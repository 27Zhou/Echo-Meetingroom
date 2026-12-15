package com.meeting;

import com.meeting.config.AppConfig;
import com.meeting.model.User;
import com.meeting.service.ProcessCleanup;
import com.meeting.ui.DashboardView;
import com.meeting.ui.DialogUtil;
import com.meeting.ui.LoginView;
import com.meeting.ui.MeetingRoomView;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.stage.Stage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 应用入口。
 * <p>
 * 链路：窗口启动 → 连接 MySQL → 登录 → 主界面 → （可选）进入会议室。
 * 运行方式：{@code mvn javafx:run}
 */
public class MainApp extends Application {

    private static final double LOGIN_WIDTH = 900;
    /**
     * 登录窗口高度。
     * 注册页包含 4 个输入框 + 用户类型下拉 + 有效期预览 + 按钮，
     * 560 在高 DPI 下会把「注 册」按钮挤出视野，故调大到 660。
     */
    private static final double LOGIN_HEIGHT = 660;
    private static final double DASHBOARD_WIDTH = 1140;
    private static final double DASHBOARD_HEIGHT = 730;

    private Stage primaryStage;
    private Scene scene;
    private FileChannel instanceLockChannel;
    private FileLock instanceLock;

    /** 当前正在展示的会议室视图；不在会议室时为 null。 */
    private volatile MeetingRoomView activeRoom;
    private volatile MeetingRoomView lastShuttingDownRoom;
    private volatile CompletableFuture<Void> roomShutdownFuture;

    /**
     * 退出流程是否已经开始。
     * <p>
     * {@code Platform.exit()} 会让主窗口隐藏，从而触发
     * {@code showingProperty} 的监听器再次调 {@link #quitApplication()}，
     * 形成重入。这个标志用于打断这条回路。
     */
    private final java.util.concurrent.atomic.AtomicBoolean exiting =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean shutdownHookRegistered =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    @Override
    public void start(Stage stage) {
        this.primaryStage = stage;

        // 运行期目录（data/videos、data/audio…）不存在则创建
        AppConfig.ensureDataDirs();
        System.out.println("[启动] JavaSound 录音可用=" + com.meeting.service.JavaSoundRecorder.isAvailable()
                + "，录音设备=" + com.meeting.service.JavaSoundRecorder.listCaptureDevices());
        try {
            if (!acquireInstanceLock()) {
                DialogUtil.alert(stage, Alert.AlertType.INFORMATION,
                        "EchoMeetingRoom 已运行",
                        "检测到已有应用实例",
                        "为避免摄像头、麦克风和录制文件冲突，请先关闭已打开的窗口。");
                Platform.exit();
                return;
            }
        } catch (IOException e) {
            DialogUtil.alert(stage, Alert.AlertType.ERROR,
                    "应用启动失败",
                    "无法锁定应用数据目录",
                    e.getMessage());
            Platform.exit();
            return;
        }

        registerShutdownHook();

        // 上次异常退出/被强杀可能遗留 ffmpeg.exe 仍占着摄像头（DirectShow 独占），
        // 后台清理一次，避免用户进入会议室时看到“摄像头被占用”。
        if (AppConfig.isWindowsFfmpeg()) {
            Thread staleCleanup = new Thread(ProcessCleanup::sweepWindowsOrphans,
                    "stale-capture-cleanup");
            staleCleanup.setDaemon(true);
            staleCleanup.start();
        }

        showLogin();

        stage.setTitle(AppConfig.APP_NAME + " · " + AppConfig.APP_SLOGAN);
        stage.setMinWidth(900);
        stage.setMinHeight(580);

        // 用户点窗口右上角 × 关闭时：
        //   1. 先释放会议室资源（内部已改为不阻塞，耗时任务丢后台）；
        //   2. 显式 Platform.exit() 夺回退出控制权。
        //
        // 为什么必须显式 exit：JavaFX 只在「最后一个窗口关闭」时自动 shutdown，
        // 但只要还有任何非守护线程存活（例如被阻塞的外部进程回调），
        // JVM 就会一直挂着不退。主动 exit + 看门狗，保证任何情况下都能把程序关掉。
        stage.setOnCloseRequest(event -> {
            event.consume();
            quitApplication();
        });

        // 兜底：某些窗口管理器（尤其是 WSLg / 远程桌面）不会把 × 转成
        // onCloseRequest，而是直接隐藏窗口。此时 JVM 仍在跑，
        // 用户看到的现象就是「窗口没了但程序还在」。
        //
        // ⚠️ 这个监听器必须防重入：quitApplication() 里的 hide()/Platform.exit()
        //    本身会让窗口隐藏，从而再次触发本监听器，形成「退出中又退出」。
        stage.showingProperty().addListener((obs, was, isNow) -> {
            if (was && !isNow && !exiting.get()) {
                Thread t = new Thread(() -> {
                    try {
                        Thread.sleep(600);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    if (!exiting.get()) {
                        try {
                            Platform.runLater(() -> {
                                if (!primaryStage.isShowing() && !exiting.get()) {
                                    quitOnFxThread();
                                }
                            });
                        } catch (IllegalStateException e) {
                            forceBackgroundExit();
                            return;
                        }
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        if (!exiting.get()) {
                            forceBackgroundExit();
                        }
                    }
                }, "window-hidden-exit");
                t.setDaemon(true);
                t.start();
            }
        });

        // 快捷键：Ctrl+Q 也能退出（终端用户友好）
        scene.getAccelerators().put(
                new javafx.scene.input.KeyCodeCombination(
                        javafx.scene.input.KeyCode.Q,
                        javafx.scene.input.KeyCombination.CONTROL_DOWN),
                this::quitApplication);

        stage.show();
    }

    /**
     * 释放会议室资源。窗口关闭或切回主界面时调用，确保不留孤儿 FFmpeg 进程。
     * <p>
     * 注意：{@link MeetingRoomView#shutdown()} 内部已经把耗时的子进程收尾
     * 交给后台线程，所以本方法本身很快返回。
     */
    private void releaseActiveRoom() {
        MeetingRoomView room = this.activeRoom;
        this.activeRoom = null;
        if (room != null) {
            this.lastShuttingDownRoom = room;
            try {
                this.roomShutdownFuture = room.shutdown();
            } catch (Exception e) {
                System.err.println("[MainApp] 关闭会议室时出错：" + e.getMessage());
            }
        }
    }

    private boolean acquireInstanceLock() throws IOException {
        Path lockPath = AppConfig.dataDir().resolve(".application.lock");
        Files.createDirectories(lockPath.getParent());
        instanceLockChannel = FileChannel.open(lockPath,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            instanceLock = instanceLockChannel.tryLock();
        } catch (OverlappingFileLockException e) {
            instanceLockChannel.close();
            instanceLockChannel = null;
            return false;
        } catch (IOException e) {
            instanceLockChannel.close();
            instanceLockChannel = null;
            throw e;
        }
        if (instanceLock == null) {
            instanceLockChannel.close();
            instanceLockChannel = null;
            return false;
        }
        return true;
    }

    private synchronized void releaseInstanceLock() {
        if (instanceLock != null) {
            try {
                instanceLock.release();
            } catch (IOException e) {
                System.err.println("[MainApp] 释放应用实例锁失败：" + e.getMessage());
            } finally {
                instanceLock = null;
            }
        }
        if (instanceLockChannel != null) {
            try {
                instanceLockChannel.close();
            } catch (IOException e) {
                System.err.println("[MainApp] 关闭应用实例锁文件失败：" + e.getMessage());
            } finally {
                instanceLockChannel = null;
            }
        }
    }

    /** 显示登录界面（固定尺寸观感更好）。 */
    private void showLogin() {
        if (exiting.get()) {
            return;
        }
        // 从会议室回到登录页前，先释放会议室资源
        releaseActiveRoom();

        LoginView loginView = new LoginView(this::showDashboard);
        // 左侧「退出程序」按钮：不依赖窗口管理器的 ×
        loginView.setOnQuit(this::quitApplication);
        switchRoot(loginView, LOGIN_WIDTH, LOGIN_HEIGHT, false);
        primaryStage.setTitle(AppConfig.APP_NAME + " · " + AppConfig.APP_SLOGAN);
        loginView.focusFirstField();
    }

    /** 登录成功后切换到主界面（允许任意缩放）。 */
    private void showDashboard(User user) {
        if (exiting.get()) {
            return;
        }
        // 回到主界面时清空并释放会议室
        releaseActiveRoom();

        DashboardView dashboard = new DashboardView(user, this::showLogin);

        // 会议视图切换：进入会议室替换根节点，离开时重建 Dashboard
        Consumer<Parent> enterMeeting = meetingView -> {
            if (exiting.get()) {
                return;
            }
            releaseActiveRoom();
            scene.setRoot(meetingView);
            // 记录当前会议室实例，供窗口关闭时释放资源
            activeRoom = (meetingView instanceof MeetingRoomView mrv) ? mrv : null;
            primaryStage.setTitle(AppConfig.APP_NAME + " · " + meetingViewTitle(meetingView));
        };
        Runnable backToHome = () -> showDashboard(user);

        dashboard.setMeetingNavigation(enterMeeting, backToHome);
        // 顶栏「关闭程序」按钮：不依赖窗口管理器的 ×
        dashboard.setOnQuit(this::quitApplication);

        switchRoot(dashboard, DASHBOARD_WIDTH, DASHBOARD_HEIGHT, true);
        primaryStage.setTitle(AppConfig.APP_NAME + " · " + user.getUsername());
    }

    private String meetingViewTitle(Parent root) {
        if (root instanceof MeetingRoomView mrv) {
            return mrv.getMeetingTitle();
        }
        return "会议";
    }

    /**
     * 切换根节点；首次创建 Scene，之后直接替换 root。
     *
     * @param resizable 登录页传 false（锁定尺寸），主界面传 true
     */
    private void switchRoot(Parent root, double width, double height, boolean resizable) {
        if (scene == null) {
            scene = new Scene(root, width, height);
            var css = MainApp.class.getResource("/styles/app.css");
            if (css != null) {
                scene.getStylesheets().add(css.toExternalForm());
            }
            primaryStage.setScene(scene);
            primaryStage.setMinWidth(900);
            primaryStage.setMinHeight(580);
        } else {
            scene.setRoot(root);
        }

        if (resizable) {
            primaryStage.setResizable(true);
            primaryStage.setWidth(Math.max(primaryStage.getWidth(), width));
            primaryStage.setHeight(Math.max(primaryStage.getHeight(), height));
        } else {
            primaryStage.setWidth(width);
            primaryStage.setHeight(height);
            primaryStage.setResizable(false);
            primaryStage.centerOnScreen();
        }
    }

    /**
     * JavaFX 平台退出时的兜底清理。
     * <p>
     * 正常情况下所有后台线程都是 daemon，{@link Platform#exit()} 后 JVM 会自行结束。
     * 但若某个第三方库/原生调用遗留了非守护线程（例如被阻塞的外部进程等待），
     * JVM 会一直挂住，用户看到的现象就是「窗口没了但进程关不掉」。
     * <p>
     * 这里先给正常退出 2 秒宽限，仍未结束则强制 {@code Runtime.halt}，
     * 保证任何情况下都能关闭。
     */
    /**
     * JavaFX 平台退出时的兜底清理。
     * <p>
     * 走到这里说明窗口已经关了。正常情况下所有后台线程都是 daemon，
     * JVM 会自行结束；但若某个外部子进程等待把非守护线程卡住了，
     * 进程就会「窗口没了但关不掉」。
     * <p>
     * 这里不等 FFmpeg 优雅收尾（最多给 2 秒），然后直接
     * {@code Runtime.halt} 强制结束。牺牲的是「极少数情况下录制文件
     * 最后几百毫秒没写完」，换来的是「100% 能关掉」。
     */
    @Override
    public void stop() {
        // 只在「不是走 quitApplication 退出」时才需要兜底。
        if (!exiting.compareAndSet(false, true)) {
            return;
        }

        MeetingRoomView room = this.activeRoom;
        this.activeRoom = null;
        CompletableFuture<Void> cleanup = this.roomShutdownFuture;
        if (room != null) {
            this.lastShuttingDownRoom = room;
            cleanup = room.shutdown();
            this.roomShutdownFuture = cleanup;
        } else {
            room = this.lastShuttingDownRoom;
        }

        startExitWatchdog(room, cleanup, 400, "app-exit-watchdog");
    }

    /**
     * 统一的「退出应用」入口。
     * <p>
     * 可从任意线程调用：若当前不在 FX 应用线程，会投递到 FX 线程执行，
     * 并附带超时兜底防止 FX 线程已被外部阻塞时无法退出。
     */
    private void quitApplication() {
        if (Platform.isFxApplicationThread()) {
            quitOnFxThread();
            return;
        }
        if (exiting.get()) {
            return;
        }
        try {
            Platform.runLater(this::quitOnFxThread);
        } catch (IllegalStateException e) {
            forceBackgroundExit();
            return;
        }
        Thread fallback = new Thread(() -> {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (!exiting.get()) {
                forceBackgroundExit();
            }
        }, "quit-fx-fallback");
        fallback.setDaemon(true);
        fallback.start();
    }

    private void quitOnFxThread() {
        // 已经开始了就不再重复触发
        if (!exiting.compareAndSet(false, true)) {
            return;
        }

        // 先关掉所有还开着的模态对话框（Alert / Dialog），避免嵌套事件循环导致异常。
        closeAllDialogs();

        // 立即隐藏主窗口，让用户感知窗口第一时间关闭
        if (primaryStage != null) {
            try {
                primaryStage.hide();
            } catch (Exception ignored) {
            }
        }

        // 在 FX 线程做毫秒级停止并把耗时子进程收尾交给后台线程
        final MeetingRoomView active = this.activeRoom;
        this.activeRoom = null;
        CompletableFuture<Void> cleanup = this.roomShutdownFuture;
        MeetingRoomView room = active;
        if (active != null) {
            this.lastShuttingDownRoom = active;
            try {
                cleanup = active.shutdown();
                this.roomShutdownFuture = cleanup;
            } catch (Exception e) {
                System.err.println("[MainApp] 关闭会议室时出错：" + e.getMessage());
            }
        } else {
            room = this.lastShuttingDownRoom;
        }

        startExitWatchdog(room, cleanup, room != null ? 300 : 500, "app-hard-exit");

        // 通过 runLater 让当前事件/嵌套事件循环退栈后再终止 JavaFX 平台
        Platform.runLater(Platform::exit);
    }

    /** FX 线程本身不可用时的兜底退出（例如窗口异常隐藏且 FX 线程被阻塞）。 */
    private void forceBackgroundExit() {
        if (!exiting.compareAndSet(false, true)) {
            return;
        }
        MeetingRoomView room = this.activeRoom;
        this.activeRoom = null;
        CompletableFuture<Void> cleanup = this.roomShutdownFuture;
        if (room != null) {
            this.lastShuttingDownRoom = room;
            cleanup = room.shutdownBackgroundOnly();
            this.roomShutdownFuture = cleanup;
        } else {
            room = this.lastShuttingDownRoom;
        }
        awaitAndFinalizeResources(room, cleanup, 4000);
        try {
            Platform.exit();
        } catch (Exception ignored) {
        }
        Runtime.getRuntime().halt(0);
    }

    /**
     * 注册 JVM 退出钩子，确保收到 SIGTERM / SIGINT（例如 {@code ./stop.sh} 或 Ctrl+C）时：
     * <ol>
     *   <li>能优雅停止正在运行的 FFmpeg / 抓屏子进程并释放实例锁；</li>
     *   <li>若其他原生关闭钩子（如 AWT {@code XToolkit-Shutdown-Thread}）卡死，看门狗仍会强制结束 JVM。</li>
     * </ol>
     */
    private void registerShutdownHook() {
        if (!shutdownHookRegistered.compareAndSet(false, true)) {
            return;
        }
        Thread hook = new Thread(() -> {
            if (!exiting.compareAndSet(false, true)) {
                awaitAndFinalizeResources(this.lastShuttingDownRoom, this.roomShutdownFuture, 2000);
                return;
            }

            MeetingRoomView room = this.activeRoom;
            this.activeRoom = null;
            CompletableFuture<Void> cleanup = this.roomShutdownFuture;
            if (room != null) {
                this.lastShuttingDownRoom = room;
                cleanup = room.shutdownBackgroundOnly();
                this.roomShutdownFuture = cleanup;
            } else {
                room = this.lastShuttingDownRoom;
            }

            startExitWatchdog(room, cleanup, 600, "sigterm-halt-watchdog");
            awaitAndFinalizeResources(room, cleanup, 4000);
        }, "app-jvm-shutdown-hook");
        Runtime.getRuntime().addShutdownHook(hook);
    }

    /** 启动后台看门狗：等待资源收尾后兜底 halt，防止原生钩子或非守护线程拖死进程。 */
    private void startExitWatchdog(MeetingRoomView room, CompletableFuture<Void> cleanup,
                                   long graceAfterMs, String threadName) {
        Thread watchdog = new Thread(() -> {
            awaitAndFinalizeResources(room, cleanup, 4000);
            try {
                Thread.sleep(graceAfterMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            Runtime.getRuntime().halt(0);
        }, threadName);
        watchdog.setDaemon(true);
        watchdog.start();
    }

    /** 等待后台收尾，超时后兜底强杀残留子进程（含 WSL 跨系统 Windows 进程）并释放单实例文件锁。 */
    private void awaitAndFinalizeResources(MeetingRoomView room, CompletableFuture<Void> cleanup,
                                           long timeoutMs) {
        boolean forceWindowsSweep = false;
        if (cleanup != null) {
            try {
                cleanup.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                forceWindowsSweep = true;
            }
        }
        MeetingRoomView targetRoom = room != null ? room : this.lastShuttingDownRoom;
        if (targetRoom != null) {
            targetRoom.forceAbortProcesses();
        }
        ProcessCleanup.abortAllAndAwait(1500, forceWindowsSweep);
        releaseInstanceLock();
    }

    /**
     * 关闭所有非主窗口（模态 Alert / Dialog）。
     * <p>
     * 只关 {@link Stage} 与 {@link javafx.stage.PopupWindow} 之外的窗口，
     * 主舞台由 {@link Platform#exit()} 负责，避免重复触发关闭事件。
     */
    /**
     * 关闭所有非主窗口（模态 Alert / Dialog）。
     * <p>
     * 只关主舞台之外的窗口；主舞台由 {@link Platform#exit()} 负责，
     * 避免重复触发关闭事件。
     * <p>
     * <b>两个必踩的坑</b>：
     * <ol>
     *   <li>{@code Window.getWindows()} 返回的是<b>活列表</b>，{@code hide()}
     *       会把窗口从中移除，边遍历边删会抛
     *       {@code IndexOutOfBoundsException}。必须先复制一份快照。</li>
     *   <li>对话框带嵌套事件循环，{@code hide()} 时若该循环已不在运行，
     *       会抛 {@code IllegalArgumentException: Key not associated with
     *       a running event loop}。所以每个窗口单独 try/catch，
     *       一个失败不影响其他窗口。</li>
     * </ol>
     */
    private void closeAllDialogs() {
        // 快照：hide() 会修改源列表
        final java.util.List<javafx.stage.Window> snapshot;
        try {
            snapshot = new java.util.ArrayList<>(javafx.stage.Window.getWindows());
        } catch (Exception e) {
            return;
        }

        for (javafx.stage.Window w : snapshot) {
            if (w == primaryStage || w == null) {
                continue;
            }
            try {
                if (w.isShowing()) {
                    w.hide();
                }
            } catch (Exception ignored) {
                // 单个窗口关不掉不应阻断退出流程
            }
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
