# Claude 안경

Meta Ray-Ban 안경으로 Claude와 한국어 음성 대화를 하는 개인용 Android 앱입니다.

- 안경 마이크로 한국어 질문 → Claude(claude-opus-5-5) → 한국어 음성으로 안경 스피커에서 답
- 안경 카메라를 켜면 질문할 때마다 지금 보이는 장면을 함께 보냄 ("이거 뭐야?")
- 이어서 대화하기: 답한 뒤 다시 듣고, 조용하거나 "그만"이라고 하면 끝

## 설치

`main`에 올라가면 GitHub Actions가 APK를 만들어 **Releases → latest** 에 `ClaudeGlasses.apk`로 올립니다.
폰 브라우저에서 GitHub에 로그인한 뒤 내려받아 설치하세요.

## 처음 실행

1. Meta AI 앱에서 개발자 모드 켜기 (설정 → 앱 정보 → 버전 5번 터치)
2. 앱 실행 → 권한 허용 → Claude API 키 붙여넣기
3. "안경 연결" → Meta AI 앱에서 허용 → 돌아오기
4. (선택) "안경 카메라로 보여주기" 켜기 → Meta AI 앱에서 카메라 허용
5. 마이크 버튼 누르고 말하기

## 구조

- `claude/ClaudeChat.kt` — Claude API 호출 (Messages API 직접 호출, 앱 용량을 줄이기 위해)
- `glasses/GlassesCamera.kt` — Meta Wearables Device Access Toolkit 카메라 세션/사진
- `voice/VoiceIO.kt` — 안드로이드 음성 인식(ko-KR) + TTS, 안경 블루투스 마이크 연결
- `MainViewModel.kt`, `ui/MainScreen.kt` — 화면과 대화 흐름

Meta Wearables Device Access Toolkit 사용 시 [Meta Wearables Developer Terms](https://wearables.developer.meta.com/terms)를 따릅니다.
