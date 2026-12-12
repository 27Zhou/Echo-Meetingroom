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
    private static final int PREVIEW_MAX_WIDTH = 640;
    /** 预览帧率，够流畅又不费 CPU。 */
    private static final int PREVIEW_FPS = 12;
    /** 单帧最大字节数保护，防止解析错乱时无限增长。 */
    private static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;

    /** 是否正在预览。 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    private Process ffmpegProcess;
    private ServerSocket serverSocket;
    private Socket clientSocket;
    private Thread acceptThread;
    private Thread readThread;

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
        if (running.get()) {
            return;
        }
        this.frameSink = onFrame;
        this.logSink = onLog;

        // 1. 先占一个空闲端口，FFmpeg 主动连过来
        serverSocket = new ServerSocket(0);
        serverSocket.setSoTimeout(10_000);
        int port = serverSocket.getLocalPort();
        log("[预览] 本地端口 " + port);

        // 2. 构造 FFmpeg 命令
        List<String> cmd = buildPreviewCommand(port);
        log("[预览] 命令：" + String.join(" ", cmd));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        ffmpegProcess = pb.start();

        // 3. FFmpeg 的日志单独一个线程读掉，否则管道写满会卡住它
        startLogDrain(ffmpegProcess);

        running.set(true);

        // 4. 等待 FFmpeg 连入并持续收帧
        acceptThread = new Thread(this::acceptLoop, "camera-preview-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /** 停止预览并回收所有资源（幂等，可重复调用）。 */
    public void stop() {
        if (!running.getAndSet(false)) {
            return;
        }
        log("[预览] 正在停止…");

        closeQuietly(clientSocket);
        closeQuietly(serverSocket);

        if (ffmpegProcess != null) {
            ffmpegProcess.destroy();
            try {
                if (!ffmpegProcess.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    ffmpegProcess.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ffmpegProcess.destroyForcibly();
            }
            ffmpegProcess = null;
        }

        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        if (readThread != null) {
            readThread.interrupt();
            readThread = null;
        }
        log("[预览] 已停止");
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
                cmd.add("-video_size");
                cmd.add("640x480");     // dshow 显式指定，避免部分摄像头挑到奇怪分辨率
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
        cmd.add("5");
        cmd.add("-r");
        cmd.add(String.valueOf(PREVIEW_FPS));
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

    /** 等待 FFmpeg 连入。 */
    private void acceptLoop() {
        try {
            log("[预览] 等待 FFmpeg 连接…");
            clientSocket = serverSocket.accept();
            clientSocket.setSoTimeout(15_000);
            log("[预览] 已连接，开始接收画面");
            readThread = new Thread(() -> readFrames(clientSocket), "camera-preview-read");
            readThread.setDaemon(true);
            readThread.start();
        } catch (IOException e) {
            if (running.get()) {
                log("[预览] 连接失败：" + e.getMessage());
            }
        }
    }

    /**
     * 从流里切出 JPEG 帧。
     * <p>
     * MJPEG 就是首尾相接的 JPEG，每帧以 {@code FF D8} 开头、{@code FF D9} 结尾。
     * 逐字节扫描比按固定长度读更稳妥（帧大小可变）。
     */
    private void readFrames(Socket socket) {
        try (InputStream in = socket.getInputStream()) {
            ByteArrayOutputStream frame = new ByteArrayOutputStream(256 * 1024);
            boolean inFrame = false;
            int prev = -1;

            int b;
            while (running.get() && (b = in.read()) != -1) {
                if (!inFrame) {
                    // 找 SOI：FF D8
                    if (prev == 0xFF && b == 0xD8) {
                        inFrame = true;
                        frame.reset();
                        frame.write(0xFF);
                        frame.write(0xD8);
                    }
                } else {
                    frame.write(b);
                    // 找 EOI：FF D9
                    if (prev == 0xFF && b == 0xD9) {
                        inFrame = false;
                        emitFrame(frame.toByteArray());
                        frame.reset();
                    } else if (frame.size() > MAX_FRAME_BYTES) {
                        // 数据错乱保护：丢弃当前帧重新同步
                        inFrame = false;
                        frame.reset();
                    }
                }
                prev = b;
            }
            log("[预览] 数据流结束");
        } catch (IOException e) {
            if (running.get()) {
                log("[预览] 读取中断：" + e.getMessage());
            }
        } finally {
            closeQuietly(socket);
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

    /** 把 FFmpeg 的 stderr 读掉，防止管道阻塞。 */
    private void startLogDrain(Process process) {
        Thread t = new Thread(() -> {
            try (var r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    process.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.isBlank()) {
                        log("[预览/ffmpeg] " + line);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "camera-preview-log");
        t.setDaemon(true);
        t.start();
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
