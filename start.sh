#!/usr/bin/env bash
# =============================================================================
# EchoMeetingRoom 一键启动
#
#   ./start.sh               前台运行：启动数据库 → 初始化表 → 探测摄像头 → 运行
#   ./start.sh --bg          后台运行：同上，但脱离终端，日志写入 logs/app.log
#   ./start.sh --no-camera   不探测摄像头（纯界面调试，速度更快）
#   ./start.sh --db-only     只把数据库拉起来并初始化，不启动应用
#   ./start.sh --rebuild     强制 mvn clean 后重新编译再运行
#   ./start.sh --status      查看当前运行状态（是否已启动、PID、端口）
#   ./start.sh --help        显示本帮助
#
# 关闭应用请用 ./stop.sh（或 ./stop.sh --all 连数据库一起停）
#
# 做的事：
#   1. 检查 JDK / Maven / Docker
#   2. 确保 MySQL 容器在跑（不存在就创建），并自动识别它映射到宿主机的真实端口
#   3. 检查 users/meetings 表，缺了就导入 sql/init.sql
#   4. 探测 Windows 侧 ffmpeg.exe 与摄像头/麦克风设备名
#   5. 把 ECHO_* 环境变量准备好，执行 mvn javafx:run
# =============================================================================

set -uo pipefail

# ---------------------------- 可调整的默认值 --------------------------------
CONTAINER="${ECHO_CONTAINER:-echo-mysql}"
IMAGE="${ECHO_IMAGE:-mariadb:11.8}"
DB_NAME="${ECHO_DB_NAME:-meeting_lite}"
DB_USER="${ECHO_DB_USER:-root}"
DB_PASS="${ECHO_DB_PASSWORD:-123456}"
PREFERRED_PORT="${ECHO_DB_PORT:-13306}"     # 首次创建容器时优先用这个宿主机端口

# 运行期文件（PID / 日志），stop.sh 依赖同一套路径
RUN_DIR="$PWD/.run"
PID_FILE="$RUN_DIR/app.pid"
LOG_FILE="$RUN_DIR/app.log"

# ---------------------------- 参数解析 --------------------------------------
NO_CAMERA=0
DB_ONLY=0
REBUILD=0
BACKGROUND=0
STATUS_ONLY=0
for arg in "$@"; do
  case "$arg" in
    --bg|--background) BACKGROUND=1 ;;
    --no-camera)       NO_CAMERA=1 ;;
    --db-only)         DB_ONLY=1 ;;
    --rebuild)         REBUILD=1 ;;
    --status)          STATUS_ONLY=1 ;;
    -h|--help)         sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "❌ 未知参数：$arg（用 --help 查看用法）"; exit 1 ;;
  esac
done

cd "$(dirname "$0")"
ROOT="$(pwd)"
RUN_DIR="$ROOT/.run"
PID_FILE="$RUN_DIR/app.pid"
LOG_FILE="$RUN_DIR/app.log"
mkdir -p "$RUN_DIR"

# ---------------------------- 小工具 ----------------------------------------
ok()   { echo "  ✅ $*"; }
warn() { echo "  ⚠️  $*"; }
die()  { echo "  ❌ $*"; exit 1; }
step() { echo ""; echo "==> $*"; }

# 找出本项目的 Java 应用进程（只匹配本项目目录，避免误杀别人的 java）
find_app_pid() {
  pgrep -f "$ROOT.*com\.meeting\.MainApp" 2>/dev/null | head -1
}

# 若当前无应用实例运行，启动前先清理上次异常退出遗留的摄像头/麦克风/抓屏进程
cleanup_stale_capture_procs() {
  [ -n "$(find_app_pid)" ] && return 0
  local stale
  stale="$({
    pgrep -f "ffmpeg.*data/(videos|audio)" 2>/dev/null
    pgrep -f "ffmpeg.*tcp://127\.0\.0\.1" 2>/dev/null
    pgrep -f "echo_share_" 2>/dev/null
    pgrep -f "whisper-cli.*ggml-" 2>/dev/null
  } | sort -un || true)"
  if [ -n "$stale" ]; then
    for p in $stale; do
      kill -9 "$p" 2>/dev/null || true
    done
    ok "已清理 WSL 侧遗留采集进程"
  fi
  if grep -qiE "microsoft|wsl" /proc/sys/kernel/osrelease 2>/dev/null \
     && command -v powershell.exe >/dev/null 2>&1; then
    local root_win=""
    command -v wslpath >/dev/null 2>&1 && root_win="$(wslpath -w "$ROOT" 2>/dev/null || true)"
    local cleaned
    cleaned="$(WSLENV="${WSLENV:+${WSLENV}:}ECHO_WIN_ROOT" ECHO_WIN_ROOT="$root_win" powershell.exe -NoProfile -NonInteractive -InputFormat None -Command '
      $rootWin = $env:ECHO_WIN_ROOT
      $procs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue
      foreach ($p in $procs) {
        if ($p.ProcessId -eq $PID) { continue }
        $cmd = [string]$p.CommandLine
        if ($cmd -match "Win32_Process") { continue }
        $name = [string]$p.Name
        $isRoot = ($rootWin -and $cmd.Contains($rootWin))
        $isFfmpeg = ($name -ieq "ffmpeg.exe") -and (
          $cmd -match "Echo-Meetingroom" -or
          $cmd -match "data[/\\](videos|audio|tmp)" -or
          $cmd -match "-f mjpeg tcp://127\.0\.0\.1:" -or
          $isRoot
        )
        $isPs = ($name -ieq "powershell.exe") -and ($cmd -match "echo_share_")
        if ($isFfmpeg -or $isPs) {
          try { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue } catch {}
          Write-Output "$($p.ProcessId):$name"
        }
      }
    ' </dev/null 2>/dev/null | tr -d '\r' || true)"
    if [ -n "$cleaned" ]; then
      ok "已释放上次遗留的 Windows 摄像头/麦克风占用（$cleaned）"
    fi
  fi
}

# ---------------------------- 状态查询 --------------------------------------
if [ "$STATUS_ONLY" -eq 1 ]; then
  echo ""
  echo "==> EchoMeetingRoom 运行状态"
  APP_PID="$(find_app_pid)"
  if [ -n "$APP_PID" ]; then
    echo "  应用    : ✅ 运行中 (PID=$APP_PID)"
    echo "  启动于  : $(ps -o lstart= -p "$APP_PID" 2>/dev/null | xargs)"
  else
    echo "  应用    : ⭕ 未运行"
  fi

  if command -v docker >/dev/null 2>&1 \
     && docker ps --format '{{.Names}}' 2>/dev/null | grep -qx "$CONTAINER"; then
    MAPPING="$(docker port "$CONTAINER" 3306/tcp 2>/dev/null | head -1 || true)"
    echo "  数据库  : ✅ 运行中（$CONTAINER -> 127.0.0.1:${MAPPING##*:}）"
  else
    echo "  数据库  : ⭕ 未运行"
  fi

  if [ -f "$LOG_FILE" ]; then
    echo "  日志    : $LOG_FILE"
  fi
  echo ""
  exit 0
fi

# ---------------------------- 1. 前置检查 -----------------------------------
step "检查运行环境"

command -v java >/dev/null 2>&1 || die "没找到 java，请安装 JDK 17+"
JAVA_VER=$(java -version 2>&1 | awk -F'"' '/version/{print $2}' | cut -d. -f1)
[ "${JAVA_VER:-0}" -ge 17 ] 2>/dev/null || die "Java 版本过低（需要 17+，当前 ${JAVA_VER:-未知}）"
ok "Java $JAVA_VER"

command -v mvn >/dev/null 2>&1 || die "没找到 mvn，请安装 Maven 3.8+"
ok "Maven $(mvn -v 2>/dev/null | awk 'NR==1{print $3}')"

# ---------------------------- 2. 数据库容器 ---------------------------------
# 这个函数把容器映射到宿主机的端口写进 HOST_PORT
resolve_db_port() {
  local mapping
  mapping=$(docker port "$CONTAINER" 3306/tcp 2>/dev/null | head -1 || true)
  if [ -n "$mapping" ]; then
    HOST_PORT="${mapping##*:}"          # 0.0.0.0:13306 -> 13306
  fi
}

wait_db_ready() {
  local i
  for i in $(seq 1 60); do
    if docker exec "$CONTAINER" mariadb -h127.0.0.1 -u"$DB_USER" -p"$DB_PASS" \
         -e "SELECT 1" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
    printf '.'
  done
  return 1
}

HOST_PORT="$PREFERRED_PORT"

step "准备数据库"

command -v docker >/dev/null 2>&1 || die "没找到 docker"

if docker ps -a --format '{{.Names}}' | grep -qx "$CONTAINER"; then
  if docker ps --format '{{.Names}}' | grep -qx "$CONTAINER"; then
    ok "容器 $CONTAINER 已在运行"
  else
    echo "  容器 $CONTAINER 存在但已停止，正在启动…"
    docker start "$CONTAINER" >/dev/null || die "启动容器失败"
    ok "容器已启动"
  fi
else
  # 挑一个没被占用的宿主机端口
  PORT_CANDIDATE="$PREFERRED_PORT"
  for p in "$PREFERRED_PORT" 3306 13307 13308 13309; do
    if ! (ss -ltn 2>/dev/null || netstat -ltn 2>/dev/null) | grep -qE "[:.]$p\b"; then
      PORT_CANDIDATE="$p"
      break
    fi
  done

  echo "  创建容器 $CONTAINER（$IMAGE，宿主机端口 $PORT_CANDIDATE）…"
  docker run -d --name "$CONTAINER" \
    -p "$PORT_CANDIDATE:3306" \
    -e MYSQL_ROOT_PASSWORD="$DB_PASS" \
    -e MYSQL_DATABASE="$DB_NAME" \
    "$IMAGE" >/dev/null || die "创建容器失败（检查镜像 $IMAGE 是否可用）"
  ok "容器已创建"
fi

resolve_db_port
echo "  等待数据库就绪（端口映射 $HOST_PORT -> 3306）"

if ! wait_db_ready; then
  echo ""
  die "数据库 60 秒内未就绪，可用 docker logs $CONTAINER 排查"
fi
echo ""
ok "数据库已就绪（127.0.0.1:$HOST_PORT）"

# ---- 初始化表结构（幂等）----
HAS_USERS=$(docker exec "$CONTAINER" mariadb -N -B -h127.0.0.1 -u"$DB_USER" -p"$DB_PASS" \
  -e "SELECT COUNT(*) FROM information_schema.tables
      WHERE table_schema='$DB_NAME' AND table_name='users'" 2>/dev/null | tr -d '[:space:]')

if [ "${HAS_USERS:-0}" = "0" ]; then
  [ -f "$ROOT/sql/init.sql" ] || die "找不到 sql/init.sql"
  echo "  首次运行，导入 sql/init.sql …"
  docker exec -i "$CONTAINER" mariadb -h127.0.0.1 -u"$DB_USER" -p"$DB_PASS" \
    "$DB_NAME" < "$ROOT/sql/init.sql" >/dev/null 2>&1 \
    || die "导入 sql/init.sql 失败"
  ok "表结构已创建（默认账号 admin / 123456）"
else
  ok "表结构已存在，跳过初始化"
fi

if [ "$DB_ONLY" -eq 1 ]; then
  echo ""
  echo "数据库已就绪，退出（--db-only）。"
  echo "连接串：jdbc:mysql://127.0.0.1:$HOST_PORT/$DB_NAME"
  exit 0
fi

# ---------------------------- 3. 摄像头/麦克风 -------------------------------
step "准备音视频设备"

cleanup_stale_capture_procs

WIN_FFMPEG=""
if [ "$NO_CAMERA" -eq 1 ]; then
  warn "已指定 --no-camera，跳过设备探测"
else
  # 优先使用已显式设置的值
  if [ -n "${ECHO_FFMPEG:-}" ] && [ -x "${ECHO_FFMPEG:-}" ]; then
    WIN_FFMPEG="$ECHO_FFMPEG"
  else
    # 常见安装位置
    for candidate in \
      "/mnt/c/Users/$USER/AppData/Local/Microsoft/WinGet/Packages/Gyan.FFmpeg_Microsoft.Winget.Source_8wekyb3d8bbwe/ffmpeg-9.1-full_build/bin/ffmpeg.exe" \
      /mnt/c/Program\ Files/ffmpeg/bin/ffmpeg.exe
    do
      [ -f "$candidate" ] && WIN_FFMPEG="$candidate" && break
    done
    # 兜底：全盘 glob
    if [ -z "$WIN_FFMPEG" ]; then
      WIN_FFMPEG=$(ls -d /mnt/c/Users/*/AppData/Local/Microsoft/WinGet/Packages/Gyan.FFmpeg*/*/bin/ffmpeg.exe 2>/dev/null | head -1 || true)
    fi
  fi

  if [ -z "$WIN_FFMPEG" ] || [ ! -f "$WIN_FFMPEG" ]; then
    warn "没找到 Windows ffmpeg.exe，录像功能不可用（界面仍可运行）"
    warn "如需录像：在 Windows 执行 winget install Gyan.FFmpeg"
  else
    ok "Windows FFmpeg: $WIN_FFMPEG"
    export ECHO_FFMPEG="$WIN_FFMPEG"

    echo "  枚举摄像头/麦克风…"
    DEVICES=$("$WIN_FFMPEG" -hide_banner -list_devices true -f dshow -i dummy 2>&1 | tr -d '\r' || true)
    # FFmpeg 8/9 的 dshow 枚举会输出 (video) / (video, audio) / (audio) / (none)，
    # 这里同时兼容旧格式与含多个类型的新格式。
    CAM=$(printf '%s\n' "$DEVICES" | grep -oP '(?<=")[^"]+(?=" \([^)]*\bvideo\b[^)]*\))' | head -1 || true)
    MIC=$(printf '%s\n' "$DEVICES" \
      | grep -oP '(?<=")[^"]+(?=" \([^)]*\baudio\b[^)]*\))' \
      | grep -iP 'microphone|麦克风|(?<![A-Za-z])mic(?![A-Za-z])' \
      | head -1 || true)

    if [ -n "$CAM" ]; then
      export ECHO_CAMERA_DEVICE="$CAM"
      ok "摄像头: $CAM"
    else
      warn "未检测到摄像头"
    fi

    if [ -n "$MIC" ]; then
      export ECHO_MIC_DEVICE="$MIC"
      ok "麦克风: $MIC"
    else
      # 不写入空值，让 Java 端再次枚举设备并尝试默认麦克风名称。
      unset ECHO_MIC_DEVICE
      warn "未从设备列表识别出麦克风名称，应用将再次探测；请检查启动日志中的实际采集模式"
    fi
  fi
fi

# ---------------------------- 4. 数据库环境变量 -----------------------------
export ECHO_DB_URL="${ECHO_DB_URL:-jdbc:mysql://127.0.0.1:${HOST_PORT:-13306}/${DB_NAME}?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=10000}"
export ECHO_DB_USER="${ECHO_DB_USER:-$DB_USER}"
export ECHO_DB_PASSWORD="${ECHO_DB_PASSWORD:-$DB_PASS}"

# ---------------------------- 5. 本地转写依赖 -------------------------------
WHISPER_MODE_UPPER="$(printf '%s' "${ECHO_WHISPER_MODE:-LOCAL}" | tr '[:lower:]' '[:upper:]')"
if [ "$WHISPER_MODE_UPPER" = "OFF" ]; then
  warn "语音转写已关闭（ECHO_WHISPER_MODE=OFF）"
else
  WHISPER_BIN="${ECHO_WHISPER_BIN:-$ROOT/tools/whisper/whisper-cli}"
  WHISPER_MODEL="${ECHO_WHISPER_MODEL:-$ROOT/tools/whisper/models/ggml-base-q5_1.bin}"
  if [ ! -x "$WHISPER_BIN" ] || [ ! -f "$WHISPER_MODEL" ]; then
    warn "本地 whisper.cpp 尚未就绪，录制可用但自动转写不可用"
    warn "需要可执行文件：$WHISPER_BIN"
    warn "需要模型文件：$WHISPER_MODEL"
    warn "可运行 ./setup-whisper.sh 安装 Linux 本地转写依赖"
  else
    ok "本地转写已就绪（whisper.cpp）"
  fi
fi

# ---------------------------- 6. 启动应用 -----------------------------------
step "启动应用"
echo "  数据库  : $ECHO_DB_URL"
echo "  FFmpeg  : ${ECHO_FFMPEG:-<未配置>}"
echo "  摄像头  : ${ECHO_CAMERA_DEVICE:-<默认>}"
echo "  麦克风  : ${ECHO_MIC_DEVICE:-<无>}"
echo ""

if [ "$REBUILD" -eq 1 ]; then
  mvn -o clean compile || die "编译失败"
fi

# ---------------------------- 7. 执行启动 -----------------------------------
if [ "$BACKGROUND" -eq 1 ]; then
  # ---- 后台模式：脱离终端，写 PID 与日志，立刻返回 ----
  EXISTING="$(find_app_pid)"
  if [ -n "$EXISTING" ]; then
    warn "应用已在运行（PID=$EXISTING），无需重复启动"
    warn "如需重启：./stop.sh && ./start.sh --bg"
    exit 0
  fi

  : > "$LOG_FILE"

  # setsid 让进程成为新会话首进程，关闭终端也不会被 SIGHUP 杀掉
  setsid nohup mvn -o javafx:run >> "$LOG_FILE" 2>&1 &
  LAUNCH_PID=$!

  echo "  正在启动…（后台，PID=$LAUNCH_PID）"

  # 最多等 90 秒，确认 JavaFX 主类真的跑起来了
  APP_PID=""
  for i in $(seq 1 90); do
    sleep 1
    APP_PID="$(find_app_pid)"
    if [ -n "$APP_PID" ]; then
      echo "$APP_PID" > "$PID_FILE"
      break
    fi
    # Maven 已退出说明启动失败，不必再等
    if ! kill -0 "$LAUNCH_PID" 2>/dev/null && [ -z "$APP_PID" ]; then
      break
    fi
  done

  echo ""
  if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
    echo "✅ 已启动（PID=$APP_PID）"
    echo ""
    echo "   日志：$LOG_FILE"
    echo "   停止：./stop.sh"
    echo "   状态：./start.sh --status"
    echo "   实时日志：tail -f $LOG_FILE"
  else
    echo "❌ 启动失败，请查看日志：$LOG_FILE"
    echo ""
    tail -20 "$LOG_FILE" 2>/dev/null | sed 's/^/   /'
    exit 1
  fi
  exit 0
else
  # ---- 前台模式：直接接管终端（Ctrl+C 即停） ----
  exec mvn -o javafx:run
fi
