# macOS: VPN + Tailscale 공유

맥북에서 켜 둔 VPN(AHAspeed 등)과 Tailscale을 **같은 Wi-Fi의 다른 기기**(폰, 태블릿, 다른 PC)에 공유합니다.

폰은 VPN 앱을 한 번에 하나만 켤 수 있고 핫스팟으로는 VPN이 공유되지 않습니다. 이 도구는 맥북에 작은 프록시를 띄워서, 다른 기기가 Wi-Fi 프록시 설정만으로 맥북의 VPN과 Tailscale을 함께 쓰게 해 줍니다.

## 설치 (맥북 터미널에 복붙)

```bash
https_proxy=$(scutil --proxy | awk '/HTTPSEnable : 1/{e=1}/HTTPSProxy/{h=$3}/HTTPSPort/{p=$3}END{if(e&&h)print "http://"h":"p}') curl -fsSL --connect-timeout 10 --retry 3 https://raw.githubusercontent.com/qkaTlehdrnf/complex-vpn-share/main/macos/install.sh | bash
```

명령 앞부분은 맥에 켜진 VPN의 프록시 주소를 찾아 curl에 알려 주는 부분입니다. 터미널의 curl은 맥의 시스템 프록시 설정을 따르지 않아서, 이게 없으면 중국에서는 GitHub 접속이 멈춘 것처럼 보입니다. VPN이 꺼져 있으면 오류로 끝나니 VPN을 켜고 다시 실행하세요.

GitHub 접속이 불안정하면 자동으로 몇 번 다시 시도하고, 그래도 안 되면 미러(jsDelivr)에서 받습니다. 계속 실패하면 VPN을 규칙 모드에서 전역(Global) 모드로 잠시 바꿔 보세요.

설치 중에는 진행 막대로 단계가 표시되고, 끝나면 화면에 **프록시 서버 IP와 포트**가 나옵니다. 그 값을 다른 기기에 넣으면 끝입니다.

- 안드로이드: [VPN Share 앱](../android/)을 쓰면 수동 설정 없이 자동으로 찾아 연결합니다.
- 아이폰: 설정 → Wi-Fi → 연결된 Wi-Fi의 (i) → 프록시 구성 → 수동 → 서버/포트 입력
- 안드로이드(수동): Wi-Fi → 연결된 네트워크 설정 → 프록시 → 수동 → 호스트/포트 입력
- PC/맥: 네트워크 프록시 설정에 같은 값 (HTTP, HTTPS, SOCKS5 모두 같은 포트)

맥에서 "들어오는 연결을 허용하겠습니까?" 창이 뜨면 허용을 누르세요.

### GitHub 접속이 안 될 때 (파일로 설치)

저장소 파일을 다른 방법으로 받아 둔 경우(ZIP 다운로드, 다른 기기에서 복사 등) `macos` 폴더 안에서 바로 설치할 수 있습니다. 이때는 아무것도 내려받지 않습니다.

```bash
bash install.sh
```

Tailscale 없이 VPN 공유만 써도 됩니다. Tailscale이 꺼져 있으면 점검에서 안내만 나오고 공유는 그대로 동작합니다.

## 명령

```bash
vpnshare            # 다른 기기에 넣을 IP/포트 다시 보기
vpnshare doctor     # VPN, Tailscale, 프록시 상태 점검
vpnshare tailscale-fix   # Tailscale 대역을 시스템 프록시 예외에 다시 등록
vpnshare devices    # 등록된 기기(안드로이드 앱) 목록
vpnshare unpair 1   # 기기 등록 해제 (번호나 이름)
vpnshare lock on    # 등록된 기기만 쓰게 잠금 (끄기: lock off)
vpnshare awake off  # 기기가 쓰는 동안 맥이 잠들지 않게 하는 기능 끄기 (기본: 켜짐)
vpnshare check      # 지금 업데이트 확인
vpnshare update     # 새 버전 적용 (설정은 그대로 유지)
vpnshare version    # 현재 버전
vpnshare stop       # 공유 끄기
vpnshare start      # 공유 켜기
vpnshare logs       # 접속 로그
vpnshare uninstall  # 제거
```

## 기기 등록과 인증 (안드로이드 앱)

- 앱에서 [등록]을 누르면 맥북 화면에 확인 창이 뜹니다. 폰에 보이는 6자리 코드와 같으면 [허용]을 누르세요. 직접 요청한 것이 아니면 [거부]를 누르세요.
- 등록된 기기는 연결할 때마다 서로 인증하고, 연결되면 맥북에 알림이 뜹니다.
- 기본값은 잠금 꺼짐이라, 같은 Wi-Fi의 기기는 수동 프록시 설정으로도 쓸 수 있습니다(아이폰 등). `vpnshare lock on`을 켜면 등록된 기기만 쓸 수 있습니다.

## 업데이트

- 로그인할 때와 6시간마다 GitHub 저장소의 `macos/` 파일을 설치된 것과 비교합니다. 내용이 하나라도 다르면 **맥 알림**으로 알려 주고, `vpnshare` 명령을 실행할 때도 안내가 나옵니다. 같은 변경은 한 번만 알립니다.
- 알림만 하고 자동으로 적용하지는 않습니다. `vpnshare update`를 실행하면 내려받아 교체하고 `업데이트 완료: v이전 → v새버전`을 보여 줍니다. 포트 등 설정은 유지됩니다.
- 저장소를 고치는 사람은 `macos/VERSION`의 숫자도 함께 올려 주세요. 올리지 않아도 변경은 감지되지만, 알림에 표시되는 버전이 같게 나옵니다.
- GitHub의 raw 파일은 최대 5분쯤 캐시되므로 푸시 직후에는 감지가 조금 늦을 수 있습니다.

## 동작 방식

- 맥북의 7899 포트에서 HTTP 프록시와 SOCKS5를 함께 받습니다. 로그인 시 자동 실행됩니다.
- 목적지가 Tailscale(`100.64.0.0/10`, `*.ts.net`)이나 사설 대역이면 맥북에서 직접 연결합니다.
- 그 밖의 목적지는 AHAspeed가 시스템 프록시 모드면 그 프록시로 넘기고, TUN 모드면 그대로 내보냅니다(TUN이 VPN으로 보냄). 모드는 자동 감지합니다.
- 설치 시 맥북의 시스템 프록시 예외 목록에 Tailscale 대역을 추가해, 맥북 자체에서도 두 가지가 충돌하지 않게 합니다.

## 알아둘 점

- 맥북이 잠들면 다른 기기의 연결이 멈춥니다. 그래서 다른 기기가 공유를 쓰는 동안에는 맥북이 저절로 잠들지 않게 합니다(사용이 멈추면 5분 안에 풀림). 덮개를 닫으면 그래도 잠듭니다. 끄려면 `vpnshare awake off`.

- 다른 기기는 맥북과 **같은 Wi-Fi**에 있어야 합니다. 기기 간 통신을 막는 Wi-Fi(일부 호텔, 공용망)에서는 안 됩니다.
- 맥북 IP가 바뀌면(다른 Wi-Fi로 이동 등) `vpnshare`로 새 IP를 확인해 다시 넣어야 합니다.
- Wi-Fi 프록시를 따르지 않는 일부 앱과 UDP 트래픽(일부 게임, 통화)은 공유되지 않습니다.
- 사설 대역과 Tailscale 대역에서 온 접속만 받습니다. 공용 Wi-Fi에서 쓸 때는 인증을 거는 것을 권장합니다: `~/Library/LaunchAgents/com.vpnshare.proxy.plist`의 환경변수에 `VPNSHARE_AUTH`를 `아이디:비밀번호`로 추가한 뒤 `vpnshare restart`.
- Tailscale을 연결하면 맥의 시스템 프록시 설정이 비어 보여서, 설치 명령이 VPN 프록시를 찾지 못할 수 있습니다. **처음 설치할 때는 Tailscale을 잠시 끄고** 실행하세요. 설치 후에는 마지막으로 쓰던 VPN 프록시 주소를 기억해 두므로 Tailscale을 켜도 공유와 업데이트가 동작합니다.
- AHAspeed가 프록시 예외 목록을 덮어쓰면 `vpnshare tailscale-fix`를 다시 실행하세요.
- 포트 변경: 설치 명령 끝의 `| bash`를 `| VPNSHARE_PORT=8888 bash`로 바꿉니다.
