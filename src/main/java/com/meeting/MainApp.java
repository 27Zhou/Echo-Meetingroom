package com.meeting;

import com.meeting.config.AppConfig;
import com.meeting.model.User;
import com.meeting.ui.DashboardView;
import com.meeting.ui.LoginView;
import com.meeting.ui.MeetingRoomView;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;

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

    /** 当前正在展示的会议室视图；不在会议室时为 null。 */
    private MeetingRoomView activeRoom;

    /**
     * 退出流程是否已经开始。
     * <p>
     * {@code Platform.exit()} 会让主窗口隐藏，从而触发
     * {@code showingProperty} 的监听器再次调 {@link #quitApplication()}，
     * 形成重入。这个标志用于打断这条回路。
     */
    private final java.util.concurrent.atomic.AtomicBoolean exiting =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    @Override
    public void start(Stage stage) {
        this.primaryStage = stage;

        // 运行期目录（data/videos、data/audio…）不存在则创建
        AppConfig.ensureDataDirs();

        showLogin();

        stage.setTitle(AppConfig.APP_NAME + " · " + AppConfig.APP_SLOGAN);
        stage.setMinWidth(900);
        stage.setMinHeight(580);

        // 用户点窗口右上角 × 关闭时：
        //   1. 先释放会议室资源（内部已改为不阻塞，耗时任务丢后台）；
        //   2. 显式 Platform.exit() 夺回退出控制权。
        //
        // 为什么必须显式 exit：JavaFX 只在「最后一个窗口关闭」时自动 shutdown，
        // 但只要还有任何非守护线程存活（例如被阻塞的外量子进程回调），
        // JVM 就会一直挂着不退。主动 exit + stop() 里的看门狗，
        // 保证任何情况下都能把程序关掉。
        //
        // ⚠️ 这里绝不能 await 任何可能超过 100ms 的操作，
        //    否则用户会觉得「点了 × 但窗口卡住不动」。
        stage.setOnCloseRequest(event -> quitApplication());

        // 兜底：某些窗口管理器（尤其是 WSLg / 远程桌面）不会把 × 转成
        // onCloseRequest，而是直接隐藏窗口。此时 JVM 仍在跑，
        // 用户看到的现象就是「窗口没了但程序还在」。
        //
        // ⚠️ 这个监听器必须防重入：quitApplication() 里的 Platform.exit()
        //    本身会让窗口隐藏，从而再次触发本监听器，形成「退出中又退出」。
        stage.showingProperty().addListener((obs, was, isNow) -> {
            if (was && !isNow && !exiting.get()) {
                Thread t = new Thread(() -> {
                    try {
                        Thread.sleep(600);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    if (!primaryStage.isShowing() && !exiting.get()) {
                        quitApplication();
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
        if (activeRoom != null) {
            try {
                activeRoom.shutdown();
            } catch (Exception e) {
                System.err.println("[MainApp] 关闭会议室时出错：" + e.getMessage());
            } finally {
                activeRoom = null;
            }
        }
    }

    /**
     * 窗口关闭专用：先摘掉引用，确保即使 shutdown 内部出问题也不会重入。
     */
    private void releaseActiveRoomAsync() {
        MeetingRoomView room = this.activeRoom;
        this.activeRoom = null;
        if (room == null) {
            return;
        }
        try {
            room.shutdown();
        } catch (Exception e) {
            System.err.println("[MainApp] 关闭会议室时出错：" + e.getMessage());
        }
    }

    /** 显示登录界面（固定尺寸观感更好）。 */
    private void showLogin() {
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
        // 回到主界面时清空并释放会议室
        releaseActiveRoom();

        DashboardView dashboard = new DashboardView(user, this::showLogin);

        // 会议视图切换：进入会议室替换根节点，离开时重建 Dashboard
        Consumer<Parent> enterMeeting = meetingView -> {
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
        // 走 quitApplication 时它自己已经起了硬退出看门狗，
        // 这里再起一个只会互相抢，没有意义。
        if (exiting.get()) {
            return;
        }
        exiting.set(true);

        releaseActiveRoom();

        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            // 到这里说明还有东西拦着 JVM，强制结束不留余地
            Runtime.getRuntime().halt(0);
        }, "app-exit-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    /**
     * 统一的「退出应用」入口。
     * <p>
     * 除了窗口 × 会被调用，也供 UI 上的退出按钮与快捷键使用。
     * <p>
     * 三条硬性要求：
     * <ol>
     *   <li><b>不能被重入</b>——{@code Platform.exit()} 会触发窗口隐藏监听器，
     *       监听器又会想再退出一次，用 {@link #exiting} 打断；</li>
     *   <li><b>不能在 FX 线程上等待</b>——所有耗时收尾都在后台线程；</li>
     *   <li><b>必须真的结束进程</b>——某些环境下 {@code Platform.exit()} 之后
     *       JVM 仍被非守护线程拖住（实测会拖到 Maven 超时 30 秒），
     *       所以起一个看门狗定时 {@code halt}。</li>
     * </ol>
     */
    private void quitApplication() {
        // 已经开始了就不再重复触发
        if (!exiting.compareAndSet(false, true)) {
            return;
        }

        // 先关掉所有还开着的模态对话框（Alert / Dialog）。
        //
        // 为什么必须先关：JavaFX 的 Dialog 会开启一个嵌套事件循环
        // （enterNestedEventLoop），如果直接 Platform.exit() 把它掀掉，
        // 会在 FX 线程抛出
        //   IllegalArgumentException: Key not associated with a running event loop
        // 虽然最终仍能退出，但控制台一片红，用户以为崩了。
        closeAllDialogs();

        // 后台收尾：释放会议室（停 FFmpeg / 停预览 / 停抓屏）
        Thread cleanup = new Thread(() -> {
            try {
                releaseActiveRoomAsync();
            } catch (Exception ignored) {
            }
        }, "app-exit-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();

        // 看门狗放在最开始启动：无论后面卡在哪，1.8 秒后一定结束进程。
        //
        // 为什么要 halt 而不是等：实测在 WSL + Maven 环境下，
        // Platform.exit() 之后 JVM 要等近 30 秒才退出（Maven 侧的线程阻止），
        // 用户体验就是「窗口没了，但 ps 里进程还在」。
        // halt 会跳过 shutdown hook，代价是极端情况下录制文件最后
        // 几百毫秒没写完；但 cleanup 线程已经先启动去停 FFmpeg 了，
        // 1.8 秒足够它把 moov 写完。
        Thread hardExit = new Thread(() -> {
            try {
                Thread.sleep(1800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            Runtime.getRuntime().halt(0);
        }, "app-hard-exit");
        hardExit.setDaemon(true);
        hardExit.start();

        Platform.exit();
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
