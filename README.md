# complex-vpn-share

한 기기에서 켠 VPN을 다른 기기와 나눠 쓰거나, 여러 VPN(예: 우회용 VPN + Tailscale)을 동시에 쓰기 위한 설정 스크립트 모음입니다. OS와 VPN 조합별로 폴더를 나누고, 각 폴더는 **복붙 한 줄로 설치**되는 것을 목표로 합니다.

## 지원 조합

| 폴더 | 공유하는 기기 | VPN 조합 | 방식 | 상태 |
|---|---|---|---|---|
| [`android/`](android/) | (받는 쪽) 안드로이드 폰 | 맥북 vpnshare의 공유를 폰 전체에 적용 | 앱: 자동 찾기, 상호 인증, VPN 서비스 | 사용 가능 (v0.1) |
| [`macos/`](macos/) | macOS | 시스템 프록시 또는 TUN 방식 VPN(AHAspeed, Clash 계열 등) + Tailscale | LAN 프록시 (HTTP/SOCKS5) | 사용 가능 |

### 안드로이드 폰 (맥북 공유에 자동 연결)

폰에서 받아 설치: https://github.com/qkaTlehdrnf/complex-vpn-share/releases/latest/download/vpnshare-android.apk

자세한 내용은 [android/README.md](android/README.md)를 보세요.

### macOS

```bash
https_proxy=$(scutil --proxy | awk '/HTTPSEnable : 1/{e=1}/HTTPSProxy/{h=$3}/HTTPSPort/{p=$3}END{if(e&&h)print "http://"h":"p}') curl -fsSL --connect-timeout 10 --retry 3 https://raw.githubusercontent.com/qkaTlehdrnf/complex-vpn-share/main/macos/install.sh | bash
```

자세한 내용은 [macos/README.md](macos/README.md)를 보세요.

설치 후에는 이 저장소가 바뀔 때마다 맥 알림으로 알려 주며, `vpnshare update`로 적용합니다.

## 폴더 규칙

새 조합을 추가할 때는 다음을 따릅니다.

- 폴더 이름은 공유하는 쪽 기기의 OS (`macos/`, `windows/`, `android/`, `linux/`, `router/` 등). 같은 OS에서 방식이 여럿이면 하위 폴더로 나눕니다.
- 각 폴더에 `README.md`(복붙용 설치 명령, 다른 기기 설정법, 제약)와 `install.sh` 또는 그 OS의 설치 스크립트를 둡니다.
- 설치 스크립트는 다시 실행해도 안전해야 하고, 제거 방법을 함께 제공합니다.
- 폴더마다 `VERSION` 파일을 두고, 내용을 고칠 때 숫자를 올립니다. 설치된 쪽은 이 폴더의 변경을 감지해 업데이트를 알립니다.
- 계정, 구독 링크, 키 같은 비밀 정보는 저장소에 넣지 않습니다.

## 라이선스

[MIT](LICENSE)
