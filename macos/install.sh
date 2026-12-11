#!/bin/bash
# complex-vpn-share: macOS 설치 스크립트
#   설치 명령은 README 참고 (중국에서는 VPN 프록시를 거쳐 받아야 해서 한 줄이 조금 길다)
# 포트를 바꾸려면:  ... | VPNSHARE_PORT=8888 bash
set -eu

REPO_RAW="${VPNSHARE_REPO_RAW:-https://raw.githubusercontent.com/qkaTlehdrnf/complex-vpn-share/main/macos}"
PORT="${VPNSHARE_PORT:-7899}"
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
  return 0
}
fetch() {
  if [ -n "$PROXY" ]; then curl -x "$PROXY" "$@"; else curl "$@"; fi
}

# 진행 막대:  [██████░░░░░░░░░░░░░░]  30%  (3/11) 설명
STEP=0
TOTAL=11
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
for f in VERSION install.sh proxy.py vpnshare; do
  progress "내려받는 중: $f"
  fetch -fsSL --connect-timeout 10 -m 60 "$REPO_RAW/$f" -o "$TMP/$f" \
    || die "$f 다운로드 실패. GitHub 에 접속할 수 없습니다. VPN(AHAspeed)이 연결돼 있는지 확인하세요."
  [ -s "$TMP/$f" ] || die "$f 가 비어 있습니다."
done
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
echo "$REPO_RAW" > "$APP_DIR/repo_raw"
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
progress "Tailscale 공존 설정"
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
