# InstaDown — 인스타그램 스토리 영상 다운로더 (개인용)

혼자 쓰기 위한 Android 앱입니다. Play 스토어 배포용이 아닙니다.
앱 안 WebView로 인스타그램에 직접 로그인한 뒤, 스토리 뷰어 페이지에서 버튼 한 번으로 **현재 보고 있는 스토리 영상**을 기기에 저장합니다.

## 사용법

1. 앱을 열면 `https://www.instagram.com` 이 WebView에 열립니다. 여기서 평소 계정으로 직접 로그인합니다.
   - 로그인 세션(쿠키)은 이 앱의 WebView 저장소에만 저장되며, 앱 데이터를 지우면 함께 사라집니다.
2. 상단 입력창에 **사용자명**(예: `instagram`)을 넣고 `열기`를 누르면 프로필 페이지가 열립니다. (스토리/릴스/게시물 주소를 직접 붙여 넣어도 됩니다.)
3. 프로필의 스토리 링(또는 전달받은 스토리 링크)을 탭해 스토리를 엽니다. 영상이 재생되기 시작할 때까지 잠깐 기다립니다.
4. 하단의 **현재 스토리 영상 저장** 버튼을 누릅니다.
   - 페이지가 불러온 `.mp4` 리소스 중에서 `efg` 정보의 `xpv_asset_id`가 같은 영상·오디오 트랙을 짝지어, **1080p(없으면 720p 등)** 영상과 오디오를 고릅니다.
   - 후보가 여러 개(미리 불러온 다음 스토리 등)면 최근에 불러온 순으로 목록이 뜨고, 저장할 영상을 고르면 됩니다.
5. 영상과 오디오를 기기 안에서 합쳐 **갤러리 → `Movies/InstaDown`** 폴더에 `InstaDown_<사용자명>_<날짜_시각>.mp4` 로 저장합니다.
   - 합치기에 실패하면(기기 코덱 지원 문제 등) 오디오 없는 영상 파일만이라도 저장하고 그 사실을 알려 줍니다.
   - Android 10 미만이거나 갤러리 저장이 실패하면 앱 전용 폴더(`Android/data/com.kimkoko.instadown/files/downloads`)에 저장합니다.

릴스·게시물 페이지에서도 같은 버튼을 써 볼 수 있지만(같은 `.mp4`/`efg` 패턴 또는 `<video>` 직접 주소), 주 대상은 스토리입니다.

## 개인정보·보안

- **모든 처리는 기기 안에서 합니다.** 앱이 운영하는 서버, 외부로 계정 정보를 보내는 코드는 없습니다.
- **권한은 `INTERNET` 하나뿐입니다.** 저장소 권한은 요청하지 않습니다(Android 10+는 MediaStore, 그 이전은 앱 전용 외부 저장소 사용).
- **로그인 쿠키**는 앱의 WebView 저장소에만 남고, 다른 곳으로 내보내지 않습니다.
- **광고·분석 SDK 없음.** 외부 라이브러리도 없습니다(Android 프레임워크만 사용).
- 다운로드 요청은 WebView가 이미 받아 온 Instagram CDN 주소에 `User-Agent`/`Referer` 헤더만 붙여 보냅니다.

## 동작 방식 (기술 메모)

- 스토리 영상은 DASH 트랙(무음 VP9 fMP4 + AAC fMP4)으로만 제공됩니다. 페이지의 `performance.getEntriesByType('resource')`에서 `*.mp4` 리소스 주소를 모읍니다.
- 각 주소의 `efg` 쿼리는 base64url JSON이며 `vencode_tag`(화질/오디오), `xpv_asset_id`(영상 1개 고유 ID), `duration_s`, `bitrate`가 들어 있습니다.
- CDN 주소의 `bytestart`/`byteend`를 `0`/`99999999`로 바꾸면 파일 전체가 200 OK로 내려옵니다. 실패하면 원래 주소로 재시도합니다.
- 내려받은 두 fMP4를 Android `MediaExtractor` + `MediaMuxer(MUXER_OUTPUT_MPEG_4)`로 하나의 MP4로 다시 씁니다.
- 주요 코드:
  - `app/src/main/java/com/kimkoko/instadown/MainActivity.kt` — WebView UI, 수집/선택/저장 흐름
  - `app/src/main/java/com/kimkoko/instadown/StoryCollector.kt` — JS 수집 스크립트, `efg` 파싱, 화질 선택
  - `app/src/main/java/com/kimkoko/instadown/MediaTools.kt` — 다운로드, 합치기, MediaStore 저장

## 빌드

GitHub Actions `.github/workflows/build.yml` 이 `assembleDebug` 로 APK를 만들고 `instadown-apk` 아티팩트로 올립니다.
(로컬: JDK 17 + Android SDK 36, `./gradlew assembleDebug`)

## 주의

- 개인 용도로만 사용하세요. 다른 사람의 콘텐츠를 내려받아 배포하면 초상권·저작권·Instagram 약관 위반이 될 수 있습니다.
- Instagram 앱·웹 UI가 바뀌면 수집 방식이 동작하지 않을 수 있습니다.
