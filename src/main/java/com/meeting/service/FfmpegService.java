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
 * FFmpeg 音视频采集服务（本机桌面/摄像头 + 麦克风）。
 * <p>
 * 设计要点：
 * <ul>
 *   <li><b>一次进程同时产出两个文件</b>：通过 {@code -map} 把视频流写入 MP4，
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

    /** 启动探测超时（毫秒）。兼顾摄像头/麦克风/DirectShow 联合初始化延迟。 */
    private static final long STARTUP_TIMEOUT_MS = 7000;

    /** 对原始麦克风做高通去嗡鸣 + 16 dB 清晰增益 + 软限幅防削波，避免外放听不清。 */
    private static final String AUDIO_ENHANCE_FILTER =
            "highpass=f=80,volume=16dB,alimiter=limit=0.95";

    /** 本服务当前正在运行的 FFmpeg 子进程（含启动探测中的进程），用于退出时强杀。 */
    private final java.util.Set<Process> activeProcesses =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 立即终止本服务发起的所有 FFmpeg 子进程（含启动探测阶段）并等待句柄释放。 */
    public void abortAll() {
        for (Process p : List.copyOf(activeProcesses)) {
            activeProcesses.remove(p);
            ProcessCleanup.terminateNow(p, 1500);
        }
    }

    /** 采集模式。 */
    public enum CaptureMode {
        /** 摄像头 + 麦克风（最佳） */
        CAMERA_AND_MIC,
        /** 摄像头 + 麦克风（Windows 分开打开 DirectShow 输入时使用） */
        CAMERA_AND_MIC_SEPARATE,
        /** 仅麦克风（无摄像头时降级） */
        MIC_ONLY,
        /** 仅摄像头（无麦克风时降级） */
        CAMERA_ONLY,
        /** 仅屏幕共享 */
        SCREEN_ONLY
    }

    /** 一次录制会话的句柄。 */
    public static final class RecordingSession {
        private final String meetingTitle;
        private final Path videoPath;
        private final Path audioPath;
        private final CaptureMode mode;
        private final boolean screenCaptured;
        private final Process process;
        private final List<String> command;
        private final LocalDateTime startedAt;
        /** 非空表示音频由 Java Sound 兜底录制（FFmpeg 不采集音频）。 */
        private final JavaSoundRecorder audioRecorder;
        private final java.util.concurrent.atomic.AtomicBoolean stopRequested =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        RecordingSession(String meetingTitle, Path videoPath, Path audioPath,
                         CaptureMode mode, boolean screenCaptured,
                         Process process, List<String> command) {
            this(meetingTitle, videoPath, audioPath, mode, screenCaptured, process, command, null);
        }

        RecordingSession(String meetingTitle, Path videoPath, Path audioPath,
                         CaptureMode mode, boolean screenCaptured,
                         Process process, List<String> command,
                         JavaSoundRecorder audioRecorder) {
            this.meetingTitle = meetingTitle;
            this.videoPath = videoPath;
            this.audioPath = audioPath;
            this.mode = mode;
            this.screenCaptured = screenCaptured;
            this.process = process;
            this.command = command;
            this.audioRecorder = audioRecorder;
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

        public boolean isScreenCaptured() {
            return screenCaptured;
        }

        public LocalDateTime getStartedAt() {
            return startedAt;
        }

        public boolean isAlive() {
            return (process != null && process.isAlive())
                    || (audioRecorder != null && audioRecorder.isRecording());
        }

        /** 音频是否来自 Java Sound 兜底（FFmpeg dshow 没有可用音频设备时）。 */
        public boolean isAudioFallback() {
            return audioRecorder != null;
        }

        /** Java Sound 录音设备名（非兜底时返回空串）。 */
        public String getAudioFallbackDevice() {
            return audioRecorder == null ? "" : audioRecorder.getDeviceName();
        }

        /** 供界面展示实际执行的命令（排查问题用）。 */
        public String getCommandLine() {
            return String.join(" ", command);
        }

        /** 视频文件是否真的产生了内容（超过文件头即视为有数据）。 */
        public boolean hasVideo() {
            return (screenCaptured || capturesCamera(mode)) && sizeOf(videoPath) > 1024;
        }

        /** 音频文件是否真的产生了内容。 */
        public boolean hasAudio() {
            return (capturesMicrophone(mode) || audioRecorder != null) && sizeOf(audioPath) > 1024;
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
        Process p = null;
        try {
            p = ProcessCleanup.track(new ProcessBuilder(AppConfig.ffmpegPath(), "-version")
                    .redirectInput(AppConfig.nullInput())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start());
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                ProcessCleanup.terminateNow(p, 1000);
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            ProcessCleanup.terminateNow(p, 1000);
            return false;
        } finally {
            ProcessCleanup.untrack(p);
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

        try {
            return readCommandOutput(cmd, 10, "ffmpeg-list-devices");
        } catch (IOException e) {
            return "执行失败：" + e.getMessage() + "\n";
        }
    }

    /* ==================== 设备探测（供界面提示 / 环境诊断） ==================== */

    /**
     * 设备探测结果。
     *
     * @param videoDevices    可用的视频设备名
     * @param audioDevices    可用的音频设备名
     * @param unusableDevices 枚举到但 FFmpeg 判定无可用媒体类型的设备
     * @param detected        是否成功执行了设备枚举（FFmpeg 不可用时为 false）
     */
    public record DeviceProbe(List<String> videoDevices, List<String> audioDevices,
                              List<String> unusableDevices, boolean detected) {
        public boolean hasVideo() {
            return !videoDevices.isEmpty();
        }

        public boolean hasAudio() {
            return !audioDevices.isEmpty();
        }
    }

    /** 执行一次设备枚举并解析结果（可能耗时 1~2 秒，调用方应在后台线程使用）。 */
    public DeviceProbe probeDevices() {
        return parseDeviceProbe(listDevices());
    }

    /**
     * 解析 {@code ffmpeg -list_devices} 的输出。
     * <p>
     * 兼容两种格式：
     * <ul>
     *   <li>旧版：{@code "name" (video)} / {@code "name" (audio)}；</li>
     *   <li>新版（FFmpeg 8+）：{@code "name" (video, audio)} / {@code "name" (none)}。</li>
     * </ul>
     */
    public static DeviceProbe parseDeviceProbe(String output) {
        List<String> video = new ArrayList<>();
        List<String> audio = new ArrayList<>();
        List<String> unusable = new ArrayList<>();
        if (output == null || output.isBlank() || output.startsWith("执行失败")) {
            return new DeviceProbe(video, audio, unusable, false);
        }
        String lowerAll = output.toLowerCase(java.util.Locale.ROOT);
        boolean detected = lowerAll.contains("could not enumerate")
                || lowerAll.contains("alternative name")
                || lowerAll.contains("directshow")
                || lowerAll.contains("error opening input file dummy")
                || lowerAll.contains("capture device");

        java.util.regex.Pattern pat = java.util.regex.Pattern
                .compile("\"([^\"]+)\"\\s*\\(([^)]*)\\)");
        for (String line : output.split("\\R")) {
            if (line.contains("Alternative name")) {
                continue;
            }
            java.util.regex.Matcher m = pat.matcher(line);
            if (!m.find()) {
                continue;
            }
            String name = m.group(1).trim();
            String tags = m.group(2).toLowerCase(java.util.Locale.ROOT);
            if (name.isEmpty()) {
                continue;
            }
            boolean isVideo = tags.contains("video");
            boolean isAudio = tags.contains("audio");
            if (isVideo && !video.contains(name)) {
                video.add(name);
            }
            if (isAudio && !audio.contains(name)) {
                audio.add(name);
            }
            if (!isVideo && !isAudio && !unusable.contains(name)) {
                unusable.add(name);
            }
        }
        if (!video.isEmpty() || !audio.isEmpty() || !unusable.isEmpty()) {
            detected = true;
        }
        return new DeviceProbe(video, audio, unusable, detected);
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
                AppConfig.hasMicConfigured(), false, logSink);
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
        return startRecording(meetingTitle, enableCamera, enableMic, false, logSink);
    }

    /**
     * 开始录制，可选将正在共享的桌面作为主画面，摄像头作为画中画。
     */
    public RecordingSession startRecording(String meetingTitle, boolean enableCamera,
                                           boolean enableMic, boolean includeScreenShare,
                                           Consumer<String> logSink) throws IOException {
        if (!enableCamera && !enableMic && !includeScreenShare) {
            throw new IOException("请至少开启摄像头或麦克风后再开始录制。");
        }
        if (includeScreenShare && AppConfig.isMac()) {
            throw new IOException("当前 macOS FFmpeg 配置未实现桌面采集；请关闭屏幕共享后录制摄像头/麦克风。");
        }
        if (includeScreenShare && !AppConfig.isWindowsFfmpeg()
                && (System.getenv("DISPLAY") == null || System.getenv("DISPLAY").isBlank())) {
            throw new IOException("无法录制共享桌面：未检测到 X11 DISPLAY。请在 X11 桌面环境中运行，或关闭屏幕共享后录制。");
        }
        if (!isFfmpegAvailable()) {
            throw new IOException("未找到可用的 FFmpeg（路径：" + AppConfig.ffmpegPath() + "）\n"
                    + "请安装 FFmpeg 或把可执行文件放到 tools/ffmpeg/ 目录。\n"
                    + "下载地址：https://www.gyan.dev/ffmpeg/builds/");
        }

        // 依赖设备名的模式，若设备名疑似不匹配，先尝试自动探测真实设备名
        if (needsDeviceAutoDetect(enableCamera, enableMic)) {
            autoDetectDeviceNames(logSink, enableCamera, enableMic, false);
        }

        // 候选模式按用户开关收敛
        List<CaptureMode> order = buildCandidateOrder(enableCamera, enableMic, includeScreenShare);

        // 把「需要麦克风的模式」与「无声模式」拆开：
        //   1) 先尝试 FFmpeg 的音频模式（摄像头+麦克风 / 仅麦克风）；
        //   2) 失败后尝试 Java Sound 音频兜底（只要 Java Sound 可用）；
        //   3) 最后才退化为无声视频模式（仅摄像头 / 仅屏幕）。
        // 这样在「有麦克风但 FFmpeg 打不开」的机器上仍能拿到音轨用于转写。
        List<CaptureMode> audioModes = new ArrayList<>();
        List<CaptureMode> silentModes = new ArrayList<>();
        for (CaptureMode m : order) {
            if (capturesMicrophone(m)) {
                audioModes.add(m);
            } else {
                silentModes.add(m);
            }
        }
        if (!enableMic) {
            silentModes = new ArrayList<>(order);
            audioModes.clear();
        }

        IOException lastError = null;
        if (!audioModes.isEmpty()) {
            RecordingAttemptResult audioAttempt = tryStartCandidates(
                    audioModes, meetingTitle, includeScreenShare, logSink);
            if (audioAttempt.session != null) {
                return audioAttempt.session;
            }
            lastError = audioAttempt.lastError;

            // 屏幕共享采集（如 Windows gdigrab error 5 / Linux x11grab 失败）时，
            // 降级去掉屏幕共享再重试摄像头/麦克风，避免整场录制一起失败。
            if (includeScreenShare && (enableCamera || enableMic)) {
                log(logSink, "[降级] 桌面屏幕采集启动失败（"
                        + (lastError == null ? "未知错误" : firstLine(lastError.getMessage()))
                        + "），将放弃桌面画面并降级为仅录制摄像头/麦克风…");
                RecordingAttemptResult fallbackAttempt = tryStartCandidates(
                        audioModes, meetingTitle, false, logSink);
                if (fallbackAttempt.session != null) {
                    return fallbackAttempt.session;
                }
                if (fallbackAttempt.lastError != null) {
                    lastError = fallbackAttempt.lastError;
                }
            }
        }

        // FFmpeg 无法提供音频输入时（Windows 声卡驱动未注册 DirectShow 采集滤镜很常见），
        // 尝试 Java Sound 录音兜底：视频仍由 FFmpeg 录制，音频由 Java Sound 写成 WAV。
        if (enableMic && AppConfig.hasMicConfigured() && JavaSoundRecorder.isAvailable()) {
            RecordingSession javaAudio = tryStartWithJavaAudio(meetingTitle, enableCamera,
                    includeScreenShare, logSink);
            if (javaAudio != null) {
                return javaAudio;
            }
        }

        // 最后退化为无声视频模式（仅摄像头 / 仅屏幕）
        if (!silentModes.isEmpty()) {
            RecordingAttemptResult silentAttempt = tryStartCandidates(
                    silentModes, meetingTitle, includeScreenShare, logSink);
            if (silentAttempt.session != null) {
                return silentAttempt.session;
            }
            if (silentAttempt.lastError != null) {
                lastError = silentAttempt.lastError;
            }
            if (includeScreenShare && enableCamera) {
                RecordingAttemptResult fallbackAttempt = tryStartCandidates(
                        silentModes, meetingTitle, false, logSink);
                if (fallbackAttempt.session != null) {
                    return fallbackAttempt.session;
                }
                if (fallbackAttempt.lastError != null) {
                    lastError = fallbackAttempt.lastError;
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
        if (includeScreenShare) {
            deviceHint += "\n\n屏幕采集还要求 FFmpeg 支持桌面输入：Windows 使用 gdigrab，"
                    + "Linux 使用 X11 x11grab。";
        }
        throw new IOException("录制启动失败。\n"
                + (lastError == null ? "" : firstLine(lastError.getMessage()))
                + diagnoseDevices(enableCamera, enableMic)
                + deviceHint);
    }

    /**
     * Java Sound 音频兜底启动：
     * <ul>
     *   <li>需要录音时：用 Java Sound 打开系统录音端点写 16 kHz 单声道 WAV；</li>
     *   <li>同时需要画面时：FFmpeg 只录视频（屏幕 / 摄像头），不带音轨；</li>
     *   <li>如果视频也起不来，就退化为纯音频录音会话。</li>
     * </ul>
     *
     * @return 成功返回会话；Java Sound 不可用返回 null（由调用方继续抛出原错误）
     */
    private RecordingSession tryStartWithJavaAudio(String title, boolean enableCamera,
                                                   boolean includeScreenShare,
                                                   Consumer<String> logSink) {
        if (!AppConfig.hasMicConfigured() || !JavaSoundRecorder.isAvailable()) {
            return null;
        }
        log(logSink, "[降级] FFmpeg 无法提供音频输入，尝试 Java Sound 录音兜底…");
        Path audioFile;
        try {
            audioFile = buildOutputPath(AppConfig.audioDir(), title, ".wav");
        } catch (IOException e) {
            log(logSink, "[降级] Java Sound 兜底：无法生成音频文件路径：" + e.getMessage());
            return null;
        }
        Path videoFile = null;
        CaptureMode mode = CaptureMode.MIC_ONLY;
        Process process = null;
        List<String> command = List.of();
        boolean screenCaptured = false;

        boolean wantVideo = enableCamera || includeScreenShare;
        if (wantVideo) {
            // 视频尝试顺序：屏幕+摄像头画中画 → 仅摄像头 → 仅屏幕
            java.util.List<Object[]> attempts = new ArrayList<>();
            if (enableCamera && includeScreenShare) {
                attempts.add(new Object[]{CaptureMode.CAMERA_ONLY, true});
            }
            if (enableCamera) {
                attempts.add(new Object[]{CaptureMode.CAMERA_ONLY, false});
            }
            if (includeScreenShare) {
                attempts.add(new Object[]{CaptureMode.SCREEN_ONLY, true});
            }
            for (Object[] attempt : attempts) {
                CaptureMode videoMode = (CaptureMode) attempt[0];
                boolean withScreen = (Boolean) attempt[1];
                try {
                    Path candidateVideo = buildOutputPath(AppConfig.videoDir(), title, ".mp4");
                    RecordingSession base = tryStart(videoMode, title, candidateVideo, audioFile,
                            AppConfig.audioInputFormat(), withScreen, logSink);
                    process = base.process;
                    command = base.command;
                    videoFile = candidateVideo;
                    mode = videoMode;
                    screenCaptured = withScreen;
                    break;
                } catch (IOException e) {
                    log(logSink, "[降级] Java Sound 兜底：视频(" + videoMode
                            + (withScreen ? "+屏幕" : "") + ")启动失败："
                            + firstLine(e.getMessage()));
                }
            }
        }

        JavaSoundRecorder recorder = new JavaSoundRecorder();
        if (!recorder.start(audioFile, logSink)) {
            if (process != null) {
                log(logSink, "[降级] Java Sound 录音启动失败，保留仅视频录制");
                return new RecordingSession(title, videoFile, audioFile, mode,
                        screenCaptured, process, command, null);
            }
            return null;
        }
        log(logSink, "[降级] 已启用 Java Sound 麦克风录音（" + recorder.getDeviceName() + "）");
        return new RecordingSession(title, videoFile, audioFile, mode,
                screenCaptured, process, command, recorder);
    }

    /**
     * 启动失败后的轻量诊断：尤其是「本机根本没有音频设备」这种最常见、也最容易误判的情况。
     * <p>
     * 只做一次设备枚举 + 关键字匹配，失败时返回空串，保证诊断本身不会再抛异常。
     */
    private String diagnoseDevices(boolean enableCamera, boolean enableMic) {
        StringBuilder sb = new StringBuilder();
        String out = listDevices();
        String lower = out == null ? "" : out.toLowerCase(java.util.Locale.ROOT);

        boolean noAudio = lower.contains("could not enumerate audio only devices")
                || !lower.contains("(audio)");
        if (enableMic && noAudio) {
            sb.append("\n\n【诊断】本机没有可用的音频采集设备（DirectShow 音频设备数为 0）。")
              .append("\n  → 请插入 USB 麦克风/耳机，或安装/修复声卡驱动（如 Realtek High Definition Audio）。")
              .append("\n  → 暂时没有麦克风时：先点「共享屏幕」，再开始录制，即可只录屏幕。");
        }
        if (enableCamera && lower.contains("unable to bindtoobject")) {
            sb.append("\n\n【诊断】摄像头能枚举到但绑定失败（可能被其它程序占用，或系统未授予摄像头权限）。")
              .append("\n  → 关闭可能占用摄像头的程序（微信/QQ/OBS/浏览器标签页），并检查机身摄像头开关。")
              .append("\n  → 打开 Windows 设置 > 隐私和安全性 > 相机，开启「摄像头访问」和「允许桌面应用访问你的相机」。")
              .append("\n  → 也可以直接运行：ms-settings:privacy-webcam")
              .append("\n  → 当前权限状态：").append(CameraPermission.describe());
            String javaHome = System.getProperty("java.home", "");
            if (!javaHome.isEmpty() && !isAsciiText(javaHome)) {
                sb.append("\n  → 当前 Java 位于中文路径：").append(javaHome)
                  .append("\n    新版 Windows 会拒绝中文路径下的 Java 启动的 ffmpeg 访问摄像头，")
                  .append("\n    请用 start-windows.ps1 启动（会自动改用英文路径 JDK）。");
            }
        }
        return sb.toString();
    }

    /** 文本是否全为 ASCII 字符。 */
    private static boolean isAsciiText(String s) {
        if (s == null) {
            return true;
        }
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) {
                return false;
            }
        }
        return true;
    }

    /**
     * Linux 桌面优先经 PulseAudio/PipeWire 采集，避免直接独占 ALSA 硬件设备；
     * 若 FFmpeg 或音频服务不支持 pulse，则回退到原有 ALSA 输入。
     */
    private List<String> audioInputFormats(CaptureMode mode) {
        String fallback = AppConfig.audioInputFormat();
        boolean hasAudio = capturesMicrophone(mode);
        boolean usesDefaultMic = System.getenv("ECHO_MIC_DEVICE") == null
                || "default".equalsIgnoreCase(AppConfig.micDevice().trim());
        if (hasAudio && !AppConfig.isWindowsFfmpeg() && !AppConfig.isMac()
                && usesDefaultMic) {
            return List.of("pulse", fallback);
        }
        return List.of(fallback);
    }

    private List<CaptureMode> buildCandidateOrder(boolean enableCamera, boolean enableMic,
                                                  boolean includeScreenShare) {
        List<CaptureMode> order = new ArrayList<>();
        if (enableCamera && enableMic) {
            order.add(CaptureMode.CAMERA_AND_MIC);
            if (AppConfig.isWindowsFfmpeg()) {
                order.add(CaptureMode.CAMERA_AND_MIC_SEPARATE);
            }
            // 屏幕共享时优先保留麦克风，避免无声录像无法生成转写。
            if (includeScreenShare) {
                order.add(CaptureMode.MIC_ONLY);
                order.add(CaptureMode.CAMERA_ONLY);
            } else {
                order.add(CaptureMode.CAMERA_ONLY);
                order.add(CaptureMode.MIC_ONLY);
            }
        } else if (enableCamera) {
            order.add(CaptureMode.CAMERA_ONLY);
        } else if (enableMic) {
            order.add(CaptureMode.MIC_ONLY);
        } else {
            order.add(CaptureMode.SCREEN_ONLY);
        }
        if (includeScreenShare && !order.contains(CaptureMode.SCREEN_ONLY)) {
            order.add(CaptureMode.SCREEN_ONLY);
        }
        return order;
    }

    private record RecordingAttemptResult(RecordingSession session, IOException lastError) {
    }

    private RecordingAttemptResult tryStartCandidates(List<CaptureMode> order, String meetingTitle,
                                                        boolean includeScreenShare,
                                                        Consumer<String> logSink) throws IOException {
        IOException lastError = null;
        for (CaptureMode mode : order) {
            for (String audioFormat : audioInputFormats(mode)) {
                Path videoFile = buildOutputPath(AppConfig.videoDir(), meetingTitle, ".mp4");
                Path audioFile = buildOutputPath(AppConfig.audioDir(), meetingTitle, ".wav");
                try {
                    RecordingSession started = tryStart(mode, meetingTitle, videoFile, audioFile,
                            audioFormat, includeScreenShare, logSink);
                    return new RecordingAttemptResult(started, null);
                } catch (IOException e) {
                    lastError = e;
                    log(logSink, "[降级] " + mode + " / " + audioFormat + " 失败："
                            + firstLine(e.getMessage()));
                    // 若失败原因是设备名不匹配，先强制重新探测友好设备名重试；
                    // 若仍失败（如中文编码差异），再用 DirectShow Alternative name 重试一次
                    if (isDeviceNameMismatch(e) && autoDetectDeviceNames(logSink,
                            capturesCamera(mode), capturesMicrophone(mode), true)) {
                        try {
                            RecordingSession retried = tryStart(mode, meetingTitle,
                                    buildOutputPath(AppConfig.videoDir(), meetingTitle, ".mp4"),
                                    buildOutputPath(AppConfig.audioDir(), meetingTitle, ".wav"),
                                    audioFormat, includeScreenShare, logSink);
                            return new RecordingAttemptResult(retried, null);
                        } catch (IOException retryError) {
                            lastError = retryError;
                            if (isDeviceNameMismatch(retryError) && switchToAlternativeNames(
                                    capturesCamera(mode), capturesMicrophone(mode), logSink)) {
                                try {
                                    RecordingSession altRetried = tryStart(mode, meetingTitle,
                                            buildOutputPath(AppConfig.videoDir(), meetingTitle, ".mp4"),
                                            buildOutputPath(AppConfig.audioDir(), meetingTitle, ".wav"),
                                            audioFormat, includeScreenShare, logSink);
                                    return new RecordingAttemptResult(altRetried, null);
                                } catch (IOException altError) {
                                    lastError = altError;
                                }
                            }
                        }
                    }
                }
            }
        }
        return new RecordingAttemptResult(null, lastError);
    }

    /* ---------- 设备名自动探测 ---------- */

    /** 自动探测到的设备名与 DirectShow Alternative name 缓存。 */
    private static volatile String detectedCamera;
    private static volatile String detectedCameraAlt;
    private static volatile String detectedMic;
    private static volatile String detectedMicAlt;

    /** 是否需要尝试自动探测设备名（仅在未显式配置环境变量时）。 */
    private boolean needsDeviceAutoDetect(boolean enableCamera, boolean enableMic) {
        if (!AppConfig.isWindowsFfmpeg()) {
            return false;   // 只有 Windows dshow 有中文设备名匹配问题
        }
        boolean camNeeded = enableCamera && System.getenv("ECHO_CAMERA_DEVICE") == null;
        boolean micNeeded = enableMic && System.getenv("ECHO_MIC_DEVICE") == null
                && AppConfig.hasMicConfigured();
        return camNeeded || micNeeded;
    }

    /**
     * 从 {@link #listDevices()} 输出里解析最优 {@code (video)} / {@code (audio)} 设备名，
     * 并在必要时更新运行时覆盖值（显式设为空串的无麦克风配置除外）。
     *
     * @return true 表示至少成功探测到一项并应用
     */
    private boolean autoDetectDeviceNames(Consumer<String> logSink,
                                          boolean wantCam, boolean wantMic,
                                          boolean forceOverride) {
        String output = listDevices();
        DeviceEntry cam = wantCam ? parseBestDevice(output, "video") : null;
        DeviceEntry mic = (wantMic && AppConfig.hasMicConfigured())
                ? parseBestDevice(output, "audio") : null;

        boolean applied = false;
        if (cam != null && (forceOverride || System.getenv("ECHO_CAMERA_DEVICE") == null)) {
            detectedCamera = cam.friendlyName;
            detectedCameraAlt = cam.alternativeName;
            applied = true;
            log(logSink, "[设备探测] 摄像头 = " + cam.friendlyName);
        }
        if (mic != null && AppConfig.hasMicConfigured()
                && (forceOverride || System.getenv("ECHO_MIC_DEVICE") == null)) {
            detectedMic = mic.friendlyName;
            detectedMicAlt = mic.alternativeName;
            applied = true;
            log(logSink, "[设备探测] 麦克风 = " + mic.friendlyName);
        }
        if (!applied) {
            log(logSink, "[设备探测] 未能从 listDevices 中解析到设备名");
        }
        return applied;
    }

    private boolean switchToAlternativeNames(boolean wantCam, boolean wantMic,
                                             Consumer<String> logSink) {
        boolean switched = false;
        if (wantCam && detectedCameraAlt != null && !detectedCameraAlt.isBlank()
                && !detectedCameraAlt.equals(detectedCamera)) {
            detectedCamera = detectedCameraAlt;
            switched = true;
            log(logSink, "[设备探测] 尝试摄像头备用标识 " + detectedCameraAlt);
        }
        if (wantMic && AppConfig.hasMicConfigured()
                && detectedMicAlt != null && !detectedMicAlt.isBlank()
                && !detectedMicAlt.equals(detectedMic)) {
            detectedMic = detectedMicAlt;
            switched = true;
            log(logSink, "[设备探测] 尝试麦克风备用标识 " + detectedMicAlt);
        }
        return switched;
    }

    private record DeviceEntry(String friendlyName, String alternativeName) {
    }

    /**
     * 从 ffmpeg -list_devices 输出中提取最优设备名及紧随其后的 Alternative name。
     * <p>
     * 音频设备优先物理麦克风（Realtek / USB / 阵列麦），排在 Steam Streaming 等虚拟设备之前。
     */
    private DeviceEntry parseBestDevice(String output, String kind) {
        if (output == null || output.isBlank()) {
            return null;
        }
        java.util.regex.Pattern devPat = java.util.regex.Pattern
                .compile("\"([^\"]+)\"\\s*\\(([^)]*)\\)");
        java.util.regex.Pattern altPat = java.util.regex.Pattern
                .compile("Alternative name\\s+\"([^\"]+)\"");
        String[] lines = output.split("\\R");
        DeviceEntry firstUsable = null;
        DeviceEntry fallbackMic = null;
        DeviceEntry noneFallback = null;

        for (int i = 0; i < lines.length; i++) {
            java.util.regex.Matcher m = devPat.matcher(lines[i]);
            if (!m.find()) {
                continue;
            }
            String tags = m.group(2).toLowerCase(java.util.Locale.ROOT);
            String name = m.group(1).trim();
            if (name.isEmpty()) {
                continue;
            }
            String alt = null;
            if (i + 1 < lines.length) {
                java.util.regex.Matcher am = altPat.matcher(lines[i + 1]);
                if (am.find()) {
                    alt = am.group(1).trim();
                }
            }
            if (!tags.contains(kind)) {
                // FFmpeg 8+/9 在设备被其它程序占用、无法 BindToObject 时输出 (none)。
                // 该设备很可能仍是可用摄像头，保留为候选，避免占用时误判“没有摄像头”。
                if ("video".equals(kind) && !tags.contains("audio")
                        && !tags.contains("video") && noneFallback == null) {
                    noneFallback = new DeviceEntry(name, alt);
                }
                continue;
            }
            DeviceEntry entry = new DeviceEntry(name, alt);
            if (firstUsable == null) {
                firstUsable = entry;
            }
            if ("audio".equals(kind)) {
                if (isPhysicalMicrophone(name)) {
                    return entry;
                }
                if (fallbackMic == null && isLikelyMicrophone(name)) {
                    fallbackMic = entry;
                }
            } else {
                return entry;
            }
        }
        if (fallbackMic != null) {
            return fallbackMic;
        }
        if (firstUsable != null) {
            return firstUsable;
        }
        return "video".equals(kind) ? noneFallback : null;
    }

    private boolean isPhysicalMicrophone(String name) {
        if (!isLikelyMicrophone(name)) {
            return false;
        }
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return !lower.contains("steam streaming")
                && !lower.contains("virtual")
                && !lower.contains("lzvirtual")
                && !lower.contains("cable");
    }

    private boolean isLikelyMicrophone(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("stereo mix") || lower.contains("立体声混音")
                || lower.contains("loopback") || lower.contains("monitor")
                || lower.contains("speaker") || lower.contains("扬声器")) {
            return false;
        }
        return lower.contains("microphone") || lower.contains("麦克风")
                || lower.matches(".*\\bmic\\b.*");
    }

    /** 判断异常是否由「设备名不匹配」引起。 */
    private boolean isDeviceNameMismatch(IOException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String l = msg.toLowerCase();
        return l.contains("could not find audio only device")
                || l.contains("could not find video only device")
                || l.contains("could not find video device")
                || l.contains("cannot open video device")
                || l.contains("error opening input")
                || l.contains("no such device");
    }

    /** 供界面显示当前实际使用的设备名（含自动探测结果）。 */
    public static String effectiveCameraDevice() {
        return detectedCamera != null ? detectedCamera : AppConfig.cameraDevice();
    }

    /** 供界面显示当前实际使用的麦克风设备名（含自动探测结果；显式置空时尊重无麦克风设置）。 */
    public static String effectiveMicDevice() {
        if (!AppConfig.hasMicConfigured()) {
            return "";
        }
        return detectedMic != null ? detectedMic : AppConfig.micDevice();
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
                                      Path videoFile, Path audioFile, String audioFormat,
                                      boolean includeScreenShare,
                                      Consumer<String> logSink) throws IOException {
        return tryStart(mode, title, videoFile, audioFile, audioFormat,
                includeScreenShare, logSink, 0);
    }

    /**
     * 录制启动实现（带「设备被占用」自动重试）。
     * <p>
     * Windows DirectShow 摄像头是独占设备：预览进程刚退出、或上一次录制降级尝试的进程
     * 刚被强杀时，驱动可能还需要几十到几百毫秒才释放句柄，立刻再打开就会报
     * {@code Unable to BindToObject / device or resource busy}。这里在判定为占用类错误时
     * 清理本项目残留 ffmpeg 进程并短暂等待后重试，避免用户看到偶发的“被占用”。
     */
    private RecordingSession tryStart(CaptureMode mode, String title,
                                      Path videoFile, Path audioFile, String audioFormat,
                                      boolean includeScreenShare,
                                      Consumer<String> logSink,
                                      int busyRetry) throws IOException {
        List<String> cmd = buildCommand(mode, videoFile, audioFile, audioFormat,
                includeScreenShare);
        log(logSink, "[FFmpeg] " + String.join(" ", cmd));

        // 清掉可能的残留文件，避免误判为"已有数据"
        java.nio.file.Files.deleteIfExists(videoFile);
        java.nio.file.Files.deleteIfExists(audioFile);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = ProcessCleanup.track(pb.start());
        activeProcesses.add(process);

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

        boolean withCamera = capturesCamera(mode);
        boolean withAudio = capturesMicrophone(mode);
        boolean withVideo = withCamera || includeScreenShare;

        long deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            // 1) 快速失败：设备打不开
            if (fatalError.get()) {
                String fatal = fatalLine.get();
                activeProcesses.remove(process);
                ProcessCleanup.terminateNow(process, 1500);
                cleanupFiles(videoFile, audioFile);
                if (busyRetry < 2 && isBusyError(fatal)) {
                    log(logSink, "[重试] 摄像头/麦克风可能仍被占用，清理残留采集进程后重试"
                            + "（第 " + (busyRetry + 1) + " 次）…");
                    if (AppConfig.isWindowsFfmpeg()) {
                        ProcessCleanup.sweepWindowsOrphans();
                    }
                    try {
                        Thread.sleep(350L * (busyRetry + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return tryStart(mode, title, videoFile, audioFile, audioFormat,
                            includeScreenShare, logSink, busyRetry + 1);
                }
                throw new IOException("设备不可用：" + fatal);
            }
            // 2) 进程已退出 → 失败
            if (!process.isAlive()) {
                int code = process.exitValue();
                activeProcesses.remove(process);
                ProcessCleanup.untrack(process);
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
                return new RecordingSession(title, videoFile, audioFile, mode,
                        includeScreenShare, process, cmd);
            }
            try {
                Thread.sleep(120);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                activeProcesses.remove(process);
                ProcessCleanup.terminateNow(process, 1500);
                throw new IOException("启动被中断", e);
            }
        }

        // 4) 超时仍无输出 → 清理并等待句柄释放后再抛失败，避免紧接着重试时设备仍被占用
        activeProcesses.remove(process);
        ProcessCleanup.terminateNow(process, 1500);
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
                || l.contains("could not find video device")
                || l.contains("could not enumerate audio")
                || l.contains("could not renderstream")
                || l.contains("could not run graph")
                || l.contains("could not open audio")
                || l.contains("could not open video")
                || l.contains("could not set audio options")
                || l.contains("could not set video options")
                || l.contains("cannot open video device")
                || l.contains("no such device")
                || l.contains("device or resource busy")
                || l.contains("already in use")
                || l.contains("unable to bindtoobject")
                || l.contains("error opening input file")
                || l.contains("invalid argument");
    }

    /** 是否是「设备被其它进程/上一次采集占用」这一类可重试错误。 */
    private boolean isBusyError(String message) {
        if (message == null) {
            return false;
        }
        String l = message.toLowerCase(java.util.Locale.ROOT);
        return l.contains("unable to bindtoobject")
                || l.contains("device or resource busy")
                || l.contains("already in use")
                || l.contains("device is in use")
                || l.contains("device busy")
                || l.contains("could not renderstream")
                || l.contains("could not run graph")
                || l.contains("error opening input")
                || l.contains("i/o error")
                || l.contains("未能打开设备")
                || l.contains("未产生任何数据");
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
     *   ffmpeg -f dshow -i video="cam":audio="mic" \
     *          -map 0:v -c:v libx264 -preset ultrafast -pix_fmt yuv420p -f mp4 out.mp4 \
     *          -map 0:a -c:a pcm_s16le -ar 16000 -ac 1 -f wav out.wav
     * </pre>
     */
    private List<String> buildCommand(CaptureMode mode, Path videoFile, Path audioFile,
                                      String audioFormat, boolean includeScreenShare)
            throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(AppConfig.ffmpegPath());
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("warning");
        cmd.add("-y"); // 覆盖同名文件

        boolean withCamera = capturesCamera(mode);
        boolean withAudio = capturesMicrophone(mode);
        boolean withVideo = withCamera || includeScreenShare;
        String cam = withCamera ? effectiveCameraDevice() : "";
        String mic = withAudio ? effectiveMicDevice() : "";
        boolean combinedWindowsAv = mode == CaptureMode.CAMERA_AND_MIC
                && withCamera && withAudio && AppConfig.isWindowsFfmpeg()
                && !cam.startsWith("lavfi:") && !mic.startsWith("lavfi:");
        int nextInputIndex = 0;
        int cameraInputIndex = -1;
        int audioInputIndex = -1;
        int screenInputIndex = -1;

        // ---------- 输入：Windows 将摄像头与麦克风放进同一 DirectShow graph ----------
        // 独立打开同一套 DirectShow 设备图可能导致其中一路报“设备被占用”。
        if (combinedWindowsAv) {
            cmd.add("-f");
            cmd.add("dshow");
            cmd.add("-rtbufsize");
            cmd.add("64M");
            cmd.add("-audio_buffer_size");
            cmd.add("50");
            cmd.add("-i");
            cmd.add("video=" + cam + ":audio=" + mic);
            cameraInputIndex = nextInputIndex;
            audioInputIndex = nextInputIndex++;
        } else {
            // 分开采集时先打开麦克风，避免摄像头驱动占用 DirectShow 资源后
            // 麦克风无法启动；输入索引记录下来供下方分别映射到 MP4/WAV。
            if (withAudio) {
                audioInputIndex = nextInputIndex;
                addAudioInput(cmd, mic, audioFormat);
                nextInputIndex++;
            }
            if (withCamera) {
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
                        cmd.add("-rtbufsize");
                        cmd.add("64M");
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
                cameraInputIndex = nextInputIndex++;
            }
        }

        if (includeScreenShare) {
            if (AppConfig.isWindowsFfmpeg()) {
                cmd.add("-f");
                cmd.add("gdigrab");
                cmd.add("-framerate");
                cmd.add("15");
                cmd.add("-i");
                cmd.add("desktop");
            } else {
                cmd.add("-f");
                cmd.add("x11grab");
                cmd.add("-framerate");
                cmd.add("15");
                cmd.add("-video_size");
                cmd.add(screenCaptureSize());
                cmd.add("-i");
                cmd.add(System.getenv().getOrDefault("DISPLAY", ":0.0"));
            }
            screenInputIndex = nextInputIndex;
        }

        // ---------- 输出 1：MP4 视频（带音轨，播放器可直接听到声音） ----------
        if (withVideo) {
            if (includeScreenShare) {
                cmd.add("-filter_complex");
                String screenInput = "[" + screenInputIndex + ":v]scale="
                        + "trunc(iw/2)*2:trunc(ih/2)*2";
                if (withCamera) {
                    cmd.add(screenInput + "[screen];[" + cameraInputIndex
                            + ":v]scale=320:-2[camera];[screen][camera]"
                            + "overlay=W-w-24:H-h-24[recorded]");
                } else {
                    cmd.add(screenInput + "[recorded]");
                }
                cmd.add("-map");
                cmd.add("[recorded]");
            } else {
                cmd.add("-map");
                cmd.add(cameraInputIndex + ":v");
            }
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

            // 音频：将增强后的麦克风流同步混入 MP4，避免录像成“哑片”
            if (withAudio) {
                cmd.add("-map");
                cmd.add(audioInputIndex + ":a");
                cmd.add("-af");
                cmd.add(AUDIO_ENHANCE_FILTER);
                cmd.add("-c:a");
                cmd.add("aac");
                cmd.add("-b:a");
                cmd.add("128k");
            }

            cmd.add("-movflags");
            cmd.add("+faststart");
            cmd.add("-flush_packets");
            cmd.add("1");
            cmd.add("-f");
            cmd.add("mp4");
            cmd.add(AppConfig.toFfmpegPath(videoFile));
        }

        // ---------- 输出 2：独立 16 kHz 单声道 WAV（保留独立音频文件并用于 Whisper 转写） ----------
        if (withAudio) {
            cmd.add("-map");
            cmd.add(audioInputIndex + ":a");
            cmd.add("-af");
            cmd.add(AUDIO_ENHANCE_FILTER);
            cmd.add("-c:a");
            cmd.add("pcm_s16le");
            cmd.add("-ar");
            cmd.add("16000");
            cmd.add("-ac");
            cmd.add("1");
            cmd.add("-flush_packets");
            cmd.add("1");
            cmd.add("-f");
            cmd.add("wav");
            cmd.add(AppConfig.toFfmpegPath(audioFile));
        }

        return cmd;
    }

    private void addAudioInput(List<String> cmd, String mic, String audioFormat) {
        if (mic.startsWith("lavfi:")) {
            cmd.add("-f");
            cmd.add("lavfi");
            cmd.add("-i");
            cmd.add(mic.substring("lavfi:".length()));
            return;
        }

        cmd.add("-f");
        cmd.add(audioFormat);
        if (AppConfig.isWindowsFfmpeg()) {
            cmd.add("-rtbufsize");
            cmd.add("16M");
            cmd.add("-audio_buffer_size");
            cmd.add("50");
        }
        cmd.add("-i");
        cmd.add(AppConfig.isWindowsFfmpeg() ? "audio=" + mic : mic);
    }

    private String screenCaptureSize() {
        String configured = System.getenv("ECHO_SCREEN_SIZE");
        if (configured != null && configured.matches("\\d+x\\d+")) {
            return configured;
        }
        try {
            java.awt.Dimension size = java.awt.Toolkit.getDefaultToolkit().getScreenSize();
            return size.width + "x" + size.height;
        } catch (RuntimeException e) {
            return "1280x720";
        }
    }

    private static boolean capturesCamera(CaptureMode mode) {
        return mode == CaptureMode.CAMERA_AND_MIC
                || mode == CaptureMode.CAMERA_AND_MIC_SEPARATE
                || mode == CaptureMode.CAMERA_ONLY;
    }

    private static boolean capturesMicrophone(CaptureMode mode) {
        return mode == CaptureMode.CAMERA_AND_MIC
                || mode == CaptureMode.CAMERA_AND_MIC_SEPARATE
                || mode == CaptureMode.MIC_ONLY;
    }

    /**
     * 停止录制：向 stdin 写 {@code q} 让 FFmpeg 正常收尾，超时则强制结束。
     *
     * @param session 录制会话
     * @return 实际生成文件的描述（可能只有 MP4 或只有 WAV）
     */
    public String stopRecording(RecordingSession session) {
        return stopRecording(session, GRACEFUL_STOP_TIMEOUT_SEC);
    }

    /**
     * 停止录制：向 stdin 写 {@code q} 让 FFmpeg 正常收尾，超时则强制结束。
     *
     * @param session                录制会话
     * @param gracefulTimeoutSeconds 优雅退出最长等待秒数
     * @return 实际生成文件的描述（可能只有 MP4 或只有 WAV）
     */
    public String stopRecording(RecordingSession session, int gracefulTimeoutSeconds) {
        if (session == null) {
            return "没有进行中的录制";
        }

        Process process = session.process;
        if (process != null) {
            if (process.isAlive()) {
                // 1) 写入 q 触发优雅退出（FFmpeg 会写完 MP4 moov / WAV header）。
                //    使用原子标记避免退出流程并发重复写入或提前关流。
                OutputStream stdin = process.getOutputStream();
                if (session.stopRequested.compareAndSet(false, true)) {
                    try {
                        stdin.write('q');
                        stdin.write('\n');
                        stdin.flush();
                    } catch (IOException e) {
                        System.err.println("[FfmpegService] 发送停止指令失败：" + e.getMessage());
                    }
                }

                // 2) 等待退出（优先优雅，超时才强杀并等待句柄释放）
                int waitSec = Math.max(1, gracefulTimeoutSeconds);
                try {
                    if (!process.waitFor(waitSec, TimeUnit.SECONDS)) {
                        System.err.println("[FfmpegService] 优雅停止超时，强制结束进程");
                        ProcessCleanup.terminate(process, 2000, 2000);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    ProcessCleanup.terminateNow(process, 1500);
                } finally {
                    activeProcesses.remove(process);
                    ProcessCleanup.untrack(process);
                }

                // 3) 进程退出后才关闭输入流
                if (!process.isAlive()) {
                    try {
                        stdin.close();
                    } catch (IOException ignored) {
                        // 进程已结束，关流失败无关紧要
                    }
                }
            } else {
                activeProcesses.remove(process);
                ProcessCleanup.untrack(process);
            }
        }

        // 4) Java Sound 兜底录音：停止并等待 WAV 头回填（最多 3 秒）
        if (session.audioRecorder != null) {
            try {
                session.audioRecorder.stop();
            } catch (Exception ignored) {
            }
        }

        // 5) FFmpeg 只录了无音轨视频而 WAV 有内容：尝试把音频混流进 MP4，
        //    让播放器能直接听到声音；失败不影响 WAV 与后续转写。
        if (session.audioRecorder != null && session.hasVideo() && session.hasAudio()) {
            muxAudioIntoVideo(session.videoPath, session.audioPath);
        }

        return session.summary();
    }

    /** 把 WAV 混流进 MP4（视频流直接拷贝，音频转 AAC）。失败仅清理临时文件。 */
    private void muxAudioIntoVideo(Path video, Path audio) {
        if (video == null || audio == null || !Files.exists(video) || !Files.exists(audio)) {
            return;
        }
        Path temp = video.resolveSibling(video.getFileName().toString()
                .replaceAll("\\.mp4$", "") + ".mux.mp4");
        Process p = null;
        try {
            List<String> cmd = List.of(
                    AppConfig.ffmpegPath(), "-hide_banner", "-loglevel", "error", "-y",
                    "-i", AppConfig.toFfmpegPath(video),
                    "-i", AppConfig.toFfmpegPath(audio),
                    "-map", "0:v:0", "-map", "1:a:0",
                    "-c:v", "copy",
                    "-af", AUDIO_ENHANCE_FILTER,
                    "-c:a", "aac", "-b:a", "128k",
                    "-shortest",
                    "-movflags", "+faststart",
                    AppConfig.toFfmpegPath(temp));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = ProcessCleanup.track(pb.start());
            p.getInputStream().readAllBytes();
            boolean finished = p.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                ProcessCleanup.terminateNow(p, 1500);
                Files.deleteIfExists(temp);
                return;
            }
            if (p.exitValue() == 0 && Files.exists(temp) && Files.size(temp) > 1024) {
                Files.move(temp, video, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.deleteIfExists(temp);
            }
        } catch (Exception e) {
            try {
                Files.deleteIfExists(temp);
            } catch (Exception ignored) {
            }
        } finally {
            if (p != null) {
                ProcessCleanup.untrack(p);
            }
        }
    }

    /**
     * 结束会议时的强制清理（不保证文件完整，仅兜底）。
     */
    public void abort(RecordingSession session) {
        if (session == null) {
            return;
        }
        if (session.process != null) {
            activeProcesses.remove(session.process);
            ProcessCleanup.terminateNow(session.process, 2000);
        }
        if (session.audioRecorder != null) {
            try {
                session.audioRecorder.stop();
            } catch (Exception ignored) {
            }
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
            String output = readCommandOutput(
                    List.of(AppConfig.ffmpegPath(), "-hide_banner", "-encoders"),
                    5,
                    "ffmpeg-encoders");
            if (output.contains("libx264")) {
                chosen = "libx264";
            }
        } catch (Exception e) {
            // 探测失败就用 mpeg4 兜底
        }
        // mpeg4 不支持 -preset/-tune/-tune zerolatency，需在命令里规避
        cachedVideoEncoder = chosen;
        return chosen;
    }

    /** 运行短时探测命令并在严格超时内收集输出，避免子进程挂起导致线程永久阻塞。 */
    private String readCommandOutput(List<String> cmd, int timeoutSeconds, String threadName)
            throws IOException {
        Process p = ProcessCleanup.track(new ProcessBuilder(cmd).redirectErrorStream(true).start());
        activeProcesses.add(p);
        StringBuilder out = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (out) {
                        out.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) {
            }
        }, threadName);
        reader.setDaemon(true);
        reader.start();

        try {
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                ProcessCleanup.terminateNow(p, 1500);
            }
            reader.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessCleanup.terminateNow(p, 1500);
        } finally {
            activeProcesses.remove(p);
            ProcessCleanup.untrack(p);
        }
        synchronized (out) {
            return out.toString();
        }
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

    /** WAV 电平检测结果，用于识别硬件静音/全零录音并反馈实际增益电平。 */
    public record WavLevel(double maxDb, double rmsDb, int maxAbsSample, long sampleCount) {
        public boolean isEffectivelySilent() {
            return sampleCount > 0 && maxAbsSample <= 16;
        }
    }

    /** 读取 16-bit PCM WAV 峰值与均方根电平；非 PCM WAV 返回 null。 */
    public static WavLevel inspectWavLevel(Path wavFile) {
        if (wavFile == null || !Files.isRegularFile(wavFile)) {
            return null;
        }
        try (var in = new java.io.BufferedInputStream(Files.newInputStream(wavFile))) {
            byte[] riff = in.readNBytes(12);
            if (riff.length < 12
                    || riff[0] != 'R' || riff[1] != 'I' || riff[2] != 'F' || riff[3] != 'F'
                    || riff[8] != 'W' || riff[9] != 'A' || riff[10] != 'V' || riff[11] != 'E') {
                return null;
            }
            int audioFormat = -1;
            int bitsPerSample = -1;
            int maxAbs = 0;
            double sumSq = 0.0;
            long samples = 0L;
            byte[] buf = new byte[8192];
            byte[] hdr = new byte[8];
            while (in.readNBytes(hdr, 0, 8) == 8) {
                String id = new String(hdr, 0, 4, StandardCharsets.US_ASCII);
                long chunkSize = Integer.toUnsignedLong(
                        (hdr[4] & 0xFF) | ((hdr[5] & 0xFF) << 8)
                                | ((hdr[6] & 0xFF) << 16) | ((hdr[7] & 0xFF) << 24));
                if ("fmt ".equals(id) && chunkSize >= 16) {
                    int readLen = (int) Math.min(chunkSize, buf.length);
                    if (in.readNBytes(buf, 0, readLen) < 16) {
                        return null;
                    }
                    audioFormat = (buf[0] & 0xFF) | ((buf[1] & 0xFF) << 8);
                    bitsPerSample = (buf[14] & 0xFF) | ((buf[15] & 0xFF) << 8);
                    skipFully(in, chunkSize - readLen);
                } else if ("data".equals(id)) {
                    if (audioFormat != 1 || bitsPerSample != 16) {
                        return null;
                    }
                    long remaining = chunkSize;
                    int carry = -1;
                    while (remaining > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                        if (n <= 0) {
                            break;
                        }
                        remaining -= n;
                        int idx = 0;
                        if (carry >= 0) {
                            int sample = (short) ((carry & 0xFF) | ((buf[0] & 0xFF) << 8));
                            int abs = sample == Short.MIN_VALUE ? 32768 : Math.abs(sample);
                            if (abs > maxAbs) {
                                maxAbs = abs;
                            }
                            double norm = sample / 32768.0;
                            sumSq += norm * norm;
                            samples++;
                            idx = 1;
                            carry = -1;
                        }
                        for (; idx + 1 < n; idx += 2) {
                            int sample = (short) ((buf[idx] & 0xFF) | ((buf[idx + 1] & 0xFF) << 8));
                            int abs = sample == Short.MIN_VALUE ? 32768 : Math.abs(sample);
                            if (abs > maxAbs) {
                                maxAbs = abs;
                            }
                            double norm = sample / 32768.0;
                            sumSq += norm * norm;
                            samples++;
                        }
                        if (idx < n) {
                            carry = buf[idx] & 0xFF;
                        }
                    }
                    break;
                } else {
                    skipFully(in, chunkSize);
                }
                if ((chunkSize & 1L) != 0L) {
                    in.read();
                }
            }
            if (samples == 0) {
                return null;
            }
            double peakNorm = maxAbs / 32768.0;
            double rmsNorm = Math.sqrt(sumSq / samples);
            double maxDb = maxAbs == 0 ? -91.0 : Math.max(-91.0, 20.0 * Math.log10(peakNorm));
            double rmsDb = rmsNorm <= 0.0 ? -91.0 : Math.max(-91.0, 20.0 * Math.log10(rmsNorm));
            return new WavLevel(maxDb, rmsDb, maxAbs, samples);
        } catch (IOException e) {
            return null;
        }
    }

    private static void skipFully(java.io.InputStream in, long bytes) throws IOException {
        long left = bytes;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    return;
                }
                left--;
            } else {
                left -= skipped;
            }
        }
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
