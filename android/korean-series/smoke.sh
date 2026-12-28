#!/bin/bash
# 에뮬레이터에 설치해 켜 보고 살아 있는지 확인. 새 APK 가 꺼지면 실패(1)로 끝나 배포가 멈춤
P=kr.simtools.koreanseries; mkdir -p smoke
diag() { # 에뮬레이터가 끊겼을 때 원인을 남김 (합격 기준은 그대로)
  echo "--- 에뮬레이터 프로그램"; pgrep -af qemu-system | cut -c1-120 || echo "에뮬레이터가 종료됨"
  echo "--- 실행 PC 메모리(MB)"; free -m
  echo "--- 에뮬레이터 충돌 기록"; sudo dmesg 2>/dev/null | grep -iE "qemu|trap|general protection|out of memory" | tail -8; coredumpctl list --no-pager 2>/dev/null | tail -3
  echo "--- 메모리를 많이 쓰는 프로그램"; ps -eo pid,rss,comm --sort=-rss | head -6
  echo "--- 커널 기록"; sudo dmesg 2>/dev/null | grep -iE "oom|killed process|segfault|kvm" | tail -8
  echo "--- 앱·화면 관련 기록"; grep -iE "chromium|webview|gpu|lowmemory|fatal|sigsegv|koreanseries" smoke/$1.live.log | tail -40
  echo "--- 마지막 기록"; tail -n 25 smoke/$1.live.log
}
run() { # $1 apk, $2 이름, $3 기다릴 초
  adb uninstall $P >/dev/null 2>&1; adb install -r "$1" >/dev/null || return 2
  adb logcat -c
  adb logcat -v time > smoke/$2.live.log 2>&1 & local LP=$!   # 연결이 끊겨도 그때까지의 기록이 남게
  adb shell am start -W -n $P/.MainActivity | tail -3
  for i in $(seq 1 $(($3/10))); do sleep 10
    if [ "$(timeout 15 adb get-state 2>/dev/null)" != device ]; then
      echo "결과 $2: 에뮬레이터 연결 끊김 (실행 후 약 $((i*10))초)"; diag $2; kill $LP 2>/dev/null; return 1; fi
    [ -z "$(timeout 15 adb shell pidof $P)" ] && break
  done
  kill $LP 2>/dev/null
  # 끊긴 상태에서 screencap 을 부르면 무한 대기 → 먼저 확인하고 원인 기록 (실패 처리는 그대로)
  if [ "$(timeout 15 adb get-state 2>/dev/null)" != device ]; then
    echo "결과 $2: 에뮬레이터 연결 끊김 (실행 직후 검사 중)"; diag $2; return 1; fi
  timeout 60 adb logcat -d > smoke/$2.log
  echo "--- $2: 오류 기록"; grep -A12 "FATAL EXCEPTION\|Fatal signal" smoke/$2.log | head -30
  echo "--- $2: 웹 오류"; grep -i "chromium.*\(error\|CONSOLE\)" smoke/$2.log | head -12
  if grep -q "FATAL EXCEPTION" smoke/$2.log || [ -z "$(adb shell pidof $P)" ]; then echo "결과 $2: 꺼짐"; [ "$(timeout 15 adb get-state 2>/dev/null)" != device ] && diag $2; return 1; fi
  echo "결과 $2: 정상 실행 중 (pid $(adb shell pidof $P))"
}
[ -f old.apk ] && run old.apk old 20
run KoreanSeries.apk new 60 || exit 1
# 홈으로 나갔다 돌아오기, 화면 돌리기, 폴더블처럼 화면 크기 바꾸기
adb shell input keyevent 3; sleep 3; adb shell am start -n $P/.MainActivity >/dev/null; sleep 4
adb shell settings put system accelerometer_rotation 0; adb shell settings put system user_rotation 1; sleep 5
adb shell wm size 1856x2160; adb shell wm density 420; sleep 8
timeout 60 adb logcat -d > smoke/fold.log
if [ -z "$(adb shell pidof $P)" ] || grep -q "FATAL EXCEPTION" smoke/fold.log; then grep -A12 "FATAL EXCEPTION" smoke/fold.log | head -30; echo "결과 화면 전환: 꺼짐"; exit 1; fi
echo "결과 화면 전환: 정상 실행 중"
# 화면 사진은 참고용이라 검사가 끝난 뒤에 찍음 (소프트웨어 그래픽 에뮬레이터가 사진 찍다 죽는 일이 있음)
timeout 60 adb exec-out screencap -p > smoke/fold.png || echo "화면 사진은 못 찍음 (검사 결과와 무관)"
exit 0
