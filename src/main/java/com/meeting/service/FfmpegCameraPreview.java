package com.meeting.service;

import com.meeting.config.AppConfig;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.imageio.ImageIO;

/**
 * 摄像头实时预览服务（零第三方依赖）。
 *
 * <h3>原理</h3>
 * 让 FFmpeg 把摄像头画面编码成连续的 JPEG，通过 TCP 推给本进程，
 * 本类在另一端按 JPEG 的 {@code FFD8 ... FFD9} 标记切帧，
 * 用 JDK 自带的 {@link ImageIO} 解码成 {@link BufferedImage} 交给界面。
 *
 * <pre>
 *   ffmpeg -f dshow -i video="Integrated Camera" \
 *          -c:v mjpeg -q:v 5 -r 10 -f mjpeg tcp://127.0.0.1:PORT
 *
 *   Java: ServerSocket 接受连接 → 扫描 SOI/EOI → 解码 → 回调
 * </pre>
 *
 * <h3>为什么不复用录制那条 FFmpeg</h3>
 * 录制进程的输出参数是为「高质量 MP4 + WAV」优化的，
 * 再挂一路 MJPEG 输出会让参数变复杂且互相牵制；
 * 预览需要的是低延迟小图，单独起一个进程更干净，关闭时也只影响预览。
 * <p>
 * 好消息：dshow 设备允许多进程同时打开（不同时独占），
 * 所以预览与录制可以并行。
 *
 * <h3>生命周期</h3>
 * {@link #start} → 后台线程接收帧 → {@link #stop} 关闭 socket 与 FFmpeg 子进程。
 * 所有回调都在内部线程上执行，调用方（UI）需自行切到 FX 线程。
 */
public class FfmpegCameraPreview {

    /** 预览分辨率上限（宽），太高会明显吃 CPU 且对预览无意义。 */
    private static final int PREVIEW_MAX_WIDTH = 480;
    /** 预览帧率，兼顾流畅度与录制/UI 资源占用。 */
    private static final int PREVIEW_FPS = 10;
    /** TCP 流每次批量读取的缓冲区大小。 */
    private static final int READ_BUFFER_BYTES = 64 * 1024;
    /** 单帧最大字节数保护，防止解析错乱时无限增长。 */
    private static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;

    /** 串行化预览启动与停止，避免快速重进会议室时新旧 FFmpeg 抢占同一摄像头。 */
    private static final Object DEVICE_HANDOVER_LOCK = new Object();
    /**
     * 全局当前预览进程：不同 {@link FfmpegCameraPreview} 实例（重进会议室会新建视图）
     * 之间也必须先等上一个进程真正退出，DirectShow 摄像头一次只允许一个进程打开。
     */
    private static Process sharedProcess;
    /** 是否正在预览。 */
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** 启停串行锁，避免快速开关摄像头时 start/stop 竞态。 */
    private final Object lifecycleLock = new Object();
    /** 最新一帧待解码的 JPEG 字节，仅保留最新帧防止堆积卡顿。 */
    private final AtomicReference<byte[]> latestJpeg = new AtomicReference<>();
    private final Object decodeLock = new Object();

    private Process ffmpegProcess;
    private volatile Process activeFfmpegProcess;
    private ServerSocket serverSocket;
    private volatile ServerSocket activeServerSocket;
    private Socket clientSocket;
    private volatile Socket activeClientSocket;
    private Thread acceptThread;
    private Thread readThread;
    private Thread decodeThread;
    /** FFmpeg stderr 中最近一条错误行，用于快速失败时给出可读原因。 */
    private volatile String lastErrorLine = "";

    private volatile Consumer<BufferedImage> frameSink;
    private volatile Consumer<String> logSink;

    /**
     * 启动预览。
     *
     * @param onFrame 每解码出一帧就回调一次（在后台线程执行，UI 需自行切线程）
     * @param onLog   日志回调，可为 null
     * @throws IOException 端口占用或 FFmpeg 启动失败
     */
    public void start(Consumer<BufferedImage> onFrame, Consumer<String> onLog) throws IOException {
        synchronized (lifecycleLock) {
            if (running.get()) {
                return;
            }
            this.frameSink = onFrame;
            this.logSink = onLog;
            this.latestJpeg.set(null);
            this.lastErrorLine = "";

            // 1. 先占一个空闲端口，FFmpeg 主动连过来
            serverSocket = new ServerSocket(0);
            activeServerSocket = serverSocket;
            serverSocket.setSoTimeout(10_000);
            int port = serverSocket.getLocalPort();
            log("[预览] 本地端口 " + port);

            // 2. 构造 FFmpeg 命令
            List<String> cmd = buildPreviewCommand(port);
            log("[预览] 命令：" + String.join(" ", cmd));

            Process liveProcess = null;
            Socket connected = null;
            IOException launchFailure = null;

            // 摄像头可能刚被上一个预览/录制进程释放，DirectShow 句柄释放有延迟：
            // 绑定失败时清理残留进程并短暂重试，而不是直接把“被占用”抛给用户。
            for (int attempt = 0; attempt < 3; attempt++) {
                lastErrorLine = "";
                final Process process;
                synchronized (DEVICE_HANDOVER_LOCK) {
                    Process previous = sharedProcess;
                    sharedProcess = null;
                    if (previous != null) {
                        ProcessCleanup.terminateNow(previous, 1500);
                        sleepQuietly(150);
                    } else if (attempt > 0) {
                        sleepQuietly(150L * attempt);
                    }
                    ProcessBuilder pb = new ProcessBuilder(cmd);
                    pb.redirectErrorStream(true);
                    process = ProcessCleanup.track(pb.start());
                    sharedProcess = process;
                    ffmpegProcess = process;
                    activeFfmpegProcess = process;
                }

                // 3. FFmpeg 的日志单独一个线程读掉，否则管道写满会卡住它
                startLogDrain(process);

                // 4. 等 FFmpeg 连入：如果绑定设备失败，进程会很快退出，这里可以快速重试
                connected = awaitConnectionOrExit(process, serverSocket, 1200);
                if (connected != null) {
                    liveProcess = process;
                    break;
                }
                if (process.isAlive()) {
                    // 摄像头打开较慢（>1.2s）：继续交给 acceptLoop 等待连接
                    liveProcess = process;
                    break;
                }

                // 进程已退出：收集 stderr 错误并决定是否重试
                waitForErrorLine(250);
                String err = lastErrorLine.isBlank()
                        ? "FFmpeg 启动后立即退出（exit=" + (process.isAlive() ? "?" : process.exitValue()) + "）"
                        : lastErrorLine;
                launchFailure = new IOException("摄像头打开失败：" + err);
                synchronized (DEVICE_HANDOVER_LOCK) {
                    if (sharedProcess == process) {
                        sharedProcess = null;
                    }
                }
                ProcessCleanup.terminateNow(process, 500);
                ffmpegProcess = null;
                activeFfmpegProcess = null;

                if (attempt < 2 && isBusyError(err)) {
                    log("[预览] 摄像头可能被占用，正在重试（" + (attempt + 2) + "/3）：" + err);
                    if (AppConfig.isWindowsFfmpeg()) {
                        ProcessCleanup.sweepWindowsOrphans();
                    }
                    continue;
                }
                break;
            }

            if (liveProcess == null) {
                closeQuietly(serverSocket);
                serverSocket = null;
                activeServerSocket = null;
                log("[预览] 启动失败：" + (launchFailure == null ? "未知错误" : launchFailure.getMessage()));
                throw launchFailure != null ? launchFailure
                        : new IOException("摄像头打开失败：FFmpeg 未能启动");
            }

            running.set(true);

            // 5. 解码线程与 TCP 收帧解耦：始终只解码最新一帧，丢弃积压旧帧
            decodeThread = new Thread(this::decodeLoop, "camera-preview-decode");
            decodeThread.setDaemon(true);
            decodeThread.start();

            if (connected != null) {
                configureClient(connected);
                log("[预览] 已连接，开始接收画面");
                final Socket sock = connected;
                readThread = new Thread(() -> readFrames(sock), "camera-preview-read");
                readThread.setDaemon(true);
                readThread.start();
            } else {
                // 摄像头初始化较慢：后台等待 FFmpeg 连入并持续收帧
                final Process proc = liveProcess;
                final ServerSocket ss = serverSocket;
                acceptThread = new Thread(() -> acceptLoop(proc, ss), "camera-preview-accept");
                acceptThread.setDaemon(true);
                acceptThread.start();
            }
        }
    }

    /** 停止预览并回收所有资源（幂等，可重复调用）。 */
    public void stop() {
        synchronized (lifecycleLock) {
            running.set(false);
            log("[预览] 正在停止…");

            latestJpeg.set(null);
            synchronized (decodeLock) {
                decodeLock.notifyAll();
            }

            // 先断开 socket：FFmpeg 写不进去会自己退出，比等它超时快得多
            closeQuietly(clientSocket);
            closeQuietly(serverSocket);
            clientSocket = null;
            serverSocket = null;
            activeClientSocket = null;
            activeServerSocket = null;

            Process process = ffmpegProcess;
            ffmpegProcess = null;
            activeFfmpegProcess = null;
            synchronized (DEVICE_HANDOVER_LOCK) {
                ProcessCleanup.terminate(process, 800, 1500);
                if (sharedProcess == process) {
                    sharedProcess = null;
                }
            }

            // 等旧读线程/解码线程真正退出，避免它在新一轮 start 后把 running 改回 false
            Thread at = acceptThread;
            acceptThread = null;
            if (at != null) {
                at.interrupt();
                joinQuietly(at, 400);
            }
            Thread rt = readThread;
            readThread = null;
            if (rt != null) {
                rt.interrupt();
                joinQuietly(rt, 500);
            }
            Thread dt = decodeThread;
            decodeThread = null;
            if (dt != null) {
                dt.interrupt();
                joinQuietly(dt, 300);
            }
            log("[预览] 已停止");
        }
    }

    /** 不等待锁或优雅退出，立即强杀预览子进程与套接字（应用强制退出前兜底用）。 */
    public void forceAbort() {
        running.set(false);
        latestJpeg.set(null);
        synchronized (decodeLock) {
            decodeLock.notifyAll();
        }
        closeQuietly(activeClientSocket);
        closeQuietly(activeServerSocket);
        Process p = activeFfmpegProcess;
        activeFfmpegProcess = null;
        ffmpegProcess = null;
        synchronized (DEVICE_HANDOVER_LOCK) {
            if (sharedProcess == p) {
                sharedProcess = null;
            }
            ProcessCleanup.terminateNow(p, 1500);
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    /* ==================== 内部实现 ==================== */

    /**
     * 构造预览命令。
     * <p>
     * 关键点：
     * <ul>
     *   <li>{@code -f mjpeg}：输出裸 JPEG 序列，无需容器，切帧简单；</li>
     *   <li>{@code -q:v 5}：质量与体积的平衡点，预览够清晰；</li>
     *   <li>{@code scale=640:-2}：限制宽度，{@code -2} 保证高度为偶数（编码器要求）；</li>
     *   <li>{@code -an}：不要音频，预览只需要画面。</li>
     * </ul>
     */
    private List<String> buildPreviewCommand(int port) {
        List<String> cmd = new ArrayList<>();
        cmd.add(AppConfig.ffmpegPath());
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-fflags");
        cmd.add("nobuffer");
        cmd.add("-flags");
        cmd.add("low_delay");

        String cam = effectiveCameraDevice();

        if (cam.startsWith("lavfi:")) {
            // 无硬件时的虚拟源，便于开发与演示
            cmd.add("-f");
            cmd.add("lavfi");
            cmd.add("-i");
            cmd.add(cam.substring("lavfi:".length()));
        } else {
            cmd.add("-f");
            cmd.add(AppConfig.videoInputFormat());

            if (AppConfig.isWindowsFfmpeg()) {
                cmd.add("-rtbufsize");
                cmd.add("16M");
                // 不再写死 -video_size 640x480：部分笔记本内置摄像头只支持 1280x720，
                // 强行指定 640x480 会报 "Could not set video options" 导致预览失败。
                // 让 dshow 使用设备默认分辨率，再由下方 scale 滤镜缩到预览尺寸。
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

        cmd.add("-an");
        cmd.add("-vf");
        cmd.add("scale=" + PREVIEW_MAX_WIDTH + ":-2");
        cmd.add("-c:v");
        cmd.add("mjpeg");
        cmd.add("-q:v");
        cmd.add("6");
        cmd.add("-r");
        cmd.add(String.valueOf(PREVIEW_FPS));
        cmd.add("-flush_packets");
        cmd.add("1");
        cmd.add("-f");
        cmd.add("mjpeg");
        cmd.add("tcp://127.0.0.1:" + port);
        return cmd;
    }

    /** 摄像头设备名（优先用 FfmpegService 自动探测到的结果）。 */
    private String effectiveCameraDevice() {
        String detected = FfmpegService.effectiveCameraDevice();
        return (detected == null || detected.isBlank())
                ? AppConfig.cameraDevice() : detected;
    }

    /** 等待 FFmpeg 连入（轮询进程存活，设备打开失败时立即报错而不是干等 10 秒）。 */
    private void acceptLoop(Process process, ServerSocket ss) {
        try {
            log("[预览] 等待 FFmpeg 连接…");
            ss.setSoTimeout(250);
            Socket sock = null;
            long deadline = System.currentTimeMillis() + 10_000;
            while (running.get() && System.currentTimeMillis() < deadline) {
                if (!process.isAlive()) {
                    waitForErrorLine(200);
                    String reason = lastErrorLine.isBlank()
                            ? "FFmpeg 已退出" : lastErrorLine;
                    throw new IOException(reason);
                }
                try {
                    sock = ss.accept();
                    break;
                } catch (java.net.SocketTimeoutException ignored) {
                    // 继续检查进程是否存活
                }
            }
            if (sock == null) {
                throw new IOException("等待摄像头画面超时");
            }
            final Socket accepted = sock;
            configureClient(accepted);
            log("[预览] 已连接，开始接收画面");
            readThread = new Thread(() -> readFrames(accepted), "camera-preview-read");
            readThread.setDaemon(true);
            readThread.start();
        } catch (IOException e) {
            boolean wasRunning = running.getAndSet(false);
            if (wasRunning) {
                log("[预览] 摄像头打开失败：" + e.getMessage());
                synchronized (decodeLock) {
                    decodeLock.notifyAll();
                }
            }
            closeQuietly(ss);
            Process p = ffmpegProcess;
            ffmpegProcess = null;
            activeFfmpegProcess = null;
            synchronized (DEVICE_HANDOVER_LOCK) {
                if (sharedProcess == p) {
                    sharedProcess = null;
                }
                ProcessCleanup.terminateNow(p, 1000);
            }
        }
    }

    /** 为已接受的客户端 socket 配置读超时与缓冲区。 */
    private void configureClient(Socket sock) throws IOException {
        clientSocket = sock;
        activeClientSocket = sock;
        sock.setSoTimeout(15_000);
        sock.setTcpNoDelay(true);
        sock.setReceiveBufferSize(256 * 1024);
    }

    /**
     * 启动后在短时间内等待 FFmpeg 连入；若进程提前退出（典型是摄像头被占用/打不开）
     * 返回 null，由调用方读取错误并决定是否重试。
     */
    private Socket awaitConnectionOrExit(Process process, ServerSocket ss, long timeoutMs) {
        if (ss == null) {
            return null;
        }
        try {
            ss.setSoTimeout(200);
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (!process.isAlive()) {
                    return null;
                }
                try {
                    return ss.accept();
                } catch (java.net.SocketTimeoutException ignored) {
                    // 继续等待并检查进程
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    /**
     * 从流里切出 JPEG 帧。
     * <p>
     * MJPEG 就是首尾相接的 JPEG，每帧以 {@code FF D8} 开头、{@code FF D9} 结尾。
     * 逐字节扫描比按固定长度读更稳妥（帧大小可变）。
     */
    private void readFrames(Socket socket) {
        try (InputStream in = socket.getInputStream()) {
            ByteArrayOutputStream frame = new ByteArrayOutputStream(128 * 1024);
            byte[] buf = new byte[READ_BUFFER_BYTES];
            boolean inFrame = false;
            int prev = -1;

            int n;
            while (running.get() && (n = in.read(buf)) != -1) {
                int i = 0;
                while (i < n) {
                    if (!inFrame) {
                        // 扫描 SOI：FF D8
                        int b = buf[i] & 0xFF;
                        if (prev == 0xFF && b == 0xD8) {
                            inFrame = true;
                            frame.reset();
                            frame.write(0xFF);
                            frame.write(0xD8);
                        }
                        prev = b;
                        i++;
                    } else {
                        // 在缓冲区内批量前扫直到遇到 EOI（FF D9）或缓冲区末尾
                        int chunkStart = i;
                        boolean closed = false;
                        boolean overflow = false;
                        while (i < n) {
                            int b = buf[i] & 0xFF;
                            if (prev == 0xFF && b == 0xD9) {
                                int len = i - chunkStart + 1;
                                if (frame.size() + len <= MAX_FRAME_BYTES) {
                                    frame.write(buf, chunkStart, len);
                                    enqueueLatestFrame(frame.toByteArray());
                                }
                                frame.reset();
                                inFrame = false;
                                prev = b;
                                i++;
                                closed = true;
                                break;
                            }
                            if (frame.size() + (i - chunkStart + 1) > MAX_FRAME_BYTES) {
                                // 数据错乱保护：丢弃当前帧重新同步
                                frame.reset();
                                inFrame = false;
                                prev = b;
                                i++;
                                overflow = true;
                                break;
                            }
                            prev = b;
                            i++;
                        }
                        if (!closed && !overflow && i > chunkStart) {
                            frame.write(buf, chunkStart, i - chunkStart);
                        }
                    }
                }
            }
            log("[预览] 数据流结束");
        } catch (IOException e) {
            if (running.get()) {
                log("[预览] 读取中断：" + e.getMessage());
            }
        } finally {
            running.set(false);
            synchronized (decodeLock) {
                decodeLock.notifyAll();
            }
            closeQuietly(socket);
            // 流已结束但进程还活着：兜底结束它，防止残留 ffmpeg 占着摄像头
            Process p = ffmpegProcess;
            if (p != null && p.isAlive()) {
                synchronized (DEVICE_HANDOVER_LOCK) {
                    if (sharedProcess == p) {
                        sharedProcess = null;
                    }
                    ProcessCleanup.terminateNow(p, 1000);
                }
            }
        }
    }

    private void enqueueLatestFrame(byte[] jpeg) {
        latestJpeg.set(jpeg);
        synchronized (decodeLock) {
            decodeLock.notifyAll();
        }
    }

    private void decodeLoop() {
        while (running.get()) {
            byte[] jpeg = latestJpeg.getAndSet(null);
            if (jpeg == null) {
                synchronized (decodeLock) {
                    jpeg = latestJpeg.getAndSet(null);
                    if (jpeg == null && running.get()) {
                        try {
                            decodeLock.wait(200);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                }
            }
            if (jpeg != null && running.get()) {
                emitFrame(jpeg);
            }
        }
    }

    /** 解码一帧并回调。 */
    private void emitFrame(byte[] jpeg) {
        try {
            BufferedImage img = ImageIO.read(new java.io.ByteArrayInputStream(jpeg));
            if (img != null && frameSink != null) {
                frameSink.accept(img);
            }
        } catch (Exception ignored) {
            // 单帧解码失败不影响后续帧
        }
    }

    /** 把 FFmpeg 的 stderr 读掉，防止管道阻塞；同时记录最近一条错误原因。 */
    private void startLogDrain(Process process) {
        Thread t = new Thread(() -> {
            try (var r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.isBlank()) {
                        if (looksLikeError(line)) {
                            lastErrorLine = line.trim();
                        }
                        log("[预览/ffmpeg] " + line);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "camera-preview-log");
        t.setDaemon(true);
        t.start();
    }

    private boolean looksLikeError(String line) {
        String l = line.toLowerCase(java.util.Locale.ROOT);
        return l.contains("error") || l.contains("failed") || l.contains("unable")
                || l.contains("bind") || l.contains("busy") || l.contains("cannot")
                || l.contains("could not") || l.contains("no such")
                || l.contains("invalid") || l.contains("denied");
    }

    private boolean isBusyError(String message) {
        if (message == null) {
            return false;
        }
        String l = message.toLowerCase(java.util.Locale.ROOT);
        return l.contains("unable to bindtoobject")
                || l.contains("device or resource busy")
                || l.contains("already in use")
                || l.contains("device busy")
                || l.contains("error opening input")
                || l.contains("could not open")
                || l.contains("cannot open video device")
                || l.contains("could not find video device")
                || l.contains("i/o error");
    }

    private void waitForErrorLine(long millis) {
        long deadline = System.currentTimeMillis() + millis;
        while (lastErrorLine.isBlank() && System.currentTimeMillis() < deadline) {
            sleepQuietly(25);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinQuietly(Thread t, long millis) {
        try {
            t.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void log(String msg) {
        Consumer<String> sink = this.logSink;
        if (sink != null) {
            sink.accept(msg);
        }
    }
}
