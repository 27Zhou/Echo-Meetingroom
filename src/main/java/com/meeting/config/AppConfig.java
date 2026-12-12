package com.meeting.config;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 全局配置中心（第一天：全部硬编码 + 环境变量覆盖，零配置框架）。
 * <p>
 * 团队约定：任何"地址、路径、开关"都只在这里出现一次，
 * 其他类一律通过本类的方法读取，禁止各自写死字符串。
 * <p>
 * 覆盖方式（不改代码即可切换环境）：
 * <pre>
 *   export ECHO_DB_URL="jdbc:mysql://192.168.1.10:3306/meeting_lite?..."
 *   export ECHO_DB_USER=root
 *   export ECHO_DB_PASSWORD=123456
 * </pre>
 */
public final class AppConfig {

    private AppConfig() {
        // 工具类，禁止实例化
    }

    /* ==================== 应用信息 ==================== */

    public static final String APP_NAME = "EchoMeetingRoom";
    public static final String APP_VERSION = "0.1.0";
    public static final String APP_SLOGAN = "轻量级智能会议与纪要系统";

    /* ==================== MySQL ==================== */

    private static final String DEFAULT_DB_URL =
            "jdbc:mysql://127.0.0.1:3306/meeting_lite"
                    + "?useUnicode=true"
                    + "&characterEncoding=UTF-8"
                    + "&serverTimezone=Asia/Shanghai"
                    + "&useSSL=false"
                    + "&allowPublicKeyRetrieval=true"
                    + "&connectTimeout=3000"
                    + "&socketTimeout=10000";

    private static final String DEFAULT_DB_USER = "root";
    private static final String DEFAULT_DB_PASSWORD = "123456";

    public static String dbUrl() {
        return env("ECHO_DB_URL", DEFAULT_DB_URL);
    }

    public static String dbUser() {
        return env("ECHO_DB_USER", DEFAULT_DB_USER);
    }

    public static String dbPassword() {
        return env("ECHO_DB_PASSWORD", DEFAULT_DB_PASSWORD);
    }

    /* ==================== 本地存储目录 ==================== */

    /** 项目根下的 data/ 目录（已被 .gitignore 排除，不提交大文件）。 */
    public static Path dataDir() {
        return Paths.get(env("ECHO_DATA_DIR", "data")).toAbsolutePath().normalize();
    }

    public static Path videoDir() {
        return dataDir().resolve("videos");
    }

    public static Path audioDir() {
        return dataDir().resolve("audio");
    }

    public static Path summaryDir() {
        return dataDir().resolve("summaries");
    }

    public static Path tempDir() {
        return dataDir().resolve("tmp");
    }

    /** 启动时确保运行期目录存在（失败不阻断启动，仅打印告警）。 */
    public static void ensureDataDirs() {
        for (Path dir : new Path[]{dataDir(), videoDir(), audioDir(), summaryDir(), tempDir()}) {
            try {
                java.nio.file.Files.createDirectories(dir);
            } catch (Exception e) {
                System.err.println("[AppConfig] 无法创建目录 " + dir + " : " + e.getMessage());
            }
        }
    }

    /* ==================== FFmpeg ==================== */

    /**
     * ffmpeg 可执行文件路径。
     * 优先使用 tools/ffmpeg 下的本地副本（便于离线答辩），否则走系统 PATH。
     */
    public static String ffmpegPath() {
        String configured = System.getenv("ECHO_FFMPEG");
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        Path bundled = Paths.get("tools", "ffmpeg", isWindows() ? "ffmpeg.exe" : "ffmpeg")
                .toAbsolutePath().normalize();
        return java.nio.file.Files.isExecutable(bundled) ? bundled.toString() : "ffmpeg";
    }

    /** ffprobe 路径，与 ffmpeg 同规则。 */
    public static String ffprobePath() {
        String configured = System.getenv("ECHO_FFPROBE");
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        Path bundled = Paths.get("tools", "ffmpeg", isWindows() ? "ffprobe.exe" : "ffprobe")
                .toAbsolutePath().normalize();
        return java.nio.file.Files.isExecutable(bundled) ? bundled.toString() : "ffprobe";
    }

    /* ==================== 采集设备（摄像头 / 麦克风） ==================== */

    /**
     * 判断「实际执行采集的 FFmpeg」是否运行在 Windows 上。
     * <p>
     * 这是一个容易踩坑的点：在 WSL 里跑 Java（{@code os.name=Linux}），
     * 但把 {@code ECHO_FFMPEG} 指向 {@code /mnt/c/.../ffmpeg.exe} 时，
     * 真正采集设备的是 **Windows 侧的 dshow**，不是 Linux 的 v4l2。
     * 因此不能只看 {@link #isWindows()}，必须还要看 ffmpeg 可执行文件本身。
     */
    public static boolean isWindowsFfmpeg() {
        String exe = ffmpegPath().toLowerCase();
        return exe.endsWith(".exe") || exe.contains("/mnt/c/") || exe.contains("\\windows\\");
    }

    /**
     * 视频采集后端格式。
     * <p>
     * Windows（含 WSL 调用 windows ffmpeg.exe）用 {@code dshow}；
     * Linux 原生用 {@code v4l2}；macOS 用 {@code avfoundation}。
     */
    public static String videoInputFormat() {
        if (isWindowsFfmpeg()) {
            return "dshow";
        }
        if (isMac()) {
            return "avfoundation";
        }
        return "v4l2";
    }

    /** 音频采集后端格式（Windows 与视频同为 dshow）。 */
    public static String audioInputFormat() {
        if (isWindowsFfmpeg()) {
            return "dshow";
        }
        if (isMac()) {
            return "avfoundation";
        }
        return "alsa";
    }

    /**
     * 摄像头设备名。
     * <p>
     * Windows 上必须是 {@code ffmpeg -list_devices true -f dshow -i dummy} 打印出的
     * 完整名称，例如 {@code "Integrated Camera"}；Linux 上是 {@code /dev/video0}。
     * <p>
     * 可用环境变量 {@code ECHO_CAMERA_DEVICE} 覆盖，无需改代码。
     */
    public static String cameraDevice() {
        String fallback;
        if (isWindowsFfmpeg()) {
            fallback = "Integrated Camera";
        } else if (isMac()) {
            fallback = "0";
        } else {
            fallback = "/dev/video0";
        }
        return env("ECHO_CAMERA_DEVICE", fallback);
    }

    /**
     * 麦克风设备名。
     * <p>
     * Windows 上同样是 {@code -list_devices} 打印出的名称，例如
     * {@code "Microphone (Realtek(R) Audio)"}；Linux 上是 {@code default} 或 {@code hw:0}。
     * <p>
     * 可用环境变量 {@code ECHO_MIC_DEVICE} 覆盖。
     * <p>
     * <b>重要</b>：如果把 {@code ECHO_MIC_DEVICE} 显式设为空字符串，
     * 表示「本机没有麦克风，请只录摄像头」，此时返回空串而不会回落到默认值。
     */
    public static String micDevice() {
        // 显式设置为空 → 明确表示无麦克风
        String explicit = System.getenv("ECHO_MIC_DEVICE");
        if (explicit != null && explicit.isBlank()) {
            return "";
        }

        String fallback;
        if (isWindowsFfmpeg()) {
            fallback = "Microphone (Realtek(R) Audio)";
        } else if (isMac()) {
            fallback = ":0";
        } else {
            fallback = "default";
        }
        return env("ECHO_MIC_DEVICE", fallback);
    }

    /** 是否配置了可用的摄像头设备名（未配置时会议录制自动降级为仅麦克风/桌面）。 */
    public static boolean hasCameraConfigured() {
        String cam = cameraDevice();
        return cam != null && !cam.isBlank();
    }

    /** 是否配置了可用的麦克风设备名。 */
    public static boolean hasMicConfigured() {
        String mic = micDevice();
        return mic != null && !mic.isBlank();
    }

    /**
     * 设备列举命令（排查设备名用）。
     * <p>
     * Windows: {@code ffmpeg -list_devices true -f dshow -i dummy}
     * <p>
     * 界面会把这条命令展示给用户，方便复制到终端里查找真实设备名。
     */
    public static String deviceListCommand() {
        if (isWindowsFfmpeg()) {
            return ffmpegPath() + " -list_devices true -f dshow -i dummy";
        }
        if (isMac()) {
            return ffmpegPath() + " -f avfoundation -list_devices true -i \"\"";
        }
        return ffmpegPath() + " -f v4l2 -list_formats all -i " + cameraDevice();
    }

    /** macOS 判断。 */
    public static boolean isMac() {
        return System.getProperty("os.name", "").toLowerCase().contains("mac");
    }

    /**
     * 判断当前是否处于「WSL 中调用 Windows ffmpeg」的跨系统场景。
     */
    public static boolean isCrossSystemFfmpeg() {
        return !isWindows() && isWindowsFfmpeg();
    }

    /**
     * 把本地（Linux/WSL）路径转换成 FFmpeg 可识别的路径。
     * <p>
     * 在 WSL 里调用 Windows 的 {@code ffmpeg.exe} 时，它不理解 {@code /home/zhou/...}
     * 这种 Linux 路径，必须换成 {@code C:\...} 或 {@code \\wsl.localhost\...}。
     * <p>
     * 策略：优先用 {@code wslpath} 转换（WSL 自带），失败则退回 {@code \\wsl$\...} 形式。
     * 原生 Windows 或原生 Linux 场景原样返回。
     */
    public static String toFfmpegPath(java.nio.file.Path path) {
        String absolute = path.toAbsolutePath().normalize().toString();

        // 原生 Windows：已经是 C:\... 形式
        if (isWindows()) {
            return absolute;
        }

        // 原生 Linux（ffmpeg 也是 Linux 版）：原样使用
        if (!isWindowsFfmpeg()) {
            return absolute;
        }

        // 跨系统：WSL 路径 → Windows 路径
        try {
            Process p = new ProcessBuilder("wslpath", "-w", absolute)
                    .redirectErrorStream(true)
                    .start();
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                String win = r.readLine();
                p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
                if (p.exitValue() == 0 && win != null && !win.isBlank()) {
                    return win.trim();
                }
            }
        } catch (Exception e) {
            // 继续走兜底方案
        }

        // 兜底：\\wsl.localhost\<发行版>\<路径>（Windows 10 22H2 / 11 默认可用）
        String distro = env("WSL_DISTRO_NAME", "Ubuntu");
        String rel = absolute.replace('/', '\\');
        return "\\\\wsl.localhost\\" + distro + rel;
    }

    /* ==================== Whisper ==================== */

    /** Whisper 运行模式。当前计划优先走 OpenAI 兼容 API，本地模型作为可选备用。 */
    public enum WhisperMode {
        /** 本地 whisper.cpp / faster-whisper 可执行程序（可选备用，需自行下载模型） */
        LOCAL,
        /** 远程 HTTP API（OpenAI 兼容接口）—— 本项目默认走这条 */
        API,
        /** 关闭语音转写（只做录制） */
        OFF
    }

    /**
     * 转写通道默认走 API：7 天工期下本地大模型（下载 / 编译 / 显存）风险过高。
     * 需要离线演示时用环境变量覆盖：ECHO_WHISPER_MODE=LOCAL
     */
    public static WhisperMode whisperMode() {
        String raw = env("ECHO_WHISPER_MODE", "API").trim().toUpperCase();
        try {
            return WhisperMode.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return WhisperMode.API;
        }
    }

    public static boolean isWhisperLocal() {
        return whisperMode() == WhisperMode.LOCAL;
    }

    public static boolean isWhisperApi() {
        return whisperMode() == WhisperMode.API;
    }

    /** 本地模型文件（如 models/ggml-medium.bin），已被 .gitignore 排除。 */
    public static Path whisperModelPath() {
        return Paths.get(env("ECHO_WHISPER_MODEL", "tools/whisper/models/ggml-base.bin"))
                .toAbsolutePath().normalize();
    }

    /**
     * whisper.cpp 可执行程序路径。
     * Windows 下必须带 .exe，否则 ProcessBuilder 报 "找不到文件"。
     */
    public static String whisperBinaryPath() {
        String defaultBin = isWindows()
                ? "tools\\whisper\\whisper-cli.exe"
                : "tools/whisper/whisper-cli";
        return env("ECHO_WHISPER_BIN", defaultBin);
    }

    /**
     * API 模式下的服务端地址。
     * <p>
     * 兼容误填基础路径的情况（如填 {@code https://api.openai.com/v1} 忘了拼
     * {@code /audio/transcriptions}），仅在路径以 {@code /v1} 结尾时自动补全。
     */
    public static String whisperApiUrl() {
        String raw = env("ECHO_WHISPER_API_URL", "https://api.openai.com/v1/audio/transcriptions").trim();
        if (raw.endsWith("/v1")) {
            return raw + "/audio/transcriptions";
        }
        if (raw.endsWith("/v1/")) {
            return raw + "audio/transcriptions";
        }
        return raw;
    }

    public static String whisperApiKey() {
        return env("ECHO_WHISPER_API_KEY", "");
    }

    public static String whisperApiModel() {
        return env("ECHO_WHISPER_API_MODEL", "whisper-1");
    }

    /**
     * 是否要求服务端返回 {@code verbose_json}（带 segment 时间戳）。
     * <p>
     * OpenAI 官方与多数兼容服务支持；若某服务不支持会导致 400，可设
     * {@code ECHO_WHISPER_VERBOSE=false} 退回纯文本模式。
     */
    public static boolean whisperApiVerbose() {
        return !"false".equalsIgnoreCase(env("ECHO_WHISPER_VERBOSE", "true"));
    }

    /** 转写请求超时（秒）。长音频需要更久，默认 180 秒。 */
    public static int whisperApiTimeoutSeconds() {
        try {
            return Integer.parseInt(env("ECHO_WHISPER_TIMEOUT", "180"));
        } catch (NumberFormatException e) {
            return 180;
        }
    }

    /**
     * 转写提示词（prompt）。可用于引导专有名词、标点风格，多数兼容服务支持。
     * 为空则不发送该字段。
     */
    public static String whisperApiPrompt() {
        return env("ECHO_WHISPER_PROMPT", "");
    }

    /** 转写语言（如 zh / en）。为空则自动检测。 */
    public static String whisperApiLanguage() {
        return env("ECHO_WHISPER_LANGUAGE", "zh");
    }

    /**
     * API 配置是否完整可用（地址与密钥都存在）。
     * <p>
     * 允许「任意 OpenAI 兼容服务」：只要实现了
     * {@code POST {base}/audio/transcriptions}（multipart/form-data，
     * 字段 file + model），就能直接用，无需改代码。
     * <p>
     * 常见可用服务：
     * <ul>
     *   <li>OpenAI 官方：https://api.openai.com/v1/audio/transcriptions</li>
     *   <li>Groq：https://api.groq.com/openai/v1/audio/transcriptions（model=whisper-large-v3）</li>
     *   <li>DeepInfra：https://api.deepinfra.com/v1/openai/audio/transcriptions</li>
     *   <li>本地 Ollama / vLLM / faster-whisper-server：http://127.0.0.1:PORT/v1/audio/transcriptions</li>
     * </ul>
     */
    public static boolean isWhisperApiConfigured() {
        String url = whisperApiUrl();
        String key = whisperApiKey();
        return url != null && !url.isBlank() && key != null && !key.isBlank();
    }

    /**
     * 转写 API 的展示名（用于界面提示，不带密钥信息）。
     */
    public static String whisperApiDisplayName() {
        String url = whisperApiUrl();
        if (url.contains("openai.com")) {
            return "OpenAI 官方";
        }
        if (url.contains("groq.com")) {
            return "Groq";
        }
        if (url.contains("deepinfra.com")) {
            return "DeepInfra";
        }
        if (url.contains("127.0.0.1") || url.contains("localhost")) {
            return "本地 OpenAI 兼容服务";
        }
        try {
            java.net.URI uri = java.net.URI.create(url);
            return uri.getHost() == null ? "自定义 OpenAI 兼容服务" : uri.getHost();
        } catch (Exception e) {
            return "自定义 OpenAI 兼容服务";
        }
    }

    /* ==================== 其他 ==================== */

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
