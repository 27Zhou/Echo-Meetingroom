# EchoMeetingRoom

> 基于 **JavaFX + FFmpeg + Whisper + MySQL** 的轻量级智能会议与纪要系统
> 期末实训项目 · 2026-12-11 立项 · 2026-12-18 答辩

---

## 一、项目简介

EchoMeetingRoom 面向中小型团队/个人，提供「录制 → 转写 → 纪要 → 检索」的闭环：

| 模块 | 说明 |
| --- | --- |
| 用户与会员 | 注册（普通/月/季/年可选）/ 登录 / 会员有效期 / 模拟充值写库 |
| 在线会议与屏幕共享 | 本地会议房间、屏幕共享、摄像头预览 |
| 录制与音频抽取 | FFmpeg 录制屏幕并抽出 16 kHz 单声道 WAV |
| 语音转写 | Whisper（**默认走 OpenAI 兼容 API**，本地 whisper.cpp 可选） |
| 会议纪要 | 转写整理为结构化纪要，支持导出 |
| 会议概要查询 | 按时间/标题/关键词检索历史会议与纪要 |

> **设计原则：极简、轻量、零冗余依赖。**
> 不引入 Spring Boot、MyBatis、JavaCV 等重型框架，所有功能用 JDK 自带能力 + 一个 JDBC 驱动完成。

---

## 二、环境准备

### 2.1 版本要求

| 组件 | 最低版本 | 本项目实测版本 |
| --- | --- | --- |
| JDK | 17 | OpenJDK 17.0.21 |
| Maven | 3.8 | 3.9.12 |
| MySQL | 8.0 | MySQL 8.0.33 驱动 / MariaDB 11.8 服务端 |
| FFmpeg | 5.0（第 2 天起需要） | 待安装 |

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

1. 左侧蓝色品牌区显示「EchoMeetingRoom」与数据库连接状态；
2. 右侧「登录 / 注册」两个 Tab；
3. 用 `admin / 123456` 登录 → 顶部出现用户信息、会员状态、「会员充值」与「退出登录」按钮；
4. 中部有「在线会议与屏幕共享」「会议概要查询」两个功能 Tab（第 1 天为占位页）。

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
├── start.sh                      # 一键启动：自动拉起数据库容器 + 初始化表 + 探测设备 + 运行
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
│   │   ├── FfmpegService.java    # FFmpeg 采集封装（摄像头+麦克风 → MP4 + WAV）
│   │   └── WhisperService.java   # 语音转写（任意 OpenAI 兼容 API + 本地 whisper.cpp）
│   └── ui/
│       ├── LoginView.java        # 登录 + 注册双 Tab（含用户类型/会员套餐）
│       ├── DashboardView.java    # Zoom 风格主大厅（开会/加入/充值/纪要入口）
│       ├── MeetingQueryView.java # 会议概要查询（检索 / 详情 / 重新转写 / 导出）
│       └── MeetingRoomView.java  # Zoom 风格会议室（倒计时/屏幕共享/录制/转写/聊天）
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

### 5.3 关于 `data.zip`

根目录如出现 `data.zip`，那是运行期产物（`data/`）的本地备份，**不应纳入版本控制**。
`.gitignore` 已通过 `*.zip` 规则排除；确认无用后可直接删除，不影响项目运行。

---

## 六、常见问题（FAQ）

**Q：`mvn javafx:run` 卡住不动？**
首次运行在下载依赖；若已离线，检查是否漏了 `-o` 且本地缓存缺失。

**Q：登录提示「数据库连接失败」？**
按顺序排查：① MySQL 服务是否启动 ② `meeting_lite` 库是否存在 ③ `AppConfig` 的连接参数
④ 用户名密码 ⑤ 端口 3306 是否被占用。登录页左侧品牌区的状态文字会直接给出原因。

**Q：Linux 下窗口打不开？**
需要图形桌面环境。WSL2 需启用 WSLg 或配置 X Server，并让 `DISPLAY` 指向它。

**Q：为什么不用 Spring Boot？**
答辩周期只有 7 天，且部署在单机演示环境。JDBC + 手写 DAO 足够，代码量少、启动快、易讲解。

**Q：目前核心功能做到哪一步了？**
6 大基础功能代码均已落地：注册/登录、会员模拟充值、Zoom 风格会议室（屏幕共享+倒计时+FFmpeg 录制 MP4/WAV）、OpenAI 兼容 API 语音转写、纪要文件保存及「会议概要查询」关键字检索。

**Q：语音转写怎么开启？**
需要任意 **OpenAI 兼容** 的音频转写服务（OpenAI / Groq / DeepInfra / 硅基流动 /
本地 vLLM、Ollama 等），只要端点形如 `.../audio/transcriptions`：

```bash
export ECHO_WHISPER_API_KEY="sk-xxx"
# 可选：换服务商与模型
export ECHO_WHISPER_API_URL="https://api.groq.com/openai/v1/audio/transcriptions"
export ECHO_WHISPER_API_MODEL="whisper-large-v3"
./start.sh
```

未配置密钥也能正常录制，只是「生成纪要」会提示未就绪；
已录好的会议可在「会议概要查询」里配置密钥后重新转写。

**Q：转写报 400 / 422？**
部分服务不支持 `verbose_json` 与 `timestamp_granularities[]`。
程序会自动降级为 `response_format=json` 重试一次（只返回全文、没有时间戳），
无需手工修改；也可显式设 `ECHO_WHISPER_VERBOSE=false` 从一开始就不用时间戳。

**Q：`meetings` 一直是空的？**
检查录制是否真的开始过（有录制才会有会议记录），以及数据库连接是否指向
`start.sh` 打印出的那个端口。管理员账号可查看所有用户的会议，普通/VIP 只能看自己的。

---

## 七、许可

本项目为课程期末实训作品，仅供学习交流使用。
