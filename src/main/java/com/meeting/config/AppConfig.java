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

    /* ==================== Whisper ==================== */

    /** Whisper 运行模式。第一天只做开关占位，第 3 天起接入。 */
    public enum WhisperMode {
        /** 本地 whisper.cpp / faster-whisper 可执行程序 */
        LOCAL,
        /** 远程 HTTP API（OpenAI 兼容接口） */
        API,
        /** 关闭语音转写（只做录制） */
        OFF
    }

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

    /** 本地模型文件（如 models/ggml-medium.bin），已被 .gitignore 排除。 */
    public static Path whisperModelPath() {
        return Paths.get(env("ECHO_WHISPER_MODEL", "tools/whisper/models/ggml-base.bin"))
                .toAbsolutePath().normalize();
    }

    /** whisper.cpp 可执行程序路径。 */
    public static String whisperBinaryPath() {
        return env("ECHO_WHISPER_BIN", "tools/whisper/whisper-cli");
    }

    /** API 模式下的服务端地址与密钥。 */
    public static String whisperApiUrl() {
        return env("ECHO_WHISPER_API_URL", "https://api.openai.com/v1/audio/transcriptions");
    }

    public static String whisperApiKey() {
        return env("ECHO_WHISPER_API_KEY", "");
    }

    public static String whisperApiModel() {
        return env("ECHO_WHISPER_API_MODEL", "whisper-1");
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
