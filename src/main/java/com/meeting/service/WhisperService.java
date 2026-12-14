package com.meeting.service;

import com.meeting.config.AppConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 语音转写服务：仅使用本地 {@code whisper.cpp}（{@code tools/whisper/whisper-cli}）和 GGML Whisper 模型。
 * <p>
 * 可通过环境变量 {@code ECHO_WHISPER_MODE=OFF} 关闭转写，默认 {@code LOCAL}。
 */
public class WhisperService {

    /** 正在运行中的本地子进程（whisper-cli / ffmpeg 抽音轨），用于关窗时兜底强杀。 */
    private final Set<Process> activeProcesses = ConcurrentHashMap.newKeySet();

    /** 立即终止所有运行中的本地转写/抽音轨子进程。 */
    public void abortActiveProcesses() {
        for (Process p : java.util.List.copyOf(activeProcesses)) {
            activeProcesses.remove(p);
            ProcessCleanup.terminateNow(p, 1500);
        }
    }

    /** 转写结果。 */
    public static final class Transcript {
        private final String text;
        private final String rawJson;
        private final String provider;
        private final long elapsedMs;
        private final List<Segment> segments;

        public Transcript(String text, String rawJson, String provider,
                          long elapsedMs, List<Segment> segments) {
            this.text = text;
            this.rawJson = rawJson;
            this.provider = provider;
            this.elapsedMs = elapsedMs;
            this.segments = segments;
        }

        /** 纯文本（无时间戳）。 */
        public String getText() {
            return text;
        }

        /** 本地 whisper.cpp 生成的原始 JSON。 */
        public String getRawJson() {
            return rawJson;
        }

        public String getProvider() {
            return provider;
        }

        public long getElapsedMs() {
            return elapsedMs;
        }

        public List<Segment> getSegments() {
            return segments;
        }

        public boolean hasSegments() {
            return segments != null && !segments.isEmpty();
        }

        /** 带时间戳的 Markdown 文本（用于存入 summary_text）。 */
        public String toMarkdown() {
            StringBuilder sb = new StringBuilder();
            sb.append("## 会议转写文本\n\n");
            sb.append("- 转写服务：").append(provider).append('\n');
            sb.append("- 耗时：").append(String.format("%.1f", elapsedMs / 1000.0)).append(" 秒\n");
            if (hasSegments()) {
                sb.append("- 时间戳：有\n\n");
                sb.append("| 时间 | 内容 |\n| --- | --- |\n");
                for (Segment s : segments) {
                    sb.append("| ").append(formatTs(s.startSeconds))
                            .append(" | ").append(escapeCell(s.text)).append(" |\n");
                }
            } else {
                sb.append("- 时间戳：无（模型未返回片段信息）\n\n");
                sb.append("```text\n").append(text).append("\n```\n");
            }
            return sb.toString();
        }

        private static String escapeCell(String s) {
            return s == null ? "" : s.replace("|", "\\|").replace("\n", " ").trim();
        }

        private static String formatTs(double seconds) {
            int total = (int) Math.round(seconds);
            return String.format("%02d:%02d", total / 60, total % 60);
        }
    }

    /** 单个转写片段（带起止时间）。 */
    public static final class Segment {
        private final double startSeconds;
        private final double endSeconds;
        private final String text;

        public Segment(double startSeconds, double endSeconds, String text) {
            this.startSeconds = startSeconds;
            this.endSeconds = endSeconds;
            this.text = text;
        }

        public double getStartSeconds() {
            return startSeconds;
        }

        public double getEndSeconds() {
            return endSeconds;
        }

        public String getText() {
            return text;
        }
    }

    /* ==================== 对外入口 ==================== */

    /**
     * 使用本地 whisper.cpp 转写音频或视频文件。
     *
     * @param audioFile 音频或视频文件（推荐 16 kHz 单声道 WAV）
     * @param logSink   日志回调，可为 null
     * @return 转写结果
     * @throws IOException 转写失败（本地程序、模型或音频错误）
     */
    public Transcript transcribe(Path audioFile, Consumer<String> logSink) throws IOException {
        if (audioFile == null || !Files.exists(audioFile)) {
            throw new IOException("音频文件不存在：" + audioFile);
        }
        long size = Files.size(audioFile);
        if (size == 0) {
            throw new IOException("音频文件为空，无法转写：" + audioFile.getFileName());
        }

        AppConfig.WhisperMode mode = AppConfig.whisperMode();
        log(logSink, "[Whisper] 模式=" + mode
                + "，文件=" + audioFile.getFileName() + "（" + formatSize(size) + "）");

        if (mode == AppConfig.WhisperMode.OFF) {
            throw new IOException("转写功能已关闭（ECHO_WHISPER_MODE=OFF）。");
        }
        Transcript transcript = transcribeByLocal(audioFile, logSink);
        if (transcript.getText() == null || transcript.getText().isBlank()) {
            throw new IOException("Whisper 没有识别出语音内容。请确认录音中有清晰人声，"
                    + "并检查麦克风输入和转写语言设置。");
        }
        return transcript;
    }

    /** 检查当前配置是否可用于转写，返回 null 表示可用，否则返回原因。 */
    public String checkAvailability() {
        switch (AppConfig.whisperMode()) {
            case OFF:
                return "转写功能已关闭（ECHO_WHISPER_MODE=OFF）";
            case LOCAL: {
                Path binary = Path.of(AppConfig.whisperBinaryPath());
                if (!Files.isRegularFile(binary)
                        || (!AppConfig.isWindows() && !Files.isExecutable(binary))) {
                    return "未找到本地 whisper 可执行文件：" + binary.toAbsolutePath().normalize()
                            + (AppConfig.isWindows()
                                    ? "\n请运行 setup-whisper.ps1 安装 whisper-cli.exe。"
                                    : "\n请运行 ./setup-whisper.sh 安装 whisper-cli 并确认具有可执行权限。");
                }
                if (!Files.isRegularFile(AppConfig.whisperModelPath())) {
                    return "未找到本地模型文件：" + AppConfig.whisperModelPath()
                            + (AppConfig.isWindows()
                                    ? "\n请运行 setup-whisper.ps1 安装程序和模型。"
                                    : "\n请运行 ./setup-whisper.sh 安装程序和模型。");
                }
                return null;
            }
            default:
                return "未知的转写模式";
        }
    }

    /* ==================== 本地 whisper.cpp ==================== */

    private Transcript transcribeByLocal(Path audioFile, Consumer<String> logSink)
            throws IOException {
        String localError = checkAvailability();
        if (localError != null) {
            throw new IOException(localError);
        }
        String bin = AppConfig.whisperBinaryPath();
        Path model = AppConfig.whisperModelPath();

        Path outBase = AppConfig.tempDir().resolve(
                "whisper_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        Files.createDirectories(outBase.getParent());

        Path extractedWav = null;
        Path inputAudio = audioFile;
        if (!isDirectlySupportedAudio(audioFile)) {
            extractedWav = extractWavFromMedia(audioFile, logSink);
            inputAudio = extractedWav;
        }

        FfmpegService.WavLevel level = FfmpegService.inspectWavLevel(inputAudio);
        if (level != null && level.isEffectivelySilent()) {
            if (extractedWav != null) {
                try {
                    Files.deleteIfExists(extractedWav);
                } catch (IOException ignored) {
                }
            }
            throw new IOException(String.format(
                    "检测到音频几乎完全静音（峰值 %.1f dB），未检测到有效人声，已跳过转写（避免产生重复幻觉文本）。\n"
                    + "请检查 Windows 麦克风权限、机身静音开关（如 Fn+F4）或录入音量后重试。",
                    level.maxDb()));
        }

        Process p = null;
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(bin);
            cmd.add("-m"); cmd.add(AppConfig.cliPath(model));
            cmd.add("-f"); cmd.add(AppConfig.cliPath(inputAudio));
            cmd.add("-oj");                       // 输出 JSON（含时间戳）
            cmd.add("-of"); cmd.add(AppConfig.cliPath(outBase));
            cmd.add("-l"); cmd.add(orAuto(AppConfig.whisperLanguage()).toLowerCase());
            cmd.add("-np");                       // 静默额外打印，只产出 JSON 文件

            log(logSink, "[Whisper] 本地执行：" + String.join(" ", cmd));
            long start = System.currentTimeMillis();

            ProcessBuilder pb = new ProcessBuilder(cmd);
            // 固定工作目录为项目根：命令行里给的是相对路径（见 AppConfig.cliPath），
            // 中文绝对路径会让 whisper.cpp 崩溃。
            pb.directory(AppConfig.projectRoot().toFile());
            pb.redirectInput(AppConfig.nullInput());
            pb.redirectErrorStream(true);
            try {
                p = ProcessCleanup.track(pb.start());
            } catch (IOException e) {
                throw new IOException("启动本地 whisper 失败：" + e.getMessage());
            }
            activeProcesses.add(p);

            final Process procRef = p;
            StringBuilder console = new StringBuilder();
            Thread outputReader = new Thread(() -> drainOutput(procRef, console, logSink),
                    "whisper-output-reader");
            outputReader.setDaemon(true);
            outputReader.start();

            int exit;
            try {
                if (!p.waitFor(AppConfig.whisperTimeoutSeconds(), TimeUnit.SECONDS)) {
                    ProcessCleanup.terminateNow(p, 1500);
                    outputReader.join(1000);
                    throw new IOException("本地转写超时。"
                            + outputDetails(console));
                }
                exit = p.exitValue();
                outputReader.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ProcessCleanup.terminateNow(p, 1500);
                outputReader.interrupt();
                throw new IOException("本地转写被中断。");
            }

            Path jsonFile = Path.of(outBase.toString() + ".json");
            if (exit != 0 || !Files.exists(jsonFile)) {
                throw new IOException("本地 whisper 执行失败（exit=" + exit + "）。\n"
                        + truncate(outputDetails(console), 800));
            }

            String json = Files.readString(jsonFile, StandardCharsets.UTF_8);
            long elapsed = System.currentTimeMillis() - start;
            Transcript t = parseLocalJson(json, elapsed);
            try {
                Files.deleteIfExists(jsonFile);
            } catch (IOException ignored) {
            }
            log(logSink, "[Whisper] 本地转写完成，耗时 "
                    + String.format("%.1f", elapsed / 1000.0) + " 秒");
            return t;
        } finally {
            if (p != null) {
                activeProcesses.remove(p);
                ProcessCleanup.untrack(p);
            }
            if (extractedWav != null) {
                try {
                    Files.deleteIfExists(extractedWav);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private boolean isDirectlySupportedAudio(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".wav") || name.endsWith(".mp3")
                || name.endsWith(".flac") || name.endsWith(".ogg");
    }

    /** 使用 FFmpeg 从视频等媒体文件中抽取 16 kHz 单声道 WAV，供 whisper-cli 转写。 */
    private Path extractWavFromMedia(Path mediaFile, Consumer<String> logSink) throws IOException {
        Path tempWav = AppConfig.tempDir().resolve(
                "whisper_in_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + ".wav");
        Files.createDirectories(tempWav.getParent());

        List<String> cmd = List.of(
                AppConfig.ffmpegPath(),
                "-hide_banner", "-loglevel", "error", "-y",
                "-i", AppConfig.toFfmpegPath(mediaFile),
                "-vn", "-acodec", "pcm_s16le", "-ar", "16000", "-ac", "1",
                AppConfig.toFfmpegPath(tempWav)
        );
        log(logSink, "[Whisper] 正在从媒体文件提取音轨：" + mediaFile.getFileName());

        Process p = null;
        try {
            try {
                p = ProcessCleanup.track(new ProcessBuilder(cmd)
                        .redirectInput(AppConfig.nullInput())
                        .redirectErrorStream(true)
                        .start());
            } catch (IOException e) {
                throw new IOException("无法调用 FFmpeg 提取视频音轨：" + e.getMessage());
            }
            activeProcesses.add(p);

            final Process procRef = p;
            StringBuilder ffmpegOut = new StringBuilder();
            Thread reader = new Thread(() -> drainOutput(procRef, ffmpegOut, logSink), "whisper-ffmpeg-extract");
            reader.setDaemon(true);
            reader.start();

            int exit;
            try {
                if (!p.waitFor(60, TimeUnit.SECONDS)) {
                    ProcessCleanup.terminateNow(p, 1500);
                    reader.join(1000);
                    Files.deleteIfExists(tempWav);
                    throw new IOException("从视频提取音轨超时。");
                }
                exit = p.exitValue();
                reader.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ProcessCleanup.terminateNow(p, 1500);
                try {
                    Files.deleteIfExists(tempWav);
                } catch (IOException ignored) {
                }
                throw new IOException("提取视频音轨被中断。");
            }

            String details = outputDetails(ffmpegOut);
            if (exit != 0 || !Files.exists(tempWav) || Files.size(tempWav) <= 44) {
                try {
                    Files.deleteIfExists(tempWav);
                } catch (IOException ignored) {
                }
                if (details.toLowerCase(Locale.ROOT).contains("does not contain any stream")
                        || details.toLowerCase(Locale.ROOT).contains("no audio")) {
                    throw new IOException("该视频文件不包含音轨（仅视频），无法进行语音转写。");
                }
                throw new IOException("无法从该文件提取音频用于转写" + (details.isEmpty() ? "。" : "：" + details));
            }
            return tempWav;
        } finally {
            if (p != null) {
                activeProcesses.remove(p);
                ProcessCleanup.untrack(p);
            }
        }
    }

    private void drainOutput(Process process, StringBuilder console,
                             Consumer<String> logSink) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (console) {
                    if (console.length() < 64 * 1024) {
                        console.append(line).append('\n');
                    }
                }
            }
        } catch (IOException e) {
            log(logSink, "[Whisper] 读取转写进程输出失败：" + e.getMessage());
        }
    }

    private String outputDetails(StringBuilder console) {
        synchronized (console) {
            String output = console.toString().trim();
            return output.isEmpty() ? "" : "\n\n" + truncate(output, 800);
        }
    }

    /**
     * 解析 whisper.cpp 的 JSON（结构：{@code transcription:[{timestamps:{from,to},text}]}）。
     */
    private Transcript parseLocalJson(String json, long elapsedMs) throws IOException {
        List<Segment> segments = new ArrayList<>();

        int scanStart = json.indexOf("\"transcription\"");
        if (scanStart >= 0) {
            int arrOpen = json.indexOf('[', scanStart);
            scanStart = arrOpen >= 0 ? arrOpen + 1 : scanStart;
        } else {
            scanStart = 0;
        }

        int cursor = scanStart;
        while (cursor < json.length()) {
            int open = json.indexOf('{', cursor);
            if (open < 0) {
                break;
            }
            int close = findMatchingBracket(json, open);
            if (close < 0) {
                break;
            }
            String obj = json.substring(open, close + 1);
            cursor = close + 1;

            String text = extractJsonString(obj, "text");
            if (text == null || text.isBlank()) {
                continue;
            }
            Double start = parseLocalTime(obj, "from");
            Double end = parseLocalTime(obj, "to");
            segments.add(new Segment(start == null ? 0 : start,
                    end == null ? 0 : end, text.trim()));
        }

        StringBuilder sb = new StringBuilder();
        for (Segment s : segments) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(s.getText());
        }

        return new Transcript(sb.toString().trim(), json, "本地 whisper.cpp", elapsedMs, segments);
    }

    private Double parseLocalTime(String obj, String field) {
        Pattern strPat = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*\"([0-9:,.]+)\"");
        Matcher sm = strPat.matcher(obj);
        if (sm.find()) {
            return parseTimestamp(sm.group(1));
        }
        Pattern numPat = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*(-?[0-9]+)");
        Matcher nm = numPat.matcher(obj);
        if (nm.find()) {
            try {
                return Long.parseLong(nm.group(1)) / 1000.0;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private Double parseTimestamp(String ts) {
        if (ts == null || ts.isBlank()) {
            return null;
        }
        String s = ts.trim().replace(',', '.');
        String[] parts = s.split(":");
        try {
            if (parts.length == 3) {
                double h = Double.parseDouble(parts[0]);
                double m = Double.parseDouble(parts[1]);
                double sec = Double.parseDouble(parts[2]);
                return h * 3600 + m * 60 + sec;
            }
            if (parts.length == 2) {
                double m = Double.parseDouble(parts[0]);
                double sec = Double.parseDouble(parts[1]);
                return m * 60 + sec;
            }
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String extractJsonString(String json, String field) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher m = p.matcher(json);
        if (m.find()) {
            return unescapeJson(m.group(1));
        }
        return null;
    }

    private int findMatchingBracket(String s, int openIdx) {
        char open = s.charAt(openIdx);
        char close = open == '[' ? ']' : '}';
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private String unescapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'u' -> {
                        if (i + 4 < s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException e) {
                                sb.append("\\u");
                            }
                        } else {
                            sb.append("\\u");
                        }
                    }
                    default -> sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /* ==================== 小工具 ==================== */

    private String orAuto(String v) {
        return (v == null || v.isBlank()) ? "auto" : v;
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private void log(Consumer<String> sink, String msg) {
        if (sink != null) {
            sink.accept(msg);
        } else {
            System.out.println(msg);
        }
    }
}
