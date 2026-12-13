package com.meeting.service;

import javax.imageio.ImageIO;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 屏幕抓取器：屏蔽不同环境下的抓屏差异。
 *
 * <h3>为什么需要这一层</h3>
 * 直接用 {@link Robot#createScreenCapture} 在大部分原生桌面是可行的，
 * 但在 <b>WSL2 + WSLg</b> 下会静默失败：Java 的 AWT 会打印
 * {@code Could not load native libraries for ScreencastHelper}，
 * 然后返回一张<b>全黑</b>的图——不抛异常，只是没内容，
 * 界面表现就是「共享屏幕一片黑」。
 * <p>
 * 根本原因是 WSLg 的合成器（Weston + RDP 后端）不向 X11 客户端暴露
 * 可读的根窗口内容，Java 的 PipeWire/XRandR 抓屏路径都取不到像素。
 *
 * <h3>回退策略</h3>
 * <ol>
 *   <li>先试 {@link Robot}：正常桌面环境一次成功，零开销；</li>
 *   <li>检查抓到的图像是否「几乎全黑」，是全黑则判定该后端不可用；</li>
 *   <li>若运行在 WSL，改用 Windows 侧抓屏（PowerShell +
 *       {@code System.Drawing.CopyFromScreen}）——WSLg 的窗口最终由
 *       Windows 的 msrdc 渲染，所以从 Windows 抓才有真实像素。</li>
 * </ol>
 *
 * 本类只负责「拿到一帧 BufferedImage」，帧率控制与 UI 刷新由调用方负责。
 */
public class ScreenCapturer {

    /** 判定「全黑」的采样步长（像素）。 */
    private static final int BLACK_TEST_STEP = 16;
    /** 非黑像素占比低于该值即认为抓屏失败。 */
    private static final double BLACK_THRESHOLD = 0.005;

    /** 抓屏后端。 */
    public enum Backend {
        /** 尚未检测。 */
        UNKNOWN,
        /** java.awt.Robot（原生桌面）。 */
        ROBOT,
        /** Windows 侧 PowerShell 抓屏（WSL 专用）。 */
        WINDOWS_POWERSHELL,
        /** 全部不可用。 */
        NONE
    }

    /** Windows 侧共享默认最长边（当调用方未指定时使用）。 */
    private static final int DEFAULT_PS_MAX_EDGE = 1280;

    private volatile Backend backend = Backend.UNKNOWN;
    private volatile boolean closed = false;

    /** 互斥锁，保护持久化 PowerShell 进程与临时截图文件串行访问。 */
    private final Object winLock = new Object();
    private volatile Process activeWinProcess;
    private Process psProcess;
    private BufferedWriter psIn;
    private BufferedReader psOut;
    private Path psWslFile;

    public ScreenCapturer() {
    }

    /** 释放后台抓屏进程与临时文件（幂等，可在任意线程调用）。 */
    public void close() {
        closed = true;
        // 先强杀可能阻塞在 readLine() 的 PowerShell 进程，立刻打断管道，避免 winLock 死锁
        Process proc = activeWinProcess;
        activeWinProcess = null;
        ProcessCleanup.terminateNow(proc, 1000);
        synchronized (winLock) {
            stopWindowsWorkerLocked();
        }
    }

    /** 当前生效的后端。 */
    public Backend backend() {
        return backend;
    }

    /** 给界面看的说明文案。 */
    public String backendDescription() {
        return switch (backend) {
            case ROBOT -> "Java Robot";
            case WINDOWS_POWERSHELL -> "Windows 侧抓屏（WSL 模式）";
            case NONE -> "不可用";
            case UNKNOWN -> "未检测";
        };
    }

    /**
     * 抓一帧。
     * <p>
     * 首次调用会自动探测可用后端；之后固定使用探测结果，避免每帧都试错。
     *
     * @param maxEdge 输出图的最长边上限（等比缩小），&lt;=0 表示不缩放
     * @return 抓到的画面；全都不可用时返回 null
     */
    public BufferedImage capture(int maxEdge) {
        if (closed) {
            return null;
        }
        if (backend == Backend.UNKNOWN) {
            backend = detectBackend();
        }
        if (closed) {
            return null;
        }

        BufferedImage img = switch (backend) {
            case ROBOT -> captureByRobot();
            case WINDOWS_POWERSHELL -> captureByWindows(maxEdge);
            default -> null;
        };

        if (img == null) {
            return null;
        }
        return maxEdge > 0 ? scaleDown(img, maxEdge) : img;
    }

    /* ==================== 后端探测 ==================== */

    private Backend detectBackend() {
        // 1. WSL 环境优先走 Windows 侧抓屏，避免初始化 AWT XToolkit 与 JavaFX/GDK 冲突
        if (isWslEnvironment()) {
            BufferedImage win = captureByWindows(DEFAULT_PS_MAX_EDGE);
            if (win != null && !isMostlyBlack(win)) {
                return Backend.WINDOWS_POWERSHELL;
            }
            return Backend.NONE;
        }

        // 2. 原生桌面环境试 Robot
        BufferedImage probe = captureByRobot();
        if (probe != null && !isMostlyBlack(probe)) {
            return Backend.ROBOT;
        }

        // 3. 都不行
        return Backend.NONE;
    }

    /** 判断是否运行在 WSL（内核版本含 microsoft）。 */
    private boolean isWslEnvironment() {
        try {
            String release = Files.readString(Path.of("/proc/sys/kernel/osrelease"))
                    .toLowerCase();
            return release.contains("microsoft") || release.contains("wsl");
        } catch (Exception e) {
            return false;
        }
    }

    /* ==================== Robot 抓屏 ==================== */

    private BufferedImage captureByRobot() {
        try {
            Robot robot = new Robot();
            Rectangle screen = new Rectangle(
                    Toolkit.getDefaultToolkit().getScreenSize());
            if (screen.width <= 0 || screen.height <= 0) {
                return null;
            }
            return robot.createScreenCapture(screen);
        } catch (Throwable e) {
            return null;
        }
    }

    /* ==================== Windows 侧抓屏（WSL） ==================== */

    /**
     * 通过 PowerShell 调用 {@code CopyFromScreen} 抓屏，再把 PNG 读回来。
     * <p>
     * 开销比 Robot 大（要起进程 + 落盘 + 读盘），所以只在 WSL 下 Robot 失效时启用；
     * 帧率建议控制在 2~4 FPS，再高收益不明显。
     * <p>
     * <b>关键坑</b>：不能让 PowerShell 直接写 {@code \\wsl.localhost\...} 这类 UNC 路径，
     * {@code Bitmap.Save} 会抛 {@code ExternalException}（GDI+ 不支持向网络路径写入 PNG）。
     * 因此先保存到 <b>Windows 本地临时目录</b>，再由 WSL 侧通过 {@code /mnt/c/...} 读回来。
     */
    /**
     * 通过常驻 Windows PowerShell 进程抓屏，并在 Windows 侧直接缩放与编码为 JPEG。
     * <p>
     * 相比每次抓屏都重新起两个 powershell.exe 并保存无损 PNG：
     * <ul>
     *   <li>只在首帧启动一次 PowerShell，加载 .NET WinForms/Drawing 程序集；</li>
     *   <li>在 Windows 侧按 {@code maxEdge} 等比缩好后以 JPEG (80%) 落盘，文件体积约 80KB；</li>
     *   <li>单帧耗时从 ~1.2s 降至 ~80-150ms，彻底消除跨进程卡顿。</li>
     * </ul>
     */
    private BufferedImage captureByWindows(int maxEdge) {
        int targetEdge = maxEdge > 0 ? maxEdge : DEFAULT_PS_MAX_EDGE;
        synchronized (winLock) {
            if (closed) {
                return null;
            }
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    if (!ensureWindowsWorkerLocked()) {
                        return null;
                    }
                    psIn.write("CAP:" + targetEdge);
                    psIn.newLine();
                    psIn.flush();

                    String reply = psOut.readLine();
                    if (!"OK".equals(reply)) {
                        stopWindowsWorkerLocked();
                        continue;
                    }
                    if (psWslFile == null || !Files.exists(psWslFile)) {
                        return null;
                    }
                    return ImageIO.read(new ByteArrayInputStream(Files.readAllBytes(psWslFile)));
                } catch (Exception e) {
                    stopWindowsWorkerLocked();
                }
            }
            return null;
        }
    }

    private boolean ensureWindowsWorkerLocked() {
        if (psProcess != null && psProcess.isAlive() && psWslFile != null) {
            return true;
        }
        stopWindowsWorkerLocked();
        if (closed) {
            return false;
        }

        try {
            long seq = FRAME_SEQ.incrementAndGet();
            String ps = "Add-Type -AssemblyName System.Windows.Forms; "
                    + "Add-Type -AssemblyName System.Drawing; "
                    + "$f=Join-Path $env:TEMP ('echo_share_' + $PID + '_" + seq + ".jpg'); "
                    + "[Console]::Out.WriteLine('READY:' + $f); [Console]::Out.Flush(); "
                    + "while(($l=[Console]::In.ReadLine()) -ne $null){ "
                    + "if($l -eq 'EXIT'){break}; "
                    + "$max=" + DEFAULT_PS_MAX_EDGE + "; if($l -match '^CAP:(\\d+)$'){$max=[int]$Matches[1]}; "
                    + "$b=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds; "
                    + "$w=$b.Width; $h=$b.Height; "
                    + "$src=New-Object System.Drawing.Bitmap $w,$h; "
                    + "$gs=[System.Drawing.Graphics]::FromImage($src); "
                    + "$gs.CopyFromScreen($b.Location,[System.Drawing.Point]::Empty,$b.Size); "
                    + "$gs.Dispose(); "
                    + "if($w -gt $max -or $h -gt $max){ "
                    + "$r=[Math]::Min([double]$max/$w,[double]$max/$h); "
                    + "$dw=[Math]::Max(1,[int]($w*$r)); $dh=[Math]::Max(1,[int]($h*$r)); "
                    + "$dst=New-Object System.Drawing.Bitmap $dw,$dh; "
                    + "$gd=[System.Drawing.Graphics]::FromImage($dst); "
                    + "$gd.DrawImage($src,0,0,$dw,$dh); $gd.Dispose(); $src.Dispose(); $out=$dst "
                    + "} else { $out=$src }; "
                    + "$out.Save($f,[System.Drawing.Imaging.ImageFormat]::Jpeg); $out.Dispose(); "
                    + "[Console]::Out.WriteLine('OK'); [Console]::Out.Flush() "
                    + "}";

            Process p = ProcessCleanup.track(new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-Command", ps)
                    .redirectErrorStream(true)
                    .start());
            ProcessCleanup.markWindowsHostUsed();
            this.activeWinProcess = p;

            BufferedReader out = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter in = new BufferedWriter(
                    new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));

            final java.util.concurrent.CompletableFuture<String> readyFuture =
                    new java.util.concurrent.CompletableFuture<>();
            Thread readyReader = new Thread(() -> {
                try {
                    String line;
                    while ((line = out.readLine()) != null) {
                        if (line.startsWith("READY:")) {
                            readyFuture.complete(line.substring("READY:".length()).trim());
                            return;
                        }
                    }
                    readyFuture.complete(null);
                } catch (Exception e) {
                    readyFuture.complete(null);
                }
            }, "screen-share-win-ready");
            readyReader.setDaemon(true);
            readyReader.start();

            String readyPath = null;
            try {
                readyPath = readyFuture.get(8, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 超时或中断，按启动失败处理
            }
            if (readyPath == null || closed) {
                ProcessCleanup.terminateNow(p, 1000);
                this.activeWinProcess = null;
                return false;
            }
            Path wslPath = windowsPathToWslPath(readyPath);
            if (wslPath == null) {
                ProcessCleanup.terminateNow(p, 1000);
                this.activeWinProcess = null;
                return false;
            }
            this.psProcess = p;
            this.psOut = out;
            this.psIn = in;
            this.psWslFile = wslPath;
            return true;
        } catch (Exception e) {
            stopWindowsWorkerLocked();
            return false;
        }
    }

    private void stopWindowsWorkerLocked() {
        if (psIn != null) {
            try {
                psIn.write("EXIT");
                psIn.newLine();
                psIn.flush();
                psIn.close();
            } catch (Exception ignored) {
            }
            psIn = null;
        }
        if (psOut != null) {
            try {
                psOut.close();
            } catch (Exception ignored) {
            }
            psOut = null;
        }
        if (psProcess != null) {
            try {
                if (!psProcess.waitFor(400, TimeUnit.MILLISECONDS)) {
                    ProcessCleanup.terminateNow(psProcess, 1000);
                } else {
                    ProcessCleanup.untrack(psProcess);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ProcessCleanup.terminateNow(psProcess, 1000);
            } catch (Exception ignored) {
                ProcessCleanup.terminateNow(psProcess, 1000);
            }
            psProcess = null;
        }
        activeWinProcess = null;
        if (psWslFile != null) {
            try {
                Files.deleteIfExists(psWslFile);
            } catch (Exception ignored) {
            }
            psWslFile = null;
        }
    }

    /** 帧序号，用于生成不重名的临时文件。 */
    private static final AtomicLong FRAME_SEQ = new AtomicLong();

    /**
     * Windows 本地路径转 WSL 可访问路径。
     * <p>
     * {@code C:\Users\x\AppData\Local\Temp\a.png} → {@code /mnt/c/Users/x/.../a.png}
     */
    private Path windowsPathToWslPath(String winPath) {
        if (winPath == null || winPath.length() < 2 || winPath.charAt(1) != ':') {
            return null;
        }
        char drive = Character.toLowerCase(winPath.charAt(0));
        String rest = winPath.substring(2).replace('\\', '/');
        return Path.of("/mnt/" + drive + rest);
    }

    /* ==================== 工具 ==================== */

    /**
     * 判断图像是否「几乎全黑」。
     * <p>
     * 采样而不是逐像素，几十毫秒即可完成；占比阈值取得很低，
     * 是为了容忍深色主题壁纸（那种画面也有明显的非黑像素）。
     */
    public static boolean isMostlyBlack(BufferedImage img) {
        if (img == null) {
            return true;
        }
        int w = img.getWidth();
        int h = img.getHeight();
        if (w <= 0 || h <= 0) {
            return true;
        }
        long sampled = 0;
        long nonBlack = 0;
        for (int y = 0; y < h; y += BLACK_TEST_STEP) {
            for (int x = 0; x < w; x += BLACK_TEST_STEP) {
                sampled++;
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                if (r > 20 || g > 20 || b > 20) {
                    nonBlack++;
                }
            }
        }
        return sampled == 0 || (double) nonBlack / sampled < BLACK_THRESHOLD;
    }

    /** 等比缩小到最长边不超过 maxEdge。 */
    private BufferedImage scaleDown(BufferedImage src, int maxEdge) {
        int w = src.getWidth();
        int h = src.getHeight();
        int longer = Math.max(w, h);
        if (longer <= maxEdge) {
            return src;
        }
        double ratio = (double) maxEdge / longer;
        int nw = Math.max(1, (int) (w * ratio));
        int nh = Math.max(1, (int) (h * ratio));

        BufferedImage dst = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        var g = dst.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, nw, nh, null);
        g.dispose();
        return dst;
    }
}
