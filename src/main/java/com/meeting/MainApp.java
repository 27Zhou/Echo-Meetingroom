package com.meeting;

import com.meeting.config.AppConfig;
import com.meeting.model.User;
import com.meeting.ui.DashboardView;
import com.meeting.ui.LoginView;
import com.meeting.ui.MeetingRoomView;
import javafx.application.Application;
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
    private static final double DASHBOARD_WIDTH = 1100;
    private static final double DASHBOARD_HEIGHT = 700;

    private Stage primaryStage;
    private Scene scene;

    /** 当前正在展示的会议室视图；不在会议室时为 null。 */
    private MeetingRoomView activeRoom;

    @Override
    public void start(Stage stage) {
        this.primaryStage = stage;

        // 运行期目录（data/videos、data/audio…）不存在则创建
        AppConfig.ensureDataDirs();

        showLogin();

        stage.setTitle(AppConfig.APP_NAME + " · " + AppConfig.APP_SLOGAN);
        stage.setMinWidth(860);
        stage.setMinHeight(520);

        // 用户直接点窗口右上角 × 关闭时，先释放会议室资源（倒计时/抓屏线程/FFmpeg 子进程）
        stage.setOnCloseRequest(event -> releaseActiveRoom());

        stage.show();
    }

    /**
     * 释放会议室资源。窗口关闭或切回主界面时调用，确保不留孤儿 FFmpeg 进程。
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

    /** 显示登录界面（固定尺寸观感更好）。 */
    private void showLogin() {
        // 从会议室回到登录页前，先释放会议室资源
        releaseActiveRoom();

        LoginView loginView = new LoginView(this::showDashboard);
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
            primaryStage.setScene(scene);
            primaryStage.setMinWidth(860);
            primaryStage.setMinHeight(520);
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

    public static void main(String[] args) {
        launch(args);
    }
}
