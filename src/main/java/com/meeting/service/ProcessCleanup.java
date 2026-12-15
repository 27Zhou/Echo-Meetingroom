package com.meeting.service;

import com.meeting.config.AppConfig;

import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 子进程生命周期与 Windows 跨系统句柄回收工具。
 * <p>
 * 解决两个核心问题：
 * <ol>
 *   <li>WSL2 下调用 Windows 的 {@code ffmpeg.exe} / {@code powershell.exe} 时，
 *       如果只调用 {@code destroyForcibly()} 而不 {@code waitFor}，或 JVM 直接
 *       {@code Runtime.halt(0)}，Windows 侧进程可能继续存活并长期占用摄像头、
 *       麦克风与系统隐私权限；</li>
 *   <li>启动探测失败快速降级或预览切录制时，必须在旧进程真正释放硬件句柄后再启动下一路采集，
 *       否则容易引发「设备被占用」。</li>
 * </ol>
 */
public final class ProcessCleanup {

    private static final Set<Process> TRACKED = ConcurrentHashMap.newKeySet();
    private static volatile boolean windowsHostUsed = false;
    private static final boolean WSL_HOST = detectWsl();

    private ProcessCleanup() {
    }

    /** 记录一个由应用托管的外部子进程，退出时兜底清理。 */
    public static <T extends Process> T track(T process) {
        if (process != null) {
            TRACKED.add(process);
            // 原生 Windows 与 WSL 调用 ffmpeg.exe 都可能留下孤儿进程占用 DirectShow 设备
            if (AppConfig.isWindowsFfmpeg()) {
                windowsHostUsed = true;
            }
        }
        return process;
    }

    /** 显式标记本次运行启动过 Windows 侧辅助进程（如 WSL 抓屏 PowerShell）。 */
    public static void markWindowsHostUsed() {
        if (WSL_HOST || AppConfig.isWindows()) {
            windowsHostUsed = true;
        }
    }

    /** 注销已退出的外部子进程。 */
    public static void untrack(Process process) {
        if (process != null) {
            TRACKED.remove(process);
        }
    }

    /**
     * 立即强杀子进程（及其后代进程），并等待其退出释放设备句柄。
     *
     * @param process     目标进程，可为 null
     * @param forceWaitMs 强杀后最多等待退出的毫秒数
     */
    public static void terminateNow(Process process, long forceWaitMs) {
        terminate(process, 0L, forceWaitMs);
    }

    /**
     * 先尝试温和终止（若 {@code gracefulWaitMs > 0}），超时后强杀整棵子进程树并等待退出。
     */
    public static void terminate(Process process, long gracefulWaitMs, long forceWaitMs) {
        if (process == null) {
            return;
        }
        try {
            List<ProcessHandle> descendants = List.of();
            try {
                descendants = process.descendants().toList();
            } catch (Exception ignored) {
            }

            if (process.isAlive() && gracefulWaitMs > 0) {
                process.destroy();
                waitQuietly(process, gracefulWaitMs);
            }

            if (process.isAlive()) {
                for (ProcessHandle child : descendants) {
                    try {
                        if (child.isAlive()) {
                            child.destroyForcibly();
                        }
                    } catch (Exception ignored) {
                    }
                }
                // 必须先强杀、等进程退出，再关闭流：
                // 若在进程还活着时 close 它的输入流，而另一线程正阻塞在 readLine() 上，
                // Windows 管道上的 close 会一直等到读线程返回；进程没死就读线程永远不返回 → 死锁。
                process.destroyForcibly();
                if (forceWaitMs > 0) {
                    waitQuietly(process, forceWaitMs);
                }
                if (!process.isAlive()) {
                    closeStreamsQuietly(process);
                }
            } else {
                for (ProcessHandle child : descendants) {
                    try {
                        if (child.isAlive()) {
                            child.destroyForcibly();
                        }
                    } catch (Exception ignored) {
                    }
                }
                closeStreamsQuietly(process);
            }
        } finally {
            TRACKED.remove(process);
        }
    }

    /**
     * 强杀当前登记的所有存活子进程并等待退出；若在 WSL 下曾有存活子进程需要强杀
     * 或被调用方要求强制扫尾，则补充执行 Windows 侧精准清理，确保硬件权限释放。
     */
    public static void abortAllAndAwait(long perProcessWaitMs) {
        abortAllAndAwait(perProcessWaitMs, false);
    }

    public static void abortAllAndAwait(long perProcessWaitMs, boolean forceWindowsSweep) {
        boolean hadLiveProcess = false;
        long waitMs = Math.max(200L, perProcessWaitMs);

        for (Process p : List.copyOf(TRACKED)) {
            if (p == null) {
                continue;
            }
            if (!p.isAlive()) {
                TRACKED.remove(p);
                continue;
            }
            hadLiveProcess = true;
            terminateNow(p, waitMs);
            if (p.isAlive()) {
                forceWindowsSweep = true;
            }
        }

        if (windowsHostUsed && (hadLiveProcess || forceWindowsSweep)) {
            sweepWindowsOrphans();
        }
    }

    /**
     * 清理仍残留在 Windows 宿主机上的本项目采集进程（仅按明确命令行特征匹配）。
     * <p>
     * 原生 Windows 下同样需要：应用被强杀 / 崩溃 / IDE 停止后，子进程 ffmpeg.exe
     * 不会随父进程自动退出，它会一直独占 DirectShow 摄像头，导致下次启动报
     * {@code Unable to BindToObject}（界面显示“摄像头被占用”）。
     */
    public static void sweepWindowsOrphans() {
        if (!WSL_HOST && !AppConfig.isWindows()) {
            return;
        }
        String projectRootWin = wslRootMarker();
        String rootClause = projectRootWin == null
                ? ""
                : " -or $cmd.Contains('" + projectRootWin.replace("'", "''") + "')";
        String psScript = "$procs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue; "
                + "foreach ($p in $procs) { "
                + "if ($p.ProcessId -eq $PID) { continue }; "
                + "$cmd = [string]$p.CommandLine; "
                + "if ($cmd -match 'Win32_Process') { continue }; "
                + "$isEchoFfmpeg = ($p.Name -ieq 'ffmpeg.exe') -and ("
                + "$cmd -match 'Echo-Meetingroom' -or "
                + "$cmd -match 'data[/\\\\](videos|audio|tmp)' -or "
                + "$cmd -match '-f mjpeg tcp://127\\.0\\.0\\.1:'"
                + rootClause
                + "); "
                + "$isEchoPs = ($p.Name -ieq 'powershell.exe') -and ($cmd -match 'echo_share_'); "
                + "$isEchoWhisper = ($p.Name -imatch 'whisper') -and ($cmd -match 'Echo-Meetingroom|whisper_in_|ggml-'); "
                + "if ($isEchoFfmpeg -or $isEchoPs -or $isEchoWhisper) { "
                + "try { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue } catch {} "
                + "} }";
        Process cleaner = null;
        try {
            cleaner = new ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-InputFormat", "None",
                    "-Command", psScript)
                    .redirectInput(AppConfig.nullInput())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!cleaner.waitFor(4, TimeUnit.SECONDS)) {
                cleaner.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (cleaner != null) {
                cleaner.destroyForcibly();
            }
        } catch (Exception ignored) {
        }
    }

    private static void waitQuietly(Process process, long timeoutMs) {
        try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeStreamsQuietly(Process process) {
        closeQuietly(process.getOutputStream());
        closeQuietly(process.getInputStream());
        closeQuietly(process.getErrorStream());
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean detectWsl() {
        if (AppConfig.isWindows()) {
            return false;
        }
        try {
            String rel = Files.readString(Path.of("/proc/sys/kernel/osrelease")).toLowerCase();
            return rel.contains("microsoft") || rel.contains("wsl");
        } catch (Exception e) {
            return false;
        }
    }

    private static String wslRootMarker() {
        try {
            String p = Path.of("").toAbsolutePath().normalize().toString();
            return p.replace('/', '\\');
        } catch (Exception e) {
            return null;
        }
    }
}
