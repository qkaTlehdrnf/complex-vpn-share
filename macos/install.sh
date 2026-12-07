#!/bin/bash
# complex-vpn-share: macOS 설치 스크립트
#   curl -fsSL https://raw.githubusercontent.com/qkaTlehdrnf/complex-vpn-share/main/macos/install.sh | bash
# 포트를 바꾸려면:  ... | VPNSHARE_PORT=8888 bash
set -eu

REPO_RAW="${VPNSHARE_REPO_RAW:-https://raw.githubusercontent.com/qkaTlehdrnf/complex-vpn-share/main/macos}"
PORT="${VPNSHARE_PORT:-7899}"
APP_DIR="$HOME/.local/share/vpnshare"
BIN_DIR="$HOME/.local/bin"
LABEL="com.vpnshare.proxy"
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
LOG="$HOME/Library/Logs/vpnshare.log"

say() { printf '\033[1m==> %s\033[0m\n' "$*"; }
die() { printf '\033[31m오류: %s\033[0m\n' "$*" >&2; exit 1; }

[ "$(uname -s)" = "Darwin" ] || die "macOS 전용입니다."

# 1) python3 확인 (/usr/bin/python3 은 Xcode Command Line Tools 가 있어야 동작)
PY="$(command -v python3 || true)"
if [ -z "$PY" ] || { [ "$PY" = "/usr/bin/python3" ] && ! xcode-select -p >/dev/null 2>&1; }; then
  die "python3 가 없습니다. 터미널에서  xcode-select --install  을 실행해 설치한 뒤 다시 시도하세요."
fi
"$PY" -c 'import sys, asyncio; sys.exit(0 if sys.version_info >= (3, 8) else 1)' \
  || die "Python 3.8 이상이 필요합니다."

# 2) 파일 내려받기
say "파일 설치 중"
mkdir -p "$APP_DIR" "$BIN_DIR" "$HOME/Library/LaunchAgents" "$HOME/Library/Logs"
curl -fsSL "$REPO_RAW/proxy.py" -o "$APP_DIR/proxy.py.new" || die "proxy.py 다운로드 실패 (VPN 이 켜져 있는지 확인)"
curl -fsSL "$REPO_RAW/vpnshare" -o "$BIN_DIR/vpnshare.new" || die "vpnshare 다운로드 실패"
mv -f "$APP_DIR/proxy.py.new" "$APP_DIR/proxy.py"
mv -f "$BIN_DIR/vpnshare.new" "$BIN_DIR/vpnshare"
chmod +x "$BIN_DIR/vpnshare"
echo "$PORT" > "$APP_DIR/port"

# 3) 로그인 시 자동 실행 (LaunchAgent)
say "자동 실행 등록 중"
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
say "Tailscale 공존 설정 중"
"$BIN_DIR/vpnshare" tailscale-fix || true

# 6) 점검 + 안내
sleep 2
say "점검"
"$BIN_DIR/vpnshare" doctor || true
"$BIN_DIR/vpnshare" info
echo "설치 완료. 새 터미널에서  vpnshare  명령을 쓸 수 있습니다. (지금 바로 쓰려면: $BIN_DIR/vpnshare)"
echo "맥에서 '들어오는 연결 허용' 창이 뜨면 [허용] 을 누르세요."
