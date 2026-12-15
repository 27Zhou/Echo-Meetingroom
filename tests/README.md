# EchoMeetingRoom 测试套件（仓库内版）

本目录是**独立于应用源码**（`src/`）的可移植自动化测试，放在仓库顶层 `tests/`：

- 控制台逐条打印 `[序号] [PASS/FAIL/SKIP] 用例名 (说明)`
- 跑完自动生成 **HTML 报告**（单文件、无外链）和 **Markdown 报告**
- 依赖缺失时自动 SKIP（没数据库 / ffmpeg / whisper / 桌面都能跑，不会崩）

## 目录

```
tests/
├─ 一键测试.bat        双击运行（自动编译 + 测试 + 打开报告）
├─ run-tests.ps1       可移植入口：自动找项目/JDK/Maven/驱动/数据库
├─ TestRunner.java     测试主体（129 条用例，自带 HTML/MD 报告生成）
├─ assets/jfk.wav      真实英语语音样本（K 组转写测试用）
├─ legacy/             早期小冒烟（LoginSmoke/MeetingSmoke/WhisperSmoke/SmokeSuite）
├─ 测试报告.md / .html  仓库附带的一份 2026-12-14 测试报告（129 项）
└─ 报告/、logs/         运行后生成（已被 .gitignore 忽略，不入库）
```

## 怎么跑

仓库已附带一份 2026-12-14 的测试报告：`tests/测试报告.md`（综合版：自动化 + 界面实测 + 修复记录 + 未验证项）和 `tests/测试报告.html`（129 项自动化明细）。

### 方式 1：双击

双击 `tests\一键测试.bat`，等控制台跑完，浏览器会自动打开 `tests\报告\latest.html`。

### 方式 2：命令行（在仓库根目录）

```powershell
powershell -ExecutionPolicy Bypass -File .\tests\run-tests.ps1 -Open

# 已经编译过，跳过 mvn
powershell -ExecutionPolicy Bypass -File .\tests\run-tests.ps1 -SkipBuild -Open

# 指定其它项目目录
powershell -ExecutionPolicy Bypass -File .\tests\run-tests.ps1 -Project "D:\code\Echo-Meetingroom" -Open
```

退出码：`0` 全过（含 SKIP）· `1` 有 FAIL · `2` 环境不满足（没 JDK/项目/驱动）。

### 最低要求

| 项 | 要求 | 缺失时 |
| --- | --- | --- |
| JDK | 17+（`JAVA_HOME` 或 PATH） | **必须**，否则 exit 2 |
| 项目源码 | 含 `pom.xml`，能编译出 `target/classes` | **必须** |
| MySQL/MariaDB | 8.0+，已执行 `sql/init.sql` | 相关用例自动 SKIP |
| FFmpeg | 可选（`tools/ffmpeg/ffmpeg.exe` 或 PATH） | 抽音轨/录制用例 SKIP |
| Whisper | 可选（`tools/whisper/whisper-cli.exe` + 模型） | 转写用例 SKIP |
| 图形桌面 | 可选 | 截屏用例 SKIP |

数据库可用环境变量指向其它实例：

```powershell
$env:ECHO_DB_URL="jdbc:mysql://192.168.1.10:3306/meeting_lite?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false"
$env:ECHO_DB_USER="root"
$env:ECHO_DB_PASSWORD="你的密码"
```

## 覆盖范围（129 条）

| 分组 | 条数 | 内容 |
| --- | --- | --- |
| L0 环境 | 7 | Java/项目/编译产物/数据库/ffmpeg/whisper/桌面 |
| A 配置 | 9 | ffmpeg/ffprobe/whisper 路径、模型大小、相对/绝对路径、data 目录 |
| B 模型 | 10 | ADMIN/VIP 有效/VIP 过期/NORMAL 的文案与判定 |
| L1 数据 | 20 | 登录、注入、注册、中文用户名、大小写、超长字段、外键、DAO |
| C 会议生命周期 | 27 | create → 录制落盘 → 纪要 → 完成 → 检索 → 清理（含权限/相对路径） |
| L2 转写 | 9 | 3 秒/20 秒/静音/中文路径/空文件/缺失文件/mp4 抽音轨 |
| L2 截屏 | 7 | 全尺寸、缩放、非全黑、PNG 编码、close 幂等 |
| G 进程清理 | 5 | track/terminate/terminateNow/sweep/带阻塞读线程强杀 |
| H 编码并发 | 5 | emoji、引号百分号、3 并发写入 |
| I 新增功能 | 19 | 摘要覆盖/设备解析/诊断报告/时间筛选 |
| J Java Sound 兜底 | 5 | 录音启动、WAV 头与格式、麦克风录制（FFmpeg 或兜底） |
| K 真实语音 | 4 | `assets/jfk.wav`：进程退出、关键词 Americans/country、耗时 |
| L2 进程泄漏 | 2 | 无残留 ffmpeg / whisper-cli |

数据库不可用时，DAO 相关用例会自动 SKIP 而不是 FAIL，退出码仍为 0。

## 注意

- 测试会**建临时用户/会议并自动清理**；`C` 组会写 1 KB 占位文件并在结束时删除
- 建议在**干净库**上跑：`mysql -u root -p < sql\init.sql`
- 报告里记录的数据库连接串包含用户名但不含密码
- 本套件不修改业务代码，不需要往 `pom.xml` 加任何依赖
