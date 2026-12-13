#!/bin/sh
# 멘트 mp3 앞뒤 무음 잘라내기 (인자: mp3 파일들)
F="silenceremove=start_periods=1:start_threshold=-45dB:start_silence=0.05,areverse,silenceremove=start_periods=1:start_threshold=-45dB:start_silence=0.12,areverse"
for f in "$@"; do
  ffmpeg -nostdin -loglevel error -y -i "$f" -af "$F" -ar 24000 -ac 1 -b:a 48k "$f.tmp.mp3" && mv "$f.tmp.mp3" "$f"
done
