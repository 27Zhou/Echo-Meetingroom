package com.meeting;

import com.meeting.config.AppConfig;
import com.meeting.model.User;
import com.meeting.ui.DashboardView;
import com.meeting.ui.LoginView;
import javafx.application.Application;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;

/**
 * 应用入口。
 * <p>
 * 第一天跑通的链路：窗口启动 → 连接 MySQL → 登录 → 进入主界面。
 * 运行方式：{@code mvn javafx:run}
 */
public class MainApp extends Application {

    private static final double LOGIN_WIDTH = 900;
    private static final double LOGIN_HEIGHT = 560;
    private static final double DASHBOARD_WIDTH = 1100;
    private static final double DASHBOARD_HEIGHT = 700;

    private Stage primaryStage;
    private Scene scene;

    @Override
    public void start(Stage stage) {
        this.primaryStage = stage;

        // 运行期目录（data/videos、data/audio…）不存在则创建
        AppConfig.ensureDataDirs();

        showLogin();

        stage.setTitle(AppConfig.APP_NAME + " · " + AppConfig.APP_SLOGAN);
        stage.setMinWidth(860);
        stage.setMinHeight(520);
        stage.show();
    }

    /** 显示登录界面（固定尺寸观感更好）。 */
    private void showLogin() {
        LoginView loginView = new LoginView(this::showDashboard);
        switchRoot(loginView, LOGIN_WIDTH, LOGIN_HEIGHT, false);
        primaryStage.setTitle(AppConfig.APP_NAME + " · " + AppConfig.APP_SLOGAN);
        loginView.focusFirstField();
    }

    /** 登录成功后切换到主界面（允许任意缩放）。 */
    private void showDashboard(User user) {
        DashboardView dashboard = new DashboardView(user, this::showLogin);
        switchRoot(dashboard, DASHBOARD_WIDTH, DASHBOARD_HEIGHT, true);
        primaryStage.setTitle(AppConfig.APP_NAME + " · " + user.getUsername());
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
