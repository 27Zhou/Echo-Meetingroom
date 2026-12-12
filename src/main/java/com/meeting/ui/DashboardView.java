package com.meeting.ui;

import com.meeting.config.AppConfig;
import com.meeting.dao.UserDao;
import com.meeting.model.User;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.Separator;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 主界面框架。
 * <p>
 * 结构：顶部用户栏（当前用户 / 会员状态 / 会员充值 / 退出登录）
 *      + 中部 TabPane（在线会议与屏幕共享、会议概要查询）。
 */
public class DashboardView extends BorderPane {

    private final UserDao userDao = new UserDao();
    private final User currentUser;
    private final Runnable onLogout;

    /* 会议视图切换回调（由 MainApp 注入，避免 UI 层反向依赖） */
    private Consumer<Parent> onEnterMeeting;
    private Runnable onBackToHome;

    /* 需要在充值后刷新的控件 */
    private final Label typeBadge = new Label();
    private final Label vipStatus = new Label();
    /** 大厅底部的会员状态条（充值后需与顶部同步刷新）。 */
    private final Label vipBar = new Label();

    public DashboardView(User currentUser, Runnable onLogout) {
        this.currentUser = currentUser;
        this.onLogout = onLogout;

        setStyle("-fx-background-color: #f4f6fb;");
        setTop(buildHeader());
        setCenter(buildBody());
        refreshUserArea();
    }

    /**
     * 注入会议视图切换能力：
     * {@code onEnterMeeting} 收到 {@link MeetingRoomView} 实例，由外层替换场景根节点；
     * {@code onBackToHome} 在会议结束后把外层切回本 Dashboard。
     */
    public void setMeetingNavigation(Consumer<Parent> onEnterMeeting, Runnable onBackToHome) {
        this.onEnterMeeting = onEnterMeeting;
        this.onBackToHome = onBackToHome;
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
        rechargeBtn.setOnAction(e -> showRechargeDialog());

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
        Tab meetingTab = new Tab("在线会议与屏幕共享", buildMeetingHome());
        Tab summaryTab = new Tab("会议概要查询", buildSummaryPlaceholder());

        meetingTab.setClosable(false);
        summaryTab.setClosable(false);

        TabPane tabPane = new TabPane(meetingTab, summaryTab);
        tabPane.setTabMinWidth(150);
        tabPane.setStyle("-fx-background-color: transparent;");

        BorderPane wrapper = new BorderPane(tabPane);
        wrapper.setPadding(new Insets(8, 16, 16, 16));
        return wrapper;
    }

    /* =========================================================
     *  会议主页（Zoom 风格：新建会议 / 加入 / 会员 / 纪要）
     * ========================================================= */

    private Region buildMeetingHome() {
        Label heading = new Label("开始一场会议");
        heading.setFont(Font.font("System", FontWeight.BOLD, 22));
        heading.setStyle("-fx-text-fill: #1f2437;");

        Label subHeading = new Label("选择下方任一入口，或在右侧查看你的会员状态");
        subHeading.setStyle("-fx-text-fill: #8a90a2; -fx-font-size: 13px;");

        VBox head = new VBox(4, heading, subHeading);
        head.setPadding(new Insets(0, 0, 18, 0));

        // 卡片一行两个，Zoom 大厅风格
        HBox row1 = new HBox(16,
                buildBigCard("📹", "开启新会议", "作为主持人创建会议房间",
                        "#4f7cf7", this::showNewMeetingDialog),
                buildBigCard("🔗", "加入会议", "输入会议号加入已有会议",
                        "#2ea043", this::showJoinMeetingDialog));

        HBox row2 = new HBox(16,
                buildBigCard("💎", "会员充值中心", "月 / 季 / 年三档套餐",
                        "#ffb020", this::showRechargeDialog),
                buildBigCard("📄", "历史会议纪要", "检索过往会议与转写文本",
                        "#7c5cf7", this::showSummaryEntry));

        row1.setAlignment(Pos.TOP_LEFT);
        row2.setAlignment(Pos.TOP_LEFT);

        // 会员状态条（内容由 refreshUserArea 统一刷新，保证与顶部一致）
        vipBar.setStyle("-fx-text-fill: #5b6178; -fx-font-size: 12px;"
                + "-fx-background-color: #eef1f8;"
                + "-fx-background-radius: 6;"
                + "-fx-padding: 10 14 10 14;");
        vipBar.setMaxWidth(Double.MAX_VALUE);
        vipBar.setWrapText(true);

        VBox body = new VBox(20, head, row1, row2, vipBar);
        body.setPadding(new Insets(28, 32, 28, 32));
        body.setStyle("-fx-background-color: white;"
                + "-fx-background-radius: 10;"
                + "-fx-border-color: #e6e9f2;"
                + "-fx-border-radius: 10;");
        body.setMaxWidth(960);

        VBox host = new VBox(body);
        host.setAlignment(Pos.TOP_CENTER);
        host.setPadding(new Insets(24));
        return host;
    }

    /** Zoom 风格大卡片按钮。 */
    private Region buildBigCard(String icon, String title, String desc,
                                String color, Runnable action) {
        Label iconLabel = new Label(icon);
        iconLabel.setStyle("-fx-font-size: 30px;");

        Label titleLabel = new Label(title);
        titleLabel.setFont(Font.font("System", FontWeight.BOLD, 16));
        titleLabel.setStyle("-fx-text-fill: #1f2437;");

        Label descLabel = new Label(desc);
        descLabel.setStyle("-fx-text-fill: #8a90a2; -fx-font-size: 12px;");
        descLabel.setWrapText(true);

        VBox textBox = new VBox(3, titleLabel, descLabel);

        HBox inner = new HBox(14, iconLabel, textBox);
        inner.setAlignment(Pos.CENTER_LEFT);
        inner.setPadding(new Insets(20, 22, 20, 22));

        HBox card = new HBox(inner);
        card.setAlignment(Pos.CENTER_LEFT);
        card.setPrefWidth(430);
        card.setPrefHeight(96);
        card.setStyle("-fx-background-color: white;"
                + "-fx-background-radius: 10;"
                + "-fx-border-color: #e6e9f2;"
                + "-fx-border-radius: 10;"
                + "-fx-border-width: 1;"
                + "-fx-cursor: hand;");
        card.setOnMouseEntered(e -> card.setStyle("-fx-background-color: white;"
                + "-fx-background-radius: 10;"
                + "-fx-border-color: " + color + ";"
                + "-fx-border-radius: 10;"
                + "-fx-border-width: 2;"
                + "-fx-cursor: hand;"
                + "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.10), 10, 0, 0, 3);"));
        card.setOnMouseExited(e -> card.setStyle("-fx-background-color: white;"
                + "-fx-background-radius: 10;"
                + "-fx-border-color: #e6e9f2;"
                + "-fx-border-radius: 10;"
                + "-fx-border-width: 1;"
                + "-fx-cursor: hand;"));
        card.setOnMouseClicked(e -> action.run());
        return card;
    }

    /** 「开启新会议」对话框：会议主题 + 倒计时时长。 */
    private void showNewMeetingDialog() {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("开启新会议");
        dialog.setHeaderText("设置会议信息");

        TextField titleField = new TextField(currentUser.getUsername() + " 的会议");
        titleField.setPromptText("请输入会议主题");
        titleField.setPrefHeight(36);

        ComboBox<Integer> durationBox = new ComboBox<>();
        durationBox.getItems().addAll(5, 15, 30, 60);
        durationBox.setValue(15);
        durationBox.setPrefHeight(36);
        durationBox.setMaxWidth(Double.MAX_VALUE);
        durationBox.setConverter(new javafx.util.StringConverter<>() {
            @Override
            public String toString(Integer v) {
                return v == null ? "" : v + " 分钟";
            }

            @Override
            public Integer fromString(String s) {
                return Integer.valueOf(s.replace(" 分钟", "").trim());
            }
        });

        VBox box = new VBox(12,
                new Label("会议主题"), titleField,
                new Label("会议倒计时时长"), durationBox,
                new Label("倒计时归零后会自动结束会议。"));
        box.getChildren().get(box.getChildren().size() - 1)
                .setStyle("-fx-text-fill: #9aa0b4; -fx-font-size: 11px;");
        box.setPadding(new Insets(12, 4, 4, 4));

        dialog.getDialogPane().setContent(box);
        ButtonType okType = new ButtonType("开启会议", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(okType, ButtonType.CANCEL);

        Optional<ButtonType> result = dialog.showAndWait();
        if (result.isEmpty() || result.get() != okType) {
            return;
        }

        String title = titleField.getText() == null ? "" : titleField.getText().trim();
        if (title.isEmpty()) {
            title = "未命名会议";
        }
        int minutes = durationBox.getValue() == null ? 15 : durationBox.getValue();
        enterMeetingRoom(title, minutes);
    }

    /** 「加入会议」对话框：会议号 / 主持人 IP + 端口。 */
    private void showJoinMeetingDialog() {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("加入会议");
        dialog.setHeaderText("输入会议信息");

        TextField hostField = new TextField("127.0.0.1");
        hostField.setPrefHeight(36);

        TextField portField = new TextField("8888");
        portField.setPrefHeight(36);

        TextField titleField = new TextField("加入的会议");
        titleField.setPrefHeight(36);

        ComboBox<Integer> durationBox = new ComboBox<>();
        durationBox.getItems().addAll(5, 15, 30, 60);
        durationBox.setValue(15);
        durationBox.setPrefHeight(36);
        durationBox.setMaxWidth(Double.MAX_VALUE);

        VBox box = new VBox(10,
                new Label("主持人 IP"), hostField,
                new Label("端口"), portField,
                new Label("会议主题（本地显示用）"), titleField,
                new Label("本地倒计时（分钟）"), durationBox,
                new Label("本版本为单机演示：跨机 TCP 互联将在后续版本接入，"
                        + "当前会直接进入本地会议室界面。"));
        Label joinHint = (Label) box.getChildren().get(box.getChildren().size() - 1);
        joinHint.setStyle("-fx-text-fill: #9aa0b4; -fx-font-size: 11px;");
        joinHint.setWrapText(true);
        box.setPadding(new Insets(12, 4, 4, 4));

        dialog.getDialogPane().setContent(box);
        ButtonType okType = new ButtonType("加入会议", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(okType, ButtonType.CANCEL);

        Optional<ButtonType> result = dialog.showAndWait();
        if (result.isEmpty() || result.get() != okType) {
            return;
        }

        String host = hostField.getText() == null ? "127.0.0.1" : hostField.getText().trim();
        String port = portField.getText() == null ? "8888" : portField.getText().trim();
        String title = titleField.getText() == null ? "加入的会议" : titleField.getText().trim();
        int minutes = durationBox.getValue() == null ? 15 : durationBox.getValue();

        Alert note = new Alert(Alert.AlertType.INFORMATION);
        note.setTitle("单机演示模式");
        note.setHeaderText("已记录目标：" + host + ":" + port);
        note.setContentText("当前版本尚未接入跨机 TCP 通信，将直接进入本地会议室界面。\n"
                + "跨机互联功能计划在后续版本实现。");
        note.showAndWait();

        enterMeetingRoom(title, minutes);
    }

    /** 进入会议室视图（替换整个场景根节点，由 MainApp 注入的回调处理）。 */
    private void enterMeetingRoom(String title, int minutes) {
        if (onEnterMeeting == null) {
            showPlaceholder("无法进入会议", "未配置会议视图切换回调。");
            return;
        }
        onEnterMeeting.accept(new MeetingRoomView(currentUser, title, minutes, onBackToHome));
    }

    private void showSummaryEntry() {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("历史会议纪要");
        alert.setHeaderText("功能开发中");
        alert.setContentText("会议纪要检索将在语音转写（OpenAI Whisper API）接入后一并上线。\n"
                + "当前可先通过「会议概要查询」页签查看框架界面。");
        alert.showAndWait();
    }

    /** 会议概要查询页占位。 */
    private Region buildSummaryPlaceholder() {
        return placeholder("会议概要查询", new String[]{
                "· 按时间 / 标题 / 关键词检索历史会议",
                "· 查看 Whisper 转写原文与自动生成的会议纪要",
                "· 导出纪要文件（.txt / .md）"
        }, "第 4 天开始实现");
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

        Label tipLabel = new Label("此模块计划在后续步骤接入，当前为界面框架。");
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

    /* =========================================================
     *  会员充值
     * ========================================================= */

    /** 刷新顶部用户区（类型徽章 + 会员状态文案）与大厅底部状态条。 */
    private void refreshUserArea() {
        typeBadge.setText(currentUser.displayUserType());
        typeBadge.setStyle(typeBadgeStyle(currentUser));
        vipStatus.setText(currentUser.displayVipStatus());
        vipBar.setText(currentUser.getUsername() + " · "
                + currentUser.displayUserType() + " · " + currentUser.displayVipStatus());
    }

    /** 会员充值弹窗：月 / 季 / 年三档，确认后直接写库。 */
    private void showRechargeDialog() {
        if (currentUser.getId() <= 0) {
            showPlaceholder("无法充值", "当前用户缺少数据库 id，请重新登录后再试。");
            return;
        }

        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("会员充值中心");
        dialog.setHeaderText("为「" + currentUser.getUsername() + "」选择充值套餐");

        VBox planBox = new VBox(10);
        planBox.setPadding(new Insets(8, 4, 4, 4));

        Label curLabel = new Label("当前状态：" + currentUser.displayVipStatus());
        curLabel.setStyle("-fx-text-fill: #4a5064; -fx-font-size: 12px; -fx-font-weight: bold;");

        VBox cards = new VBox(10,
                buildPlanCard("月会员", 30, "¥ 29", "#4f7cf7", dialog),
                buildPlanCard("季会员", 90, "¥ 79", "#7c5cf7", dialog),
                buildPlanCard("年会员", 120, "¥ 259", "#e2467a", dialog));

        planBox.getChildren().addAll(curLabel, new Separator(), cards,
                new Label("提示：模拟支付，点击套餐后确认即直接写入数据库。"));
        planBox.getChildren().get(planBox.getChildren().size() - 1)
                .setStyle("-fx-text-fill: #9aa0b4; -fx-font-size: 11px;");

        dialog.getDialogPane().setContent(planBox);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CANCEL);
        if (dialog.getDialogPane().lookupButton(ButtonType.CANCEL) instanceof Button b) {
            b.setText("关闭");
        }
        dialog.showAndWait();
    }

    /** 单个套餐卡片；点击后走确认流程。 */
    private Region buildPlanCard(String planName, int days, String price,
                                 String color, Dialog<ButtonType> dialog) {
        Label nameLabel = new Label(planName);
        nameLabel.setStyle("-fx-text-fill: white; -fx-font-size: 15px; -fx-font-weight: bold;");

        Label daysLabel = new Label(days + " 天");
        daysLabel.setStyle("-fx-text-fill: rgba(255,255,255,0.9); -fx-font-size: 12px;");

        Label priceLabel = new Label(price);
        priceLabel.setStyle("-fx-text-fill: white; -fx-font-size: 20px; -fx-font-weight: bold;");

        VBox left = new VBox(2, nameLabel, daysLabel);
        left.setAlignment(Pos.CENTER_LEFT);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox card = new HBox(12, left, spacer, priceLabel);
        card.setAlignment(Pos.CENTER_LEFT);
        card.setPadding(new Insets(14, 18, 14, 18));
        card.setPrefWidth(360);
        card.setStyle("-fx-background-color: " + color + ";"
                + "-fx-background-radius: 8;"
                + "-fx-cursor: hand;");
        card.setOnMouseClicked(e -> {
            dialog.close();
            doRecharge(planName, days);
        });
        card.setOnMouseEntered(e -> card.setOpacity(0.88));
        card.setOnMouseExited(e -> card.setOpacity(1.0));
        return card;
    }

    /** 二次确认后执行充值。 */
    private void doRecharge(String planName, int days) {
        boolean isAdmin = currentUser.isAdmin();

        String newEndText = isAdmin
                ? "不适用（管理员无到期限制）"
                : (currentUser.isVipActive() && currentUser.getVipEndTime() != null
                    ? currentUser.getVipEndTime().plusDays(days)
                      .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                    : LocalDateTime.now().plusDays(days)
                      .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));

        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
        confirm.setTitle("确认充值");
        confirm.setHeaderText("确认开通「" + planName + "」？");
        confirm.setContentText((isAdmin
                ? "当前为永久管理员账号，此操作仅用于演示充值流程。\n\n"
                : "套餐时长：" + days + " 天\n充值后到期时间：" + newEndText + "\n\n")
                + "（模拟支付，不产生真实扣款）");
        Optional<ButtonType> result = confirm.showAndWait();
        if (result.isEmpty() || result.get() != ButtonType.OK) {
            return;
        }

        Task<Optional<LocalDateTime>> task = new Task<>() {
            @Override
            protected Optional<LocalDateTime> call() throws Exception {
                return userDao.rechargeVipAndSync(currentUser, planName, days);
            }
        };

        task.setOnSucceeded(e -> {
            Optional<LocalDateTime> newEnd = task.getValue();
            refreshUserArea();
            if (newEnd.isPresent()) {
                Alert ok = new Alert(Alert.AlertType.INFORMATION);
                ok.setTitle("充值成功");
                ok.setHeaderText("「" + planName + "」已生效");
                ok.setContentText((isAdmin
                        ? "管理员账号已演示充值流程，权限保持不变。\n"
                        : "到期时间：" + newEnd.get()
                          .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + "\n")
                        + "当前状态：" + currentUser.displayVipStatus());
                ok.showAndWait();
            } else {
                showPlaceholder("充值失败", "数据库中未找到该用户，请重新登录。");
            }
        });

        task.setOnFailed(e -> {
            Throwable ex = task.getException();
            Throwable cur = ex;
            while (cur != null && cur.getCause() != null && cur.getCause() != cur) {
                cur = cur.getCause();
            }
            showPlaceholder("充值失败", "原因：" + (cur == null ? "未知错误" : cur.getMessage()));
        });

        Thread t = new Thread(task, "recharge-task");
        t.setDaemon(true);
        t.start();
    }
}
