package com.meeting.service;

import javax.imageio.ImageIO;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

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

    private Backend backend = Backend.UNKNOWN;

    /** 暂存目录（Windows 侧抓屏的图片落点）。 */
    private final Path tempImage;

    public ScreenCapturer() {
        this.tempImage = com.meeting.config.AppConfig.tempDir()
                .resolve("share_frame.png");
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
        if (backend == Backend.UNKNOWN) {
            backend = detectBackend();
        }

        BufferedImage img = switch (backend) {
            case ROBOT -> captureByRobot();
            case WINDOWS_POWERSHELL -> captureByWindows();
            default -> null;
        };

        if (img == null) {
            return null;
        }
        return maxEdge > 0 ? scaleDown(img, maxEdge) : img;
    }

    /* ==================== 后端探测 ==================== */

    private Backend detectBackend() {
        // 1. 试 Robot
        BufferedImage probe = captureByRobot();
        if (probe != null && !isMostlyBlack(probe)) {
            return Backend.ROBOT;
        }

        // 2. WSL 环境：试 Windows 侧抓屏
        if (isWslEnvironment()) {
            BufferedImage win = captureByWindows();
            if (win != null && !isMostlyBlack(win)) {
                return Backend.WINDOWS_POWERSHELL;
            }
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
    private BufferedImage captureByWindows() {
        Path wslFile = null;
        try {
            String winFile = resolveWindowsTempDir();
            if (winFile == null) {
                return null;
            }
            winFile = winFile.replace('\\', '/').replaceAll("/+$", "")
                    + "/echo_share_" + FRAME_SEQ.incrementAndGet() + ".png";

            wslFile = windowsPathToWslPath(winFile);
            if (wslFile == null) {
                return null;
            }
            if (Files.exists(wslFile)) {
                Files.deleteIfExists(wslFile);
            }

            // 让 PowerShell 自己解析 $env:TEMP，避免 cmd.exe 在 UNC 工作目录下失效
            String ps = "Add-Type -AssemblyName System.Windows.Forms; "
                    + "Add-Type -AssemblyName System.Drawing; "
                    + "$b=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds; "
                    + "$bmp=New-Object System.Drawing.Bitmap $b.Width,$b.Height; "
                    + "$g=[System.Drawing.Graphics]::FromImage($bmp); "
                    + "$g.CopyFromScreen($b.Location,[System.Drawing.Point]::Empty,$b.Size); "
                    + "$bmp.Save('" + winFile + "',[System.Drawing.Imaging.ImageFormat]::Png); "
                    + "$g.Dispose();$bmp.Dispose()";

            Process p = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass", "-Command", ps)
                    .redirectErrorStream(true)
                    .start();

            try (var in = p.getInputStream()) {
                in.readAllBytes();
            }
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            if (!Files.exists(wslFile)) {
                return null;
            }
            return ImageIO.read(new ByteArrayInputStream(Files.readAllBytes(wslFile)));
        } catch (Exception e) {
            return null;
        } finally {
            if (wslFile != null) {
                try {
                    Files.deleteIfExists(wslFile);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 帧序号，用于生成不重名的临时文件。 */
    private static final java.util.concurrent.atomic.AtomicLong FRAME_SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * 取 Windows 侧本地临时目录。
     * <p>
     * <b>不能用 {@code cmd.exe /c echo %TEMP%}</b>：进程工作目录若在
     * {@code \\wsl.localhost\...}（WSL 路径）下，cmd.exe 会拒绝 UNC 路径并
     * 回退到 Windows 目录，输出大段提示信息而不是路径。
     * 因此改为让 PowerShell 输出 {@code $env:TEMP}，它会自己解析。
     */
    private String resolveWindowsTempDir() {
        try {
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile",
                    "-NonInteractive", "-Command", "$env:TEMP")
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            out = out.replace("\r", "").replace("\n", "").trim();
            // 必须是 X:\... 形式
            if (out.length() < 4 || out.charAt(1) != ':') {
                return null;
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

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
