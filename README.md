# EchoMeetingRoom

> 基于 **JavaFX + FFmpeg + Whisper + MySQL** 的轻量级智能会议与纪要系统
> 期末实训项目 · 2026-12-11 立项 · 2026-12-18 答辩

---

## 一、项目简介

EchoMeetingRoom 面向中小型团队/个人，提供「录制 → 转写 → 纪要 → 检索」的闭环：

| 模块 | 说明 |
| --- | --- |
| 用户与会员 | 注册（普通/月/季/年可选）/ 登录 / 会员有效期 / 模拟充值写库 |
| 在线会议与屏幕共享 | 本地会议房间、屏幕共享、摄像头预览、会议号复制、倒计时 |
| 录制与音频抽取 | FFmpeg 录制屏幕共享画面与摄像头画中画，并抽出 16 kHz 单声道 WAV；无麦克风时自动降级为仅录屏幕；FFmpeg 采集不到声卡时自动改用 Java Sound 录音兜底 |
| 语音转写 | 本地 whisper.cpp + GGML Whisper 模型（离线推理，不调用云 API） |
| 会议纪要 | 转写整理为结构化纪要，自动落盘并支持重复导出覆盖更新 |
| 会议概要查询 | 按时间/标题/关键词检索历史会议与纪要，支持重新转写、回看、删除与文件级清理 |
| 环境诊断 | 一键检查数据库、FFmpeg、Whisper、摄像头/麦克风与数据目录 |

> **设计原则：极简、轻量、零冗余依赖。**
> 不引入 Spring Boot、MyBatis、JavaCV 等重型框架，所有功能用 JDK 自带能力 + 一个 JDBC 驱动完成。

---

## 二、环境准备

### 2.1 版本要求

| 组件 | 最低版本 | 本项目实测版本 |
| --- | --- | --- |
| JDK | 17 | OpenJDK 17.0.21.1 |
| Maven | 3.8 | 3.9.9 |
| MySQL | 8.0 | MySQL 8.0.33 驱动 / MariaDB 11.8.10 服务端 |
| FFmpeg | 5.0（第 2 天起需要） | 9.1 essentials |

### 2.2 环境自检（**先跑这三条再问问题**）

```bash
java -version
mvn -version
ffmpeg -version
```

预期输出要点：

- `java -version` → `openjdk version "17.x"`（**不能是 21 或 11**，本项目是 JDK 17 + JavaFX 21 组合）
- `mvn -version` → 显示 `Java version: 17.x`
- `ffmpeg -version` → 显示 `ffmpeg version 5.x` 以上

> FFmpeg 未安装时的兜底方案：把 `ffmpeg` / `ffprobe` 可执行文件放到 `tools/ffmpeg/` 目录，
> `AppConfig` 会自动优先使用它（`tools/` 已被 `.gitignore` 忽略，无需提交）。

**常见环境问题**

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `mvn` 报 `release version 17 not supported` | Maven 用的是 JDK 8/11 | 设 `JAVA_HOME` 指向 JDK 17 |
| 启动报 `JavaFX runtime components are missing` | 直接用 `java -jar` 运行 | 必须用 `mvn javafx:run` |
| Linux 报 `Unable to open DISPLAY` | 无图形环境（SSH 无 X11） | 需在桌面环境运行，或 `ssh -X` |
| 中文显示成方块 | 缺中文字体 | Ubuntu：`sudo apt install fonts-wqy-microhei` |

---

## 三、数据库初始化

### 3.1 建库建表

```bash
# 方式一：直接导入（会创建 meeting_lite 库、两张表与测试账号）
mysql -u root -p < sql/init.sql
```

```bash
# 方式二：在 MySQL 客户端内执行
mysql -u root -p
> source sql/init.sql
```

脚本是**幂等**的（`CREATE ... IF NOT EXISTS` + `ON DUPLICATE KEY UPDATE`），可重复执行。

### 3.2 验证

```bash
mysql -u root -p -e "USE meeting_lite; SHOW TABLES; SELECT id,username,user_type FROM users;"
```

应看到 `meetings`、`users` 两张表，以及测试账号：

| 用户名 | 密码 | 类型 |
| --- | --- | --- |
| `admin` | `123456` | ADMIN（永久会员） |

### 3.3 修改连接配置

默认连接 `127.0.0.1:3306/meeting_lite`，用户 `root`，密码 `123456`。
**不改代码**即可覆盖（推荐用环境变量，避免密码进仓库）：

```bash
export ECHO_DB_URL="jdbc:mysql://127.0.0.1:3306/meeting_lite?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
export ECHO_DB_USER=root
export ECHO_DB_PASSWORD=你的密码
```

Windows PowerShell：

```powershell
$env:ECHO_DB_URL="jdbc:mysql://127.0.0.1:3306/meeting_lite?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
$env:ECHO_DB_PASSWORD="你的密码"
```

### 3.4 没有本地 MySQL？用 Docker 一条命令

```bash
docker run -d --name echo-mysql \
  -e MYSQL_ROOT_PASSWORD=123456 \
  -e MYSQL_DATABASE=meeting_lite \
  -p 3306:3306 \
  mysql:8.0 --character-set-server=utf8mb4 --collation-server=utf8mb4_general_ci

# 等约 20 秒初始化完成后导入
mysql -h 127.0.0.1 -u root -p123456 meeting_lite < sql/init.sql
```

---

## 四、运行

```bash
# 1. 编译（可选，mvn javafx:run 会自动编译）
mvn clean compile

# 2. 启动图形界面
mvn javafx:run
```

启动后应看到：

1. 左侧蓝色品牌区显示「EchoMeetingRoom」、数据库连接状态（绿色已连接 / 红色失败）与「环境诊断」按钮；
2. 右侧「登录 / 注册」两个 Tab；
3. 用 `admin / 123456` 登录 → 顶部出现用户信息、会员状态、「会员充值」「环境诊断」与「退出登录」按钮；
4. 中部有「在线会议与屏幕共享」「会议概要查询」两个功能 Tab：前者含开启/加入会议、会员充值、历史纪要入口，后者支持关键字 + 时间范围检索、回看、重新转写、导出与删除。

> 首次运行 Maven 需下载 JavaFX 依赖，约 50 MB，请耐心等待。

### 离线构建

依赖已在本地 `~/.m2` 缓存时，可加 `-o`：

```bash
mvn -o clean compile
mvn -o javafx:run
```

---

## 五、项目结构

```
EchoMeetingRoom/
├── pom.xml                       # 依赖与 javafx-maven-plugin
├── start.sh                      # Linux 一键启动：自动拉起数据库容器 + 初始化表 + 探测设备 + 运行
├── start-windows.ps1             # Windows 一键启动：自动定位 JDK/DB/FFmpeg，处理摄像头权限
├── stop-windows.ps1              # Windows 一键停止
├── 一键启动.bat / 停止.bat        # Windows 双击入口
├── sql/init.sql                  # 建库建表 + 测试账号
├── run-with-windows-camera.sh    # WSL 下调用 Windows 摄像头启动脚本（自动探测设备名）
├── src/main/java/com/meeting/
│   ├── MainApp.java              # 应用入口（登录 → 主界面 → 会议室切换、窗口关闭兜底）
│   ├── config/AppConfig.java     # 集中配置：数据库 / FFmpeg / 采集设备 / Whisper
│   ├── dao/
│   │   ├── DbUtil.java           # JDBC 连接工具
│   │   ├── UserDao.java          # 登录 / 注册 / 会员充值
│   │   └── MeetingDao.java       # 会议记录：创建 / 回填路径 / 保存纪要 / 查询检索
│   ├── model/
│   │   ├── User.java             # 用户实体（含会员状态判定）
│   │   └── Meeting.java          # 会议实体（时长计算、转写状态判定）
│   ├── service/
│   │   ├── FfmpegService.java    # FFmpeg 采集封装（摄像头+麦克风 → MP4 + WAV）+ 设备探测
│   │   ├── JavaSoundRecorder.java# FFmpeg 无音频设备时的麦克风录音兜底（16k 单声道 WAV）
│   │   ├── CameraPermission.java # Windows 摄像头隐私权限检测 / 开启引导
│   │   ├── MediaPlayerLauncher.java # 跨平台启动录像默认播放器
│   │   ├── WhisperService.java   # 使用本地 whisper.cpp 执行语音转写
│   │   ├── Diagnostics.java      # 环境诊断与麦克风自检
│   │   ├── SummaryStore.java     # 纪要文件命名 / 覆盖写入
│   │   ├── MeetingFilter.java    # 会议时间范围筛选
│   │   └── ProcessCleanup.java   # 子进程统一清理（防泄漏/防死锁）
│   └── ui/
│       ├── LoginView.java        # 登录 + 注册双 Tab（含用户类型/会员套餐）
│       ├── DashboardView.java    # Zoom 风格主大厅（开会/加入/充值/纪要入口）
│       ├── MeetingQueryView.java # 会议概要查询（检索 / 详情 / 回看 / 重新转写 / 导出）
│       ├── MeetingRoomView.java  # Zoom 风格会议室（倒计时/屏幕共享/录制/转写/聊天）
│       ├── EnvironmentDialog.java# 环境诊断对话框
│       └── DialogUtil.java       # 统一对话框（绑定主窗口、置顶）
├── tests/                        # 独立测试套件（与 src 分离，129 条自动化用例）
│   ├── 一键测试.bat
│   ├── run-tests.ps1
│   ├── TestRunner.java
│   ├── assets/jfk.wav            # 真实语音转写样本
│   └── legacy/                   # 早期冒烟脚本
└── data/                         # 运行期产物（videos/audio/summaries，已忽略）
```

**运行期目录**（首次启动自动创建，均被 `.gitignore` 排除）：

```
data/videos/      录制的 MP4（含 AAC 音轨，播放器可直接听声音）
data/audio/       16 kHz 单声道 WAV（供 Whisper 转写）
data/summaries/   自动保存与手动导出的纪要（.md）
data/tmp/         临时文件
```

### 5.1 关于 `start.sh`（推荐的一键启动方式）

```bash
./start.sh                # 全自动：数据库 + 设备探测 + 启动
./start.sh --no-camera    # 不探测摄像头，纯界面调试，启动更快
./start.sh --db-only      # 只准备数据库，不启动应用
./start.sh --rebuild      # 先 mvn clean 再编译运行
```

脚本会自动完成四件事，省去手工配置：

1. **数据库**：检测容器 `echo-mysql`，不存在则创建、存在但停止则启动，
   并用 `docker port` 读出容器映射到宿主机的**真实端口**（默认 13306），
   自动拼出 `ECHO_DB_URL`，避免「代码连 3306、容器在 13306」的连接失败。
2. **表结构**：检查 `users` 表是否存在，缺失则导入 `sql/init.sql`（幂等，重复执行安全）。
3. **采集设备**：定位 Windows 侧 `ffmpeg.exe`，枚举 dshow 设备，自动填入摄像头/麦克风真实名称。
4. **启动**：准备好全部 `ECHO_*` 环境变量后执行 `mvn -o javafx:run`。

端口冲突时会自动改用 3306 / 13307 / 13308 / 13309；也可用 `ECHO_DB_PORT=13310 ./start.sh` 指定。

### 5.2 关于 `run-with-windows-camera.sh`

WSL 里跑 Java 时，`java.awt.Robot` 与 Linux 版 ffmpeg 都拿不到 Windows 的物理摄像头。
这个脚本的做法是：

1. 定位 Windows 侧的 `ffmpeg.exe`（`winget install Gyan.FFmpeg` 安装）
2. 执行 `ffmpeg -list_devices true -f dshow -i dummy` 自动解析摄像头/麦克风名称
3. 设置 `ECHO_FFMPEG` / `ECHO_CAMERA_DEVICE` / `ECHO_MIC_DEVICE` 后启动应用

```bash
./run-with-windows-camera.sh
```

> 功能是 `start.sh` 的子集（不处理数据库），保留它是因为不需要 Docker 时更轻量。
> 若不想提交它，可加入 `.gitignore`。
> 启动脚本优先选择名称中标明 Microphone/麦克风的 DirectShow 音频设备；如果列表未能识别，
> Java 启动时会再枚举一次。请勿把 `ECHO_MIC_DEVICE` 设为空，否则会禁用麦克风采集。

### 5.3 关于 `data.zip`

根目录如出现 `data.zip`，那是运行期产物（`data/`）的本地备份，**不应纳入版本控制**。
`.gitignore` 已通过 `*.zip` 规则排除；确认无用后可直接删除，不影响项目运行。

### 5.4 配置本地 Whisper 转写

转写由 **whisper.cpp** 在本机运行，不需要 OpenAI API 密钥，也不会上传录音。
Linux 可执行以下脚本编译 whisper.cpp 并下载多语言量化 `base-q5_1` 模型：

```bash
./setup-whisper.sh
```

Linux 脚本需要 `git`、`cmake`、C++ 编译器和 `curl`。Windows 安装 Git、CMake 和 Visual Studio C++ Build Tools 后，可运行：

```powershell
powershell -ExecutionPolicy Bypass -File .\setup-whisper.ps1
```

程序默认查找：

- Linux：`tools/whisper/whisper-cli`
- Windows：`tools/whisper/whisper-cli.exe`
- 模型：`tools/whisper/models/ggml-base-q5_1.bin`

两个脚本会构建 whisper.cpp 并下载模型。多语言模型也可从
[Hugging Face whisper.cpp 模型库](https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin)
下载并保存到 `tools/whisper/models/ggml-base-q5_1.bin`。
若文件放在其他位置，可通过 `ECHO_WHISPER_BIN`、`ECHO_WHISPER_MODEL` 指定路径。
`ECHO_WHISPER_LANGUAGE` 默认为 `zh`，设为空可让 Whisper 自动检测语言；
设置 `ECHO_WHISPER_MODE=OFF` 可关闭转写。构建产物和模型位于 `tools/`，不会提交到 Git。

### 5.5 界面增强（2026-12-14）

- **环境诊断**：登录页 / 主界面顶栏的「环境诊断」按钮，一键检查数据库、FFmpeg 版本、Whisper、摄像头/麦克风与数据目录，可复制诊断信息。
- **设备自动探测**：进入会议室后在后台枚举摄像头/麦克风；未检测到设备时自动关闭对应开关并在聊天区提示，避免「按钮亮着但一录就失败」；点击关闭的设备按钮会重新探测（支持热插拔）。
- **Java Sound 音频兜底**：部分 Windows 机器声卡驱动没有注册 DirectShow 采集滤镜（FFmpeg 报 `Could not enumerate audio only devices`），但 Windows 录音端点可用。此时自动改用 Java Sound 录制 16 kHz 单声道 WAV（默认跟随 **Windows 默认录音设备**，可用 `ECHO_MIC_DEVICE` 指定设备名，如 `iKF-V11 Pro`），视频仍由 FFmpeg 录制，停止后自动把 WAV 混流成 AAC 音轨嵌入 MP4；转写直接使用这份 WAV。
- **仅屏幕录制回退**：录制启动失败时弹窗给出具体原因与排查建议，并可一键「开启屏幕共享并重试」，自动降级为仅屏幕录制。
- **对话框置顶**：所有提示/确认框统一绑定主窗口并置顶，不再被其它程序窗口挡住。
- **导出覆盖**：同一会议重复「导出纪要」会覆盖已有 .md 文件，不再堆积大量带时间戳的重复文件。
- **时间范围筛选**：会议概要查询支持 全部时间 / 今天 / 最近 7 天 / 最近 30 天。
- **会议号复制**：点击会议室左上角会议 ID 可复制到剪贴板。
- **输入校验**：会议主题 ≤ 200 字、密码 6~100 位、联系方式 ≤ 100 字符。

### 5.6 自动化测试（`tests/`，与 `src/` 分离）

测试套件独立放在仓库顶层 `tests/`，共 **129 条**自动化用例，覆盖：

- 环境/配置/用户模型/数据库 DAO/会议生命周期/Whisper/屏幕采集/进程清理/编码注入并发
- 新增功能（纪要覆盖、设备解析、诊断报告、时间筛选）
- Java Sound 麦克风兜底（WAV 头与 16 kHz 格式、实际录制）
- 真实语音转写（`tests/assets/jfk.wav`，识别关键词与耗时）

```powershell
# 在仓库根目录运行，跑完自动打开 HTML 报告
powershell -ExecutionPolicy Bypass -File .\tests\run-tests.ps1 -Open

# 或直接双击 tests\一键测试.bat
```

缺少数据库/FFmpeg/Whisper/桌面时，相关用例会自动 SKIP；通过 `ECHO_DB_URL` 等环境变量可指向其它数据库。报告输出在 `tests\报告\`（已被 `.gitignore` 忽略）。

### 5.7 Windows 一键启动与摄像头权限

Windows 上推荐双击 `一键启动.bat`（调用 `start-windows.ps1`）：自动定位 JDK 17+ / MariaDB / FFmpeg / MySQL 驱动，复用或启动数据库、增量编译并启动应用；`停止.bat` 关闭应用与数据库。

摄像头相关说明：

- 应用会把位于中文路径下的 ffmpeg/ffprobe 自动复制到 `%LOCALAPPDATA%\EchoMeetingRoom\tools\ffmpeg\` 再调用（`start-windows.ps1` 也会预先复制）。Windows 11 较新版本的摄像头隐私校验会对含中文等非 ASCII 字符的可执行文件路径报 `Unable to BindToObject` / `E_ACCESSDENIED`，这是此前摄像头打不开的根本原因。
- 首次使用摄像头时，Windows 可能弹出“未验证应用请求摄像头权限”；也可在「设置 → 隐私和安全性 → 摄像头」中允许桌面应用 / 未签名应用访问摄像头。应用内摄像头权限对话框（`CameraPermission`）会检测并引导开启。
- 使用摄像头前请关闭占用摄像头的程序（微信 / QQ / OBS / 浏览器等）；失败原因会写入聊天区与 `.run\app.out.log`。
- 仓库不包含 FFmpeg/Whisper 二进制（`tools/` 被 `.gitignore` 忽略）；换机器请先安装或按 README 2.2 放到 `tools\`。

---

## 六、常见问题（FAQ）

**Q：`mvn javafx:run` 卡住不动？**
首次运行在下载依赖；若已离线，检查是否漏了 `-o` 且本地缓存缺失。

**Q：登录提示「数据库连接失败」？**
按顺序排查：① MySQL 服务是否启动 ② `meeting_lite` 库是否存在 ③ `AppConfig` 的连接参数
④ 用户名密码 ⑤ 端口 3306 是否被占用。登录页左侧品牌区的状态文字会直接给出原因。

**Q：Linux 下窗口打不开？**
需要图形桌面环境。WSL2 需启用 WSLg 或配置 X Server，并让 `DISPLAY` 指向它。

**Q：录像只有摄像头，没有屏幕共享画面？**
录制前先开启屏幕共享并等待预览就绪，再开始录制。MP4 会以桌面为主画面、摄像头为画中画；
录制期间会锁定共享开关，避免停止共享后仍继续采集桌面。Windows 使用 FFmpeg `gdigrab`，
Linux 使用 X11 `x11grab`；macOS 当前不支持把共享桌面写入录制文件。

**Q：录制后如何回看？**
停止录制后可在完成提示中选择「立即回看」，也可在「会议概要查询」中选中会议并点击「回看录像」。
WSL 下会把录像路径转换为 Windows 路径并交给 Windows 文件关联打开；原生 Linux 使用 `xdg-open`。

**Q：录制结束提示没有音频，转写没有启动？**
转写必须有本次录制产生的 WAV 文件。WSL 通常不能通过 Linux PulseAudio 直接访问 Windows 麦克风，
请用 `./start.sh` 或 `./run-with-windows-camera.sh` 启动，让 Windows FFmpeg/DirectShow 采集设备；
检查启动日志识别到的麦克风名称和录制开始时是否出现 FFmpeg 降级信息。仅有 MP4 画面时不会假装转写成功。

**Q：怎样删除整条历史会议？**
在「会议概要查询」中选中会议后点击「删除会议」，确认后会同时删除数据库记录及关联的录像、音频和纪要文件。
「删除纪要」只清除纪要，不会删除会议记录或录音。

**Q：为什么不用 Spring Boot？**
答辩周期只有 7 天，且部署在单机演示环境。JDBC + 手写 DAO 足够，代码量少、启动快、易讲解。

**Q：目前核心功能做到哪一步了？**
6 大基础功能代码均已落地：注册/登录、会员模拟充值、Zoom 风格会议室（屏幕共享+倒计时+FFmpeg 录制 MP4/WAV）、本地 whisper.cpp 语音转写、纪要文件保存及「会议概要查询」关键字检索。

**Q：语音转写怎么开启？**
按上文运行 `./setup-whisper.sh` 并确保本地程序和模型文件存在。会议录制停止并保存后会自动生成纪要；
已录好的会议可在「会议概要查询」中选择并重新转写。若本地依赖缺失，应用会提示检查 whisper.cpp
和模型文件，录制及其他功能仍可使用。

**Q：`meetings` 一直是空的？**
检查录制是否真的开始过（有录制才会有会议记录），以及数据库连接是否指向
`start.sh` 打印出的那个端口。管理员账号可查看所有用户的会议，普通/VIP 只能看自己的。

---

## 七、许可

本项目为课程期末实训作品，仅供学习交流使用。
