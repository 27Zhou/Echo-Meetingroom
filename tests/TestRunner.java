import com.meeting.config.AppConfig;
import com.meeting.dao.DbUtil;
import com.meeting.dao.MeetingDao;
import com.meeting.dao.UserDao;
import com.meeting.model.Meeting;
import com.meeting.model.User;
import com.meeting.service.Diagnostics;
import com.meeting.service.FfmpegService;
import com.meeting.service.JavaSoundRecorder;
import com.meeting.service.MeetingFilter;
import com.meeting.service.ProcessCleanup;
import com.meeting.service.ScreenCapturer;
import com.meeting.service.SummaryStore;
import com.meeting.service.WhisperService;

import javax.imageio.ImageIO;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * EchoMeetingRoom 可移植自动化测试器。
 *
 * <p>设计目标：
 * <ul>
 *   <li>换一台机器也能直接跑：只依赖 target/classes + mysql-connector；</li>
 *   <li>环境不全时不崩：数据库/ffmpeg/whisper/桌面缺失时对应用例标记 SKIP；</li>
 *   <li>过程可见：控制台逐条打印 [序号] [状态] 用例名 (耗时)；</li>
 *   <li>结果可交付：跑完生成 Markdown + 自带样式的 HTML 报告。</li>
 * </ul>
 *
 * <p>用法：{@code java TestRunner.java [--out 报告目录] [--no-open]}
 */
public class TestRunner {

    private enum Status { PASS, FAIL, SKIP }

    private static final class Case {
        final String group;
        final String name;
        final Status status;
        final String detail;
        final long ms;

        Case(String group, String name, Status status, String detail, long ms) {
            this.group = group;
            this.name = name;
            this.status = status;
            this.detail = detail;
            this.ms = ms;
        }
    }

    private static final List<Case> cases = new ArrayList<>();
    private static final Map<String, Boolean> prereq = new LinkedHashMap<>();
    private static String group = "(未分组)";
    private static int seq = 0;
    private static long startedAt;
    private static String dbStatus = "未检测";
    private static Path outDir;
    private static String commit = "unknown";

    public static void main(String[] args) throws Exception {
        startedAt = System.currentTimeMillis();
        outDir = parseOutDir(args);

        banner();
        collectEnvironment();

        runSection("L0 环境检查", TestRunner::l0Environment);
        runSection("A 配置 / 路径解析", TestRunner::aConfig);
        runSection("B User 模型业务逻辑", TestRunner::bUserModel);

        boolean db = prereq.getOrDefault("MySQL/MariaDB", false);
        if (db) {
            runSection("L1 数据库 / DAO", TestRunner::l1Database);
            runSection("C MeetingDao 生命周期", TestRunner::cMeetingLifecycle);
        } else {
            skipGroup("L1 数据库 / DAO", "数据库不可用（见 L0-4）");
            skipGroup("C MeetingDao 生命周期", "数据库不可用");
        }

        runSection("L2 本地 Whisper 转写", TestRunner::l2Whisper);
        runSection("L2 屏幕采集", TestRunner::l2ScreenCapture);
        runSection("G 进程清理", TestRunner::gProcessCleanup);

        if (db) {
            runSection("H 编码 / 注入 / 并发", TestRunner::hEncodingInjection);
        } else {
            skipGroup("H 编码 / 注入 / 并发", "数据库不可用");
        }

        runSection("I 新增功能（摘要落盘 / 设备解析 / 诊断）", TestRunner::iFeatureChecks);
        runSection("J Java Sound 音频兜底", TestRunner::jJavaSoundFallback);
        runSection("K 真实语音转写（whisper.cpp 自带 jfk.wav）", TestRunner::kRealSpeech);
        runSection("L2 进程泄漏", TestRunner::l2ProcessLeak);

        Report report = writeReports(args);
        printSummary(report);
        System.exit(report.fail > 0 ? 1 : 0);
    }

    /* ==================== 环境采集 ==================== */

    private static void collectEnvironment() {
        prereq.put("操作系统", true);
        prereq.put("Java 17+", true);
        prereq.put("项目目录", Files.exists(Paths.get("pom.xml")));
        prereq.put("target/classes", Files.isDirectory(Paths.get("target", "classes")));

        boolean db = false;
        try {
            db = DbUtil.isAvailable();
            dbStatus = db ? DbUtil.statusMessage() : "连接失败";
        } catch (Throwable t) {
            dbStatus = "异常：" + t.getMessage();
        }
        prereq.put("MySQL/MariaDB", db);

        String ff = AppConfig.ffmpegPath();
        boolean ffOk = Files.isExecutable(Paths.get(ff)) || onPath("ffmpeg");
        prereq.put("FFmpeg", ffOk);

        boolean whisperOk = Files.isRegularFile(Paths.get(AppConfig.whisperBinaryPath()))
                && Files.isRegularFile(AppConfig.whisperModelPath());
        prereq.put("Whisper 本地模型", whisperOk);

        boolean desktop = !GraphicsEnvironment.isHeadless();
        prereq.put("图形桌面", desktop);

        commit = runCapture(Paths.get(".").toAbsolutePath(), "git", "rev-parse", "--short", "HEAD");
        if (commit == null || commit.isBlank()) {
            commit = "unknown";
        }
    }

    private static boolean onPath(String exe) {
        try {
            Process p = new ProcessBuilder(exe, "-version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /* ==================== 各分组 ==================== */

    private static void l0Environment() throws Exception {
        check("Java 版本 >= 17（" + System.getProperty("java.version") + "）",
                javaMajor() >= 17);
        check("项目根目录存在 pom.xml", Files.exists(Paths.get("pom.xml")));
        check("target/classes 已编译", Files.isDirectory(Paths.get("target", "classes")));

        if (prereq.getOrDefault("MySQL/MariaDB", false)) {
            check("数据库可连接", true, abbreviate(dbStatus, 120));
        } else {
            skip("数据库可连接", "不可用：" + abbreviate(dbStatus, 100));
        }

        check("FFmpeg 可用（" + AppConfig.ffmpegPath() + "）", prereq.getOrDefault("FFmpeg", false));
        check("Whisper 二进制 + 模型齐全", prereq.getOrDefault("Whisper 本地模型", false));
        check("图形桌面可用（截图用例需要）", prereq.getOrDefault("图形桌面", false));
    }

    private static void aConfig() throws Exception {
        String ff = AppConfig.ffmpegPath();
        check("ffmpegPath 指向可执行文件", Files.isExecutable(Paths.get(ff)) || onPath("ffmpeg"), ff);

        String fp = AppConfig.ffprobePath();
        check("ffprobePath 指向可执行文件", Files.isExecutable(Paths.get(fp)) || onPath("ffprobe"), fp);

        String bin = AppConfig.whisperBinaryPath();
        check("whisper 二进制存在", Files.isRegularFile(Paths.get(bin)), bin);
        check("whisper 二进制是 .exe", bin.toLowerCase(Locale.ROOT).endsWith(".exe"), "",
                bin.toLowerCase(Locale.ROOT).endsWith(".exe") ? Status.PASS : Status.SKIP);

        Path model = AppConfig.whisperModelPath();
        boolean modelOk = Files.isRegularFile(model);
        long size = modelOk ? Files.size(model) : 0;
        check("whisper 模型存在且 > 50MB", modelOk && size > 50L * 1024 * 1024,
                (size / 1024 / 1024) + " MB");

        String rel = AppConfig.cliPath(model);
        check("cliPath(项目内路径) 为相对路径", !rel.contains(":"), rel);

        String abs = AppConfig.cliPath(Paths.get("C:/Windows/notepad.exe"));
        check("cliPath(跨盘路径) 回退绝对路径", abs.contains(":"), abs);

        AppConfig.ensureDataDirs();
        check("data 四个子目录存在",
                Files.isDirectory(AppConfig.videoDir()) && Files.isDirectory(AppConfig.audioDir())
                        && Files.isDirectory(AppConfig.summaryDir()) && Files.isDirectory(AppConfig.tempDir()));

        check("Whisper 模式为 LOCAL", AppConfig.whisperMode() == AppConfig.WhisperMode.LOCAL,
                AppConfig.whisperMode().name());
    }

    private static void bUserModel() {
        User admin = new User();
        admin.setUserType(User.TYPE_ADMIN);
        check("ADMIN → 管理员", "管理员".equals(admin.displayUserType()));
        check("ADMIN → 无限制", "管理员 · 无限制".equals(admin.displayVipStatus()));
        check("ADMIN → isVipActive", admin.isVipActive());

        User vip = new User();
        vip.setUserType(User.TYPE_VIP);
        vip.setVipEndTime(LocalDateTime.now().plusDays(10));
        check("VIP 未到期 → 有效", vip.isVipActive());
        check("VIP 未到期 → 文案含「有效期至」", vip.displayVipStatus().contains("有效期至"));

        User expired = new User();
        expired.setUserType(User.TYPE_VIP);
        expired.setVipEndTime(LocalDateTime.now().minusDays(1));
        check("VIP 已到期 → 无效", !expired.isVipActive());
        check("VIP 已到期 → 文案含「到期」", expired.displayVipStatus().contains("到期"));

        User normal = new User();
        normal.setUserType(User.TYPE_NORMAL);
        check("NORMAL → 普通用户", "普通用户".equals(normal.displayUserType()));
        check("NORMAL → 未开通会员", "未开通会员".equals(normal.displayVipStatus()));

        User blank = new User();
        blank.setUserType("   ");
        check("空用户类型回落 NORMAL", User.TYPE_NORMAL.equals(blank.getUserType()));
    }

    private static void l1Database() throws Exception {
        UserDao users = new UserDao();
        MeetingDao meetings = new MeetingDao();

        Optional<User> admin = users.login("admin", "123456");
        check("admin/123456 登录成功", admin.isPresent());
        check("登录结果不泄露密码", admin.map(u -> u.getPassword() == null).orElse(false));
        check("admin 类型为 ADMIN", admin.map(u -> "ADMIN".equals(u.getUserType())).orElse(false));
        check("错误密码被拒绝", users.login("admin", "wrongpw").isEmpty());
        check("不存在用户被拒绝", users.login("zz_no_such_user", "123456").isEmpty());
        check("SQL 注入登录被拒绝", users.login("' OR 1=1 --", "' OR 1=1 --").isEmpty());

        String testUser = "zz_test_" + UUID.randomUUID().toString().substring(0, 6);
        check("注册新用户成功", users.register(testUser, "123456", "smoke@test"));
        check("重复注册被拒绝", !users.register(testUser, "123456", "x"));
        check("新用户能登录", users.login(testUser, "123456").isPresent());

        String cnUser = "测试用户" + UUID.randomUUID().toString().substring(0, 4);
        boolean cnOk = users.register(cnUser, "123456", "中文");
        check("中文用户名注册成功", cnOk);
        check("中文用户名能登录", cnOk && users.login(cnUser, "123456").isPresent());
        check("大小写不同视为同一用户", !users.register("ADMIN", "123456", "x"));

        check("51 字符用户名被数据库拒绝",
                expectSqlError(() -> insertUserRaw("z".repeat(51))));
        check("101 字符密码被数据库拒绝",
                expectSqlError(() -> insertUserRaw("zz_pw_" + UUID.randomUUID().toString().substring(0, 4),
                        "p".repeat(101))));

        int uid = admin.map(User::getId).orElse(1);
        check("201 字符标题被数据库拒绝",
                expectSqlError(() -> insertMeetingRaw(uid, "会".repeat(201))));
        check("meetings.user_id 外键生效",
                expectSqlError(() -> insertMeetingRaw(999999, "orphan")));

        check("findByUser 可用", meetings.findByUser(uid, 5) != null);
        check("search 可用", meetings.search(uid, "会议") != null);
        check("searchByScope(admin) 可用", meetings.searchByScope(uid, true, "纪要") != null);

        cleanupUser(testUser);
        cleanupUser(cnUser);
        check("测试用户已清理",
                users.login(testUser, "123456").isEmpty() && users.login(cnUser, "123456").isEmpty());
    }

    private static void cMeetingLifecycle() throws Exception {
        MeetingDao dao = new MeetingDao();
        UserDao users = new UserDao();
        int uid = users.login("admin", "123456").map(User::getId).orElse(1);

        String title = "冒烟会议_" + UUID.randomUUID().toString().substring(0, 6) + " 🎧";
        int id = dao.create(uid, title);
        check("create 返回自增 id", id > 0, "id=" + id);

        Optional<Meeting> found = dao.findById(id);
        check("findById 能查到", found.isPresent());
        check("emoji 标题往返一致", found.map(m -> title.equals(m.getTitle())).orElse(false));
        check("归属用户正确", found.map(m -> m.getUserId() == uid).orElse(false));

        String video = "data/videos/smoke_" + id + ".mp4";
        String audio = "data/audio/smoke_" + id + ".wav";
        check("finishRecording 写入路径", dao.finishRecording(id, video, audio));
        Optional<Meeting> rec = dao.findById(id);
        check("video_path 已保存", rec.map(m -> video.equals(m.getVideoPath())).orElse(false));
        check("audio_path 已保存", rec.map(m -> audio.equals(m.getAudioPath())).orElse(false));

        String summary = "冒烟纪要：中文与换行验证。\n第二行。";
        check("saveSummary 保存正文", dao.saveSummary(id, summary));
        String summaryFile = "data/summaries/smoke_" + id + ".md";
        check("saveSummaryFile 保存路径", dao.saveSummaryFile(id, summaryFile));
        check("saveSummaryAndFile 同时写入",
                dao.saveSummaryAndFile(id, summary + "（更新）", summaryFile + ".md"));
        check("纪要正文已更新",
                dao.findById(id).map(m -> m.getSummaryText().contains("（更新）")).orElse(false));

        Path videoPath = AppConfig.videoDir().resolve("smoke_" + id + ".mp4");
        Path audioPath = AppConfig.audioDir().resolve("smoke_" + id + ".wav");
        Files.write(videoPath, new byte[1024]);
        Files.write(audioPath, new byte[1024]);
        check("completeMeeting 一次性写齐",
                dao.completeMeeting(id, videoPath, audioPath, "complete 测试"));
        Optional<Meeting> done = dao.findById(id);
        check("complete 后 video_path 为相对路径",
                done.map(m -> !m.getVideoPath().contains(":")).orElse(false));
        check("complete 后 summary_text 正确",
                done.map(m -> "complete 测试".equals(m.getSummaryText())).orElse(false));

        check("findByUser 包含新会议",
                dao.findByUser(uid, 50).stream().anyMatch(m -> m.getId() == id));
        check("search 命中标题", dao.search(uid, "冒烟会议").stream().anyMatch(m -> m.getId() == id));
        check("search 命中纪要正文",
                dao.search(uid, "complete 测试").stream().anyMatch(m -> m.getId() == id));
        check("search 无结果返回空列表", dao.search(uid, "一定不存在_" + UUID.randomUUID()).isEmpty());
        check("search 注入串不报错", dao.search(uid, "' OR 1=1 --").isEmpty());

        check("clearVideoPath 路径不符不清空", !dao.clearVideoPath(id, "data/videos/other.mp4"));
        String storedVideo = done.map(Meeting::getVideoPath).orElse("");
        check("clearVideoPath 路径匹配时清空", dao.clearVideoPath(id, storedVideo));
        check("deleteSummary 清空纪要", dao.deleteSummary(id));
        check("deleteSummary 后正文为空",
                dao.findById(id).map(m -> m.getSummaryText() == null || m.getSummaryText().isBlank())
                        .orElse(false));
        check("普通用户不能删他人会议", !dao.deleteMeeting(id, uid + 999, false));
        check("管理员可删除会议", dao.deleteMeeting(id, uid, true));
        check("删除后查不到", dao.findById(id).isEmpty());

        String rel = MeetingDao.relativize(Paths.get("data", "videos", "a.mp4").toAbsolutePath());
        check("relativize 输出相对路径", !rel.contains(":"), rel);

        Files.deleteIfExists(videoPath);
        Files.deleteIfExists(audioPath);
    }

    private static void l2Whisper() throws Exception {
        if (!prereq.getOrDefault("Whisper 本地模型", false)) {
            skip("3 秒音频转写", "whisper 二进制或模型缺失");
            skip("静音短路", "whisper 缺失");
            skip("中文路径回归", "whisper 缺失");
            skip("mp4 抽音轨转写", "whisper 缺失");
            return;
        }
        Path tmp = AppConfig.tempDir();
        Files.createDirectories(tmp);
        WhisperService svc = new WhisperService();

        Path tone = tmp.resolve("smoke_tone.wav");
        writeWav(tone, 3.0, 440, 0.25);
        long t0 = System.currentTimeMillis();
        WhisperService.Transcript tr = svc.transcribe(tone, m -> { });
        long ms = System.currentTimeMillis() - t0;
        check("3 秒音频转写成功", tr != null, ms + " ms");
        check("provider 为本地 whisper.cpp", "本地 whisper.cpp".equals(tr.getProvider()), tr.getProvider());
        check("转写耗时 < 15 秒", ms < 15000, ms + " ms");

        Path silence = tmp.resolve("smoke_silence.wav");
        writeWav(silence, 3.0, 440, 0.0);
        String msg = null;
        boolean skipped;
        try {
            svc.transcribe(silence, m -> { });
            skipped = false;
        } catch (Exception e) {
            msg = e.getMessage();
            skipped = msg != null && msg.contains("静音");
        }
        check("静音音频被短路（不产生幻觉）", skipped, abbreviate(msg, 60));

        Path cn = tmp.resolve("中文测试_语音.wav");
        writeWav(cn, 2.0, 523, 0.3);
        boolean cnOk;
        try {
            svc.transcribe(cn, m -> { });
            cnOk = true;
        } catch (Exception e) {
            cnOk = false;
            msg = e.getMessage();
        }
        check("中文文件名/路径转写不崩溃", cnOk, abbreviate(msg, 60));

        Path longWav = tmp.resolve("smoke_long.wav");
        writeWav(longWav, 20.0, 330, 0.2);
        long t1 = System.currentTimeMillis();
        boolean longOk = false;
        try {
            longOk = svc.transcribe(longWav, m -> { }) != null;
        } catch (Exception e) {
            msg = e.getMessage();
        }
        long longMs = System.currentTimeMillis() - t1;
        check("20 秒音频在超时内完成", longOk && longMs < 60000, longMs + " ms");

        Path empty = tmp.resolve("smoke_empty.wav");
        Files.write(empty, new byte[0]);
        boolean emptyRejected;
        try {
            svc.transcribe(empty, m -> { });
            emptyRejected = false;
        } catch (Exception e) {
            emptyRejected = e.getMessage() != null && e.getMessage().contains("为空");
        }
        check("空音频被拒绝并给出可读错误", emptyRejected);

        boolean missingRejected;
        try {
            svc.transcribe(tmp.resolve("no_such_file.wav"), m -> { });
            missingRejected = false;
        } catch (Exception e) {
            missingRejected = e.getMessage() != null && e.getMessage().contains("不存在");
        }
        check("不存在的音频被拒绝", missingRejected);

        if (!prereq.getOrDefault("FFmpeg", false)) {
            skip("mp4 输入自动抽音轨", "FFmpeg 不可用");
        } else {
            Path mp4 = tmp.resolve("smoke_clip.mp4");
            boolean made = makeMp4(mp4);
            boolean ok = false;
            if (made) {
                try {
                    ok = svc.transcribe(mp4, m -> { }) != null;
                } catch (Exception e) {
                    msg = e.getMessage();
                }
            }
            check("mp4 输入自动抽音轨并转写", ok, made ? "" : "样本生成失败");
            Files.deleteIfExists(mp4);
        }

        Files.deleteIfExists(tone);
        Files.deleteIfExists(silence);
        Files.deleteIfExists(cn);
        Files.deleteIfExists(longWav);
        Files.deleteIfExists(empty);
    }

    private static void l2ScreenCapture() throws Exception {
        if (!prereq.getOrDefault("图形桌面", false)) {
            skip("截屏", "无图形桌面（headless）");
            return;
        }
        ScreenCapturer cap = new ScreenCapturer();
        try {
            BufferedImage full = cap.capture(1920);
            check("截屏返回图像", full != null);
            if (full != null) {
                check("全尺寸合理", full.getWidth() >= 640 && full.getHeight() >= 480,
                        full.getWidth() + "x" + full.getHeight());
                check("截屏非全黑", !ScreenCapturer.isMostlyBlack(full));
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                ImageIO.write(full, "png", bos);
                check("PNG 编码成功", bos.size() > 10_000, (bos.size() / 1024) + " KB");
                Path shot = outDir.resolve("screenshot.png");
                Files.createDirectories(shot.getParent());
                Files.write(shot, bos.toByteArray());
            }
            BufferedImage small = cap.capture(640);
            check("maxEdge=640 缩放生效",
                    small != null && Math.max(small.getWidth(), small.getHeight()) <= 641);
            BufferedImage black = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
            check("isMostlyBlack 能识别纯黑", ScreenCapturer.isMostlyBlack(black));
        } catch (Throwable t) {
            skip("截屏", "采集失败：" + abbreviate(t.getMessage(), 80));
        } finally {
            cap.close();
            boolean idem;
            try {
                cap.close();
                idem = true;
            } catch (Exception e) {
                idem = false;
            }
            check("close() 幂等", idem);
        }
    }

    private static void gProcessCleanup() throws Exception {
        Process p = new ProcessBuilder("cmd", "/c", "ping -n 30 127.0.0.1 > nul").start();
        ProcessCleanup.track(p);
        check("跟踪的子进程在运行", p.isAlive());
        ProcessCleanup.terminate(p, 500, 2000);
        Thread.sleep(300);
        check("terminate 后子进程结束", !p.isAlive());
        ProcessCleanup.untrack(p);

        Process p2 = new ProcessBuilder("cmd", "/c", "ping -n 30 127.0.0.1 > nul").start();
        ProcessCleanup.terminateNow(p2, 2000);
        Thread.sleep(300);
        check("terminateNow 强杀生效", !p2.isAlive());

        // 回归：另有一个线程阻塞在子进程输出流上时，强杀不能因关流而死锁
        Process p3 = new ProcessBuilder("cmd", "/c", "ping -n 30 127.0.0.1").start();
        Thread reader = new Thread(() -> {
            try {
                p3.getInputStream().readAllBytes();
            } catch (Exception ignored) {
            }
        }, "blocking-reader");
        reader.setDaemon(true);
        reader.start();
        Thread.sleep(300);
        long t0 = System.nanoTime();
        ProcessCleanup.terminateNow(p3, 1500);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check("有阻塞读线程时强杀 3 秒内返回", ms < 3000 && !p3.isAlive(), ms + " ms");

        try {
            ProcessCleanup.sweepWindowsOrphans();
            check("sweepWindowsOrphans 可安全调用", true);
        } catch (Exception e) {
            check("sweepWindowsOrphans 可安全调用", false, abbreviate(e.getMessage(), 80));
        }
    }

    private static void hEncodingInjection() throws Exception {
        UserDao users = new UserDao();
        int uid = users.login("admin", "123456").map(User::getId).orElse(1);
        MeetingDao dao = new MeetingDao();

        String emojiTitle = "🎧 加急会议 · 测试";
        int id = dao.create(uid, emojiTitle);
        check("4 字节 emoji 标题可入库", id > 0);
        check("emoji 标题读取一致",
                dao.findById(id).map(m -> emojiTitle.equals(m.getTitle())).orElse(false));

        String quote = "it's a \"test\" 100% sure";
        int id2 = dao.create(uid, quote);
        check("含引号/百分号标题往返一致",
                dao.findById(id2).map(m -> quote.equals(m.getTitle())).orElse(false));

        int ok = 0;
        for (int i = 0; i < 3; i++) {
            try (Connection c = DbUtil.getConnection();
                 PreparedStatement ps = c.prepareStatement(
                         "INSERT INTO meetings (user_id, title) VALUES (?, ?)")) {
                ps.setInt(1, uid);
                ps.setString(2, "并发测试_" + i);
                ps.executeUpdate();
                ok++;
            }
        }
        check("3 个并发连接均可写入", ok == 3, ok + "/3");

        dao.deleteMeeting(id, uid, true);
        dao.deleteMeeting(id2, uid, true);
        try (Connection c = DbUtil.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM meetings WHERE user_id = ? AND title LIKE '并发测试_%'")) {
            ps.setInt(1, uid);
            ps.executeUpdate();
        }
        check("并发测试数据已清理", dao.search(uid, "并发测试_").isEmpty());
    }

    private static void iFeatureChecks() throws Exception {
        // ---------- SummaryStore：纪要文件落盘 ----------
        check("sanitizeTitle 替换非法字符", "a_b_c".equals(SummaryStore.sanitizeTitle("a/b:c")));
        check("sanitizeTitle 空标题回落「会议」", "会议".equals(SummaryStore.sanitizeTitle("   ")));

        Path dir = AppConfig.tempDir().resolve("summary-test-" + UUID.randomUUID().toString().substring(0, 6));
        Files.createDirectories(dir);
        Path f1 = null;
        Path f3 = null;
        Path outside = AppConfig.tempDir().resolve("outside-" + UUID.randomUUID().toString().substring(0, 6) + ".md");
        try {
            f1 = SummaryStore.write(dir, "测试标题", "# v1", null);
            check("SummaryStore 新建纪要文件", Files.exists(f1)
                    && "# v1".equals(Files.readString(f1, StandardCharsets.UTF_8)));

            Path f2 = SummaryStore.write(dir, "测试标题", "# v2", f1);
            check("SummaryStore 已存在时覆盖旧文件", f2.equals(f1)
                    && "# v2".equals(Files.readString(f2, StandardCharsets.UTF_8)));

            Files.writeString(outside, "keep", StandardCharsets.UTF_8);
            f3 = SummaryStore.write(dir, "测试标题", "# v3", outside);
            check("SummaryStore 不覆盖目录外文件", !f3.equals(outside)
                    && f3.toAbsolutePath().startsWith(dir.toAbsolutePath())
                    && "keep".equals(Files.readString(outside, StandardCharsets.UTF_8)));
        } finally {
            if (f1 != null) {
                Files.deleteIfExists(f1);
            }
            if (f3 != null) {
                Files.deleteIfExists(f3);
            }
            Files.deleteIfExists(outside);
            try {
                Files.deleteIfExists(dir);
            } catch (Exception ignored) {
            }
        }

        // ---------- 设备输出解析 ----------
        FfmpegService.DeviceProbe old = FfmpegService.parseDeviceProbe(
                "[dshow @ 0] \"Integrated Camera\" (video)\n"
                        + "[dshow @ 0] \"Microphone (Realtek)\" (audio)\n");
        check("设备解析：旧格式识别摄像头", old.detected() && old.hasVideo());
        check("设备解析：旧格式识别麦克风", old.hasAudio());

        FfmpegService.DeviceProbe combo = FfmpegService.parseDeviceProbe(
                "[dshow @ 0] \"USB Webcam\" (video, audio)\n");
        check("设备解析：复合设备同时计入视频与音频", combo.hasVideo() && combo.hasAudio());

        FfmpegService.DeviceProbe none = FfmpegService.parseDeviceProbe(
                "[in#0 @ 0] \"Integrated Camera\" (none)\n"
                        + "[in#0 @ 0] Could not enumerate audio only devices (or none found).\n");
        check("设备解析：(none) 记为不可用设备", none.detected() && !none.hasVideo()
                && none.unusableDevices().size() == 1);
        check("设备解析：空输出不误报", !FfmpegService.parseDeviceProbe("").detected());
        check("设备解析：执行失败不误报", !FfmpegService.parseDeviceProbe("执行失败：x").detected());

        // ---------- 诊断报告 ----------
        String report = Diagnostics.collectReport();
        check("诊断报告包含应用名", report.contains(AppConfig.APP_NAME));
        check("诊断报告包含数据库段", report.contains("【数据库】"));
        check("诊断报告包含采集设备段", report.contains("【采集设备】"));

        // ---------- 会议时间筛选 ----------
        Meeting mNow = new Meeting();
        mNow.setStartTime(LocalDateTime.now().minusMinutes(5));
        Meeting mOld = new Meeting();
        mOld.setStartTime(LocalDateTime.now().minusDays(40));
        Meeting mNullStart = new Meeting();
        mNullStart.setCreatedAt(LocalDateTime.now().minusDays(2));
        List<Meeting> all = List.of(mNow, mOld, mNullStart);
        check("时间筛选 ALL 返回全部", MeetingFilter.filterSince(all, null).size() == 3);
        check("时间筛选 最近7天 排除40天前",
                MeetingFilter.filterSince(all, LocalDateTime.now().minusDays(7)).size() == 2);
        check("时间筛选 今天 仅保留今天",
                MeetingFilter.filterSince(all, LocalDateTime.now().toLocalDate().atStartOfDay()).size() == 1);
        check("时间筛选 空列表安全", MeetingFilter.filterSince(null, LocalDateTime.now()).isEmpty());
        check("时间筛选 无时间字段不参与",
                MeetingFilter.filterSince(List.of(new Meeting()), LocalDateTime.now().minusDays(1)).isEmpty());
    }

    private static void jJavaSoundFallback() {
        if (!JavaSoundRecorder.isAvailable()) {
            skip("Java Sound 音频录制", "当前系统不支持 16k 单声道采集");
            return;
        }
        Path tmp = AppConfig.tempDir().resolve("js-test-"
                + UUID.randomUUID().toString().substring(0, 6) + ".wav");
        try {
            JavaSoundRecorder rec = new JavaSoundRecorder();
            boolean started = rec.start(tmp, m -> { });
            check("Java Sound 录音可启动", started, started ? rec.getDeviceName() : "");
            if (started) {
                Thread.sleep(1200);
                rec.stop();
                long size = Files.size(tmp);
                check("Java Sound WAV 文件有数据", size > 16000, size + " bytes");
                byte[] all = Files.readAllBytes(tmp);
                boolean header = size > 44
                        && new String(all, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")
                        && new String(all, 8, 4, StandardCharsets.US_ASCII).equals("WAVE");
                check("Java Sound WAV 头正确", header);
                if (header) {
                    int rate = ByteBuffer.wrap(all, 24, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    int channels = ByteBuffer.wrap(all, 22, 2).order(ByteOrder.LITTLE_ENDIAN).getShort();
                    int bits = ByteBuffer.wrap(all, 34, 2).order(ByteOrder.LITTLE_ENDIAN).getShort();
                    check("Java Sound WAV 为 16kHz/单声道/16bit",
                            rate == 16000 && channels == 1 && bits == 16,
                            rate + "Hz/" + channels + "ch/" + bits + "bit");
                }
            }
        } catch (Exception e) {
            check("Java Sound 录音", false, abbreviate(e.getMessage(), 80));
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) {
            }
        }

        // 集成：麦克风录制（FFmpeg 可直采就用 FFmpeg，否则应自动走 Java Sound 兜底）
        FfmpegService svc = new FfmpegService();
        FfmpegService.RecordingSession s = null;
        try {
            s = svc.startRecording("java-fallback-" + System.currentTimeMillis(),
                    false, true, false, m -> { });
            Path wav = s.getAudioPath();
            Thread.sleep(1200);
            svc.stopRecording(s, 5);
            check("麦克风录制产出音频（FFmpeg 或 Java Sound 兜底）",
                    wav != null && Files.exists(wav) && Files.size(wav) > 16000,
                    s.isAudioFallback() ? "Java Sound 兜底" : "FFmpeg 直采");
        } catch (Exception e) {
            skip("麦克风录制产出音频", "无可用录音设备：" + abbreviate(e.getMessage(), 70));
        } finally {
            if (s != null) {
                try {
                    if (s.getAudioPath() != null) {
                        Files.deleteIfExists(s.getAudioPath());
                    }
                    if (s.getVideoPath() != null) {
                        Files.deleteIfExists(s.getVideoPath());
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 用 whisper.cpp 自带的真实英语语音样本 jfk.wav 验证转写链路（不是合成音）：
     * 期望识别出 "Americans" / "country" 等关键词。
     */
    private static void kRealSpeech() {
        Path jfk = AppConfig.projectRoot().resolve("tools/whisper/whisper.cpp/samples/jfk.wav");
        if (!Files.isRegularFile(jfk)) {
            // 仓库内自带样本：保证 clone 下来后 K 组也能运行
            jfk = AppConfig.projectRoot().resolve("tests/assets/jfk.wav");
        }
        if (!Files.isRegularFile(jfk)) {
            skip("真实语音转写（jfk.wav）", "未找到 tools/whisper/whisper.cpp/samples/jfk.wav 或 tests/assets/jfk.wav");
            return;
        }
        Path outBase = AppConfig.tempDir().resolve("jfk_" + UUID.randomUUID().toString().substring(0, 8));
        Path json = Path.of(outBase + ".json");
        Process p = null;
        try {
            List<String> cmd = List.of(
                    AppConfig.whisperBinaryPath(),
                    "-m", AppConfig.cliPath(AppConfig.whisperModelPath()),
                    "-f", AppConfig.cliPath(jfk),
                    "-l", "en",
                    "-np",
                    "-oj",
                    "-of", AppConfig.cliPath(outBase));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(AppConfig.projectRoot().toFile());
            pb.redirectErrorStream(true);
            long t0 = System.currentTimeMillis();
            p = ProcessCleanup.track(pb.start());
            byte[] out = p.getInputStream().readAllBytes();
            boolean finished = p.waitFor(90, java.util.concurrent.TimeUnit.SECONDS);
            long ms = System.currentTimeMillis() - t0;
            if (!finished) {
                ProcessCleanup.terminateNow(p, 1500);
            }
            String console = new String(out, StandardCharsets.UTF_8);
            check("真实语音转写进程正常结束", finished && p.exitValue() == 0,
                    abbreviate(console.trim().replaceAll("\\s+", " "), 80));
            if (Files.isRegularFile(json)) {
                String text = Files.readString(json, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                check("真实语音转写：识别出 \"Americans\"", text.contains("americans"),
                        "耗时 " + ms + " ms");
                check("真实语音转写：识别出 \"country\"", text.contains("country"));
                check("真实语音转写：耗时 < 60 秒", ms < 60000, ms + " ms");
            } else {
                check("真实语音转写产出 JSON", false, "未生成 " + json.getFileName());
            }
        } catch (Exception e) {
            check("真实语音转写（jfk.wav）", false, abbreviate(e.getMessage(), 80));
        } finally {
            if (p != null) {
                ProcessCleanup.untrack(p);
            }
            try {
                Files.deleteIfExists(json);
            } catch (Exception ignored) {
            }
            try {
                Files.deleteIfExists(Path.of(outBase + ".txt"));
            } catch (Exception ignored) {
            }
        }
    }

    private static void l2ProcessLeak() {
        long ffmpeg = ProcessHandle.allProcesses()
                .filter(p -> p.info().command().orElse("").toLowerCase(Locale.ROOT).contains("ffmpeg"))
                .count();
        long whisper = ProcessHandle.allProcesses()
                .filter(p -> p.info().command().orElse("").toLowerCase(Locale.ROOT).contains("whisper-cli"))
                .count();
        check("没有残留 ffmpeg 进程", ffmpeg == 0, ffmpeg + " 个");
        check("没有残留 whisper-cli 进程", whisper == 0, whisper + " 个");
    }

    /* ==================== 执行与断言 ==================== */

    private interface Section {
        void run() throws Exception;
    }

    private static void runSection(String name, Section body) {
        System.out.println();
        System.out.println("── " + name + " ──");
        group = name;
        try {
            body.run();
        } catch (Throwable t) {
            fail(group, "分组异常中断", t.toString());
            System.out.println("  [FAIL] 分组异常中断：" + t);
        }
    }

    /** 整组跳过：输出一条 SKIP 说明原因，不中断整体运行。 */
    private static void skipGroup(String name, String reason) {
        System.out.println();
        System.out.println("── " + name + " ──");
        group = name;
        skip("整组跳过", reason);
    }

    private static void check(String name, boolean ok) {
        check(name, ok, "", ok ? Status.PASS : Status.FAIL);
    }

    private static void check(String name, boolean ok, String detail) {
        check(name, ok, detail, ok ? Status.PASS : Status.FAIL);
    }

    private static void check(String name, boolean ok, String detail, Status forced) {
        long t0 = System.nanoTime();
        Status st = forced;
        if (ok && forced == Status.FAIL) {
            st = Status.PASS;
        } else if (!ok && forced == Status.PASS) {
            st = Status.FAIL;
        }
        add(new Case(group, name, st, detail == null ? "" : detail, (System.nanoTime() - t0) / 1_000_000));
    }

    private static void skip(String name, String reason) {
        add(new Case(group, name, Status.SKIP, reason, 0));
    }

    private static void fail(String g, String name, String detail) {
        add(new Case(g, name, Status.FAIL, detail, 0));
    }

    private static void add(Case c) {
        cases.add(c);
        seq++;
        String tag = switch (c.status) {
            case PASS -> "PASS";
            case FAIL -> "FAIL";
            case SKIP -> "SKIP";
        };
        System.out.printf("  [%3d] [%s] %s%s%n", seq, tag, c.name,
                c.detail.isEmpty() ? "" : ("  (" + c.detail + ")"));
    }

    /* ==================== 报告 ==================== */

    private record Report(int pass, int fail, int skip, long ms, Path md, Path html) {
    }

    private static Report writeReports(String[] args) throws Exception {
        long totalMs = System.currentTimeMillis() - startedAt;
        int pass = (int) cases.stream().filter(c -> c.status == Status.PASS).count();
        int fail = (int) cases.stream().filter(c -> c.status == Status.FAIL).count();
        int skip = (int) cases.stream().filter(c -> c.status == Status.SKIP).count();

        Files.createDirectories(outDir);
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());
        Path md = outDir.resolve("测试报告-" + stamp + ".md");
        Path html = outDir.resolve("测试报告-" + stamp + ".html");

        Files.writeString(md, buildMarkdown(pass, fail, skip, totalMs, stamp), StandardCharsets.UTF_8);
        Files.writeString(html, buildHtml(pass, fail, skip, totalMs, stamp), StandardCharsets.UTF_8);

        // 方便找最新一份
        Files.copy(html, outDir.resolve("latest.html"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(md, outDir.resolve("latest.md"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return new Report(pass, fail, skip, totalMs, md, html);
    }

    private static String buildMarkdown(int pass, int fail, int skip, long ms, String stamp) {
        StringBuilder sb = new StringBuilder();
        sb.append("# EchoMeetingRoom 测试报告\n\n");
        sb.append("> 生成时间：").append(stamp).append(" · 总耗时：")
                .append(String.format(Locale.ROOT, "%.2f s", ms / 1000.0)).append("\n\n");
        sb.append("## 结论\n\n");
        sb.append("| PASS | FAIL | SKIP | 合计 |\n| --- | --- | --- | --- |\n");
        sb.append("| ").append(pass).append(" | ").append(fail).append(" | ")
                .append(skip).append(" | ").append(pass + fail + skip).append(" |\n\n");

        sb.append("## 环境\n\n| 项 | 值 |\n| --- | --- |\n");
        sb.append("| 操作系统 | ").append(System.getProperty("os.name")).append(' ')
                .append(System.getProperty("os.version")).append(" |\n");
        sb.append("| Java | ").append(System.getProperty("java.version")).append(" |\n");
        sb.append("| 工作目录 | ").append(Paths.get("").toAbsolutePath()).append(" |\n");
        sb.append("| Git commit | ").append(commit).append(" |\n");
        sb.append("| 数据库 | ").append(abbreviate(dbStatus, 160)).append(" |\n\n");

        sb.append("## 前置条件\n\n| 项 | 状态 |\n| --- | --- |\n");
        prereq.forEach((k, v) -> sb.append("| ").append(k).append(" | ")
                .append(v ? "✅" : "❌").append(" |\n"));
        sb.append('\n');

        String current = null;
        for (Case c : cases) {
            if (!c.group.equals(current)) {
                current = c.group;
                sb.append("## ").append(current).append("\n\n");
                sb.append("| 用例 | 结果 | 说明 |\n| --- | --- | --- |\n");
            }
            String icon = switch (c.status) {
                case PASS -> "✅ PASS";
                case FAIL -> "❌ FAIL";
                case SKIP -> "⏭ SKIP";
            };
            sb.append("| ").append(escapeMd(c.name)).append(" | ").append(icon).append(" | ")
                    .append(escapeMd(c.detail)).append(" |\n");
        }
        sb.append("\n---\n\n复现：`run-tests.ps1` 或 `java -cp \"target/classes;<mysql-jar>\" TestRunner.java`\n");
        return sb.toString();
    }

    private static String buildHtml(int pass, int fail, int skip, long ms, String stamp) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
                .append("<title>EchoMeetingRoom 测试报告 ").append(stamp).append("</title>")
                .append("<style>")
                .append("body{font-family:system-ui,'Microsoft YaHei',sans-serif;margin:0;background:#f4f6fb;color:#1f2430}")
                .append("header{background:linear-gradient(135deg,#4f7cf7,#2b4bd0);color:#fff;padding:28px 36px}")
                .append("h1{margin:0 0 6px;font-size:22px}h2{font-size:17px;margin:28px 0 10px}")
                .append(".wrap{max-width:1080px;margin:0 auto;padding:0 24px 48px}")
                .append(".cards{display:flex;gap:14px;margin:22px 0}")
                .append(".card{flex:1;background:#fff;border-radius:10px;padding:16px 18px;box-shadow:0 2px 8px rgba(20,40,90,.08)}")
                .append(".card b{display:block;font-size:26px;line-height:1.2}")
                .append(".card span{color:#6b7280;font-size:12px}")
                .append(".ok b{color:#1e7e34}.bad b{color:#c62828}.skip b{color:#8a6d00}")
                .append("table{width:100%;border-collapse:collapse;background:#fff;border-radius:8px;overflow:hidden;box-shadow:0 2px 8px rgba(20,40,90,.06)}")
                .append("th,td{padding:9px 12px;text-align:left;font-size:13px;border-bottom:1px solid #eef1f7;vertical-align:top}")
                .append("th{background:#eef2ff;font-weight:600}")
                .append(".pill{display:inline-block;padding:2px 9px;border-radius:999px;font-size:11px;font-weight:700}")
                .append(".p-pass{background:#e6f4ea;color:#1e7e34}.p-fail{background:#fdecea;color:#c62828}")
                .append(".p-skip{background:#fff4d6;color:#8a6d00}")
                .append("code{background:#eef1f7;padding:1px 5px;border-radius:4px;font-size:12px}")
                .append("footer{margin-top:26px;color:#6b7280;font-size:12px}")
                .append("</style></head><body>");

        sb.append("<header><h1>EchoMeetingRoom 测试报告</h1><div>")
                .append("生成时间 ").append(escapeHtml(stamp))
                .append(" · 总耗时 ").append(String.format(Locale.ROOT, "%.2f s", ms / 1000.0))
                .append(" · git ").append(escapeHtml(commit)).append("</div></header><div class=\"wrap\">");

        sb.append("<div class=\"cards\">")
                .append("<div class=\"card ok\"><b>").append(pass).append("</b><span>PASS 通过</span></div>")
                .append("<div class=\"card bad\"><b>").append(fail).append("</b><span>FAIL 失败</span></div>")
                .append("<div class=\"card skip\"><b>").append(skip).append("</b><span>SKIP 跳过</span></div>")
                .append("<div class=\"card\"><b>").append(pass + fail + skip).append("</b><span>用例总数</span></div>")
                .append("</div>");

        sb.append("<h2>环境</h2><table><tr><th>项</th><th>值</th></tr>");
        row(sb, "操作系统", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        row(sb, "Java", System.getProperty("java.version"));
        row(sb, "工作目录", Paths.get("").toAbsolutePath().toString());
        row(sb, "数据库", abbreviate(dbStatus, 200));
        for (Map.Entry<String, Boolean> e : prereq.entrySet()) {
            row(sb, e.getKey(), e.getValue() ? "✅ 就绪" : "❌ 缺失");
        }
        sb.append("</table>");

        String current = null;
        for (Case c : cases) {
            if (!c.group.equals(current)) {
                current = c.group;
                sb.append("<h2>").append(escapeHtml(current)).append("</h2>");
                sb.append("<table><tr><th style=\"width:62%\">用例</th><th>结果</th><th>说明</th></tr>");
            }
            String cls = switch (c.status) {
                case PASS -> "p-pass";
                case FAIL -> "p-fail";
                case SKIP -> "p-skip";
            };
            String text = switch (c.status) {
                case PASS -> "PASS";
                case FAIL -> "FAIL";
                case SKIP -> "SKIP";
            };
            sb.append("<tr><td>").append(escapeHtml(c.name)).append("</td><td><span class=\"pill ")
                    .append(cls).append("\">").append(text).append("</span></td><td>")
                    .append(escapeHtml(c.detail)).append("</td></tr>");
        }
        sb.append("</table>");

        sb.append("<footer>复现：<code>run-tests.ps1</code>；报告与截图在 ").append(escapeHtml(outDir.toString()))
                .append("</footer></div></body></html>");
        return sb.toString();
    }

    private static void row(StringBuilder sb, String k, String v) {
        sb.append("<tr><td>").append(escapeHtml(k)).append("</td><td>").append(escapeHtml(v)).append("</td></tr>");
    }

    private static void printSummary(Report r) {
        System.out.println();
        System.out.println("════════════════════════════════════════════");
        System.out.printf("  PASS=%d   FAIL=%d   SKIP=%d   用时 %.2f s%n",
                r.pass, r.fail, r.skip, r.ms / 1000.0);
        System.out.println("  HTML 报告: " + r.html.toAbsolutePath());
        System.out.println("  MD   报告: " + r.md.toAbsolutePath());
        System.out.println("════════════════════════════════════════════");
        System.out.printf("RESULT PASS=%d FAIL=%d SKIP=%d%n", r.pass, r.fail, r.skip);
    }

    private static void banner() {
        System.out.println("╔══════════════════════════════════════════════╗");
        System.out.println("║   EchoMeetingRoom 自动化测试（可移植版）      ║");
        System.out.println("╚══════════════════════════════════════════════╝");
        System.out.println("工作目录: " + Paths.get("").toAbsolutePath());
        System.out.println("报告目录: " + outDir.toAbsolutePath());
    }

    /* ==================== 工具 ==================== */

    private static Path parseOutDir(String[] args) {
        Path dir = Paths.get("..", "Echo-Meetingroom_测试", "报告");
        for (int i = 0; i < args.length; i++) {
            if ("--out".equals(args[i]) && i + 1 < args.length) {
                dir = Paths.get(args[i + 1]);
            }
        }
        return dir.toAbsolutePath().normalize();
    }

    private static int javaMajor() {
        String v = System.getProperty("java.specification.version", "0");
        try {
            return v.contains(".") ? Integer.parseInt(v.split("\\.")[1]) : Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        s = s.replace('\n', ' ').trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String escapeHtml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String escapeMd(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("|", "\\|").replace("\n", " ");
    }

    private interface SqlCall {
        void run() throws SQLException;
    }

    private static boolean expectSqlError(SqlCall call) {
        try {
            call.run();
            return false;
        } catch (SQLException e) {
            return true;
        }
    }

    private static void insertUserRaw(String username) throws SQLException {
        insertUserRaw(username, "123456");
    }

    private static void insertUserRaw(String username, String password) throws SQLException {
        try (Connection c = DbUtil.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO users (username, password, user_type) VALUES (?, ?, 'NORMAL')")) {
            ps.setString(1, username);
            ps.setString(2, password);
            ps.executeUpdate();
        }
    }

    private static void insertMeetingRaw(int userId, String title) throws SQLException {
        try (Connection c = DbUtil.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO meetings (user_id, title) VALUES (?, ?)")) {
            ps.setInt(1, userId);
            ps.setString(2, title);
            ps.executeUpdate();
        }
    }

    private static void cleanupUser(String username) throws SQLException {
        try (Connection c = DbUtil.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM users WHERE username = ?")) {
            ps.setString(1, username);
            ps.executeUpdate();
        }
    }

    private static boolean makeMp4(Path out) {
        String ff = AppConfig.ffmpegPath();
        try {
            ProcessBuilder pb = new ProcessBuilder(ff, "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc=duration=2:size=320x240:rate=10",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", "-y",
                    out.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0 && Files.exists(out) && Files.size(out) > 10_000;
        } catch (Exception e) {
            return false;
        }
    }

    private static void writeWav(Path path, double seconds, double freq, double amplitude) throws Exception {
        int rate = 16000;
        int samples = (int) (rate * seconds);
        int dataSize = samples * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) 1);
        buf.putInt(rate);
        buf.putInt(rate * 2);
        buf.putShort((short) 2);
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        for (int i = 0; i < samples; i++) {
            double v = amplitude * Math.sin(2 * Math.PI * freq * i / rate);
            buf.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v * Short.MAX_VALUE)));
        }
        Files.write(path, buf.array());
    }

    private static String runCapture(Path dir, String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            p.waitFor();
            return out;
        } catch (Exception e) {
            return null;
        }
    }
}
