#!/usr/bin/env bash
# Generate the demo clip for the car page: 1920x1200 (Model 3 screen), 60 fps,
# 10 s, H.264 High L5.0, 10 Mbit/s, no B-frames, CBR with a one-frame buffer,
# one keyframe per loop. That matches what the phone encoder produces. AUD NAL
# units mark frame boundaries; parameter sets are repeated before every keyframe.
set -euo pipefail
OUT="$(dirname "$0")/../web/public/demo/clip.h264"
mkdir -p "$(dirname "$OUT")"
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i "testsrc2=size=1920x1200:rate=60" -t 10 -pix_fmt yuv420p \
  -c:v libx264 -preset veryfast -tune zerolatency -profile:v high -level 5.0 \
  -b:v 10M -maxrate 10M -bufsize 170k -g 600 -bf 0 \
  -x264-params "aud=1:repeat-headers=1:nal-hrd=cbr" \
  -f h264 "$OUT"
ls -lh "$OUT"
