# 홈봇 고정 멘트 mp3

- 파일 이름: `{voiceId}_{key}.mp3` (예: `ko-KR-SunHiNeural_call_listen.mp3`, `cgSgspJ2msm6clMCkdW9_tv_on.mp3`)
- `manifest.json`: `{ "ver": 1, "files": { "{voiceId}_{key}": "파일명" } }` — 앱은 여기에 적힌 파일만 씁니다.
- 멘트 key 와 문구: `android/homebot/smoke/phrases.tsv`
- ElevenLabs(예: Jessica) mp3 를 직접 넣을 때: 위 이름 규칙으로 이 폴더에 넣고 manifest.json 의 files 에 항목을 추가하세요.
- 같은 이름의 파일을 새 내용으로 바꿀 때: manifest.json 의 `ver` 를 1 올려야 앱에 저장된 예전 소리가 갱신됩니다.
- 새 Edge 멘트 만들기: Actions → "홈봇 멘트 음성 만들기" (없는 파일만 만들고, 있는 파일은 덮어쓰지 않습니다)
