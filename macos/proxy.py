#!/usr/bin/env python3
"""vpnshare proxy - 맥북의 VPN(AHAspeed 등)과 Tailscale을 다른 기기에 공유하는 LAN 프록시.

- 한 포트에서 HTTP 프록시(CONNECT 포함)와 SOCKS5를 함께 받는다.
- Tailscale 대역(100.64.0.0/10, *.ts.net)과 사설 대역은 맥에서 직접 연결한다.
- 그 밖의 목적지는 맥의 시스템 프록시(AHAspeed 프록시 모드)가 켜져 있으면 그쪽으로 넘기고,
  꺼져 있으면(TUN 모드) 그냥 직접 연결한다. TUN이 알아서 VPN으로 보낸다.
- 표준 라이브러리만 사용한다 (Python 3.8+).
"""
import asyncio
import base64
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import socket
import subprocess
import sys
import time
import urllib.request
from urllib.parse import urlsplit

PORT = int(os.environ.get("VPNSHARE_PORT", "7899"))
AUTH = os.environ.get("VPNSHARE_AUTH", "")  # "user:pass" 를 주면 HTTP 프록시 인증 사용
UPSTREAM_OVERRIDE = os.environ.get("VPNSHARE_UPSTREAM", "")  # http://h:p | socks5://h:p | direct
NO_DIRECT = os.environ.get("VPNSHARE_NO_DIRECT", "") == "1"  # 테스트용
CONNECT_TIMEOUT = 15

APP_DIR = os.path.dirname(os.path.abspath(__file__))
PAIR_FILE = os.path.join(APP_DIR, "paired.json")   # 등록(페어링)된 기기와 토큰
ID_FILE = os.path.join(APP_DIR, "mac_id")
LOCK_FILE = os.path.join(APP_DIR, "lock")          # 이 파일이 있으면 등록된 기기만 프록시 사용 가능
OSASCRIPT = os.environ.get("VPNSHARE_OSASCRIPT", "osascript")

DIRECT_NETS = [ipaddress.ip_network(n) for n in (
    "100.64.0.0/10", "fd7a:115c:a1e0::/48",          # Tailscale
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",  # 사설망
    "127.0.0.0/8", "169.254.0.0/16", "::1/128", "fc00::/7", "fe80::/10",
)]
DIRECT_SUFFIXES = (".ts.net", ".local", ".lan")

# 프록시를 쓸 수 있는 클라이언트: 같은 LAN, Tailscale 기기, 맥 자신
ALLOWED_CLIENTS = DIRECT_NETS


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def to_ip(host):
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return None
    if ip.version == 6 and ip.ipv4_mapped:
        return ip.ipv4_mapped
    return ip


def is_direct(host):
    if NO_DIRECT:
        return False
    ip = to_ip(host)
    if ip is not None:
        return any(ip in n for n in DIRECT_NETS if n.version == ip.version)
    h = host.lower().rstrip(".")
    return "." not in h or h.endswith(DIRECT_SUFFIXES)


def client_allowed(peer):
    ip = to_ip(peer.split("%")[0])
    if ip is None:
        return False
    return any(ip in n for n in ALLOWED_CLIENTS if n.version == ip.version)


# ---------------------------------------------------------------- upstream 감지
_up_cache = (0.0, None)
_pac_cache = {}


def _parse_url(u):
    s = urlsplit(u)
    if s.scheme in ("http", "socks5") and s.hostname and s.port:
        return (s.scheme, s.hostname, s.port)
    return None


def _from_pac(url):
    now = time.time()
    hit = _pac_cache.get(url)
    if hit and now - hit[0] < 60:
        return hit[1]
    res = None
    try:
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        body = opener.open(url, timeout=2).read(200000).decode("utf-8", "replace")
        m = re.search(r"\b(PROXY|SOCKS5|SOCKS)\s+([\w.\-]+):(\d+)", body)
        if m:
            res = ("http" if m.group(1) == "PROXY" else "socks5", m.group(2), int(m.group(3)))
    except Exception:
        pass
    _pac_cache[url] = (now, res)
    return res


def _detect_upstream():
    if UPSTREAM_OVERRIDE:
        return None if UPSTREAM_OVERRIDE == "direct" else _parse_url(UPSTREAM_OVERRIDE)
    try:
        out = subprocess.run(["scutil", "--proxy"], capture_output=True, text=True, timeout=3).stdout
    except Exception:
        return None
    kv = dict(re.findall(r"^\s*(\w+)\s*:\s*(\S+)\s*$", out, re.M))
    res = None
    for key, scheme in (("HTTPS", "http"), ("HTTP", "http"), ("SOCKS", "socks5")):
        if kv.get(key + "Enable") == "1" and kv.get(key + "Proxy") and kv.get(key + "Port"):
            res = (scheme, kv[key + "Proxy"], int(kv[key + "Port"]))
            break
    if res is None and kv.get("ProxyAutoConfigEnable") == "1" and kv.get("ProxyAutoConfigURLString"):
        res = _from_pac(kv["ProxyAutoConfigURLString"])
    if res and res[2] == PORT and is_loopback(res[1]):
        return None  # 자기 자신을 가리키면 무시
    if res:
        _save_last(res)
        return res
    # Tailscale 같은 다른 VPN 이 연결되면 맥의 "현재" 시스템 프록시가 비어 보인다.
    # 그럴 때는 네트워크 서비스별 설정과 마지막으로 쓰던 주소를 확인해, 실제로 열려 있으면 쓴다.
    for cand in _from_services() + _load_last():
        if not (cand[2] == PORT and is_loopback(cand[1])) and _listening(cand[1], cand[2]):
            return cand
    return None


LAST_FILE = os.path.join(APP_DIR, "last_upstream")


def _save_last(res):
    try:
        line = "%s://%s:%d" % res
        if not os.path.exists(LAST_FILE) or open(LAST_FILE).read().strip() != line:
            with open(LAST_FILE, "w") as f:
                f.write(line + "\n")
    except Exception:
        pass


def _load_last():
    try:
        r = _parse_url(open(LAST_FILE).read().strip())
        return [r] if r else []
    except Exception:
        return []


def _listening(host, port):
    try:
        socket.create_connection((host, port), timeout=0.5).close()
        return True
    except Exception:
        return False


def _from_services():
    found = []
    try:
        out = subprocess.run(["networksetup", "-listallnetworkservices"],
                             capture_output=True, text=True, timeout=3).stdout
        for svc in [l.lstrip("*").strip() for l in out.splitlines()[1:] if l.strip()]:
            for flag, scheme in (("-getsecurewebproxy", "http"), ("-getwebproxy", "http"),
                                 ("-getsocksfirewallproxy", "socks5")):
                o = subprocess.run(["networksetup", flag, svc], capture_output=True, text=True, timeout=3).stdout
                kv = dict(re.findall(r"^(\w[\w ]*):\s*(\S+)\s*$", o, re.M))
                if kv.get("Enabled") == "Yes" and kv.get("Server") and kv.get("Port", "0") != "0":
                    cand = (scheme, kv["Server"], int(kv["Port"]))
                    if cand not in found:
                        found.append(cand)
                    break
    except Exception:
        pass
    return found


def is_loopback(host):
    ip = to_ip(host)
    return host == "localhost" or (ip is not None and ip.is_loopback)


def get_upstream():
    global _up_cache
    now = time.time()
    if now - _up_cache[0] > (5 if _up_cache[1] else 10):
        _up_cache = (now, _detect_upstream())
    return _up_cache[1]


# ---------------------------------------------------------------- 기기 등록(페어링)과 상호 인증
# 등록:  폰이 6자리 코드를 보내면 맥 화면에 확인 창을 띄우고, 사람이 허용해야 토큰을 발급한다.
# 인증:  hello 에서 맥이 HMAC(토큰, "mac:"+폰의 nonce) 로 자신을 증명하고 challenge 를 준다.
#        connect 에서 폰이 HMAC(토큰, "dev:"+challenge) 로 자신을 증명한다. 토큰 자체는 오가지 않는다.
# 사용:  SOCKS5 사용자 이름/비밀번호 = 기기 ID/토큰.
_challenges = {}
_notified = {}
_pair_busy = False


def app_version():
    try:
        return open(os.path.join(APP_DIR, "VERSION")).readline().strip()
    except Exception:
        return "?"


def mac_id():
    try:
        v = open(ID_FILE).read().strip()
        if v:
            return v
    except Exception:
        pass
    v = secrets.token_hex(8)
    try:
        with open(ID_FILE, "w") as f:
            f.write(v + "\n")
    except Exception:
        pass
    return v


_name_cache = None


def mac_name():
    global _name_cache
    if _name_cache is None:
        try:
            _name_cache = subprocess.run(["scutil", "--get", "ComputerName"], capture_output=True,
                                         text=True, timeout=3).stdout.strip()
        except Exception:
            _name_cache = ""
        _name_cache = _name_cache or socket.gethostname()
    return _name_cache


def load_paired():
    try:
        with open(PAIR_FILE) as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def save_paired(d):
    tmp = PAIR_FILE + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(d, f, ensure_ascii=False, indent=1)
    os.replace(tmp, PAIR_FILE)


def locked():
    return os.path.exists(LOCK_FILE)


def check_device(dev_id, token):
    ent = load_paired().get(dev_id or "")
    return bool(ent) and hmac.compare_digest(str(ent.get("token", "")), token or "")


def _mac(token, msg):
    return hmac.new(token.encode(), msg.encode(), hashlib.sha256).hexdigest()


def _clean_id(v):
    v = str(v or "")
    return v if re.fullmatch(r"[A-Za-z0-9_-]{8,64}", v) else ""


def _clean_name(v):
    v = re.sub(r"[\x00-\x1f\"\\]", "", str(v or "")).strip()[:40]
    return v or "이름 없는 기기"


async def _osascript(script_lines, arg, timeout):
    args = [OSASCRIPT]
    for line in script_lines:
        args += ["-e", line]
    args.append(arg)
    try:
        proc = await asyncio.create_subprocess_exec(*args, stdout=asyncio.subprocess.PIPE,
                                                    stderr=asyncio.subprocess.DEVNULL)
        out, _ = await asyncio.wait_for(proc.communicate(), timeout)
        return out.decode("utf-8", "replace")
    except Exception:
        return ""


async def notify(msg):
    await _osascript(["on run argv", 'display notification (item 1 of argv) with title "vpnshare"', "end run"], msg, 10)


async def ask_allow(msg):
    """맥 화면에 허용/거부 창을 띄운다. 'allow' | 'deny' | 'timeout'"""
    out = await _osascript([
        "on run argv",
        'display dialog (item 1 of argv) with title "vpnshare 기기 등록" buttons {"거부", "허용"} '
        'default button "거부" cancel button "거부" giving up after 60',
        "end run"], msg, 75)
    if "gave up:true" in out:
        return "timeout"
    return "allow" if "button returned:허용" in out else "deny"


async def api_pair(body, peer):
    global _pair_busy
    try:
        d = json.loads(body.decode("utf-8"))
    except Exception:
        return {"ok": False, "reason": "bad_request"}
    dev_id, name = _clean_id(d.get("device_id")), _clean_name(d.get("device_name"))
    code = re.sub(r"\D", "", str(d.get("code", "")))
    if not dev_id or len(code) != 6:
        return {"ok": False, "reason": "bad_request"}
    if _pair_busy:
        return {"ok": False, "reason": "busy"}
    _pair_busy = True
    try:
        log(peer, "등록 요청:", name)
        asyncio.ensure_future(notify("'%s' 기기가 등록을 요청했습니다. 확인 창을 봐 주세요." % name))
        ans = await ask_allow("'%s' (%s) 기기가 이 맥의 VPN 공유에 등록하려고 합니다.\n\n"
                              "폰 화면에 보이는 코드가  %s %s  와 같으면 [허용]을 누르세요.\n"
                              "직접 요청한 것이 아니면 [거부]를 누르세요." % (name, peer, code[:3], code[3:]))
    finally:
        _pair_busy = False
    if ans != "allow":
        log(peer, "등록", "시간 초과" if ans == "timeout" else "거부", name)
        return {"ok": False, "reason": "timeout" if ans == "timeout" else "denied"}
    token = secrets.token_hex(32)
    paired = load_paired()
    paired[dev_id] = {"name": name, "token": token, "paired_at": time.strftime("%Y-%m-%d %H:%M:%S")}
    save_paired(paired)
    log(peer, "등록 완료:", name)
    return {"ok": True, "token": token, "mac_id": mac_id(), "mac_name": mac_name()}


def api_hello(query):
    q = dict(p.split("=", 1) for p in query.split("&") if "=" in p)
    dev_id, nonce = _clean_id(q.get("device")), q.get("nonce", "")
    ent = load_paired().get(dev_id)
    if not ent or not re.fullmatch(r"[0-9a-f]{16,64}", nonce):
        return {"ok": False, "reason": "unpaired", "mac_id": mac_id(), "mac_name": mac_name()}
    challenge = secrets.token_hex(16)
    now = time.time()
    for k in [k for k, v in _challenges.items() if v[1] < now]:
        del _challenges[k]
    _challenges[dev_id] = (challenge, now + 60)
    return {"ok": True, "mac_id": mac_id(), "mac_name": mac_name(),
            "proof": _mac(ent["token"], "mac:" + nonce), "challenge": challenge}


async def api_connect(body, peer):
    try:
        d = json.loads(body.decode("utf-8"))
    except Exception:
        return {"ok": False, "reason": "bad_request"}
    dev_id = _clean_id(d.get("device_id"))
    ent = load_paired().get(dev_id)
    ch = _challenges.pop(dev_id, None)
    if not ent or not ch or ch[1] < time.time():
        return {"ok": False, "reason": "unpaired" if not ent else "expired"}
    if not hmac.compare_digest(_mac(ent["token"], "dev:" + ch[0]), str(d.get("proof", ""))):
        log(peer, "인증 실패:", ent.get("name"))
        return {"ok": False, "reason": "auth_failed"}
    log(peer, "인증 성공, 연결:", ent.get("name"))
    if time.time() - _notified.get(dev_id, 0) > 60:
        _notified[dev_id] = time.time()
        asyncio.ensure_future(notify("'%s' 기기가 VPN 공유에 연결했습니다." % ent.get("name")))
    return {"ok": True, "mac_id": mac_id(), "mac_name": mac_name()}


# ---------------------------------------------------------------- 연결
def hostport(host, port):
    return ("[%s]:%d" if ":" in host else "%s:%d") % (host, port)


async def open_tunnel(host, port):
    """목적지까지의 (reader, writer, 경로) 를 돌려준다."""
    up = None if is_direct(host) else get_upstream()
    if up is None:
        r, w = await asyncio.wait_for(asyncio.open_connection(host, port), CONNECT_TIMEOUT)
        return r, w, "direct"
    scheme, uh, uport = up
    r, w = await asyncio.wait_for(asyncio.open_connection(uh, uport), CONNECT_TIMEOUT)
    try:
        if scheme == "http":
            hp = hostport(host, port)
            w.write(("CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\n" % (hp, hp)).encode())
            await w.drain()
            head = await asyncio.wait_for(r.readuntil(b"\r\n\r\n"), CONNECT_TIMEOUT)
            if head.split(b" ", 2)[1] != b"200":
                raise OSError("upstream refused: " + head.split(b"\r\n", 1)[0].decode("latin-1"))
        else:
            w.write(b"\x05\x01\x00")
            await w.drain()
            if await asyncio.wait_for(r.readexactly(2), CONNECT_TIMEOUT) != b"\x05\x00":
                raise OSError("upstream socks auth refused")
            hb = host.encode("idna") if to_ip(host) is None else host.encode()
            w.write(b"\x05\x01\x00\x03" + bytes([len(hb)]) + hb + port.to_bytes(2, "big"))
            await w.drain()
            rep = await asyncio.wait_for(r.readexactly(4), CONNECT_TIMEOUT)
            if rep[1] != 0:
                raise OSError("upstream socks error %d" % rep[1])
            n = {1: 4, 4: 16}.get(rep[3])
            if n is None:
                n = (await r.readexactly(1))[0]
            await r.readexactly(n + 2)
    except Exception:
        w.close()
        raise
    return r, w, "vpn"


async def pipe(reader, writer):
    try:
        while True:
            data = await reader.read(65536)
            if not data:
                break
            writer.write(data)
            await writer.drain()
    except Exception:
        pass
    finally:
        try:
            if writer.can_write_eof():
                writer.write_eof()
        except Exception:
            pass


async def relay(cr, cw, ur, uw):
    await asyncio.gather(pipe(cr, uw), pipe(ur, cw))
    for w in (cw, uw):
        try:
            w.close()
        except Exception:
            pass


# ---------------------------------------------------------------- 핸들러
def http_reply(cw, code, reason, body=b"", ctype="text/plain; charset=utf-8", extra=""):
    cw.write(("HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\n%sConnection: close\r\n\r\n"
              % (code, reason, ctype, len(body), extra)).encode() + body)


async def handle_socks(cr, cw, peer):
    nmethods = (await cr.readexactly(1))[0]
    methods = await cr.readexactly(nmethods)
    if 2 in methods and not AUTH:
        # 등록된 기기: 사용자 이름 = 기기 ID, 비밀번호 = 토큰
        cw.write(b"\x05\x02")
        await cw.drain()
        if (await cr.readexactly(1))[0] != 1:
            return
        user = (await cr.readexactly((await cr.readexactly(1))[0])).decode("utf-8", "replace")
        pw = (await cr.readexactly((await cr.readexactly(1))[0])).decode("utf-8", "replace")
        if not check_device(user, pw):
            log(peer, "SOCKS 인증 실패")
            cw.write(b"\x01\x01")
            return
        cw.write(b"\x01\x00")
        await cw.drain()
    elif AUTH or 0 not in methods or locked():
        cw.write(b"\x05\xff")
        return
    else:
        cw.write(b"\x05\x00")
        await cw.drain()
    ver, cmd, _, atyp = await cr.readexactly(4)
    if atyp == 1:
        host = str(ipaddress.IPv4Address(await cr.readexactly(4)))
    elif atyp == 4:
        host = str(ipaddress.IPv6Address(await cr.readexactly(16)))
    elif atyp == 3:
        host = (await cr.readexactly((await cr.readexactly(1))[0])).decode("latin-1")
    else:
        return
    port = int.from_bytes(await cr.readexactly(2), "big")
    if cmd != 1:
        cw.write(b"\x05\x07\x00\x01" + bytes(6))
        return
    try:
        ur, uw, via = await open_tunnel(host, port)
    except Exception as e:
        log(peer, "SOCKS", hostport(host, port), "FAIL", e)
        cw.write(b"\x05\x05\x00\x01" + bytes(6))
        return
    log(peer, "SOCKS", hostport(host, port), via)
    cw.write(b"\x05\x00\x00\x01" + bytes(6))
    await cw.drain()
    await relay(cr, cw, ur, uw)


def send_json(cw, obj, code=200):
    http_reply(cw, code, "OK" if code == 200 else "Error",
               json.dumps(obj, ensure_ascii=False).encode("utf-8"), "application/json; charset=utf-8")


async def local_page(cw, method, path, host_header, body, peer):
    me = host_header or ("127.0.0.1:%d" % PORT)
    if ":" not in me.rsplit("]", 1)[-1]:
        me += ":%d" % PORT
    route, _, query = path.partition("?")
    if route == "/vpnshare.json":
        send_json(cw, {"app": "vpnshare", "version": app_version(), "mac_id": mac_id(),
                       "mac_name": mac_name(), "port": PORT, "lock": locked()})
        return
    if route == "/vpnshare/hello":
        send_json(cw, api_hello(query))
        return
    if route == "/vpnshare/pair" and method == "POST":
        send_json(cw, await api_pair(body, peer))
        return
    if route == "/vpnshare/connect" and method == "POST":
        send_json(cw, await api_connect(body, peer))
        return
    if path.startswith("/proxy.pac"):
        body = ('function FindProxyForURL(url, host) { return "PROXY %s; DIRECT"; }\n' % me).encode()
        http_reply(cw, 200, "OK", body, "application/x-ns-proxy-autoconfig")
        return
    up = get_upstream()
    mode = "%s://%s:%d (프록시 모드)" % up if up else "직접 연결 (TUN 모드이거나 VPN 꺼짐)"
    body = ("vpnshare 동작 중 (v%s)\n프록시 주소: %s\nVPN 경로: %s\nPAC: http://%s/proxy.pac\n등록된 기기: %d대%s\n"
            % (app_version(), me, mode, me, len(load_paired()), " (등록된 기기만 허용)" if locked() else "")).encode()
    http_reply(cw, 200, "OK", body)


async def handle_http(first, cr, cw, peer):
    head = first + await asyncio.wait_for(cr.readuntil(b"\r\n\r\n"), 30)
    lines = head[:-4].decode("latin-1").split("\r\n")
    try:
        method, target, version = lines[0].split(" ", 2)
    except ValueError:
        http_reply(cw, 400, "Bad Request")
        return
    headers = [l.split(":", 1) for l in lines[1:] if ":" in l]
    hget = lambda name: next((v.strip() for k, v in headers if k.strip().lower() == name), "")

    if target.startswith("/"):
        body = b""
        try:
            n = min(int(hget("content-length") or 0), 65536)
        except ValueError:
            n = 0
        if n > 0:
            body = await asyncio.wait_for(cr.readexactly(n), 15)
        await local_page(cw, method.upper(), target, hget("host"), body, peer)
        return

    if AUTH or locked():
        got = hget("proxy-authorization")
        okay = False
        if AUTH:
            okay = got == "Basic " + base64.b64encode(AUTH.encode()).decode()
        if not okay and got.startswith("Basic "):
            try:
                u, _, pw = base64.b64decode(got[6:]).decode("utf-8").partition(":")
                okay = check_device(u, pw)
            except Exception:
                okay = False
        if not okay:
            http_reply(cw, 407, "Proxy Authentication Required",
                       extra='Proxy-Authenticate: Basic realm="vpnshare"\r\n')
            return

    if method.upper() == "CONNECT":
        host, _, p = target.rpartition(":")
        host = host.strip("[]")
        try:
            port = int(p)
            ur, uw, via = await open_tunnel(host, port)
        except Exception as e:
            log(peer, "CONNECT", target, "FAIL", e)
            http_reply(cw, 502, "Bad Gateway", str(e).encode())
            return
        log(peer, "CONNECT", target, via)
        cw.write(b"HTTP/1.1 200 Connection established\r\n\r\n")
        await cw.drain()
        await relay(cr, cw, ur, uw)
        return

    s = urlsplit(target)
    if s.scheme != "http" or not s.hostname:
        http_reply(cw, 400, "Bad Request")
        return
    host, port = s.hostname, s.port or 80
    path = (s.path or "/") + ("?" + s.query if s.query else "")
    try:
        ur, uw, via = await open_tunnel(host, port)
    except Exception as e:
        log(peer, method, target, "FAIL", e)
        http_reply(cw, 502, "Bad Gateway", str(e).encode())
        return
    log(peer, method, hostport(host, port), via)
    drop = ("proxy-connection", "proxy-authorization", "connection")
    out = ["%s %s %s" % (method, path, version)]
    out += ["%s:%s" % (k, v) for k, v in headers if k.strip().lower() not in drop]
    out += ["Connection: close", "", ""]
    uw.write("\r\n".join(out).encode("latin-1"))
    await uw.drain()
    await relay(cr, cw, ur, uw)


_awake = {"proc": None, "at": 0.0}
NO_AWAKE_FILE = os.path.join(APP_DIR, "no_awake")


def keep_awake():
    """다른 기기가 쓰는 동안에는 맥이 저절로 잠들지 않게 한다 (화면은 꺼질 수 있고, 덮개를 닫으면 잠든다).
    5분짜리 caffeinate 를 띄워 두고, 사용이 이어지면 4분마다 새로 띄운다. 사용이 멈추면 저절로 끝난다."""
    now = time.time()
    if now - _awake["at"] < 240 or os.path.exists(NO_AWAKE_FILE):
        return
    _awake["at"] = now
    try:
        if _awake["proc"] is not None:
            _awake["proc"].poll()
        _awake["proc"] = subprocess.Popen(["caffeinate", "-i", "-t", "300"],
                                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except Exception:
        pass


async def handle(cr, cw):
    peer = (cw.get_extra_info("peername") or ("?",))[0]
    try:
        if not client_allowed(peer):
            log(peer, "거부 (허용되지 않은 대역)")
            return
        if not is_loopback(peer.split("%")[0]):
            keep_awake()
        first = await asyncio.wait_for(cr.readexactly(1), 30)
        if first == b"\x05":
            await handle_socks(cr, cw, peer)
        else:
            await handle_http(first, cr, cw, peer)
        await cw.drain()
    except (asyncio.IncompleteReadError, asyncio.TimeoutError, ConnectionError, asyncio.LimitOverrunError):
        pass
    except Exception as e:
        log(peer, "오류", repr(e))
    finally:
        try:
            cw.close()
        except Exception:
            pass


class DiscoveryResponder(asyncio.DatagramProtocol):
    """같은 Wi-Fi 의 기기가 UDP 방송으로 "vpnshare-discover" 를 보내면 내 정보를 답한다 (앱의 자동 찾기용)."""

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data, addr):
        if data.strip() != b"vpnshare-discover" or not client_allowed(addr[0]):
            return
        info = {"app": "vpnshare", "version": app_version(), "mac_id": mac_id(),
                "mac_name": mac_name(), "port": PORT, "lock": locked()}
        try:
            self.transport.sendto(json.dumps(info, ensure_ascii=False).encode("utf-8"), addr)
        except Exception:
            pass


async def main():
    server = await asyncio.start_server(handle, host=None, port=PORT, reuse_address=True)
    try:
        await asyncio.get_running_loop().create_datagram_endpoint(
            DiscoveryResponder, local_addr=("0.0.0.0", PORT), allow_broadcast=True)
    except Exception as e:
        log("자동 찾기 응답(UDP)을 켜지 못함:", e)
    up = get_upstream()
    log("vpnshare listening on port %d, upstream=%s" % (PORT, "%s://%s:%d" % up if up else "direct"))
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        sys.exit(0)
