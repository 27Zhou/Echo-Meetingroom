package com.meeting.service;

import com.meeting.config.AppConfig;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 语音转写服务：支持「任意 OpenAI 兼容 API」与「本地 whisper.cpp」两种通道。
 *
 * <h3>一、OpenAI 兼容 API（默认，推荐）</h3>
 * 只要服务端实现了标准 OpenAI 端点即可直接使用，**无需改代码**：
 * <pre>
 *   POST {ECHO_WHISPER_API_URL}
 *   Content-Type: multipart/form-data
 *   Authorization: Bearer {ECHO_WHISPER_API_KEY}
 *   fields: file(音频), model, language, response_format
 * </pre>
 * 已验证/常见可用的服务：
 * <table border="1">
 *   <tr><th>服务</th><th>ECHO_WHISPER_API_URL</th><th>ECHO_WHISPER_API_MODEL</th></tr>
 *   <tr><td>OpenAI 官方</td><td>https://api.openai.com/v1/audio/transcriptions</td><td>whisper-1</td></tr>
 *   <tr><td>Groq</td><td>https://api.groq.com/openai/v1/audio/transcriptions</td><td>whisper-large-v3</td></tr>
 *   <tr><td>DeepInfra</td><td>https://api.deepinfra.com/v1/openai/audio/transcriptions</td><td>openai/whisper-large-v3</td></tr>
 *   <tr><td>硅基流动</td><td>https://api.siliconflow.cn/v1/audio/transcriptions</td><td>FunAudioLLM/SenseVoiceSmall</td></tr>
 *   <tr><td>本地 Ollama / vLLM</td><td>http://127.0.0.1:8000/v1/audio/transcriptions</td><td>whisper-1（服务端自定）</td></tr>
 * </table>
 * <p>
 * ⚠️ 注意：这是**音频转写**接口，不是聊天补全接口。
 * DeepSeek / 通义千问的 chat/completions 不支持音频，不能直接用作转写服务。
 *
 * <h3>二、本地 whisper.cpp（可选，离线演示用）</h3>
 * 需自行下载模型与可执行文件到 {@code tools/whisper/}，通过
 * {@code ECHO_WHISPER_MODE=LOCAL} 启用。
 *
 * <h3>三、第三方依赖</h3>
 * 零依赖：HTTP 用 JDK 自带 {@link HttpURLConnection}，multipart 手工拼装。
 */
public class WhisperService {

    /** 单次请求允许的最大音频文件（字节）。默认 25 MB，与 OpenAI 官方一致。 */
    private static final long MAX_AUDIO_BYTES = 25L * 1024 * 1024;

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

        /** 服务端原始响应（verbose_json 时是完整 JSON）。 */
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
                sb.append("- 时间戳：无（服务端未返回 segment）\n\n");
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
     * 转写音频文件。按 {@link AppConfig#whisperMode()} 自动选择通道。
     *
     * @param audioFile 音频文件（推荐 16 kHz 单声道 WAV）
     * @param logSink   日志回调，可为 null
     * @return 转写结果
     * @throws IOException 转写失败（网络、鉴权、格式、服务端错误）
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

        switch (mode) {
            case API:
                return transcribeByApi(audioFile, logSink);
            case LOCAL:
                return transcribeByLocal(audioFile, logSink);
            case OFF:
            default:
                throw new IOException("转写功能已关闭（ECHO_WHISPER_MODE=OFF）。"
                        + "设为 API 或 LOCAL 后重试。");
        }
    }

    /** 检查当前配置是否可用于转写，返回 null 表示可用，否则返回原因。 */
    public String checkAvailability() {
        switch (AppConfig.whisperMode()) {
            case OFF:
                return "转写功能已关闭（ECHO_WHISPER_MODE=OFF）";
            case API:
                if (!AppConfig.isWhisperApiConfigured()) {
                    return "未配置 OpenAI 兼容 API 密钥。\n"
                            + "请设置环境变量 ECHO_WHISPER_API_KEY（以及可选的 "
                            + "ECHO_WHISPER_API_URL / ECHO_WHISPER_API_MODEL）。";
                }
                return null;
            case LOCAL:
                if (!Files.isExecutable(Path.of(AppConfig.whisperBinaryPath()))) {
                    return "未找到本地 whisper 可执行文件：" + AppConfig.whisperBinaryPath();
                }
                if (!Files.exists(AppConfig.whisperModelPath())) {
                    return "未找到本地模型文件：" + AppConfig.whisperModelPath();
                }
                return null;
            default:
                return "未知的转写模式";
        }
    }

    /* ==================== OpenAI 兼容 API ==================== */

    private Transcript transcribeByApi(Path audioFile, Consumer<String> logSink)
            throws IOException {
        if (!AppConfig.isWhisperApiConfigured()) {
            throw new IOException("未配置 API 密钥。请设置环境变量 ECHO_WHISPER_API_KEY。\n"
                    + "任何 OpenAI 兼容服务都可以，例如：\n"
                    + "  OpenAI 官方  ECHO_WHISPER_API_URL=https://api.openai.com/v1/audio/transcriptions\n"
                    + "  Groq        ECHO_WHISPER_API_URL=https://api.groq.com/openai/v1/audio/transcriptions\n"
                    + "  本地 vLLM   ECHO_WHISPER_API_URL=http://127.0.0.1:8000/v1/audio/transcriptions");
        }

        long fileSize = Files.size(audioFile);
        if (fileSize > MAX_AUDIO_BYTES) {
            throw new IOException("音频文件过大（" + formatSize(fileSize) + "），"
                    + "超过单次请求上限 " + formatSize(MAX_AUDIO_BYTES)
                    + "。请先裁剪或分段转写。");
        }

        boolean verbose = AppConfig.whisperApiVerbose();
        log(logSink, "[Whisper] model=" + AppConfig.whisperApiModel()
                + "，language=" + orAuto(AppConfig.whisperApiLanguage())
                + "，verbose=" + verbose);

        try {
            return doApiRequest(audioFile, verbose, logSink);
        } catch (HttpStatusException e) {
            // 部分 OpenAI 兼容服务不支持 verbose_json / timestamp_granularities[]，
            // 会直接返回 400 / 422。此时自动退回纯 json 再试一次。
            boolean degradable = verbose && (e.status == 400 || e.status == 422);
            if (!degradable) {
                throw new IOException(explainHttpError(e.status, e.body), e);
            }
            log(logSink, "[Whisper] 服务端不支持时间戳参数（HTTP " + e.status
                    + "），自动降级为 response_format=json 重试…");
            try {
                return doApiRequest(audioFile, false, logSink);
            } catch (HttpStatusException e2) {
                throw new IOException(explainHttpError(e2.status, e2.body)
                        + "\n\n（已自动尝试降级为 json 格式，仍失败。）", e2);
            }
        }
    }

    /** 携带 HTTP 状态码的异常，便于上层判断是否可降级重试。 */
    private static final class HttpStatusException extends IOException {
        private final int status;
        private final String body;

        HttpStatusException(int status, String body) {
            super("HTTP " + status);
            this.status = status;
            this.body = body;
        }
    }

    /**
     * 执行一次实际的转写请求。
     *
     * @param verbose true = verbose_json + 时间戳；false = 纯 json
     */
    private Transcript doApiRequest(Path audioFile, boolean verbose, Consumer<String> logSink)
            throws IOException {
        String url = AppConfig.whisperApiUrl();
        String boundary = "----EchoMeetingBoundary" + UUID.randomUUID().toString().replace("-", "");
        byte[] body = buildMultipartBody(boundary, audioFile, verbose);

        log(logSink, "[Whisper] POST " + url + "（response_format="
                + (verbose ? "verbose_json" : "json") + "）");

        long start = System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            int timeoutMs = AppConfig.whisperApiTimeoutSeconds() * 1000;
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(Math.min(timeoutMs, 20000));
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type",
                    "multipart/form-data; boundary=" + boundary);
            conn.setRequestProperty("Authorization", "Bearer " + AppConfig.whisperApiKey());
            conn.setRequestProperty("Accept", "application/json");
            // 某些服务（如 Cloudflare 前置）要求 UA
            conn.setRequestProperty("User-Agent", "EchoMeetingRoom/0.1");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }

            int code = conn.getResponseCode();
            String respBody = readBody(code >= 400 ? conn.getErrorStream() : conn.getInputStream());

            if (code < 200 || code >= 300) {
                throw new HttpStatusException(code, respBody);
            }

            long elapsed = System.currentTimeMillis() - start;
            Transcript t = parseResponse(respBody, elapsed);
            log(logSink, "[Whisper] 成功，耗时 " + String.format("%.1f", elapsed / 1000.0)
                    + " 秒，文本 " + (t.getText() == null ? 0 : t.getText().length()) + " 字"
                    + (t.hasSegments() ? "，片段 " + t.getSegments().size() + " 段" : ""));
            return t;

        } catch (java.net.SocketTimeoutException e) {
            throw new IOException("转写请求超时（" + AppConfig.whisperApiTimeoutSeconds()
                    + " 秒）。音频较长时可用 ECHO_WHISPER_TIMEOUT 调大，或先裁剪音频。");
        } catch (java.net.UnknownHostException e) {
            throw new IOException("无法解析服务端地址：" + url + "\n请检查网络或 ECHO_WHISPER_API_URL。");
        } catch (javax.net.ssl.SSLException e) {
            throw new IOException("HTTPS 握手失败：" + e.getMessage()
                    + "\n请检查代理设置或改用服务端提供的 http 地址。");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 手工拼装 multipart/form-data 请求体。
     * <p>
     * 不用第三方库，因此需要自己写边界与字段。字段顺序：
     * {@code file} → {@code model} → {@code response_format} → {@code language} → {@code prompt}
     */
    private byte[] buildMultipartBody(String boundary, Path audioFile, boolean verbose)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String crlf = "\r\n";

        // --- file 字段 ---
        writeText(out, "--" + boundary + crlf);
        writeText(out, "Content-Disposition: form-data; name=\"file\"; filename=\""
                + audioFile.getFileName() + "\"" + crlf);
        writeText(out, "Content-Type: " + guessContentType(audioFile) + crlf);
        writeText(out, crlf);
        out.write(Files.readAllBytes(audioFile));
        writeText(out, crlf);

        // --- model 字段 ---
        addFormField(out, boundary, "model", AppConfig.whisperApiModel());

        // --- response_format 字段 ---
        if (verbose) {
            addFormField(out, boundary, "response_format", "verbose_json");
            // verbose_json 需要显式声明要哪些时间戳粒度
            addFormField(out, boundary, "timestamp_granularities[]", "segment");
        } else {
            addFormField(out, boundary, "response_format", "json");
        }

        // --- language 字段（auto 时不发送） ---
        String lang = AppConfig.whisperApiLanguage();
        if (lang != null && !lang.isBlank() && !"auto".equalsIgnoreCase(lang)) {
            addFormField(out, boundary, "language", lang);
        }

        // --- prompt 字段（可选） ---
        String prompt = AppConfig.whisperApiPrompt();
        if (prompt != null && !prompt.isBlank()) {
            addFormField(out, boundary, "prompt", prompt);
        }

        // --- 结束边界 ---
        writeText(out, "--" + boundary + "--" + crlf);
        return out.toByteArray();
    }

    private void addFormField(ByteArrayOutputStream out, String boundary,
                              String name, String value) throws IOException {
        String crlf = "\r\n";
        writeText(out, "--" + boundary + crlf);
        writeText(out, "Content-Disposition: form-data; name=\"" + name + "\"" + crlf);
        writeText(out, crlf);
        writeText(out, value + crlf);
    }

    private void writeText(ByteArrayOutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
    }

    /** 根据扩展名猜测音频 MIME，便于服务端正确识别。 */
    private String guessContentType(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        if (name.endsWith(".wav")) {
            return "audio/wav";
        }
        if (name.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (name.endsWith(".m4a")) {
            return "audio/mp4";
        }
        if (name.endsWith(".mp4")) {
            return "video/mp4";
        }
        if (name.endsWith(".webm") || name.endsWith(".ogg")) {
            return "audio/webm";
        }
        if (name.endsWith(".flac")) {
            return "audio/flac";
        }
        return "application/octet-stream";
    }

    /**
     * 解析响应。同时兼容两种格式：
     * <ul>
     *   <li>{@code {"text": "..."}}（response_format=json，无时间戳）</li>
     *   <li>{@code {"text":"...","segments":[{"start":0.0,"end":2.5,"text":"..."}]}}
     *       （verbose_json，有时间戳）</li>
     * </ul>
     * 不用 JSON 库，用手写轻量解析，只要拿到 text 与 segments 即可。
     */
    private Transcript parseResponse(String body, long elapsedMs) throws IOException {
        if (body == null || body.isBlank()) {
            throw new IOException("服务端返回空响应。");
        }

        List<Segment> segments = extractSegments(body);
        // 剥离 segments 数组后再提取顶层 text，避免某些服务把 segments 排在前面时误命中首个分段 text
        String topLevelBody = stripSegmentsArray(body);
        String text = extractJsonString(topLevelBody, "text");

        if ((text == null || text.isBlank()) && (segments == null || segments.isEmpty())) {
            // 有些兼容服务直接返回纯文本而非 JSON
            if (!body.trim().startsWith("{")) {
                return new Transcript(body.trim(), body, AppConfig.whisperApiDisplayName(),
                        elapsedMs, new ArrayList<>());
            }
            throw new IOException("无法从响应中解析转写文本。原始响应：\n" + truncate(body, 500));
        }

        // 若只有 segments 没有顶层 text，则用 segments 拼装
        if ((text == null || text.isBlank()) && segments != null && !segments.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Segment s : segments) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(s.getText());
            }
            text = sb.toString();
        }

        return new Transcript(text == null ? "" : text.trim(), body,
                AppConfig.whisperApiDisplayName(), elapsedMs,
                segments == null ? new ArrayList<>() : segments);
    }

    /** 移除 JSON 中的 segments 数组部分，确保提取到顶层字段。 */
    private String stripSegmentsArray(String json) {
        int idx = json.indexOf("\"segments\"");
        if (idx < 0) {
            return json;
        }
        int arrStart = json.indexOf('[', idx);
        if (arrStart < 0) {
            return json;
        }
        int arrEnd = findMatchingBracket(json, arrStart);
        if (arrEnd < 0) {
            return json;
        }
        return json.substring(0, idx) + json.substring(arrEnd + 1);
    }

    /** 从 JSON 里提取字符串字段（支持转义）。 */
    private String extractJsonString(String json, String field) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher m = p.matcher(json);
        if (m.find()) {
            return unescapeJson(m.group(1));
        }
        return null;
    }

    /** 提取 segments 数组中的每段 start/end/text。 */
    private List<Segment> extractSegments(String json) {
        List<Segment> list = new ArrayList<>();
        int idx = json.indexOf("\"segments\"");
        if (idx < 0) {
            return list;
        }
        int arrStart = json.indexOf('[', idx);
        if (arrStart < 0) {
            return list;
        }
        int arrEnd = findMatchingBracket(json, arrStart);
        if (arrEnd < 0) {
            return list;
        }
        String arr = json.substring(arrStart, arrEnd + 1);

        Pattern objPattern = Pattern.compile("\\{[^{}]*}");
        Matcher om = objPattern.matcher(arr);
        while (om.find()) {
            String obj = om.group();
            Double start = extractJsonNumber(obj, "start");
            Double end = extractJsonNumber(obj, "end");
            String text = extractJsonString(obj, "text");
            if (text != null) {
                list.add(new Segment(start == null ? 0 : start, end == null ? 0 : end, text.trim()));
            }
        }
        return list;
    }

    private Double extractJsonNumber(String json, String field) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*(-?[0-9.]+)");
        Matcher m = p.matcher(json);
        if (m.find()) {
            try {
                return Double.parseDouble(m.group(1));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /** 从开括号位置找匹配的闭括号下标（跳过字符串内括号）。 */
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

    /** 把 HTTP 错误码翻译成人话，便于界面直接展示。 */
    private String explainHttpError(int code, String body) {
        String hint;
        switch (code) {
            case 400 -> hint = "请求格式被拒绝。可能原因：服务端不支持 verbose_json 时间戳"
                    + "（可试 ECHO_WHISPER_VERBOSE=false），或模型名不正确。";
            case 401 -> hint = "API 密钥无效或未授权（ECHO_WHISPER_API_KEY）。";
            case 403 -> hint = "权限不足，该密钥无权访问此模型。";
            case 404 -> hint = "接口地址不存在。请检查 ECHO_WHISPER_API_URL 是否为"
                    + " xxx/audio/transcriptions。";
            case 413 -> hint = "音频文件过大（HTTP 413）。请裁剪或分段。";
            case 429 -> hint = "请求过于频繁或超出配额，请稍后重试。";
            case 500, 502, 503, 504 -> hint = "服务端错误（" + code + "），稍后重试。";
            default -> hint = "服务端返回 HTTP " + code + "。";
        }
        return "转写失败（HTTP " + code + "）：" + hint
                + (body == null || body.isBlank() ? "" : "\n\n服务端响应：\n" + truncate(body, 800));
    }

    /* ==================== 本地 whisper.cpp ==================== */

    private Transcript transcribeByLocal(Path audioFile, Consumer<String> logSink)
            throws IOException {
        String bin = AppConfig.whisperBinaryPath();
        Path model = AppConfig.whisperModelPath();
        if (!Files.isExecutable(Path.of(bin))) {
            throw new IOException("未找到 whisper 可执行文件：" + bin + "\n"
                    + "请下载 whisper.cpp 并放到 tools/whisper/ 目录。");
        }
        if (!Files.exists(model)) {
            throw new IOException("未找到模型文件：" + model + "\n"
                    + "请下载 ggml 模型（如 ggml-medium.bin）到该路径。");
        }

        Path outBase = AppConfig.tempDir().resolve(
                "whisper_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        Files.createDirectories(outBase.getParent());

        List<String> cmd = new ArrayList<>();
        cmd.add(bin);
        cmd.add("-m"); cmd.add(model.toString());
        cmd.add("-f"); cmd.add(audioFile.toAbsolutePath().toString());
        cmd.add("-oj");                       // 输出 JSON（含时间戳）
        cmd.add("-of"); cmd.add(outBase.toString());
        cmd.add("-l"); cmd.add(orAuto(AppConfig.whisperApiLanguage()).toLowerCase());
        cmd.add("-nt");                       // 不打印进度日志到 stdout

        log(logSink, "[Whisper] 本地执行：" + String.join(" ", cmd));
        long start = System.currentTimeMillis();

        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new IOException("启动本地 whisper 失败：" + e.getMessage());
        }

        StringBuilder console = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                console.append(line).append('\n');
            }
        }
        int exit;
        try {
            if (!p.waitFor(AppConfig.whisperApiTimeoutSeconds(), java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("本地转写超时。");
            }
            exit = p.exitValue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            throw new IOException("本地转写被中断。");
        }

        Path jsonFile = Path.of(outBase.toString() + ".json");
        if (exit != 0 || !Files.exists(jsonFile)) {
            throw new IOException("本地 whisper 执行失败（exit=" + exit + "）。\n"
                    + truncate(console.toString(), 800));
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
    }

    /**
     * 解析 whisper.cpp 的 JSON（结构：{@code transcription:[{timestamps:{from,to},text}]}）。
     * <p>
     * whisper.cpp 的 {@code -oj} 输出把时间放在嵌套对象里：
     * <pre>
     * { "transcription": [ { "timestamps": { "from": "00:00:00,000", "to": "00:00:02,500" },
     *                        "offsets": { "from": 0, "to": 2500 },
     *                        "text": " ..." } ] }
     * </pre>
     * 新版还带毫秒级 {@code offsets}，优先用它；否则回退解析 {@code HH:mm:ss,mmm} 字符串。
     */
    private Transcript parseLocalJson(String json, long elapsedMs) throws IOException {
        List<Segment> segments = new ArrayList<>();

        // whisper.cpp 每个元素形如：
        //   { "timestamps": { "from": "00:00:00,000", "to": "00:00:01,500" },
        //     "offsets":    { "from": 0, "to": 1500 },
        //     "text": " ..." }
        // 含嵌套大括号，普通正则匹配不到，因此用括号配对扫描逐个取出完整对象。
        //
        // 注意：必须只扫描 transcription 数组内部，否则第一个 '{' 会命中整个文档根对象，
        // 配对时直接跳到文档末尾，导致只解析出一条（甚至零条）记录。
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

            // 只处理带 text 字段的对象（timestamps/offsets 子对象没有 text，会被跳过）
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

    /**
     * 解析 whisper.cpp 的时间：优先毫秒整数 {@code offsets}，否则解析 {@code HH:mm:ss,mmm}。
     *
     * @param obj   单个 transcription 元素
     * @param field {@code from} 或 {@code to}
     * @return 秒数；解析不到返回 null
     */
    private Double parseLocalTime(String obj, String field) {
        // 1) timestamps 里的 "HH:mm:ss,mmm"
        Pattern strPat = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*\"([0-9:,.]+)\"");
        Matcher sm = strPat.matcher(obj);
        if (sm.find()) {
            return parseTimestamp(sm.group(1));
        }
        // 2) offsets 里的毫秒整数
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

    /** 把 {@code HH:mm:ss,mmm} / {@code mm:ss.mmm} 转成秒。 */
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

    /* ==================== 小工具 ==================== */

    private String orAuto(String v) {
        return (v == null || v.isBlank()) ? "auto" : v;
    }

    private String readBody(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8);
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
