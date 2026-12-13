#!/usr/bin/env bash
# =============================================================================
# EchoMeetingRoom 一键关闭
#
#   ./stop.sh              优雅关闭应用（保存录制文件、清理 FFmpeg），数据库保持运行
#   ./stop.sh --all        同时停止数据库容器（下次启动会重新拉起）
#   ./stop.sh --force      跳过优雅关闭，直接强杀（FFmpeg 录制可能损坏）
#   ./stop.sh --status     只查看状态，不执行任何停止动作
#   ./stop.sh --help       显示本帮助
#
# 停止顺序（很重要）：
#   1. 向 Java 进程发 SIGTERM
#      → JavaFX 触发 stop() → releaseActiveRoom() → FFmpeg 用 'q' 优雅收尾，
#        保证 MP4 的 moov 与 WAV 的 header 正确写入，文件可正常播放。
#   2. 等待最多 15 秒。
#   3. 仍未退出则 SIGKILL 强杀，并清理可能残留的 FFmpeg 子进程。
#
# 与 start.sh 共用 .run/ 下的 app.pid / app.log。
# =============================================================================

set -uo pipefail

# ---------------------------- 默认值 ----------------------------------------
CONTAINER="${ECHO_CONTAINER:-echo-mysql}"
GRACEFUL_TIMEOUT=15          # 优雅关闭最长等待秒数

# ---------------------------- 参数解析 --------------------------------------
STOP_DB=0
FORCE=0
STATUS_ONLY=0
for arg in "$@"; do
  case "$arg" in
    --all|-a)     STOP_DB=1 ;;
    --force|-f)   FORCE=1 ;;
    --status|-s)  STATUS_ONLY=1 ;;
    -h|--help)    sed -n '2,19p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "❌ 未知参数：$arg（用 --help 查看用法）"; exit 1 ;;
  esac
done

cd "$(dirname "$0")"
ROOT="$(pwd)"
RUN_DIR="$ROOT/.run"
PID_FILE="$RUN_DIR/app.pid"
LOG_FILE="$RUN_DIR/app.log"

# ---------------------------- 小工具 ----------------------------------------
ok()   { echo "  ✅ $*"; }
warn() { echo "  ⚠️  $*"; }
info() { echo "  ·  $*"; }
step() { echo ""; echo "==> $*"; }

# 找出本项目的 Java 应用进程（多个时全部返回）
find_app_pids() {
  pgrep -f "$ROOT.*com\.meeting\.MainApp" 2>/dev/null
}

# 找出本项目的采集与转写子进程（WSL 侧 FFmpeg / 抓屏 PowerShell / 本地 Whisper）。
#
# 本项目会用多类外部命令：
#   1) 录制   … -f mp4  <项目>/data/videos/xxx.mp4
#   2) 预览   … -f mjpeg tcp://127.0.0.1:PORT
#   3) 抓屏   powershell.exe … echo_share_…
#   4) 转写   whisper-cli … -m …ggml-…
find_ffmpeg_pids() {
  local base self
  base="$(basename "$ROOT")"
  self=$$
  {
    pgrep -f "ffmpeg.*${base}" 2>/dev/null
    pgrep -f "ffmpeg.*data/videos" 2>/dev/null
    pgrep -f "ffmpeg.*data/audio" 2>/dev/null
    pgrep -f "ffmpeg.*tcp://127\.0\.0\.1" 2>/dev/null
    pgrep -f "ffmpeg.*-f mjpeg" 2>/dev/null
    pgrep -f "echo_share_" 2>/dev/null
    pgrep -f "whisper-cli.*ggml-" 2>/dev/null
  } | sort -un | while read -r pid; do
    # 排除自身与此刻已退出的 pid，只留真实存活的采集/转写子进程
    [ "$pid" = "$self" ] && continue
    if [ -r "/proc/$pid/cmdline" ] && \
       tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -qE "ffmpeg|echo_share_|whisper-cli"; then
      echo "$pid"
    fi
  done
}

is_wsl_host() {
  grep -qiE "microsoft|wsl" /proc/sys/kernel/osrelease 2>/dev/null \
    && command -v powershell.exe >/dev/null 2>&1
}

# 查询或清理 Windows 宿主机上仍占着摄像头/麦克风/抓屏权限的本项目遗留进程。
# 用法：win_capture_procs list  |  win_capture_procs kill
win_capture_procs() {
  local mode="${1:-list}"
  is_wsl_host || return 0
  local root_win=""
  if command -v wslpath >/dev/null 2>&1; then
    root_win="$(wslpath -w "$ROOT" 2>/dev/null || true)"
  fi
  WSLENV="${WSLENV:+${WSLENV}:}ECHO_WIN_MODE:ECHO_WIN_ROOT" \
  ECHO_WIN_MODE="$mode" \
  ECHO_WIN_ROOT="$root_win" \
  powershell.exe -NoProfile -NonInteractive -InputFormat None -Command '
    $mode = $env:ECHO_WIN_MODE
    $rootWin = $env:ECHO_WIN_ROOT
    $procs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue
    foreach ($p in $procs) {
      if ($p.ProcessId -eq $PID) { continue }
      $cmd = [string]$p.CommandLine
      if ($cmd -match "Win32_Process") { continue }
      $name = [string]$p.Name
      $isRootMatch = ($rootWin -and $cmd.Contains($rootWin))
      $isEchoFfmpeg = ($name -ieq "ffmpeg.exe") -and (
        $cmd -match "Echo-Meetingroom" -or
        $cmd -match "data[/\\](videos|audio|tmp)" -or
        $cmd -match "-f mjpeg tcp://127\.0\.0\.1:" -or
        $isRootMatch
      )
      $isEchoPs = ($name -ieq "powershell.exe") -and ($cmd -match "echo_share_")
      $isEchoWhisper = ($name -imatch "whisper") -and ($cmd -match "Echo-Meetingroom|whisper_in_|ggml-")
      if ($isEchoFfmpeg -or $isEchoPs -or $isEchoWhisper) {
        if ($mode -eq "kill") {
          try { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue } catch {}
        }
        Write-Output "$($p.ProcessId):$name"
      }
    }
  ' </dev/null 2>/dev/null | tr -d '\r' || true
}

# ---------------------------- 状态查询 --------------------------------------
if [ "$STATUS_ONLY" -eq 1 ]; then
  step "EchoMeetingRoom 运行状态"

  PIDS="$(find_app_pids)"
  if [ -n "$PIDS" ]; then
    for p in $PIDS; do
      echo "  应用    : ✅ 运行中 (PID=$p)"
      info "启动于 $(ps -o lstart= -p "$p" 2>/dev/null | xargs)"
    done
  else
    echo "  应用    : ⭕ 未运行"
  fi

  FF="$(find_ffmpeg_pids)"
  if [ -n "$FF" ]; then
    echo "  录制/采集: 🔴 有子进程在跑（PID: $(echo "$FF" | tr '\n' ' ')）"
  else
    echo "  录制/采集: ⭕ 无"
  fi

  WIN_PROCS="$(win_capture_procs list)"
  if [ -n "$WIN_PROCS" ]; then
    echo "  硬件权限 : 🔴 Windows 侧有未释放的采集进程（$(echo "$WIN_PROCS" | tr '\n' ' ')）"
  else
    echo "  硬件权限 : ⭕ 已释放（Windows 侧无残留摄像头/麦克风/抓屏进程）"
  fi

  if command -v docker >/dev/null 2>&1 \
     && docker ps --format '{{.Names}}' 2>/dev/null | grep -qx "$CONTAINER"; then
    MAPPING="$(docker port "$CONTAINER" 3306/tcp 2>/dev/null | head -1 || true)"
    echo "  数据库  : ✅ 运行中（$CONTAINER -> 127.0.0.1:${MAPPING##*:}）"
  else
    echo "  数据库  : ⭕ 未运行"
  fi
  echo ""
  exit 0
fi

# ---------------------------- 1. 停止应用 -----------------------------------
step "停止应用"

PIDS="$(find_app_pids)"

# 没找到进程，但 PID 文件还在 → 说明是脏状态，顺手清理
if [ -z "$PIDS" ]; then
  ok "应用未在运行"
  [ -f "$PID_FILE" ] && rm -f "$PID_FILE" && info "已清理过期 PID 文件"
else
  if [ "$FORCE" -eq 1 ]; then
    # ---------- 强制模式 ----------
    warn "强制模式：直接 SIGKILL，正在录制的文件可能损坏"
    for p in $PIDS; do
      kill -9 "$p" 2>/dev/null || true
      info "已强杀 PID=$p"
    done
    sleep 1
  else
    # ---------- 优雅模式 ----------
    for p in $PIDS; do
      info "向 PID=$p 发送 SIGTERM（FFmpeg 将优雅收尾）"
      kill -TERM "$p" 2>/dev/null || true
    done

    echo -n "  等待退出"
    EXITED=0
    for i in $(seq 1 "$GRACEFUL_TIMEOUT"); do
      sleep 1
      echo -n "."
      if [ -z "$(find_app_pids)" ]; then
        EXITED=1
        break
      fi
    done
    echo ""

    if [ "$EXITED" -eq 1 ]; then
      ok "应用已正常退出"
    else
      warn "超过 ${GRACEFUL_TIMEOUT} 秒仍未退出，转为强制结束"
      for p in $(find_app_pids); do
        kill -9 "$p" 2>/dev/null || true
        info "已强杀 PID=$p"
      done
      sleep 1
    fi
  fi
fi

# ---------------------------- 2. 清理残留采集与权限进程 ---------------------
step "清理采集与硬件权限进程"

FF="$(find_ffmpeg_pids)"
if [ -n "$FF" ]; then
  for p in $FF; do
    kill -TERM "$p" 2>/dev/null || true
  done
  sleep 1
  for p in $(find_ffmpeg_pids); do
    kill -9 "$p" 2>/dev/null || true
  done
  ok "已清理 WSL 侧残留采集/转写进程"
else
  ok "WSL 侧无残留采集进程"
fi

KILLED_WIN="$(win_capture_procs kill)"
if [ -n "$KILLED_WIN" ]; then
  sleep 1
  REMAIN_WIN="$(win_capture_procs kill)"
  if [ -n "$REMAIN_WIN" ]; then
    warn "Windows 侧仍有进程未立即退出：$REMAIN_WIN"
  else
    ok "已清理 Windows 侧采集进程并释放摄像头/麦克风权限（$KILLED_WIN）"
  fi
else
  ok "Windows 侧硬件权限已完全释放"
fi

# ---------------------------- 3. 清理 PID 文件 ------------------------------
rm -f "$PID_FILE"

# ---------------------------- 4. 可选：停止数据库 ---------------------------
if [ "$STOP_DB" -eq 1 ]; then
  step "停止数据库"
  if command -v docker >/dev/null 2>&1; then
    if docker ps --format '{{.Names}}' 2>/dev/null | grep -qx "$CONTAINER"; then
      info "停止容器 $CONTAINER（数据保留在数据卷中，下次启动自动恢复）"
      if docker stop "$CONTAINER" >/dev/null 2>&1; then
        ok "数据库已停止"
      else
        warn "停止数据库失败，可用 docker logs $CONTAINER 排查"
      fi
    else
      ok "数据库未在运行"
    fi
  else
    warn "未安装 docker，跳过"
  fi
else
  info "数据库保持运行（如需一并停止：./stop.sh --all）"
fi

# ---------------------------- 完成 ------------------------------------------
echo ""
echo "✅ 关闭完成"
if [ -f "$LOG_FILE" ]; then
  echo "   本次日志：$LOG_FILE"
fi
echo ""
