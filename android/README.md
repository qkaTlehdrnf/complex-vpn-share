# 안드로이드: VPN Share 앱

맥북에 설치한 [vpnshare](../macos/)의 VPN 공유에 **폰을 자동으로 연결**하는 앱입니다. Wi-Fi 프록시를 손으로 입력할 필요가 없고, 폰 전체(모든 앱)의 트래픽이 맥북의 VPN을 거칩니다.

## 설치

1. 맥북에 먼저 [vpnshare를 설치](../macos/README.md)합니다 (v1.4.0 이상).
2. 폰에서 아래 주소를 열어 APK를 받아 설치합니다. "출처를 알 수 없는 앱" 설치 허용을 물으면 허용하세요.

   https://github.com/qkaTlehdrnf/complex-vpn-share/releases/latest/download/vpnshare-android.apk

안드로이드 8.0 이상에서 동작합니다.

## 쓰는 법

**처음 한 번 (등록)**

1. 폰을 맥북과 같은 Wi-Fi에 연결하고 앱을 엽니다. 앱이 맥북을 찾아 목록에 보여 줍니다.
2. [등록]을 누르면 폰에 6자리 코드가 뜨고, 맥북 화면에 같은 코드가 적힌 확인 창이 뜹니다.
3. 코드가 같으면 맥북에서 [허용]을 누릅니다. 등록이 끝나면 이어서 바로 연결됩니다.
4. 안드로이드가 VPN 연결을 허용할지 물으면 [확인]을 누릅니다 (처음 한 번).

**그다음부터**

- 등록된 맥북과 같은 Wi-Fi에 연결되면 "연결할까요?" 알림이 옵니다. 누르면 연결됩니다.
- 앱을 열었을 때도 같은 방식으로 묻습니다.
- 끊을 때는 앱의 [연결 끊기] 또는 알림의 [연결 끊기]를 누릅니다.

**끊겼을 때**

- Wi-Fi가 잠깐 끊겼다 돌아오면(공유기 사이 이동 등) 끊지 않고 이어집니다. 30초 넘게 안 돌아오면 연결을 내려 모바일 데이터를 쓸 수 있게 하고, Wi-Fi가 돌아오면 **묻지 않고 자동으로 다시 연결**합니다.
- 시스템이 앱을 종료시킨 경우에도 자동으로 다시 시작됩니다.
- 맥북이 잠들거나 응답이 없으면 상태에 "맥북이 답하지 않음"이 표시되고, 돌아오면 그대로 이어집니다.
- 자동 재연결은 직접 [연결 끊기]를 누르기 전까지 유지됩니다. 설정에서 끌 수 있습니다.
- 앱 아래쪽 "최근 기록"에 언제 왜 끊겼는지 남습니다.

## 연결되는 조건

Wi-Fi 이름만 보고 연결하지 않습니다. 아래를 모두 통과해야 "연결할까요?"를 묻습니다.

| 단계 | 확인하는 것 |
|---|---|
| 1. 접속 | 같은 Wi-Fi에서 맥북을 찾고(방송으로 묻기 → 안 되면 주소를 하나씩 확인), 공유 포트(기본 7899)에 실제로 접속되고 vpnshare가 응답하는가 |
| 2. 맥북 인증 | 그 상대가 등록해 둔 바로 그 맥북인가 (폰이 보낸 임의 값에 맥북이 등록 토큰으로 서명해 답함) |
| 3. 폰 인증 | 이 폰이 등록된 기기인가 (맥북이 보낸 임의 값에 폰이 등록 토큰으로 서명해 답함) |
| 4. 동의 | 폰에서 [연결]을 누름. 맥북 쪽 동의는 처음 등록할 때 [허용]으로 받고, 연결될 때마다 맥북에 알림이 뜸 |

맥북에서 등록된 기기를 보거나 지우려면 터미널에서 `vpnshare devices`, `vpnshare unpair <번호>`를 씁니다. `vpnshare lock on`을 켜면 등록된 기기만 공유를 쓸 수 있습니다.

## 업데이트

- 앱이 하루에 한 번 새 버전을 확인하고, 설정의 [지금 업데이트 확인]으로 바로 확인할 수도 있습니다.
- 새 버전이 있으면 [받기]로 APK를 받아 그 위에 설치합니다. 등록한 맥북과 설정은 그대로 남고, 업데이트 후 첫 실행 때 "업데이트 완료" 안내가 뜹니다.
- 이 앱은 VPN을 다루는 네이티브 코드가 핵심이라, 웹 앱처럼 재설치 없이 바뀐 부분만 받는 방식은 쓰지 못합니다.

## 원리

| 원리 | 근거 | 이 앱에 적용한 방식 |
|---|---|---|
| 앱이 폰 전체 트래픽을 받는 가상 네트워크를 만들 수 있다 | Android [VpnService](https://developer.android.com/reference/android/net/VpnService) | 모든 트래픽을 TUN으로 받아 맥북으로 넘김. 앱 자신의 통신만 예외 |
| IP 패킷을 SOCKS5 연결로 바꿔 프록시에 실을 수 있다 | [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel), SOCKS5 [RFC 1928](https://www.rfc-editor.org/rfc/rfc1928)·[RFC 1929](https://www.rfc-editor.org/rfc/rfc1929) | 맥북 vpnshare의 SOCKS5로 연결. 사용자 이름/비밀번호로 기기 ID/토큰 사용 |
| 이름 풀이(DNS)를 프록시 쪽에서 해야 차단·오염을 피한다 | hev-socks5-tunnel의 mapdns | 폰의 DNS 질문에는 가짜 주소로 답하고, 실제 도메인 이름을 맥북에 넘겨 VPN 쪽에서 풀이 |
| 공유 비밀을 보내지 않고도 서로를 확인할 수 있다 | HMAC [RFC 2104](https://www.rfc-editor.org/rfc/rfc2104) 기반 시도-응답 | 등록 때 받은 토큰으로 양쪽이 서로의 임의 값에 서명 |
| Wi-Fi가 "인터넷 없음"으로 표시되면 폰이 모바일 데이터를 기본 경로로 쓴다 | Android [ConnectivityManager.bindProcessToNetwork](https://developer.android.com/reference/android/net/ConnectivityManager#bindProcessToNetwork(android.net.Network)) | 맥북으로 가는 통신을 Wi-Fi에 고정 |

## 참고한 것

| 대상 | 라이선스 | 어떻게 썼나 |
|---|---|---|
| [heiher/sockstun](https://github.com/heiher/sockstun) | MIT | VPN 서비스(`TProxyService`)와 빌드 구성을 바탕으로 고쳐 씀. 화면, 찾기, 등록, 인증, 알림은 새로 작성 |
| [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) | MIT | 네이티브 터널 라이브러리. 서브모듈로 포함해 그대로 빌드 |

앱 이름, 아이콘, 화면은 독자적으로 만들었습니다.

## 파일 구조

```
android/
  VERSION                     버전 (이 숫자를 올려 main 에 올리면 새 릴리스가 만들어짐)
  app/build.gradle            빌드 설정
  app/src/main/
    AndroidManifest.xml
    java/app/vpnshare/
      MainActivity.java       화면: 찾기, 등록, 연결, 업데이트
      Discovery.java          같은 Wi-Fi 에서 맥북 찾기
      Api.java                맥북과의 요청, 상호 인증
      TProxyService.java      VPN 서비스
      NetReceiver.java        Wi-Fi 연결 감지 → "연결할까요?" 알림
      Store.java, Peer.java   설정과 등록된 맥북
      State.java              연결 상태
      Events.java             최근 기록 (끊긴 이유 확인용)
      Updater.java            새 버전 확인
    jni/hev-socks5-tunnel/    네이티브 터널 (서브모듈)
```

빌드는 GitHub Actions(`.github/workflows/android.yml`)가 합니다. 직접 빌드하려면 저장소를 `--recurse-submodules`로 받은 뒤 `android/`에서 `./gradlew assembleRelease`를 실행합니다.

## 알아둘 점

- 맥북의 프록시는 TCP만 넘깁니다. UDP만 쓰는 기능(일부 게임, 일부 통화)은 동작하지 않을 수 있습니다. 웹과 대부분의 앱은 TCP로 동작합니다.
- 맥북과의 통신은 같은 Wi-Fi 안에서 암호화 없이(http) 오갑니다. 등록할 때 토큰이 한 번 전달되고, 연결 중에는 SOCKS5 인증에 토큰이 쓰입니다. 같은 Wi-Fi를 엿볼 수 있는 사람이 있는 곳(공용 Wi-Fi)에서는 등록하지 마세요. 사이트와의 통신 자체는 평소처럼 HTTPS로 보호됩니다.
- 기기 간 통신을 막는 Wi-Fi(일부 호텔, 공용망)에서는 맥북을 찾지 못합니다.
- 맥북을 못 찾으면: 맥북의 vpnshare가 v1.4.1 이상인지 확인하고(`vpnshare update`), 앱의 [주소 직접 입력]에 맥북 주소를 넣어 보세요. 폰 브라우저에서 `http://맥북주소:7899/vpnshare.json`이 열리면 맥북 쪽은 정상입니다. 방송으로 찾기는 맥북 v1.5.0 이상에서 동작합니다.
- 서명 키(`release.keystore`)는 이 공개 저장소에 들어 있습니다. 개인용으로 편하게 자동 빌드하기 위한 것이라, 서명만으로 제작자를 보증하지는 못합니다. APK는 이 저장소의 릴리스에서만 받으세요.
- 제조사의 배터리 절약 기능이 강한 폰에서는 앱이 꺼져 있을 때 "연결할까요?" 알림이 늦거나 오지 않을 수 있습니다. 그럴 때는 앱을 열면 바로 찾습니다.

## 라이선스

[MIT](../LICENSE). 포함된 hev-socks5-tunnel과 바탕이 된 sockstun도 MIT입니다.
