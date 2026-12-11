#!/bin/bash
# complex-vpn-share: macOS 설치 스크립트
#   설치 명령은 README 참고 (중국에서는 VPN 프록시를 거쳐 받아야 해서 한 줄이 조금 길다)
# 포트를 바꾸려면:  ... | VPNSHARE_PORT=8888 bash
set -eu

REPO_RAW="${VPNSHARE_REPO_RAW:-https://raw.githubusercontent.com/qkaTlehdrnf/complex-vpn-share/main/macos}"
PORT="${VPNSHARE_PORT:-7899}"
# GitHub 원본이 안 되면 미러(jsDelivr)를 차례로 시도한다. 원본 주소를 직접 지정했으면 그것만 쓴다.
if [ -n "${VPNSHARE_REPO_RAW:-}" ]; then
  SOURCES="$REPO_RAW"
else
  SOURCES="$REPO_RAW https://cdn.jsdelivr.net/gh/qkaTlehdrnf/complex-vpn-share@main/macos https://fastly.jsdelivr.net/gh/qkaTlehdrnf/complex-vpn-share@main/macos"
fi
APP_DIR="$HOME/.local/share/vpnshare"
BIN_DIR="$HOME/.local/bin"
LABEL="com.vpnshare.proxy"
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
LOG="$HOME/Library/Logs/vpnshare.log"
ULABEL="com.vpnshare.updatecheck"
UPLIST="$HOME/Library/LaunchAgents/$ULABEL.plist"
OLD_VER="${VPNSHARE_UPDATE_FROM:-}"

# 터미널의 curl 은 맥의 "시스템 프록시"를 따르지 않는다. VPN 이 프록시 모드로 켜져 있으면
# 그 주소를 찾아 curl 에 직접 넘긴다. (TUN 모드이거나 이미 https_proxy 가 있으면 그대로 둔다)
PROXY=""
detect_proxy() {
  [ -n "${https_proxy:-}${HTTPS_PROXY:-}${all_proxy:-}${ALL_PROXY:-}" ] && return 0
  PROXY="$(scutil --proxy 2>/dev/null | awk '
    /HTTPSEnable : 1/{he=1} /HTTPSProxy/{hh=$3} /HTTPSPort/{hp=$3}
    /HTTPEnable : 1/{e=1}   /HTTPProxy/{h=$3}   /HTTPPort/{p=$3}
    /SOCKSEnable : 1/{se=1} /SOCKSProxy/{sh=$3} /SOCKSPort/{sp=$3}
    END { if (he && hh && hp) print "http://" hh ":" hp
          else if (e && h && p) print "http://" h ":" p
          else if (se && sh && sp) print "socks5h://" sh ":" sp }')"
  # 자동 프록시 구성(PAC) 방식이면 PAC 파일 안의 프록시 주소를 꺼내 쓴다
  if [ -z "$PROXY" ]; then
    local pac hit
    pac="$(scutil --proxy 2>/dev/null | awk '/ProxyAutoConfigEnable : 1/{e=1} /ProxyAutoConfigURLString/{u=$3} END{if(e)print u}')"
    if [ -n "$pac" ]; then
      hit="$(curl -s -m 3 --noproxy '*' "$pac" 2>/dev/null | grep -oE '(PROXY|SOCKS5?) +[A-Za-z0-9.-]+:[0-9]+' | head -n1)"
      case "$hit" in
        PROXY*) PROXY="http://${hit##* }" ;;
        SOCKS*) PROXY="socks5h://${hit##* }" ;;
      esac
    fi
  fi
  # Tailscale 같은 다른 VPN 이 연결돼 있으면 위 결과가 비어 보인다.
  # 네트워크 서비스별 설정과 마지막으로 쓰던 주소를 확인해, 실제로 열려 있으면 쓴다.
  if [ -z "$PROXY" ]; then
    local svc out h p cand
    while IFS= read -r svc; do
      [ -n "$svc" ] || continue
      out="$(networksetup -getsecurewebproxy "$svc" 2>/dev/null || true)"
      case "$out" in *"Enabled: Yes"*) ;; *) continue ;; esac
      h="$(printf '%s\n' "$out" | awk '/^Server:/{print $2}')"
      p="$(printf '%s\n' "$out" | awk '/^Port:/{print $2}')"
      if [ -n "$h" ] && [ -n "$p" ] && [ "$p" != 0 ] && port_open "$h" "$p"; then PROXY="http://$h:$p"; break; fi
    done <<EOF_SVC
$(networksetup -listallnetworkservices 2>/dev/null | tail -n +2 | sed 's/^\*//')
EOF_SVC
    if [ -z "$PROXY" ]; then
      cand="$(head -n1 "$HOME/.local/share/vpnshare/last_upstream" 2>/dev/null || true)"
      h="${cand#*://}"; p="${h##*:}"; h="${h%:*}"
      if [ -n "$cand" ] && port_open "$h" "$p"; then PROXY="$cand"; fi
    fi
  fi
  return 0
}
# 내 컴퓨터(로컬)의 포트가 열려 있는지만 확인한다. 다른 주소는 확인 없이 통과시킨다.
port_open() {
  case "$1" in 127.*|localhost) (exec 3<>"/dev/tcp/$1/$2") 2>/dev/null ;; *) return 0 ;; esac
}
fetch() {
  if [ -n "$PROXY" ]; then curl -x "$PROXY" "$@"; else curl "$@"; fi
}
# 한 번의 연결로 네 파일을 모두 받는다 (연결 횟수를 줄여 불안정한 회선에서 실패를 줄임). $1=주소, $2=저장 폴더
fetch_set() {
  fetch -fsSL --fail-early --connect-timeout 10 -m "${FETCH_MAX:-120}" --retry "${FETCH_RETRY:-3}" --retry-delay 1 \
    "$1/VERSION" -o "$2/VERSION" "$1/install.sh" -o "$2/install.sh" \
    "$1/proxy.py" -o "$2/proxy.py" "$1/vpnshare" -o "$2/vpnshare" \
    && [ -s "$2/VERSION" ] && [ -s "$2/install.sh" ] && [ -s "$2/proxy.py" ] && [ -s "$2/vpnshare" ]
}

# 진행 막대:  [██████░░░░░░░░░░░░░░]  30%  (3/8) 설명
STEP=0
TOTAL=8
progress() {
  STEP=$((STEP + 1))
  local width=20 filled i bar=""
  filled=$((STEP * width / TOTAL))
  i=0
  while [ "$i" -lt "$width" ]; do
    if [ "$i" -lt "$filled" ]; then bar="${bar}█"; else bar="${bar}░"; fi
    i=$((i + 1))
  done
  printf '\033[1m[%s] %3d%%  (%d/%d) %s\033[0m\n' "$bar" $((STEP * 100 / TOTAL)) "$STEP" "$TOTAL" "$*"
}
die() { printf '\033[31m오류: %s\033[0m\n' "$*" >&2; exit 1; }

[ "$(uname -s)" = "Darwin" ] || die "macOS 전용입니다."

progress "환경 확인"
detect_proxy
[ -n "$PROXY" ] && echo "  VPN 프록시 감지: $PROXY (이 주소로 내려받습니다)"
# 1) python3 확인 (/usr/bin/python3 은 Xcode Command Line Tools 가 있어야 동작)
PY="$(command -v python3 || true)"
if [ -z "$PY" ] || { [ "$PY" = "/usr/bin/python3" ] && ! xcode-select -p >/dev/null 2>&1; }; then
  die "python3 가 없습니다. 터미널에서  xcode-select --install  을 실행해 설치한 뒤 다시 시도하세요."
fi
"$PY" -c 'import sys, asyncio; sys.exit(0 if sys.version_info >= (3, 8) else 1)' \
  || die "Python 3.8 이상이 필요합니다."

# 2) 파일 내려받기
mkdir -p "$APP_DIR" "$BIN_DIR" "$HOME/Library/LaunchAgents" "$HOME/Library/Logs"
TMP="$(mktemp -d)"
# 이 스크립트가 파일로 실행됐고 옆에 나머지 파일이 있으면(저장소를 통째로 받은 경우) 내려받지 않고 그것을 쓴다.
LOCAL_SRC=""
if [ -f "$0" ] && [ "$(basename "$0")" = "install.sh" ]; then
  d="$(cd "$(dirname "$0")" && pwd)"
  if [ -s "$d/VERSION" ] && [ -s "$d/proxy.py" ] && [ -s "$d/vpnshare" ]; then LOCAL_SRC="$d"; fi
fi
GOT=""
if [ -n "$LOCAL_SRC" ]; then
  progress "로컬 파일 사용 (내려받기 생략)"
  cp "$LOCAL_SRC/VERSION" "$LOCAL_SRC/install.sh" "$LOCAL_SRC/proxy.py" "$LOCAL_SRC/vpnshare" "$TMP/" && GOT="local"
else
  progress "내려받는 중 (파일 4개)"
  for src in $SOURCES; do
    if fetch_set "$src" "$TMP"; then GOT="$src"; break; fi
    echo "  ! 접속 실패: ${src%%/qkaTlehdrnf*} → 다른 경로로 다시 시도합니다"
  done
fi
[ -n "$GOT" ] || die "다운로드 실패. GitHub 과 미러 모두 접속할 수 없습니다. VPN(AHAspeed)이 연결돼 있는지 확인하고, 규칙 모드라면 잠시 전역(Global) 모드로 바꿔 다시 실행해 보세요."
case "$GOT" in *jsdelivr*) echo "  미러(jsDelivr)에서 받았습니다. 최신 반영이 조금 늦을 수 있으니 나중에  vpnshare check  를 실행해 보세요." ;; esac
progress "파일 검증 및 설치"
bash -n "$TMP/vpnshare" || die "받은 vpnshare 파일이 손상됐습니다."
"$PY" -c 'import sys; compile(open(sys.argv[1]).read(), "proxy.py", "exec")' "$TMP/proxy.py" || die "받은 proxy.py 파일이 손상됐습니다."
# 설치된 내용의 지문. vpnshare 가 GitHub 과 비교해 업데이트를 감지하는 데 쓴다.
cat "$TMP/VERSION" "$TMP/install.sh" "$TMP/proxy.py" "$TMP/vpnshare" | shasum -a 256 | cut -d' ' -f1 > "$TMP/installed.sha"
NEW_VER="$(head -n1 "$TMP/VERSION")"
mv -f "$TMP/proxy.py" "$APP_DIR/proxy.py"
mv -f "$TMP/VERSION" "$APP_DIR/VERSION"
mv -f "$TMP/installed.sha" "$APP_DIR/installed.sha"
mv -f "$TMP/vpnshare" "$BIN_DIR/vpnshare"
chmod +x "$BIN_DIR/vpnshare"
echo "$PORT" > "$APP_DIR/port"
echo "$PY" > "$APP_DIR/python"
echo "${VPNSHARE_REPO_RAW:-}" > "$APP_DIR/repo_raw"
: > "$APP_DIR/update-available"

# 3) 로그인 시 자동 실행 (LaunchAgent)
progress "로그인 시 자동 실행 등록"
cat > "$PLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>$LABEL</string>
  <key>ProgramArguments</key>
  <array><string>$PY</string><string>$APP_DIR/proxy.py</string></array>
  <key>EnvironmentVariables</key>
  <dict><key>VPNSHARE_PORT</key><string>$PORT</string></dict>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>$LOG</string>
  <key>StandardErrorPath</key><string>$LOG</string>
</dict>
</plist>
EOF
launchctl bootout "gui/$(id -u)/$LABEL" >/dev/null 2>&1 || true
launchctl bootstrap "gui/$(id -u)" "$PLIST" || die "서비스 등록 실패"

progress "업데이트 자동 확인 등록"
# 3-1) 업데이트 자동 확인 (로그인 시 + 6시간마다). 알림만 하고, 적용은 vpnshare update 로 한다.
cat > "$UPLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>$ULABEL</string>
  <key>ProgramArguments</key>
  <array><string>/bin/bash</string><string>$BIN_DIR/vpnshare</string><string>auto-check</string></array>
  <key>RunAtLoad</key><true/>
  <key>StartInterval</key><integer>21600</integer>
  <key>StandardOutPath</key><string>$LOG</string>
  <key>StandardErrorPath</key><string>$LOG</string>
</dict>
</plist>
EOF
launchctl bootout "gui/$(id -u)/$ULABEL" >/dev/null 2>&1 || true
launchctl bootstrap "gui/$(id -u)" "$UPLIST" || echo "  ! 업데이트 자동 확인 등록 실패 (vpnshare check 로 수동 확인 가능)"

# 4) PATH 등록
case ":$PATH:" in
  *":$BIN_DIR:"*) ;;
  *)
    RC="$HOME/.zshrc"
    if ! grep -qs '\.local/bin' "$RC"; then
      printf '\n# vpnshare\nexport PATH="$HOME/.local/bin:$PATH"\n' >> "$RC"
    fi
    ;;
esac

# 5) Tailscale 과 같이 쓰기 위한 프록시 예외 설정
progress "Tailscale 공존 설정 (Tailscale 을 안 써도 무해)"
"$BIN_DIR/vpnshare" tailscale-fix || true

# 6) 점검 + 안내
sleep 2
progress "동작 점검"
"$BIN_DIR/vpnshare" doctor || true
progress "완료"
"$BIN_DIR/vpnshare" info
if [ -n "$OLD_VER" ]; then
  printf '\033[32m✔ 업데이트 완료: v%s → v%s\033[0m\n' "$OLD_VER" "$NEW_VER"
  osascript -e "display notification \"v$OLD_VER → v$NEW_VER 업데이트 완료\" with title \"vpnshare\"" >/dev/null 2>&1 || true
else
  echo "설치 완료 (v$NEW_VER). 새 터미널에서  vpnshare  명령을 쓸 수 있습니다. (지금 바로 쓰려면: $BIN_DIR/vpnshare)"
  echo "GitHub 저장소가 바뀌면 맥 알림으로 알려 줍니다. 적용은  vpnshare update"
fi
echo "맥에서 '들어오는 연결 허용' 창이 뜨면 [허용] 을 누르세요."
