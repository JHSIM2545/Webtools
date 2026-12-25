#!/bin/bash
# 에뮬레이터에 설치해 켜 보고 살아 있는지 확인. 새 APK 가 꺼지면 실패(1)로 끝나 배포가 멈춤
P=kr.simtools.koreanseries; mkdir -p smoke
run() { # $1 apk, $2 이름, $3 기다릴 초
  adb uninstall $P >/dev/null 2>&1; adb install -r "$1" >/dev/null || return 2
  adb logcat -c; adb shell am start -W -n $P/.MainActivity | tail -3
  for i in $(seq 1 $(($3/10))); do sleep 10; [ -z "$(adb shell pidof $P)" ] && break; done
  adb exec-out screencap -p > smoke/$2.png; adb logcat -d > smoke/$2.log
  echo "--- $2: 오류 기록"; grep -A12 "FATAL EXCEPTION\|Fatal signal" smoke/$2.log | head -30
  echo "--- $2: 웹 오류"; grep -i "chromium.*\(error\|CONSOLE\)" smoke/$2.log | head -12
  if grep -q "FATAL EXCEPTION" smoke/$2.log || [ -z "$(adb shell pidof $P)" ]; then echo "결과 $2: 꺼짐"; return 1; fi
  echo "결과 $2: 정상 실행 중 (pid $(adb shell pidof $P))"
}
[ -f old.apk ] && run old.apk old 20
run KoreanSeries.apk new 60 || exit 1
# 홈으로 나갔다 돌아오기, 화면 돌리기, 폴더블처럼 화면 크기 바꾸기
adb shell input keyevent 3; sleep 3; adb shell am start -n $P/.MainActivity >/dev/null; sleep 4
adb shell settings put system accelerometer_rotation 0; adb shell settings put system user_rotation 1; sleep 5
adb shell wm size 1856x2160; adb shell wm density 420; sleep 8
adb exec-out screencap -p > smoke/fold.png; adb logcat -d > smoke/fold.log
if [ -z "$(adb shell pidof $P)" ] || grep -q "FATAL EXCEPTION" smoke/fold.log; then grep -A12 "FATAL EXCEPTION" smoke/fold.log | head -30; echo "결과 화면 전환: 꺼짐"; exit 1; fi
echo "결과 화면 전환: 정상 실행 중"
exit 0
