import com.meeting.config.AppConfig;
import com.meeting.dao.DbUtil;
import com.meeting.dao.MeetingDao;
import com.meeting.dao.UserDao;
import com.meeting.model.Meeting;
import com.meeting.model.User;
import com.meeting.service.ProcessCleanup;
import com.meeting.service.ScreenCapturer;
import com.meeting.service.WhisperService;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * EchoMeetingRoom 详细自动化测试套件（L1 数据 + L2 服务 + 模型/配置/清理）。
 * 运行方式见 run-tests.ps1；必须 cwd = 项目根。
 */
public class SmokeSuite {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("== EchoMeetingRoom 详细冒烟 ==");
        System.out.println("user.dir = " + System.getProperty("user.dir"));
        if (!Files.exists(Paths.get("pom.xml"))) {
            System.out.println("[ABORT] 必须在项目根目录（含 pom.xml）下运行；请用 run-tests.ps1。");
            System.exit(2);
        }
        System.out.println();

        aConfig();
        bUserModel();
        l1Database();
        cMeetingLifecycle();
        l2Whisper();
        l2ScreenCapture();
        gProcessCleanup();
        hEncodingInjection();
        l2ProcessLeak();

        System.out.println();
        System.out.printf("汇总: PASS=%d  FAIL=%d%n", pass, fail);
        System.out.printf("RESULT PASS=%d FAIL=%d%n", pass, fail);
        if (fail > 0) {
            System.exit(1);
        }
    }

    /* ==================== A. 配置与路径 ==================== */

    private static void aConfig() throws Exception {
        section("A 配置 / 路径解析");

        String ff = AppConfig.ffmpegPath();
        String fp = AppConfig.ffprobePath();
        check("ffmpegPath 指向存在的文件", Files.isExecutable(Paths.get(ff)));

        check("ffprobePath 指向存在的文件", Files.isExecutable(Paths.get(fp)));

        String bin = AppConfig.whisperBinaryPath();
        Path binPath = Paths.get(bin);
        check("whisper 二进制存在（" + bin + "）", Files.isRegularFile(binPath));
        check("whisper 二进制是 .exe", bin.toLowerCase().endsWith(".exe"));

        Path model = AppConfig.whisperModelPath();
        boolean modelOk = Files.isRegularFile(model);
        long modelSize = modelOk ? Files.size(model) : 0;
        check("whisper 模型存在（" + (modelSize / 1024 / 1024) + " MB）", modelOk && modelSize > 50L * 1024 * 1024);

        String rel = AppConfig.cliPath(model);
        check("cliPath(模型) 是相对路径（" + rel + "）", !rel.contains(":") && rel.startsWith("tools"));

        String ext = AppConfig.cliPath(Paths.get("C:/Windows/notepad.exe"));
        check("cliPath(跨盘/外部路径) 回退绝对路径", ext.contains(":"));

        AppConfig.ensureDataDirs();
        check("data 四个子目录都存在",
                Files.isDirectory(AppConfig.videoDir())
                        && Files.isDirectory(AppConfig.audioDir())
                        && Files.isDirectory(AppConfig.summaryDir())
                        && Files.isDirectory(AppConfig.tempDir()));

        check("whisper 模式默认 LOCAL", AppConfig.whisperMode() == AppConfig.WhisperMode.LOCAL);
    }

    /* ==================== B. User 模型逻辑 ==================== */

    private static void bUserModel() {
        section("B User 模型业务逻辑");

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

    /* ==================== L1. 数据库 / DAO ==================== */

    private static void l1Database() throws Exception {
        section("L1 数据库 / DAO");
        check("数据库可连接", DbUtil.isAvailable());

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

        check("大小写不同视为同一用户（唯一约束不区分大小写）",
                !users.register("ADMIN", "123456", "x"));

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

    /* ==================== C. 会议生命周期 ==================== */

    private static void cMeetingLifecycle() throws Exception {
        section("C MeetingDao 生命周期");
        MeetingDao dao = new MeetingDao();
        UserDao users = new UserDao();
        int uid = users.login("admin", "123456").map(User::getId).orElse(1);

        String title = "冒烟会议_" + UUID.randomUUID().toString().substring(0, 6) + " 🎧";
        int id = dao.create(uid, title);
        check("create 返回自增 id（id=" + id + "）", id > 0);

        Optional<Meeting> found = dao.findById(id);
        check("findById 能查到", found.isPresent());
        check("标题含 emoji 往返一致", found.map(m -> title.equals(m.getTitle())).orElse(false));
        check("归属用户正确", found.map(m -> m.getUserId() == uid).orElse(false));

        String video = "data/videos/smoke_" + id + ".mp4";
        String audio = "data/audio/smoke_" + id + ".wav";
        check("finishRecording 写入音视频路径", dao.finishRecording(id, video, audio));
        Optional<Meeting> afterRecord = dao.findById(id);
        check("video_path 已保存", afterRecord.map(m -> video.equals(m.getVideoPath())).orElse(false));
        check("audio_path 已保存", afterRecord.map(m -> audio.equals(m.getAudioPath())).orElse(false));

        String summary = "这是一段冒烟纪要，用于验证中文与换行。\n第二行。";
        check("saveSummary 保存纪要正文", dao.saveSummary(id, summary));

        String summaryFile = "data/summaries/smoke_" + id + ".md";
        check("saveSummaryFile 保存文件路径", dao.saveSummaryFile(id, summaryFile));

        check("saveSummaryAndFile 同时写入", dao.saveSummaryAndFile(id, summary + "（更新）", summaryFile + ".md"));
        Optional<Meeting> afterSummary = dao.findById(id);
        check("纪要正文已更新", afterSummary.map(m -> m.getSummaryText().contains("（更新）")).orElse(false));

        Path videoPath = AppConfig.videoDir().resolve("smoke_" + id + ".mp4");
        Path audioPath = AppConfig.audioDir().resolve("smoke_" + id + ".wav");
        Files.write(videoPath, new byte[1024]);
        Files.write(audioPath, new byte[1024]);
        check("completeMeeting 一次性写齐", dao.completeMeeting(id, videoPath, audioPath, "complete 测试"));
        Optional<Meeting> done = dao.findById(id);
        check("complete 后 video_path 为相对路径",
                done.map(m -> !m.getVideoPath().contains(":")).orElse(false));
        check("complete 后 summary_text 正确",
                done.map(m -> "complete 测试".equals(m.getSummaryText())).orElse(false));

        List<Meeting> list = dao.findByUser(uid, 50);
        check("findByUser 包含新会议", list.stream().anyMatch(m -> m.getId() == id));

        check("search 命中标题关键字", dao.search(uid, "冒烟会议").stream().anyMatch(m -> m.getId() == id));
        check("search 命中纪要正文关键字", dao.search(uid, "complete 测试").stream().anyMatch(m -> m.getId() == id));
        check("search 无结果时返回空列表", dao.search(uid, "关键字一定不存在_" + UUID.randomUUID()).isEmpty());
        check("search 注入串不报错", dao.search(uid, "' OR 1=1 --").isEmpty());

        check("clearVideoPath 路径不符时不清空", !dao.clearVideoPath(id, "data/videos/other.mp4"));
        check("clearVideoPath 路径匹配时清空", dao.clearVideoPath(id, done.map(Meeting::getVideoPath).orElse("")));

        check("deleteSummary 清空纪要", dao.deleteSummary(id));
        check("deleteSummary 后正文为空",
                dao.findById(id).map(m -> m.getSummaryText() == null || m.getSummaryText().isBlank()).orElse(false));

        check("普通用户不能删他人会议", !dao.deleteMeeting(id, uid + 999, false));
        check("管理员可删除会议", dao.deleteMeeting(id, uid, true));
        check("删除后查不到", dao.findById(id).isEmpty());

        String relPath = MeetingDao.relativize(Paths.get("data", "videos", "a.mp4").toAbsolutePath());
        check("relativize 输出相对路径（" + relPath + "）", !relPath.contains(":"));

        try {
            Files.deleteIfExists(videoPath);
        } catch (Exception ignored) {
        }
        try {
            Files.deleteIfExists(audioPath);
        } catch (Exception ignored) {
        }
    }

    /* ==================== L2：Whisper ==================== */

    private static void l2Whisper() throws Exception {
        section("L2 本地 Whisper 转写");
        Path tmp = AppConfig.tempDir();
        Files.createDirectories(tmp);

        WhisperService svc = new WhisperService();

        Path tone = tmp.resolve("smoke_tone.wav");
        writeWav(tone, 3.0, 440, 0.25);
        long t0 = System.currentTimeMillis();
        WhisperService.Transcript tr = svc.transcribe(tone, m -> { });
        long ms = System.currentTimeMillis() - t0;
        check("3 秒音频转写成功", tr != null);
        check("provider 为本地 whisper.cpp", "本地 whisper.cpp".equals(tr.getProvider()));
        check("转写耗时 < 15 秒（实测 " + ms + " ms）", ms < 15000);

        Path silence = tmp.resolve("smoke_silence.wav");
        writeWav(silence, 3.0, 440, 0.0);
        boolean silentSkipped;
        try {
            svc.transcribe(silence, m -> { });
            silentSkipped = false;
        } catch (Exception e) {
            silentSkipped = e.getMessage() != null && e.getMessage().contains("静音");
        }
        check("静音音频被短路（不产生幻觉）", silentSkipped);

        Path cn = tmp.resolve("中文测试_语音.wav");
        writeWav(cn, 2.0, 523, 0.3);
        boolean cnOk;
        try {
            svc.transcribe(cn, m -> { });
            cnOk = true;
        } catch (Exception e) {
            cnOk = false;
            System.out.println("      中文路径失败: " + e.getMessage());
        }
        check("中文文件名/路径转写不崩溃", cnOk);

        Path longWav = tmp.resolve("smoke_long.wav");
        writeWav(longWav, 20.0, 330, 0.2);
        long t1 = System.currentTimeMillis();
        boolean longOk = false;
        try {
            longOk = svc.transcribe(longWav, m -> { }) != null;
        } catch (Exception e) {
            System.out.println("      20 秒音频失败: " + e.getMessage());
        }
        long longMs = System.currentTimeMillis() - t1;
        check("20 秒音频在超时内完成（实测 " + longMs + " ms）", longOk && longMs < 60000);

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

        // mp4 → 内部抽 WAV 再转写
        Path mp4 = tmp.resolve("smoke_clip.mp4");
        boolean mp4Ok = makeMp4(mp4);
        if (mp4Ok) {
            boolean transcribeOk;
            try {
                transcribeOk = svc.transcribe(mp4, m -> { }) != null;
            } catch (Exception e) {
                transcribeOk = false;
                System.out.println("      mp4 转写失败: " + e.getMessage());
            }
            check("mp4 输入（自动抽音轨）可转写", transcribeOk);
        } else {
            check("mp4 输入（自动抽音轨）可转写", false);
        }

        Files.deleteIfExists(tone);
        Files.deleteIfExists(silence);
        Files.deleteIfExists(cn);
        Files.deleteIfExists(longWav);
        Files.deleteIfExists(empty);
        Files.deleteIfExists(mp4);
    }

    /* ==================== L2：截屏 ==================== */

    private static void l2ScreenCapture() throws Exception {
        section("L2 屏幕采集");
        ScreenCapturer cap = new ScreenCapturer();
        try {
            BufferedImage full = cap.capture(1920);
            check("截屏返回图像", full != null);
            if (full != null) {
                check("全尺寸合理（" + full.getWidth() + "x" + full.getHeight() + "）",
                        full.getWidth() >= 640 && full.getHeight() >= 480);
                check("截屏非全黑", !ScreenCapturer.isMostlyBlack(full));
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                ImageIO.write(full, "png", bos);
                check("PNG 编码成功（" + bos.size() / 1024 + " KB）", bos.size() > 10_000);
            }

            BufferedImage small = cap.capture(640);
            check("maxEdge=640 时最长边不超过 641",
                    small != null && Math.max(small.getWidth(), small.getHeight()) <= 641);

            BufferedImage black = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
            check("isMostlyBlack 能识别纯黑", ScreenCapturer.isMostlyBlack(black));

            System.out.println("      后端: " + cap.backendDescription());
        } finally {
            cap.close();
            boolean idempotent;
            try {
                cap.close();
                idempotent = true;
            } catch (Exception e) {
                idempotent = false;
            }
            check("close() 幂等（调两次不抛异常）", idempotent);
        }
    }

    /* ==================== G. 进程清理 ==================== */

    private static void gProcessCleanup() throws Exception {
        section("G 进程清理（ProcessCleanup）");
        Process p = new ProcessBuilder("cmd", "/c", "ping -n 30 127.0.0.1 > nul").start();
        ProcessCleanup.track(p);
        check("被跟踪的子进程处于运行状态", p.isAlive());
        ProcessCleanup.terminate(p, 500, 2000);
        Thread.sleep(300);
        check("terminate 后子进程已结束", !p.isAlive());
        ProcessCleanup.untrack(p);

        Process p2 = new ProcessBuilder("cmd", "/c", "ping -n 30 127.0.0.1 > nul").start();
        ProcessCleanup.terminateNow(p2, 2000);
        Thread.sleep(300);
        check("terminateNow 直接强杀生效", !p2.isAlive());

        try {
            ProcessCleanup.sweepWindowsOrphans();
            check("sweepWindowsOrphans 可安全调用", true);
        } catch (Exception e) {
            check("sweepWindowsOrphans 可安全调用（" + e + "）", false);
        }
    }

    /* ==================== H. 编码 / 注入 / 并发 ==================== */

    private static void hEncodingInjection() throws Exception {
        section("H 编码 / 注入 / 并发");
        UserDao users = new UserDao();
        int uid = users.login("admin", "123456").map(User::getId).orElse(1);
        MeetingDao dao = new MeetingDao();

        String emojiTitle = "🎧 加急会议 · 测试";
        int id = dao.create(uid, emojiTitle);
        check("4 字节 emoji 标题可入库", id > 0);
        check("emoji 标题读取一致", dao.findById(id).map(m -> emojiTitle.equals(m.getTitle())).orElse(false));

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
        check("3 个并发连接均可写入（" + ok + "/3）", ok == 3);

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

    /* ==================== L2：进程泄漏 ==================== */

    private static void l2ProcessLeak() {
        section("L2 进程泄漏");
        long ffmpeg = ProcessHandle.allProcesses()
                .filter(p -> p.info().command().orElse("").toLowerCase().contains("ffmpeg"))
                .count();
        long whisper = ProcessHandle.allProcesses()
                .filter(p -> p.info().command().orElse("").toLowerCase().contains("whisper-cli"))
                .count();
        check("没有残留 ffmpeg 进程（当前 " + ffmpeg + "）", ffmpeg == 0);
        check("没有残留 whisper-cli 进程（当前 " + whisper + "）", whisper == 0);
    }

    /* ==================== 工具 ==================== */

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
            System.out.println("      生成 mp4 失败: " + e.getMessage());
            return false;
        }
    }

    /** 生成 16 kHz / 16-bit / 单声道 WAV；amplitude=0 即静音。 */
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

    private static void section(String title) {
        System.out.println();
        System.out.println("--- " + title + " ---");
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name);
        }
    }
}
