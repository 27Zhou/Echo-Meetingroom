#!/usr/bin/env bash
# =============================================================
# 在 WSL 里启动 EchoMeetingRoom，并使用 Windows 侧的摄像头
#
# 原理：WSL 的 Java 进程通过 WSL interop 直接执行 Windows 的 ffmpeg.exe，
#       ffmpeg.exe 跑在 Windows 原生环境，可以访问 DirectShow(dshow) 设备，
#       也就是 Windows 摄像头。
#
# 用法：
#   chmod +x run-with-windows-camera.sh
#   ./run-with-windows-camera.sh
# =============================================================

set -e

# ---------- 1. 定位 Windows ffmpeg ----------
WIN_FFMPEG="/mnt/c/Users/$USER/AppData/Local/Microsoft/WinGet/Packages/Gyan.FFmpeg_Microsoft.Winget.Source_8wekyb3d8bbwe/ffmpeg-9.1-full_build/bin/ffmpeg.exe"

if [ ! -f "$WIN_FFMPEG" ]; then
  # 兜底：在常见位置搜索
  WIN_FFMPEG=$(ls -d /mnt/c/Users/*/AppData/Local/Microsoft/WinGet/Packages/Gyan.FFmpeg*/*/bin/ffmpeg.exe 2>/dev/null | head -1 || true)
fi

if [ -z "$WIN_FFMPEG" ] || [ ! -f "$WIN_FFMPEG" ]; then
  echo "❌ 没找到 Windows ffmpeg.exe"
  echo "   请先在 Windows 里安装：winget install Gyan.FFmpeg"
  exit 1
fi

echo "✅ Windows FFmpeg: $WIN_FFMPEG"

# ---------- 2. 自动探测摄像头设备名 ----------
echo ""
echo "🔍 正在枚举 Windows 摄像头/麦克风设备..."
DEVICES=$("$WIN_FFMPEG" -hide_banner -list_devices true -f dshow -i dummy 2>&1 | tr -d '\r' || true)

# FFmpeg 8/9 输出格式为 (video) / (video, audio) / (audio) / (none)
CAM=$(echo "$DEVICES" | grep -oP '(?<=")[^"]+(?=" \([^)]*\bvideo\b[^)]*\))' | head -1 || true)
MIC=$(echo "$DEVICES" \
  | grep -oP '(?<=")[^"]+(?=" \([^)]*\baudio\b[^)]*\))' \
  | grep -iP 'microphone|麦克风|(?<![A-Za-z])mic(?![A-Za-z])' \
  | head -1 || true)

echo "   摄像头: ${CAM:-未找到}"
echo "   麦克风: ${MIC:-未明确识别（应用会再次探测）}"

# ---------- 3. 数据库配置 ----------
# 如果你的 MySQL 端口/密码不是默认值，改这里或手动 export
export ECHO_DB_URL="${ECHO_DB_URL:-jdbc:mysql://127.0.0.1:3306/meeting_lite?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true}"
export ECHO_DB_USER="${ECHO_DB_USER:-root}"
export ECHO_DB_PASSWORD="${ECHO_DB_PASSWORD:-123456}"

# ---------- 4. FFmpeg 与设备配置 ----------
export ECHO_FFMPEG="$WIN_FFMPEG"
[ -n "$CAM" ] && export ECHO_CAMERA_DEVICE="$CAM"
[ -n "$MIC" ] && export ECHO_MIC_DEVICE="$MIC"
[ -n "$MIC" ] || unset ECHO_MIC_DEVICE

echo ""
echo "🚀 启动应用..."
echo "   ECHO_FFMPEG   = $ECHO_FFMPEG"
echo "   ECHO_CAMERA   = ${ECHO_CAMERA_DEVICE:-<默认>}"
echo "   ECHO_MIC      = ${ECHO_MIC_DEVICE:-<启动时自动探测>}"
echo ""

cd "$(dirname "$0")"
mvn -o javafx:run
