package com.meeting.service;

import com.meeting.config.AppConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * FFmpeg 音视频采集服务（本机摄像头 + 麦克风）。
 * <p>
 * 设计要点：
 * <ul>
 *   <li><b>一次进程同时产出两个文件</b>：通过 {@code -map} 把摄像头流写入 MP4，
 *       把麦克风流写入 16 kHz 单声道 WAV，避免两次启动 FFmpeg 造成音画不同步。</li>
 *   <li><b>优雅停止</b>：向 ffmpeg 的 stdin 写入 {@code q}，FFmpeg 会正常结束封装，
 *       让 MP4 的 moov atom 与 WAV 的头部完整写出；超时才 {@code destroyForcibly()}。</li>
 *   <li><b>自动降级</b>：摄像头失败 → 仅录音；麦克风失败 → 仅录摄像头；
 *       两者都不可用时返回明确的可读错误，绝不静默崩溃。</li>
 *   <li><b>非阻塞</b>：所有方法都设计为在后台线程调用，调用方负责放到 Task 里。</li>
 * </ul>
 *
 * <h3>Windows 设备名排查</h3>
 * <pre>
 *   ffmpeg -list_devices true -f dshow -i dummy
 * </pre>
 * 把输出里「(video)」「(audio)」后面的名称分别填到：
 * <pre>
 *   set ECHO_CAMERA_DEVICE=Integrated Camera
 *   set ECHO_MIC_DEVICE=Microphone (Realtek(R) Audio)
 * </pre>
 */
public class FfmpegService {

    private static final DateTimeFormatter NAME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    /** 优雅退出等待时间（秒）。超时后强制销毁。 */
    private static final int GRACEFUL_STOP_TIMEOUT_SEC = 10;

    /** 启动探测超时（毫秒）。超时仍无输出即判失败。 */
    private static final long STARTUP_TIMEOUT_MS = 4000;

    /** 采集模式。 */
    public enum CaptureMode {
        /** 摄像头 + 麦克风（最佳） */
        CAMERA_AND_MIC,
        /** 仅麦克风（无摄像头时降级） */
        MIC_ONLY,
        /** 仅摄像头（无麦克风时降级） */
        CAMERA_ONLY
    }

    /** 一次录制会话的句柄。 */
    public static final class RecordingSession {
        private final String meetingTitle;
        private final Path videoPath;
        private final Path audioPath;
        private final CaptureMode mode;
        private final Process process;
        private final List<String> command;
        private final LocalDateTime startedAt;

        RecordingSession(String meetingTitle, Path videoPath, Path audioPath,
                         CaptureMode mode, Process process, List<String> command) {
            this.meetingTitle = meetingTitle;
            this.videoPath = videoPath;
            this.audioPath = audioPath;
            this.mode = mode;
            this.process = process;
            this.command = command;
            this.startedAt = LocalDateTime.now();
        }

        public String getMeetingTitle() {
            return meetingTitle;
        }

        public Path getVideoPath() {
            return videoPath;
        }

        public Path getAudioPath() {
            return audioPath;
        }

        public CaptureMode getMode() {
            return mode;
        }

        public LocalDateTime getStartedAt() {
            return startedAt;
        }

        public boolean isAlive() {
            return process.isAlive();
        }

        /** 供界面展示实际执行的命令（排查问题用）。 */
        public String getCommandLine() {
            return String.join(" ", command);
        }

        /** 视频文件是否真的产生了内容（超过文件头即视为有数据）。 */
        public boolean hasVideo() {
            return mode != CaptureMode.MIC_ONLY && sizeOf(videoPath) > 1024;
        }

        /** 音频文件是否真的产生了内容。 */
        public boolean hasAudio() {
            return mode != CaptureMode.CAMERA_ONLY && sizeOf(audioPath) > 1024;
        }

        public String summary() {
            StringBuilder sb = new StringBuilder();
            if (hasVideo()) {
                sb.append("MP4: ").append(videoPath.toAbsolutePath());
            }
            if (hasAudio()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append("WAV: ").append(audioPath.toAbsolutePath());
            }
            return sb.length() == 0 ? "未生成任何有效文件" : sb.toString();
        }

        private static long sizeOf(Path p) {
            try {
                return Files.exists(p) ? Files.size(p) : 0L;
            } catch (IOException e) {
                return 0L;
            }
        }
    }

    /* ==================== 环境探测 ==================== */

    /**
     * 检查 ffmpeg 是否可用（执行 {@code -version}）。
     *
     * @return true 表示可执行
     */
    public boolean isFfmpegAvailable() {
        try {
            Process p = new ProcessBuilder(AppConfig.ffmpegPath(), "-version")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    /**
     * 执行设备列举命令，返回完整输出文本（供界面展示给用户排查设备名）。
     */
    public String listDevices() {
        List<String> cmd = new ArrayList<>();
        cmd.add(AppConfig.ffmpegPath());
        if (AppConfig.isWindowsFfmpeg()) {
            cmd.add("-list_devices");
            cmd.add("true");
            cmd.add("-f");
            cmd.add("dshow");
            cmd.add("-i");
            cmd.add("dummy");
        } else if (AppConfig.isMac()) {
            cmd.add("-f");
            cmd.add("avfoundation");
            cmd.add("-list_devices");
            cmd.add("true");
            cmd.add("-i");
            cmd.add("");
        } else {
            cmd.add("-f");
            cmd.add("v4l2");
            cmd.add("-list_formats");
            cmd.add("all");
            cmd.add("-i");
            cmd.add(AppConfig.cameraDevice());
        }

        StringBuilder out = new StringBuilder();
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            p.waitFor(10, TimeUnit.SECONDS);
        } catch (IOException e) {
            out.append("执行失败：").append(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out.toString();
    }

    /* ==================== 录制 ==================== */

    /**
     * 开始录制（兼容旧签名）：摄像头与麦克风都由配置决定。
     *
     * @param meetingTitle 会议主题，用于生成文件名
     * @param logSink      日志输出回调（可为 null），用于界面展示 FFmpeg 输出
     * @return 录制会话句柄
     * @throws IOException 无法启动进程或设备不可用
     */
    public RecordingSession startRecording(String meetingTitle, Consumer<String> logSink)
            throws IOException {
        return startRecording(meetingTitle, AppConfig.hasCameraConfigured(),
                AppConfig.hasMicConfigured(), logSink);
    }

    /**
     * 开始录制，由调用方显式指定是否使用摄像头 / 麦克风。
     * <p>
     * 这是会议室「麦克风 / 摄像头」开关真正生效的入口：
     * <ul>
     *   <li>两者都关闭 → 抛异常提示用户先开启至少一个</li>
     *   <li>只开摄像头 → 只走 {@link CaptureMode#CAMERA_ONLY}</li>
     *   <li>只开麦克风 → 只走 {@link CaptureMode#MIC_ONLY}</li>
     *   <li>两者都开 → 先试 {@link CaptureMode#CAMERA_AND_MIC}，失败后按单路降级</li>
     * </ul>
     *
     * @param meetingTitle 会议主题
     * @param enableCamera 是否采集摄像头
     * @param enableMic    是否采集麦克风
     * @param logSink      日志回调（可为 null）
     * @return 录制会话句柄
     * @throws IOException 启动失败或参数非法
     */
    public RecordingSession startRecording(String meetingTitle, boolean enableCamera,
                                           boolean enableMic, Consumer<String> logSink)
            throws IOException {
        if (!enableCamera && !enableMic) {
            throw new IOException("请至少开启摄像头或麦克风后再开始录制。");
        }
        if (!isFfmpegAvailable()) {
            throw new IOException("未找到可用的 FFmpeg（路径：" + AppConfig.ffmpegPath() + "）\n"
                    + "请安装 FFmpeg 或把可执行文件放到 tools/ffmpeg/ 目录。\n"
                    + "下载地址：https://www.gyan.dev/ffmpeg/builds/");
        }

        // 依赖设备名的模式，若设备名疑似不匹配，先尝试自动探测真实设备名
        if (needsDeviceAutoDetect(enableCamera, enableMic)) {
            autoDetectDeviceNames(logSink);
        }

        // 候选模式按用户开关收敛
        java.util.List<CaptureMode> order = new ArrayList<>();
        if (enableCamera && enableMic) {
            order.add(CaptureMode.CAMERA_AND_MIC);
            // 双子模式失败时按单路降级，尽量让用户录到东西
            order.add(CaptureMode.CAMERA_ONLY);
            order.add(CaptureMode.MIC_ONLY);
        } else if (enableCamera) {
            order.add(CaptureMode.CAMERA_ONLY);
        } else {
            order.add(CaptureMode.MIC_ONLY);
        }

        IOException lastError = null;
        for (CaptureMode mode : order) {
            Path videoFile = buildOutputPath(AppConfig.videoDir(), meetingTitle, ".mp4");
            Path audioFile = buildOutputPath(AppConfig.audioDir(), meetingTitle, ".wav");
            try {
                return tryStart(mode, meetingTitle, videoFile, audioFile, logSink);
            } catch (IOException e) {
                lastError = e;
                log(logSink, "[降级] " + mode + " 失败：" + firstLine(e.getMessage()));
                // 若失败原因是设备名不匹配，再自动探测一次后重试该模式
                if (isDeviceNameMismatch(e) && autoDetectDeviceNames(logSink)) {
                    try {
                        return tryStart(mode, meetingTitle,
                                buildOutputPath(AppConfig.videoDir(), meetingTitle, ".mp4"),
                                buildOutputPath(AppConfig.audioDir(), meetingTitle, ".wav"),
                                logSink);
                    } catch (IOException retryError) {
                        lastError = retryError;
                    }
                }
            }
        }

        // 全部模式失败：给出可操作的排查提示
        String deviceHint = "\n\n请先列出本机设备名：\n  " + AppConfig.deviceListCommand()
                + "\n然后用环境变量指定（或写进 run-with-windows-camera.sh）：\n"
                + "  ECHO_CAMERA_DEVICE=<摄像头名称>\n"
                + "  ECHO_MIC_DEVICE=<麦克风名称>\n"
                + "（没有麦克风时把它设为空字符串，表示只录摄像头）\n\n"
                + "当前识别到的设备：\n"
                + "  摄像头 = " + AppConfig.cameraDevice() + "\n"
                + "  麦克风 = " + (AppConfig.micDevice().isBlank()
                        ? "<未启用>" : AppConfig.micDevice());
        throw new IOException("录制启动失败。\n"
                + (lastError == null ? "" : firstLine(lastError.getMessage()))
                + deviceHint);
    }

    /* ---------- 设备名自动探测 ---------- */

    /** 自动探测到的设备名缓存，避免每次录制都重跑 listDevices。 */
    private static volatile String detectedCamera;
    private static volatile String detectedMic;

    /** 是否需要尝试自动探测设备名（仅在未显式配置环境变量时）。 */
    private boolean needsDeviceAutoDetect(boolean enableCamera, boolean enableMic) {
        if (!AppConfig.isWindowsFfmpeg()) {
            return false;   // 只有 Windows dshow 有中文设备名匹配问题
        }
        boolean camNeeded = enableCamera && System.getenv("ECHO_CAMERA_DEVICE") == null;
        boolean micNeeded = enableMic && System.getenv("ECHO_MIC_DEVICE") == null;
        return camNeeded || micNeeded;
    }

    /**
     * 从 {@link #listDevices()} 输出里解析第一个 {@code (video)} / {@code (audio)} 设备名，
     * 并写入 {@link AppConfig} 的运行时覆盖值。
     *
     * @return true 表示至少成功探测到一项并应用
     */
    private boolean autoDetectDeviceNames(Consumer<String> logSink) {
        String output = listDevices();
        String cam = parseFirstDevice(output, "video");
        String mic = parseFirstDevice(output, "audio");

        boolean applied = false;
        if (cam != null && System.getenv("ECHO_CAMERA_DEVICE") == null) {
            detectedCamera = cam;
            applied = true;
            log(logSink, "[设备探测] 摄像头 = " + cam);
        }
        if (mic != null && System.getenv("ECHO_MIC_DEVICE") == null) {
            detectedMic = mic;
            applied = true;
            log(logSink, "[设备探测] 麦克风 = " + mic);
        }
        if (!applied) {
            log(logSink, "[设备探测] 未能从 listDevices 中解析到设备名");
        }
        return applied;
    }

    /**
     * 从 ffmpeg -list_devices 输出中提取第一个指定类型设备名。
     * <p>
     * 兼容两类输出格式：
     * <pre>
     *   "Integrated Camera" (video)
     *   [dshow @ 0000] "麦克风阵列 (Realtek(R) Audio)" (audio)
     * </pre>
     * 注意中文设备名：ffmpeg 在 Windows 下输出可能是 GBK，因此读取时已按 UTF-8 解码，
     * 若出现乱码则本次解析失败但不影响后续流程（会回落到配置默认值）。
     */
    private String parseFirstDevice(String output, String kind) {
        if (output == null || output.isBlank()) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"([^\"]+)\"\\s*\\(" + kind + "\\)")
                .matcher(output);
        if (m.find()) {
            String name = m.group(1).trim();
            return name.isEmpty() ? null : name;
        }
        return null;
    }

    /** 判断异常是否由「设备名不匹配」引起。 */
    private boolean isDeviceNameMismatch(IOException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String l = msg.toLowerCase();
        return l.contains("could not find audio only device")
                || l.contains("cannot open video device")
                || l.contains("error opening input")
                || l.contains("no such device");
    }

    /** 供界面显示当前实际使用的设备名（含自动探测结果）。 */
    public static String effectiveCameraDevice() {
        return detectedCamera != null && System.getenv("ECHO_CAMERA_DEVICE") == null
                ? detectedCamera : AppConfig.cameraDevice();
    }

    /** 供界面显示当前实际使用的麦克风设备名（含自动探测结果）。 */
    public static String effectiveMicDevice() {
        return detectedMic != null && System.getenv("ECHO_MIC_DEVICE") == null
                ? detectedMic : AppConfig.micDevice();
    }

    /**
     * 按指定模式启动 FFmpeg，并确认「真的在写数据」才算成功。
     * <p>
     * 判定逻辑（多层，兼顾速度与准确性）：
     * <ol>
     *   <li><b>快速失败</b>：捕获到 {@code Error opening input} 一类关键字 → 立即失败，
     *       不必等满 3 秒。这能让设备不可用时的降级从 3 秒降到几百毫秒。</li>
     *   <li>进程退出 → 失败（设备打不开、参数错误）</li>
     *   <li>输出文件已有数据（&gt; 1 KB）→ 成功</li>
     *   <li>超过 {@value #STARTUP_TIMEOUT_MS} 毫秒仍无任何输出 → 失败</li>
     * </ol>
     */
    private RecordingSession tryStart(CaptureMode mode, String title,
                                      Path videoFile, Path audioFile,
                                      Consumer<String> logSink) throws IOException {
        List<String> cmd = buildCommand(mode, videoFile, audioFile);
        log(logSink, "[FFmpeg] " + String.join(" ", cmd));

        // 清掉可能的残留文件，避免误判为"已有数据"
        java.nio.file.Files.deleteIfExists(videoFile);
        java.nio.file.Files.deleteIfExists(audioFile);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        // 记录错误关键字，供主循环快速判定
        java.util.concurrent.atomic.AtomicBoolean fatalError =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<String> fatalLine =
                new java.util.concurrent.atomic.AtomicReference<>("");

        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (isFatalFfmpegError(line) && fatalError.compareAndSet(false, true)) {
                        fatalLine.set(line);
                    }
                    log(logSink, line);
                }
            } catch (IOException ignored) {
                // 进程被强制结束时读流抛异常属正常现象
            }
        }, "ffmpeg-output-reader");
        reader.setDaemon(true);
        reader.start();

        boolean withVideo = mode != CaptureMode.MIC_ONLY;
        boolean withAudio = mode != CaptureMode.CAMERA_ONLY;

        long deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            // 1) 快速失败：设备打不开
            if (fatalError.get()) {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
                cleanupFiles(videoFile, audioFile);
                throw new IOException("设备不可用：" + fatalLine.get());
            }
            // 2) 进程已退出 → 失败
            if (!process.isAlive()) {
                int code = process.exitValue();
                cleanupFiles(videoFile, audioFile);
                throw new IOException("FFmpeg 启动后退出（exit=" + code
                        + "），设备打不开或参数不被支持。");
            }
            // 3) 输出文件开始增长 → 成功
            //    同时录视频和音频时，必须两路都确认有数据，
            //    否则会出现「视频正常但音轨实际已失败」的假成功。
            boolean videoGrowing = withVideo && sizeOf(videoFile) > 1024;
            boolean audioGrowing = withAudio && sizeOf(audioFile) > 1024;
            boolean ready = (withVideo && withAudio)
                    ? (videoGrowing && audioGrowing)
                    : (videoGrowing || audioGrowing);
            if (ready) {
                return new RecordingSession(title, videoFile, audioFile, mode, process, cmd);
            }
            try {
                Thread.sleep(120);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                throw new IOException("启动被中断", e);
            }
        }

        // 4) 超时仍无输出 → 清理并失败
        if (process.isAlive()) {
            process.destroyForcibly();
        }
        cleanupFiles(videoFile, audioFile);
        throw new IOException("FFmpeg 启动 " + (STARTUP_TIMEOUT_MS / 1000)
                + " 秒内未产生任何数据，设备可能被占用或无响应。");
    }

    /** 判定 FFmpeg 输出是否表示"输入设备打不开"这类不可恢复错误。 */
    private boolean isFatalFfmpegError(String line) {
        if (line == null) {
            return false;
        }
        String l = line.toLowerCase();
        return l.contains("error opening input")
                || l.contains("could not find audio only device")
                || l.contains("could not enumerate audio")
                || l.contains("could not renderstream")
                || l.contains("cannot open video device")
                || l.contains("no such device")
                || l.contains("device or resource busy")
                || l.contains("invalid argument");
    }

    /** 清理未成功启动时生成的空文件。 */
    private void cleanupFiles(Path... files) {
        for (Path f : files) {
            try {
                if (f != null && java.nio.file.Files.exists(f)
                        && java.nio.file.Files.size(f) <= 1024) {
                    java.nio.file.Files.deleteIfExists(f);
                }
            } catch (IOException ignored) {
            }
        }
    }

    private static long sizeOf(Path p) {
        try {
            return java.nio.file.Files.exists(p) ? java.nio.file.Files.size(p) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * 构造 FFmpeg 命令行。
     * <p>
     * 同时输出 MP4 与 WAV 的关键在于两个输出文件各自的 {@code -map}：
     * <pre>
     *   ffmpeg -f dshow -i video="cam" -f dshow -i audio="mic" \
     *          -map 0:v -c:v libx264 -preset ultrafast -pix_fmt yuv420p -f mp4 out.mp4 \
     *          -map 1:a -c:a pcm_s16le -ar 16000 -ac 1 -f wav out.wav
     * </pre>
     */
    private List<String> buildCommand(CaptureMode mode, Path videoFile, Path audioFile) {
        List<String> cmd = new ArrayList<>();
        cmd.add(AppConfig.ffmpegPath());
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("warning");
        cmd.add("-y"); // 覆盖同名文件

        boolean withVideo = mode != CaptureMode.MIC_ONLY;
        boolean withAudio = mode != CaptureMode.CAMERA_ONLY;

        // ---------- 输入 0：摄像头 ----------
        if (withVideo) {
            String cam = effectiveCameraDevice();
            if (cam.startsWith("lavfi:")) {
                // 测试/无硬件环境：ECHO_CAMERA_DEVICE=lavfi:testsrc=... 直接用虚拟源
                cmd.add("-f");
                cmd.add("lavfi");
                cmd.add("-i");
                cmd.add(cam.substring("lavfi:".length()));
            } else {
                cmd.add("-f");
                cmd.add(AppConfig.videoInputFormat());
                if (AppConfig.isWindowsFfmpeg()) {
                    cmd.add("-i");
                    cmd.add("video=" + cam);
                } else if (AppConfig.isMac()) {
                    cmd.add("-framerate");
                    cmd.add("30");
                    cmd.add("-i");
                    cmd.add(cam);
                } else {
                    cmd.add("-i");
                    cmd.add(cam);
                }
            }
        }

        // ---------- 输入 1：麦克风 ----------
        if (withAudio) {
            String mic = effectiveMicDevice();
            if (mic.startsWith("lavfi:")) {
                // 测试/无硬件环境：ECHO_MIC_DEVICE=lavfi:sine=... 直接用虚拟源
                cmd.add("-f");
                cmd.add("lavfi");
                cmd.add("-i");
                cmd.add(mic.substring("lavfi:".length()));
            } else {
                cmd.add("-f");
                cmd.add(AppConfig.audioInputFormat());
                if (AppConfig.isWindowsFfmpeg()) {
                    cmd.add("-i");
                    cmd.add("audio=" + mic);
                } else if (AppConfig.isMac()) {
                    cmd.add("-i");
                    cmd.add(mic);
                } else {
                    cmd.add("-i");
                    cmd.add(mic);
                }
            }
        }

        // ---------- 输出 1：MP4 视频（带音轨，播放器可直接听到声音） ----------
        if (withVideo) {
            int videoIndex = 0;
            cmd.add("-map");
            cmd.add(videoIndex + ":v");
            boolean x264 = supportsX264Options();
            cmd.add("-c:v");
            cmd.add(resolveVideoEncoder());
            if (x264) {
                // -preset/-tune 是 x264 专有参数，mpeg4 不认
                cmd.add("-preset");
                cmd.add("ultrafast");     // 低延迟，机器性能一般也能跑
                cmd.add("-tune");
                cmd.add("zerolatency");
            }
            // 保证码率合理，避免 mpeg4 默认画质过低
            cmd.add("-b:v");
            cmd.add("1500k");
            cmd.add("-pix_fmt");
            cmd.add("yuv420p");       // 兼容 Windows 播放器

            // 音频：把麦克风流也混进 MP4，否则播放器打开是「哑片」
            if (withAudio) {
                int audioIndex = 1;   // 有摄像头时麦克风是输入 1
                cmd.add("-map");
                cmd.add(audioIndex + ":a");
                cmd.add("-c:a");
                cmd.add("aac");
                cmd.add("-b:a");
                cmd.add("128k");
            }

            cmd.add("-f");
            cmd.add("mp4");
            cmd.add(AppConfig.toFfmpegPath(videoFile));
        }

        // ---------- 输出 2：16 kHz 单声道 WAV（Whisper 要求的格式） ----------
        if (withAudio) {
            // 麦克风在输入列表中的位置：有摄像头时是 1，否则是 0
            int audioIndex = withVideo ? 1 : 0;
            cmd.add("-map");
            cmd.add(audioIndex + ":a");
            cmd.add("-c:a");
            cmd.add("pcm_s16le");
            cmd.add("-ar");
            cmd.add("16000");
            cmd.add("-ac");
            cmd.add("1");
            cmd.add("-f");
            cmd.add("wav");
            cmd.add(AppConfig.toFfmpegPath(audioFile));
        }

        return cmd;
    }

    /**
     * 停止录制：向 stdin 写 {@code q} 让 FFmpeg 正常收尾，超时则强制结束。
     *
     * @param session 录制会话
     * @return 实际生成文件的描述（可能只有 MP4 或只有 WAV）
     */
    public String stopRecording(RecordingSession session) {
        if (session == null) {
            return "没有进行中的录制";
        }

        Process process = session.process;
        if (!process.isAlive()) {
            return "录制进程已结束。\n" + session.summary();
        }

        // 1) 写入 q 触发优雅退出（FFmpeg 会写完 MP4 moov / WAV header）。
        //    注意：这里只 flush 不 close，提前关流会让 FFmpeg 收不到后续写入；
        //    等进程真正退出后再关流（下方 finally）。
        OutputStream stdin = process.getOutputStream();
        try {
            stdin.write('q');
            stdin.write('\n');
            stdin.flush();
        } catch (IOException e) {
            System.err.println("[FfmpegService] 发送停止指令失败：" + e.getMessage());
        }

        // 2) 等待退出（优先优雅，超时才强制）
        try {
            if (!process.waitFor(GRACEFUL_STOP_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                System.err.println("[FfmpegService] 优雅停止超时，强制结束进程");
                process.destroy();
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }

        // 3) 进程退出后才关闭输入流
        try {
            stdin.close();
        } catch (IOException ignored) {
            // 进程已结束，关流失败无关紧要
        }

        return session.summary();
    }

    /**
     * 结束会议时的强制清理（不保证文件完整，仅兜底）。
     */
    public void abort(RecordingSession session) {
        if (session != null && session.process.isAlive()) {
            session.process.destroyForcibly();
        }
    }

    /* ==================== 内部工具 ==================== */

    /** 缓存的视频编码器探测结果。 */
    private static volatile String cachedVideoEncoder;

    /**
     * 选择可用的 H.264 编码器。
     * <p>
     * 优先 {@code libx264}（兼容性最好），不可用时退回内置 {@code mpeg4}，
     * 避免部分精简版 FFmpeg 未编译 libx264 导致录制直接失败。
     */
    private String resolveVideoEncoder() {
        if (cachedVideoEncoder != null) {
            return cachedVideoEncoder;
        }
        String chosen = "mpeg4";
        try {
            Process p = new ProcessBuilder(AppConfig.ffmpegPath(), "-hide_banner", "-encoders")
                    .redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.contains("libx264")) {
                        chosen = "libx264";
                        break;
                    }
                }
            }
            p.waitFor(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            // 探测失败就用 mpeg4 兜底
        }
        // mpeg4 不支持 -preset/-tune/-tune zerolatency，需在命令里规避
        cachedVideoEncoder = chosen;
        return chosen;
    }

    /** 当前编码器是否支持 ultrafast/zerolatency 这类 x264 专有参数。 */
    private boolean supportsX264Options() {
        return "libx264".equals(resolveVideoEncoder());
    }

    /** 生成带时间戳的输出文件路径，并确保父目录存在。 */
    private Path buildOutputPath(Path dir, String title, String ext) throws IOException {
        Files.createDirectories(dir);
        String safeTitle = sanitize(title);
        String fileName = safeTitle + "_" + LocalDateTime.now().format(NAME_FMT) + ext;
        return dir.resolve(fileName);
    }

    /** 去掉文件名中的非法字符，避免 Windows 上创建文件失败。 */
    private String sanitize(String raw) {
        String base = (raw == null || raw.isBlank()) ? "meeting" : raw.trim();
        String cleaned = base.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (cleaned.length() > 40) {
            cleaned = cleaned.substring(0, 40);
        }
        return cleaned.isBlank() ? "meeting" : cleaned;
    }

    private void log(Consumer<String> sink, String line) {
        if (sink != null) {
            sink.accept(line);
        } else {
            System.out.println("[FfmpegService] " + line);
        }
    }

    private String firstLine(String msg) {
        if (msg == null) {
            return "";
        }
        int idx = msg.indexOf('\n');
        return idx < 0 ? msg : msg.substring(0, idx);
    }
}
