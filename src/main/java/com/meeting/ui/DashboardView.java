package com.meeting.ui;

import com.meeting.config.AppConfig;
import com.meeting.model.User;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Separator;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;

import java.util.function.Consumer;

/**
 * 主界面框架（第一天只做骨架与占位）。
 * <p>
 * 结构：顶部用户栏（当前用户 / 会员状态 / 充值占位 / 退出登录）
 *      + 中部 TabPane（在线会议与屏幕共享、会议概要查询）。
 */
public class DashboardView extends BorderPane {

    private final User currentUser;
    private final Runnable onLogout;

    public DashboardView(User currentUser, Runnable onLogout) {
        this.currentUser = currentUser;
        this.onLogout = onLogout;

        setStyle("-fx-background-color: #f4f6fb;");
        setTop(buildHeader());
        setCenter(buildBody());
    }

    /* =========================================================
     *  顶部：用户栏
     * ========================================================= */

    private Region buildHeader() {
        Label appName = new Label(AppConfig.APP_NAME);
        appName.setFont(Font.font("System", FontWeight.BOLD, 17));
        appName.setStyle("-fx-text-fill: #1f2437;");

        Label appVersion = new Label("v" + AppConfig.APP_VERSION);
        appVersion.setStyle("-fx-text-fill: #9aa0b4; -fx-font-size: 11px;");

        VBox brand = new VBox(1, appName, appVersion);
        brand.setAlignment(Pos.CENTER_LEFT);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Label welcome = new Label("你好，" + currentUser.getUsername());
        welcome.setStyle("-fx-text-fill: #1f2437; -fx-font-size: 13px; -fx-font-weight: bold;");

        Label typeBadge = new Label(currentUser.displayUserType());
        typeBadge.setStyle(typeBadgeStyle(currentUser));

        Label vipStatus = new Label(currentUser.displayVipStatus());
        vipStatus.setStyle("-fx-text-fill: #6b7285; -fx-font-size: 11px;");

        VBox userInfo = new VBox(2, welcome, vipStatus);
        userInfo.setAlignment(Pos.CENTER_RIGHT);

        Button rechargeBtn = new Button("会员充值");
        rechargeBtn.setStyle("-fx-background-color: #ffb020;"
                + "-fx-text-fill: white;"
                + "-fx-font-size: 12px;"
                + "-fx-font-weight: bold;"
                + "-fx-background-radius: 5;"
                + "-fx-cursor: hand;"
                + "-fx-padding: 6 14 6 14;");
        // 占位：第 6 天接入充值/会员模块
        rechargeBtn.setOnAction(e -> showPlaceholder("会员充值", "会员充值与支付功能将在第 6 天接入。"));

        Button logoutBtn = new Button("退出登录");
        logoutBtn.setStyle("-fx-background-color: transparent;"
                + "-fx-border-color: #d7dbe6;"
                + "-fx-border-radius: 5;"
                + "-fx-text-fill: #4a5064;"
                + "-fx-font-size: 12px;"
                + "-fx-cursor: hand;"
                + "-fx-padding: 5 12 5 12;");
        logoutBtn.setOnAction(e -> onLogout.run());

        HBox bar = new HBox(12, brand, spacer, typeBadge, userInfo, rechargeBtn, logoutBtn);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(12, 20, 12, 20));
        bar.setStyle("-fx-background-color: white;"
                + "-fx-border-color: transparent transparent #e6e9f2 transparent;"
                + "-fx-border-width: 0 0 1 0;");
        return bar;
    }

    private String typeBadgeStyle(User user) {
        String color = user.isAdmin() ? "#e2467a" : (user.isVipActive() ? "#ff9a02" : "#8a90a2");
        return "-fx-background-color: " + color + "1a;"
                + "-fx-text-fill: " + color + ";"
                + "-fx-font-size: 11px;"
                + "-fx-font-weight: bold;"
                + "-fx-background-radius: 10;"
                + "-fx-padding: 3 10 3 10;";
    }

    /* =========================================================
     *  中部：功能 Tab
     * ========================================================= */

    private Region buildBody() {
        Tab meetingTab = new Tab("在线会议与屏幕共享", placeholder(
                "在线会议与屏幕共享",
                new String[]{
                        "· 创建 / 加入在线会议房间",
                        "· 本地屏幕共享与摄像头预览（JavaFX Media / 后续 FFmpeg）",
                        "· 一键开始录音录像，自动落盘到 data/videos"
                },
                "第 2 天开始实现"));

        Tab summaryTab = new Tab("会议概要查询",
                placeholder("会议概要查询", new String[]{
                        "· 按时间 / 标题 / 关键词检索历史会议",
                        "· 查看 Whisper 转写原文与自动生成的会议纪要",
                        "· 导出纪要文件（.txt / .md）"
                }, "第 4 天开始实现"));

        meetingTab.setClosable(false);
        summaryTab.setClosable(false);

        TabPane tabPane = new TabPane(meetingTab, summaryTab);
        tabPane.setTabMinWidth(150);
        tabPane.setStyle("-fx-background-color: transparent;");

        BorderPane wrapper = new BorderPane(tabPane);
        wrapper.setPadding(new Insets(8, 16, 16, 16));
        return wrapper;
    }

    /** 统一的"施工中"占位面板。 */
    private Region placeholder(String title, String[] bullets, String note) {
        Label titleLabel = new Label(title);
        titleLabel.setFont(Font.font("System", FontWeight.BOLD, 18));
        titleLabel.setStyle("-fx-text-fill: #1f2437;");

        VBox list = new VBox(8);
        for (String b : bullets) {
            Label item = new Label(b);
            item.setStyle("-fx-text-fill: #5b6178; -fx-font-size: 13px;");
            item.setWrapText(true);
            list.getChildren().add(item);
        }

        Separator sep = new Separator();
        sep.setMaxWidth(360);

        Label noteLabel = new Label("开发计划：" + note);
        noteLabel.setStyle("-fx-text-fill: #4f7cf7; -fx-font-size: 12px; -fx-font-weight: bold;");

        Label tipLabel = new Label("当前为第 1 天项目骨架，此模块界面待实现。");
        tipLabel.setStyle("-fx-text-fill: #9aa0b4; -fx-font-size: 12px;");

        VBox card = new VBox(14, titleLabel, sep, list, noteLabel, tipLabel);
        card.setPadding(new Insets(28, 32, 28, 32));
        card.setStyle("-fx-background-color: white;"
                + "-fx-background-radius: 8;"
                + "-fx-border-color: #e6e9f2;"
                + "-fx-border-radius: 8;");
        card.setMaxWidth(640);

        VBox host = new VBox(card);
        host.setAlignment(Pos.TOP_CENTER);
        host.setPadding(new Insets(24));
        return host;
    }

    private void showPlaceholder(String title, String content) {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(content);
        alert.showAndWait();
    }
}
