# EchoMeetingRoom

> 基于 **JavaFX + FFmpeg + Whisper + MySQL** 的轻量级智能会议与纪要系统
> 期末实训项目 · 2026-12-11 立项 · 2026-12-18 答辩

---

## 一、项目简介

EchoMeetingRoom 面向中小型团队/个人，提供「录制 → 转写 → 纪要 → 检索」的闭环：

| 模块 | 说明 |
| --- | --- |
| 用户与会员 | 注册 / 登录 / 会员有效期 / 充值（占位） |
| 在线会议与屏幕共享 | 本地会议房间、屏幕共享、摄像头预览 |
| 录制与音频抽取 | FFmpeg 录制屏幕并抽出 16 kHz 单声道 WAV |
| 语音转写 | Whisper（本地 whisper.cpp 或兼容 OpenAI 的 API） |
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
├── sql/init.sql                  # 建库建表 + 测试账号
├── src/main/java/com/meeting/
│   ├── MainApp.java              # 应用入口（登录 → 主界面切换）
│   ├── config/AppConfig.java     # 集中配置：数据库 / FFmpeg / Whisper
│   ├── dao/
│   │   ├── DbUtil.java           # JDBC 连接工具
│   │   └── UserDao.java          # 登录 / 注册 / 查询
│   ├── model/User.java           # 用户实体
│   └── ui/
│       ├── LoginView.java        # 登录 + 注册双 Tab
│       └── DashboardView.java    # 主界面框架（顶部用户栏 + 功能 Tab）
├── docs/                         # 项目管理文档（仅本地，已被 .gitignore 排除）
└── data/                         # 运行期产物（videos/audio/summaries，已忽略）
```

**运行期目录**（首次启动自动创建，均被 `.gitignore` 排除）：

```
data/videos/      录制的视频
data/audio/       抽取的音频
data/summaries/   导出的纪要
data/tmp/         临时文件
```

---

## 六、团队协作规范

### 6.0 队友首次初始化（照着复制粘贴即可）

> 三人小组：[成员A] 已把骨架推到 `main` 与 `dev`，两位队友按下面 6 步走一遍。
> **全程约 5 分钟**，中途不要跳过验证步骤。

#### 第 1 步：确认本机环境（缺一不可）

```bash
java -version     # 必须是 17.x
mvn -version      # Java version 也要是 17.x
```

> `ffmpeg` 第 2 天才需要，现在没装不影响。

#### 第 2 步：配置 Git 身份（首次使用 Git 才需要）

```bash
git config --global user.name "你的名字"
git config --global user.email "你的邮箱"
```

#### 第 3 步：克隆仓库

```bash
git clone https://github.com/27Zhou/Echo-Meetingroom.git
cd Echo-Meetingroom
```

#### 第 4 步：切到集成分支 `dev`（**不要直接在 main 上开发**）

```bash
git checkout dev
git branch -vv      # 确认输出里有 * dev  [origin/dev]
```

#### 第 5 步：编译验证（证明环境 OK）

```bash
mvn -o clean compile
```

- 输出 `BUILD SUCCESS` → 通过。
- 报 `release version 17 not supported` → 你的 Maven 用的是旧 JDK，设 `JAVA_HOME` 指向 JDK 17。
- 报下载失败 → 去掉 `-o`，联网跑一次 `mvn clean compile` 拉依赖。

#### 第 6 步：初始化数据库并启动

```bash
# 6.1 导入表结构（会建 meeting_lite 库 + users/meetings 两张表 + admin 账号）
mysql -u root -p < sql/init.sql

# 6.2 如数据库密码不是 123456，用环境变量覆盖（不改代码）
export ECHO_DB_PASSWORD="你的密码"

# 6.3 启动
mvn javafx:run
```

**验收标准**：窗口弹出 → 左上角显示「数据库已连接」→ 用 `admin / 123456` 登录 → 进入主界面看到顶部用户栏和两个 Tab。

#### 第 7 步：开自己的功能分支，开始干活

```bash
git checkout -b feature/record-ffmpeg     # 换成你的模块名
```

| 成员 | 建议分支名 |
| --- | --- |
| [成员A] | `feature/member-vip` |
| [成员B] | `feature/record-ffmpeg`、`feature/meeting-room` |
| [成员C] | `feature/whisper-transcribe`、`feature/summary-query` |

### 6.1 日常同步（每天开工前跑）

```bash
# 1. 切回 dev 拉最新
git checkout dev
git pull --rebase origin dev

# 2. 回到自己的功能分支，把 dev 的新提交合并进来
git checkout feature/你的分支
git rebase dev

# 3. 有冲突就解决后：git add <文件> && git rebase --continue
```

**收工前必须推送**：

```bash
git add .
git commit -m "feat(scope): 简述"
git push -u origin feature/你的分支
```

> 首次 `git push` 需要 GitHub 账号认证（HTTPS 会弹用户名 + Personal Access Token，
> SSH 需先把公钥加到 GitHub）。**遇到认证问题直接在群里问，别自己瞎试。**

### 6.2 分支模型（简化 Git Flow）

| 分支 | 用途 | 谁能推 |
| --- | --- | --- |
| `main` | 随时可运行、可演示的稳定版本 | 仅负责人合并 |
| `dev` | 日常集成分支 | 全员 |
| `feature/xxx` | 单个功能开发 | 各自成员 |
| `fix/xxx` | 缺陷修复 | 各自成员 |

**三人分工速览**（详细 WBS、甘特图与关键路径见本地 `docs/project_plan.md`）

| 成员 | 负责模块 | 主要交付物 |
| --- | --- | --- |
| [成员A] | 架构 / 数据库 / 会员 | 骨架、`sql/init.sql`、会员模块、答辩 PPT |
| [成员B] | 音视频 / 录制界面 | `FfmpegService`、`RecordView`、`MeetingRoomView` |
| [成员C] | 转写 / 纪要 / 查询 | `WhisperService`、`SummaryService`、`MeetingQueryView` |

### 6.3 开一个新功能的标准流程

```bash
# 1. 同步最新 dev
git checkout dev
git pull origin dev

# 2. 从 dev 开功能分支（命名：feature/模块名-简述）
git checkout -b feature/record-ffmpeg

# 3. 小步提交（见 6.4 提交规范）
git add .
git commit -m "feat(record): 用 FFmpeg 录制屏幕并保存到 data/videos"

# 4. 推送并开 PR 合回 dev
git push -u origin feature/record-ffmpeg
```

### 6.4 Git 提交规范（Conventional Commits）

```
<type>(<scope>): <中文简述>
```

| type | 含义 |
| --- | --- |
| `feat` | 新功能 |
| `fix` | 修复 bug |
| `docs` | 文档 |
| `style` | 格式（不影响逻辑） |
| `refactor` | 重构 |
| `test` | 测试 |
| `chore` | 构建/依赖/配置 |

示例：

```
feat(auth): 实现登录校验与注册入库
fix(ui): 修正登录失败后密码框未清空
docs(plan): 补充 7 天 WBS 与甘特图
```

**硬性规则**

1. **禁止直接改 `main`**，一律走 `feature/*` → PR → `dev` → 负责人合并 `main`。
2. **禁止提交** `data/`、`tools/`、`target/`、`*.mp4`、模型文件（`.gitignore` 已覆盖）。
3. 每天结束前把当天工作推到远端，**当天留痕**。
4. 拉代码前先 `git pull --rebase`，减少无意义 merge 提交。
5. 提交前必须能通过 `mvn -o clean compile`。

### 6.5 冲突处理

```bash
git checkout dev
git pull --rebase origin dev
# 解决冲突后
git add <冲突文件>
git rebase --continue
```

**遇到无法解决的冲突，立即在群里说明，不要强推（`--force`）到 `dev` / `main`。**

---

## 七、7 天里程碑一览

| 日期 | 里程碑 | 交付物 |
| --- | --- | --- |
| 12-11（D1） | 立项、骨架跑通 | 本项目骨架 + 登录链路 + 项目管理文档 |
| 12-12（D2） | 录制与音频抽取 | FFmpeg 录屏 + WAV 抽取 |
| 12-13（D3） | 语音转写 | Whisper 接入，生成转写文本 |
| 12-14（D4） | 录制界面 + 纪要生成 | 录制管理界面 + 纪要文本 |
| 12-15（D5） | 查询 + 屏幕共享 + 会员 | 纪要检索导出、会议房间、会员状态 |
| 12-16（D6） | 联调与修复 | 端到端跑通，缺陷清零 |
| 12-17（D7） | 提测与演练 | 演示脚本 + 答辩 PPT 初稿 |
| 12-18 | 答辩 | 现场演示 + 答辩材料 |

详细任务分解见 `docs/project_plan.md`（本地文件，未纳入版本控制）。

---

## 八、常见问题（FAQ）

**Q：`mvn javafx:run` 卡住不动？**
首次运行在下载依赖；若已离线，检查是否漏了 `-o` 且本地缓存缺失。

**Q：登录提示「数据库连接失败」？**
按顺序排查：① MySQL 服务是否启动 ② `meeting_lite` 库是否存在 ③ `AppConfig` 的连接参数
④ 用户名密码 ⑤ 端口 3306 是否被占用。登录页左侧品牌区的状态文字会直接给出原因。

**Q：Linux 下窗口打不开？**
需要图形桌面环境。WSL2 需启用 WSLg 或配置 X Server，并让 `DISPLAY` 指向它。

**Q：为什么不用 Spring Boot？**
答辩周期只有 7 天，且部署在单机演示环境。JDBC + 手写 DAO 足够，代码量少、启动快、易讲解。

**Q：第 1 天做到哪一步？**
窗口启动 → 连接 MySQL → 登录 → 进入主界面，这条链路已完整跑通，其余模块为占位页。

---

## 九、许可

本项目为课程期末实训作品，仅供学习交流使用。
