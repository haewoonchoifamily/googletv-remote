# 📺 Google TV Wi-Fi 리모컨

같은 Wi-Fi에 있는 Google TV / Android TV를 휴대폰으로 조작하는 리모컨입니다.
구글 공식 리모컨과 같은 **Android TV Remote 프로토콜 v2** (TLS + protobuf, 포트 6466/6467)를 사용합니다.

## 📱 안드로이드 앱 (추천)

**[⬇️ GoogleTVRemote.apk 내려받기](https://github.com/haewoonchoifamily/googletv-remote/releases/latest/download/GoogleTVRemote.apk)**

1. 휴대폰에서 위 링크를 눌러 APK를 내려받습니다.
2. 파일을 열어 설치합니다. ("출처를 알 수 없는 앱" 설치 허용이 필요할 수 있습니다)
3. 앱을 열면 **같은 Wi-Fi의 TV를 자동으로 검색** → 조작할 TV 선택
4. TV 화면에 뜬 **6자리 코드** 입력 → 끝 (최초 1회만)

```
[휴대폰 앱] ──TLS 6466/6467──▶ [Google TV]      (서버 불필요)
```

### 기능
- 전원, 입력 전환, 설정, 방향키/OK, 뒤로/홈, 어시스턴트
- 볼륨(현재 볼륨 표시)·음소거·채널, 재생/일시정지·되감기·빨리감기·이전/다음
- 버튼 길게 누르면 반복 (방향키·볼륨·채널·탐색)
- **페어링 한 번으로 모든 휴대폰**: 앱에 가족 공용 인증서가 들어 있어, 한 휴대폰이 페어링하면 다른 휴대폰은 코드 없이 연결
- **터치패드 모드**: 방향키 옆 전환 버튼 → 밀어서 이동(빠르게 튕기면 여러 칸), 탭 = OK, 길게 = 길게 OK
- **휴대폰 볼륨 버튼 = TV 볼륨** (TV에 연결된 동안)
- **취침 타이머** (🌙): 15분~2시간 뒤 TV 자동 끄기. 앱을 닫아도 동작, TV가 이미 꺼져 있으면 아무것도 안 함
- 텍스트 입력(⌨️) — TV 검색창에 바로 입력
- 바로가기: YouTube · TV · Netflix (TV 버튼을 길게 눌러 '지금 TV 화면 저장' → 라이브 TV 앱 실행)
- 현재 실행 중인 앱·전원 상태 표시, 연결이 끊기면 자동 재연결, TV IP가 바뀌어도 다시 찾아 연결
- TV 검색: mDNS(리모컨·캐스트 서비스) + 같은 대역 포트 스캔(6466/6467), 못 찾으면 원인 진단 정보 표시

요구 사항: Android 8.0 이상. TV와 휴대폰이 같은 Wi-Fi에 있어야 합니다 (게스트망/AP 격리 시 불가).

### 빌드
Android SDK가 있는 환경에서:
```bash
cd android && ./gradlew assembleRelease
```
환경 변수:
- `SIGNING_KEYSTORE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`: 릴리스 서명 키 (없으면 디버그 키)
- `SHARED_CERT_DIR`: `household.p12`(가족 공용 인증서)가 있는 폴더. **공개 저장소에 올리지 마세요.**
- `VERSION_CODE`, `VERSION_NAME`

`main`에 푸시하면 GitHub Actions가 APK를 빌드해 Releases의 `latest`에 올립니다 (저장소 secret: `SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`, `SHARED_CERT_B64`).

## 💻 PC/라즈베리파이 서버 버전

아이폰이나 PC 브라우저에서 쓰려면, 같은 Wi-Fi의 PC/라즈베리파이에서 중계 서버를 실행합니다.
```
[휴대폰 브라우저] ──HTTP/WebSocket──▶ [server.py] ──TLS 6466/6467──▶ [Google TV]
```
```bash
cd server
pip install -r requirements.txt
python server.py
```
터미널에 표시되는 주소(예: `http://192.168.0.10:8080`)를 휴대폰 브라우저로 엽니다.

## 구조
| 경로 | 내용 |
|---|---|
| `web/index.html` | 리모컨 화면 (앱과 서버가 함께 사용) |
| `android/` | 안드로이드 앱. `tv/` 패키지에 프로토콜 구현 (페어링, 명령, 검색) |
| `server/` | Python 중계 서버 (`androidtvremote2` 라이브러리 사용) |
| `site/` | 안내 페이지 (APK 다운로드 + 화면 미리보기) |

## 문제 해결
| 증상 | 해결 |
|---|---|
| TV가 검색되지 않음 | TV 전원·같은 Wi-Fi 여부 확인, 아래 IP 직접 입력 (TV 설정 → 네트워크) |
| 페어링을 다시 하고 싶음 | 📺 → "다시 페어링" / 서버: `server/data/` 삭제 |
| 업데이트 설치가 안 됨 | 서명 키가 다른 빌드입니다. 이전 버전 삭제 후 재설치 |
