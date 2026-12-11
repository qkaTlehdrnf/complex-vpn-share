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
import ipaddress
import os
import re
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


LAST_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "last_upstream")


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
    import socket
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
    if AUTH or 0 not in methods:
        cw.write(b"\x05\xff")
        return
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


def local_page(cw, path, host_header):
    me = host_header or ("127.0.0.1:%d" % PORT)
    if ":" not in me.rsplit("]", 1)[-1]:
        me += ":%d" % PORT
    if path.startswith("/proxy.pac"):
        body = ('function FindProxyForURL(url, host) { return "PROXY %s; DIRECT"; }\n' % me).encode()
        http_reply(cw, 200, "OK", body, "application/x-ns-proxy-autoconfig")
        return
    up = get_upstream()
    mode = "%s://%s:%d (프록시 모드)" % up if up else "직접 연결 (TUN 모드이거나 VPN 꺼짐)"
    body = ("vpnshare 동작 중\n프록시 주소: %s\nVPN 경로: %s\nPAC: http://%s/proxy.pac\n" % (me, mode, me)).encode()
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
        local_page(cw, target, hget("host"))
        return

    if AUTH:
        want = "Basic " + base64.b64encode(AUTH.encode()).decode()
        if hget("proxy-authorization") != want:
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


async def handle(cr, cw):
    peer = (cw.get_extra_info("peername") or ("?",))[0]
    try:
        if not client_allowed(peer):
            log(peer, "거부 (허용되지 않은 대역)")
            return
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


async def main():
    server = await asyncio.start_server(handle, host=None, port=PORT, reuse_address=True)
    up = get_upstream()
    log("vpnshare listening on port %d, upstream=%s" % (PORT, "%s://%s:%d" % up if up else "direct"))
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        sys.exit(0)
