package com.meeting.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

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
     * <p>
     * 查找顺序：环境变量 {@code ECHO_FFMPEG} → 工作目录 / 项目根 / 上层目录里的
     * {@code tools/ffmpeg/ffmpeg.exe} → 系统 PATH 里的 {@code ffmpeg}。
     * <p>
     * 不能只按 {@code user.dir} 找 {@code tools/ffmpeg}：从 IDE 启动、或从别的目录启动时
     * 工作目录不是项目根，会掉到 PATH 兜底，然后报
     * {@code Cannot run program "ffmpeg": CreateProcess error=2}。
     */
    public static String ffmpegPath() {
        String configured = System.getenv("ECHO_FFMPEG");
        if (configured != null && !configured.isBlank()) {
            return asciiSafeExecutable(configured, "ffmpeg");
        }
        return resolveTool("ffmpeg");
    }

    /** ffprobe 路径，与 ffmpeg 同规则。 */
    public static String ffprobePath() {
        String configured = System.getenv("ECHO_FFPROBE");
        if (configured != null && !configured.isBlank()) {
            return asciiSafeExecutable(configured, "ffprobe");
        }
        return resolveTool("ffprobe");
    }

    /** 在候选根目录下找 {@code tools/ffmpeg/<name>[.exe]}；都没有则返回裸命令名（走 PATH）。 */
    private static String resolveTool(String baseName) {
        String exeName = isWindows() ? baseName + ".exe" : baseName;
        for (Path root : candidateRoots()) {
            Path candidate = root.resolve("tools").resolve("ffmpeg").resolve(exeName);
            if (Files.isExecutable(candidate)) {
                return asciiSafeExecutable(candidate.toString(), baseName);
            }
        }
        return baseName;
    }

    /**
     * 保证 FFmpeg 可执行文件路径只含 ASCII 字符。
     * <p>
     * Windows 新版摄像头隐私校验（含 DirectShow 绑定）对含中文等非 ASCII 字符的
     * 可执行文件路径会失败，表现为 FFmpeg 报
     * {@code Unable to BindToObject ... (E_ACCESSDENIED)}，看起来像“摄像头被占用”。
     * 项目位于中文目录（如 {@code D:\deepseekharness工作区\...}）时，
     * 这里自动把 ffmpeg/ffprobe 复制到用户本地英文目录再执行。
     *
     * @param path      原始可执行文件路径
     * @param baseName  ffmpeg / ffprobe（用于目标文件名）
     * @return 原路径（无需迁移或迁移失败）或迁移后的 ASCII 路径
     */
    private static final java.util.Map<String, String> ASCII_SAFE_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String asciiSafeExecutable(String path, String baseName) {
        if (!isWindows() || path == null || path.isBlank() || isAscii(path)) {
            return path;
        }
        String cached = ASCII_SAFE_CACHE.get(path);
        if (cached != null) {
            return cached;
        }
        try {
            Path src = Paths.get(path);
            if (!Files.isRegularFile(src)) {
                return path;
            }
            String base = System.getenv("LOCALAPPDATA");
            if (base == null || base.isBlank()) {
                base = System.getProperty("user.home", ".");
            }
            Path dir = Paths.get(base).resolve("EchoMeetingRoom").resolve("tools").resolve("ffmpeg");
            Files.createDirectories(dir);
            String fileName = src.getFileName().toString();
            Path dst = dir.resolve(fileName);
            if (!Files.isRegularFile(dst)
                    || Files.size(dst) != Files.size(src)
                    || Files.getLastModifiedTime(dst).toMillis() < Files.getLastModifiedTime(src).toMillis()) {
                Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            String result = dst.toString();
            ASCII_SAFE_CACHE.put(path, result);
            return result;
        } catch (Exception e) {
            return path;
        }
    }

    /** 字符串是否全为 ASCII 字符。 */
    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) {
                return false;
            }
        }
        return true;
    }

    /**
     * 候选项目根目录：当前工作目录往上 4 级 + class 文件所在目录往上 4 级。
     * <p>
     * IDE 里跑时 class 在 {@code target/classes}，往上两级正好是项目根。
     */
    private static List<Path> candidateRoots() {
        List<Path> seeds = new ArrayList<>();
        seeds.add(Paths.get("").toAbsolutePath());
        Path codeBase = codeBaseDir();
        if (codeBase != null) {
            seeds.add(codeBase);
        }

        LinkedHashSet<Path> roots = new LinkedHashSet<>();
        for (Path seed : seeds) {
            Path p = seed;
            for (int depth = 0; depth < 4 && p != null; depth++) {
                roots.add(p);
                p = p.getParent();
            }
        }
        return new ArrayList<>(roots);
    }

    /** 当前 class 所在目录（{@code target/classes}，或 jar 所在目录）；取不到返回 null。 */
    private static Path codeBaseDir() {
        try {
            java.net.URL url = AppConfig.class.getProtectionDomain().getCodeSource().getLocation();
            if (url == null) {
                return null;
            }
            Path p = Paths.get(url.toURI());
            return Files.isDirectory(p) ? p : p.getParent();
        } catch (Exception e) {
            return null;
        }
    }

    /* ==================== 原生程序路径 ==================== */

    /** 项目根目录（mvn javafx:run / 启动脚本运行时即当前工作目录）。 */
    public static Path projectRoot() {
        return Paths.get("").toAbsolutePath().normalize();
    }

    /**
     * 传给原生程序（whisper.cpp 等）的路径：能相对项目根就给相对路径。
     * <p>
     * whisper.cpp 的 Windows 构建拿到含中文的绝对路径会直接崩溃（0xC0000409：
     * 打完 “loading model from ...” 就无输出退出），改成相对路径即可正常推理；
     * 跨盘符等无法相对化的场景仍回退绝对路径。
     */
    public static String cliPath(Path path) {
        if (path == null) {
            return "";
        }
        Path abs = path.toAbsolutePath().normalize();
        try {
            Path rel = projectRoot().relativize(abs);
            if (!rel.isAbsolute() && !rel.startsWith("..")) {
                return rel.toString();
            }
        } catch (IllegalArgumentException ignored) {
            // 跨盘符无法相对化，退回绝对路径
        }
        return abs.toString();
    }

    /* ==================== 采集设备（摄像头 / 麦克风） ==================== */

    /**
     * 判断「实际执行采集的 FFmpeg」是否运行在 Windows 上。
     * <p>
     * 这是一个容易踩坑的点：原生 Windows 即使只通过 PATH 找到名为 {@code ffmpeg}
     * 的命令，也必须使用 dshow；在 WSL 里跑 Java（{@code os.name=Linux}），
     * 但把 {@code ECHO_FFMPEG} 指向 {@code /mnt/c/.../ffmpeg.exe} 时，
     * 真正采集设备的是 **Windows 侧的 dshow**，不是 Linux 的 v4l2。
     * 因此同时判断宿主系统和 ffmpeg 可执行文件路径。
     */
    public static boolean isWindowsFfmpeg() {
        String exe = ffmpegPath().toLowerCase();
        return isWindows() || exe.endsWith(".exe")
                || exe.contains("/mnt/c/") || exe.contains("\\windows\\");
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
        String win = wslPathToWindows(path);
        if (win != null) {
            return win;
        }

        // 兜底：\\wsl.localhost\<发行版>\<路径>（Windows 10 22H2 / 11 默认可用）
        String distro = env("WSL_DISTRO_NAME", "Ubuntu");
        String rel = absolute.replace('/', '\\');
        return "\\\\wsl.localhost\\" + distro + rel;
    }

    /**
     * 将 WSL 路径转换为 Windows 路径（带严格超时保护，防止子进程卡死）。
     *
     * @return Windows 路径；转换失败或超时返回 null
     */
    public static String wslPathToWindows(Path path) {
        if (path == null) {
            return null;
        }
        String absolute = path.toAbsolutePath().normalize().toString();
        Process p = null;
        try {
            p = new ProcessBuilder("wslpath", "-w", absolute)
                    .redirectErrorStream(true)
                    .start();
            final Process procRef = p;
            final StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (java.io.InputStream in = procRef.getInputStream()) {
                    out.append(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                } catch (java.io.IOException ignored) {
                }
            }, "wslpath-reader");
            reader.setDaemon(true);
            reader.start();

            if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            reader.join(500);
            String win = out.toString().trim();
            return (p.exitValue() == 0 && !win.isBlank()) ? win : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) {
                p.destroyForcibly();
            }
            return null;
        } catch (Exception e) {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
            return null;
        }
    }

    /* ==================== Whisper ==================== */

    /** 本地 Whisper 转写模式。 */
    public enum WhisperMode {
        /** 本地 whisper.cpp 可执行程序与 GGML 模型 */
        LOCAL,
        /** 关闭语音转写（只做录制） */
        OFF
    }

    /** 默认使用本地 whisper.cpp；仅支持 LOCAL 与 OFF（非法值一律回退 LOCAL）。 */
    public static WhisperMode whisperMode() {
        String raw = env("ECHO_WHISPER_MODE", "LOCAL").trim().toUpperCase();
        try {
            return WhisperMode.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return WhisperMode.LOCAL;
        }
    }

    public static boolean isWhisperLocal() {
        return whisperMode() == WhisperMode.LOCAL;
    }

    /** 默认使用多语言量化模型，运行时文件已被 .gitignore 排除。 */
    public static Path whisperModelPath() {
        return Paths.get(env("ECHO_WHISPER_MODEL",
                        "tools/whisper/models/ggml-base-q5_1.bin"))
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
        String configured = env("ECHO_WHISPER_BIN", defaultBin);
        if (isWindows() && !configured.toLowerCase().endsWith(".exe")) {
            Path configuredPath = Paths.get(configured);
            Path fileName = configuredPath.getFileName();
            if (fileName != null) {
                Path exeCandidate = configuredPath.resolveSibling(fileName + ".exe");
                return exeCandidate.toString();
            }
        }
        return configured;
    }

    /** 本地转写超时（秒）。长音频需要更久，默认 180 秒。 */
    public static int whisperTimeoutSeconds() {
        try {
            return Integer.parseInt(env("ECHO_WHISPER_TIMEOUT", "180"));
        } catch (NumberFormatException e) {
            return 180;
        }
    }

    /** 转写语言（如 zh / en）。为空则自动检测。 */
    public static String whisperLanguage() {
        return env("ECHO_WHISPER_LANGUAGE", "zh");
    }

    /* ==================== 其他 ==================== */

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 跨平台空输入重定向（/dev/null 或 NUL）；ProcessBuilder.Redirect.DISCARD 仅用于输出流。 */
    public static ProcessBuilder.Redirect nullInput() {
        return ProcessBuilder.Redirect.from(new java.io.File(isWindows() ? "NUL" : "/dev/null"));
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
