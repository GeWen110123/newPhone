#!/usr/bin/env bash
set -euo pipefail
# Run on 192.168.0.61 after installing JDK 21, adb platform-tools and ffmpeg.
export ADB_PATH="${ADB_PATH:-$(command -v adb)}"
export FFMPEG_PATH="${FFMPEG_PATH:-$(command -v ffmpeg)}"
export FFPROBE_PATH="${FFPROBE_PATH:-$(command -v ffprobe)}"
export TIKTOK_SERIAL="${TIKTOK_SERIAL:-192.168.0.27:5555}"
export TIKTOK_APP_PACKAGE=com.zhiliaoapp.musically
export TIKTOK_TRANSPORT=adb
export TIKTOK_COMMENT_LIMIT=2000
export TIKTOK_COMMENT_PROFILE_ENABLED=true
export TIKTOK_COMMENT_SESSION_MINUTES=0
export TIKTOK_COMMENT_MAX_HEAP_MB=300
export TIKTOK_ACCOUNT_SESSION_MINUTES=0
export TIKTOK_BATCH_MAX_VIDEOS=0
export DOUYIN_OUTPUT="${DOUYIN_OUTPUT:-/srv/phone/output}"
export TIKTOK_SCHEDULER_ENABLED="${TIKTOK_SCHEDULER_ENABLED:-true}"
# Set WITH_DOUYIN=true to retain the main service's Douyin device/runtime settings.
if [[ "${WITH_DOUYIN:-false}" != true ]]; then
export DOUYIN_SCHEDULER_DEVICE_ID="$TIKTOK_SERIAL"
export DOUYIN_MAINTENANCE_ENABLED=false
export DOUYIN_EMULATOR_ENABLED=false
fi
export DOUYIN_SCHEDULER_ENABLED=true
"$ADB_PATH" connect "$TIKTOK_SERIAL"
test "$("$ADB_PATH" -s "$TIKTOK_SERIAL" get-state)" = device
"$ADB_PATH" -s "$TIKTOK_SERIAL" shell pm path "$TIKTOK_APP_PACKAGE"
exec java -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8 -jar "${TIKTOK_JAR:-phone.jar}" "$@"
