package com.meeting.ui;

import com.meeting.config.AppConfig;
import com.meeting.dao.DbUtil;
import com.meeting.dao.UserDao;
import com.meeting.model.User;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.function.Consumer;

/**
 * 登录 / 注册界面（左侧品牌区 + 右侧 TabPane）。
 * <p>
 * 网络与数据库操作全部放在后台线程（{@link Task}），避免阻塞 JavaFX 应用线程。
 */
public class LoginView extends HBox {

    private final UserDao userDao = new UserDao();
    private final Consumer<User> onLoginSuccess;

    /** 关闭整个应用程序的回调（由 MainApp 注入）。 */
    private Runnable onQuit;

    /** 左侧品牌区的数据库状态提示（登录前即可看到连接情况）。 */
    private final Label dbStatus = new Label("正在检测数据库连接…");

    /* 登录表单 */
    private final TextField loginUsername = new TextField();
    private final PasswordField loginPassword = new PasswordField();
    private final Label loginMessage = new Label();
    private Button loginBtn;

    /* 注册表单 */
    private final TextField regUsername = new TextField();
    private final PasswordField regPassword = new PasswordField();
    private final PasswordField regPassword2 = new PasswordField();
    private final TextField regContact = new TextField();
    private final ComboBox<AccountType> regUserType = new ComboBox<>();
    private final Label regVipPreview = new Label();
    private final Label regMessage = new Label();
    private Button registerBtn;

    /** 注册时可选的开户类型（与会员天数绑定）。 */
    public enum AccountType {
        NORMAL("普通用户", 0),
        MONTH("月会员（30 天）", UserDao.PLAN_MONTH_DAYS),
        QUARTER("季会员（90 天）", UserDao.PLAN_QUARTER_DAYS),
        YEAR("年会员（120 天）", UserDao.PLAN_YEAR_DAYS);

        private final String label;
        private final int days;

        AccountType(String label, int days) {
            this.label = label;
            this.days = days;
        }

        public int days() {
            return days;
        }

        /** 普通用户存 NORMAL，其余均存 VIP。 */
        public String dbUserType() {
            return this == NORMAL ? User.TYPE_NORMAL : User.TYPE_VIP;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public LoginView(Consumer<User> onLoginSuccess) {
        this.onLoginSuccess = onLoginSuccess;

        setStyle("-fx-background-color: #f4f6fb;");

        getChildren().addAll(buildBrandPane(), buildFormPane());
        HBox.setHgrow(getChildren().get(0), Priority.NEVER);
        HBox.setHgrow(getChildren().get(1), Priority.ALWAYS);

        checkDatabaseAsync();
    }

    /**
     * 注入「退出程序」能力。
     * <p>
     * 供左侧品牌区的「退出程序」按钮使用，让用户在任何环境下都能退出，
     * 而不必依赖窗口右上角的 ×。
     */
    public void setOnQuit(Runnable onQuit) {
        this.onQuit = onQuit;
    }

    /* =========================================================
     *  左侧品牌区
     * ========================================================= */

    private Region buildBrandPane() {
        Label title = new Label(AppConfig.APP_NAME);
        title.setFont(Font.font("System", FontWeight.BOLD, 30));
        title.setStyle("-fx-text-fill: white;");

        Label slogan = new Label(AppConfig.APP_SLOGAN);
        slogan.setStyle("-fx-text-fill: rgba(255,255,255,0.92); -fx-font-size: 15px;");

        VBox highlights = new VBox(8,
                brandFeature("•  本地摄像头 + 麦克风实时预览与录制"),
                brandFeature("•  本地 Whisper 模型自动生成会议纪要"),
                brandFeature("•  历史会议检索与 Markdown 一键导出"));
        highlights.setPadding(new Insets(12, 0, 0, 0));

        Label version = new Label("v" + AppConfig.APP_VERSION + " · 面向对象程序设计期末实训");
        version.setStyle("-fx-text-fill: rgba(255,255,255,0.75); -fx-font-size: 12px;");

        // 关闭程序按钮：避免 WSLg / 远程桌面下点窗口 × 无响应时无法退出
        Button quitBtn = new Button("退出程序");
        quitBtn.getStyleClass().add("btn-quit-brand");
        quitBtn.setTooltip(new Tooltip("关闭并退出应用"));
        quitBtn.setOnAction(e -> {
            if (onQuit != null) {
                onQuit.run();
            }
        });

        Button diagBtn = new Button("环境诊断");
        diagBtn.getStyleClass().add("btn-quit-brand");
        diagBtn.setTooltip(new Tooltip("检查数据库、FFmpeg、Whisper、摄像头/麦克风是否就绪"));
        diagBtn.setOnAction(e -> EnvironmentDialog.show(
                getScene() == null ? null : getScene().getWindow()));

        HBox actions = new HBox(8, diagBtn, quitBtn);
        actions.setAlignment(Pos.CENTER_LEFT);

        dbStatus.setStyle("-fx-text-fill: rgba(255,255,255,0.88); -fx-font-size: 11.5px;");
        dbStatus.setWrapText(true);
        dbStatus.setMaxWidth(270);

        Separator sp = new Separator();
        sp.setMaxWidth(64);
        sp.setStyle("-fx-background-color: rgba(255,255,255,0.55);");

        Region spacer = new Region();
        VBox.setVgrow(spacer, Priority.ALWAYS);

        VBox box = new VBox(12, title, slogan, sp, highlights, spacer, dbStatus, version, actions);
        box.setAlignment(Pos.CENTER_LEFT);
        box.setPadding(new Insets(48, 36, 36, 36));
        box.setPrefWidth(330);
        box.setMinWidth(300);
        box.setStyle("-fx-background-color: linear-gradient(to bottom right, #4f7cf7, #2b4bd0);");

        return box;
    }

    private Label brandFeature(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-text-fill: rgba(255,255,255,0.88); -fx-font-size: 13px;");
        l.setWrapText(true);
        return l;
    }

    /* =========================================================
     *  右侧表单区
     * ========================================================= */

    private Region buildFormPane() {
        Tab loginTab = new Tab("登录", wrapScrollable(buildLoginForm()));
        loginTab.setClosable(false);

        Tab registerTab = new Tab("注册", wrapScrollable(buildRegisterForm()));
        registerTab.setClosable(false);

        TabPane tabPane = new TabPane(loginTab, registerTab);
        tabPane.getStyleClass().add("light-tabs");
        tabPane.setTabMinWidth(100);
        tabPane.setStyle("-fx-background-color: transparent;");

        VBox wrapper = new VBox(tabPane);
        wrapper.setAlignment(Pos.CENTER);
        wrapper.setPadding(new Insets(24, 40, 24, 40));
        wrapper.setMaxWidth(560);
        VBox.setVgrow(tabPane, Priority.ALWAYS);

        StackPane host = new StackPane(wrapper);
        host.setAlignment(Pos.CENTER);
        return host;
    }

    /**
     * 把表单包进透明 ScrollPane。
     * <p>
     * 目的：Windows 高 DPI 缩放（125% / 150%）或窗口高度不足时，
     * 底部按钮不会被裁切，用户可以滚动到它并点击。
     */
    private ScrollPane wrapScrollable(Region form) {
        ScrollPane scroll = new ScrollPane(form);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroll.setPannable(true);
        // 透明背景 + 透明边框，避免出现灰色内嵌块
        scroll.setStyle("-fx-background: transparent;"
                + "-fx-background-color: transparent;"
                + "-fx-border-color: transparent;"
                + "-fx-padding: 0;");
        scroll.setPadding(Insets.EMPTY);
        return scroll;
    }

    private Region buildLoginForm() {
        loginUsername.setPromptText("请输入用户名，如 admin");
        loginPassword.setPromptText("请输入密码（按 Enter 登录）");

        styleField(loginUsername);
        styleField(loginPassword);

        loginMessage.setStyle("-fx-text-fill: #d93025; -fx-font-size: 12.5px;");
        loginMessage.setWrapText(true);
        loginMessage.setMinHeight(22);

        loginBtn = new Button("登 录");
        loginBtn.setMaxWidth(Double.MAX_VALUE);
        stylePrimaryButton(loginBtn);
        loginBtn.setTooltip(new Tooltip("验证账号密码并进入主界面"));
        loginBtn.setOnAction(e -> doLogin());
        loginPassword.setOnAction(e -> doLogin());
        loginUsername.setOnAction(e -> loginPassword.requestFocus());

        Label hint = new Label("提示：内置演示账号 admin / 123456，也可切换「注册」创建新账号");
        hint.setStyle("-fx-text-fill: #5c647a; -fx-font-size: 12px;");
        hint.setWrapText(true);

        VBox box = new VBox(14,
                label("用户名"), loginUsername,
                label("密  码"), loginPassword,
                loginMessage,
                loginBtn,
                hint);
        box.setPadding(new Insets(28, 8, 8, 8));
        return box;
    }

    private Region buildRegisterForm() {
        regUsername.setPromptText("2-50 个字符，登录后不可修改");
        regPassword.setPromptText("至少 6 位");
        regPassword2.setPromptText("再次输入密码");
        regContact.setPromptText("手机号或邮箱（选填）");

        styleField(regUsername);
        styleField(regPassword);
        styleField(regPassword2);
        styleField(regContact);

        // 用户类型下拉框：选择会员则自动算好到期时间
        regUserType.getItems().setAll(AccountType.values());
        regUserType.setValue(AccountType.NORMAL);
        regUserType.setMaxWidth(Double.MAX_VALUE);
        regUserType.setPrefHeight(38);
        regUserType.setStyle("-fx-background-color: white;"
                + "-fx-border-color: #d7dbe6;"
                + "-fx-border-radius: 6;"
                + "-fx-background-radius: 6;"
                + "-fx-font-size: 13px;");
        regUserType.valueProperty().addListener((obs, oldV, newV) -> refreshVipPreview());

        regVipPreview.setStyle("-fx-text-fill: #1e7e34; -fx-font-size: 12px;");
        regVipPreview.setWrapText(true);
        regVipPreview.setMinHeight(20);
        refreshVipPreview();

        regMessage.setStyle("-fx-text-fill: #d93025; -fx-font-size: 12.5px;");
        regMessage.setWrapText(true);
        regMessage.setMinHeight(22);

        registerBtn = new Button("注 册");
        registerBtn.setMaxWidth(Double.MAX_VALUE);
        stylePrimaryButton(registerBtn);
        registerBtn.setOnAction(e -> doRegister());
        regPassword2.setOnAction(e -> doRegister());

        VBox box = new VBox(10,
                label("用户名"), regUsername,
                label("密  码"), regPassword,
                label("确认密码"), regPassword2,
                label("联系方式"), regContact,
                label("用户类型 / 会员套餐"), regUserType,
                regVipPreview,
                regMessage,
                registerBtn);
        box.setPadding(new Insets(20, 8, 8, 8));
        return box;
    }

    /** 会员到期时间预览（选普通用户时隐藏提示）。 */
    private void refreshVipPreview() {
        AccountType type = regUserType.getValue();
        if (type == null || type == AccountType.NORMAL) {
            regVipPreview.setText("当前选择：普通用户（可在登录后随时模拟充值会员）");
            regVipPreview.setStyle("-fx-text-fill: #5c647a; -fx-font-size: 12px;");
            return;
        }
        LocalDateTime start = LocalDateTime.now();
        LocalDateTime end = start.plusDays(type.days());
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
        regVipPreview.setText("✓ 会员生效：" + start.format(fmt)
                + "　到期：" + end.format(fmt)
                + "（共 " + type.days() + " 天）");
        regVipPreview.setStyle("-fx-text-fill: #1e7e34; -fx-font-size: 12px;");
    }

    /* =========================================================
     *  行为：登录
     * ========================================================= */

    private void doLogin() {
        if (loginBtn != null && loginBtn.isDisabled()) {
            return;
        }
        String username = loginUsername.getText().trim();
        String password = loginPassword.getText();

        if (username.isEmpty() || password.isEmpty()) {
            setMessage(loginMessage, "请输入用户名和密码。", false);
            return;
        }

        if (loginBtn != null) {
            loginBtn.setDisable(true);
        }
        setMessage(loginMessage, "正在验证…", true);
        Task<User> task = new Task<>() {
            @Override
            protected User call() throws Exception {
                return userDao.login(username, password).orElse(null);
            }
        };

        task.setOnSucceeded(e -> {
            User user = task.getValue();
            if (user == null) {
                if (loginBtn != null) {
                    loginBtn.setDisable(false);
                }
                setMessage(loginMessage, "用户名或密码错误。", false);
                loginPassword.clear();
                loginPassword.requestFocus();
            } else {
                setMessage(loginMessage, "登录成功，正在进入…", true);
                onLoginSuccess.accept(user);
            }
        });

        task.setOnFailed(e -> {
            if (loginBtn != null) {
                loginBtn.setDisable(false);
            }
            Throwable ex = task.getException();
            setMessage(loginMessage, "登录失败：" + rootMessage(ex), false);
        });

        runInBackground(task);
    }

    /* =========================================================
     *  行为：注册
     * ========================================================= */

    private void doRegister() {
        if (registerBtn != null && registerBtn.isDisabled()) {
            return;
        }
        String username = regUsername.getText().trim();
        String pwd1 = regPassword.getText();
        String pwd2 = regPassword2.getText();
        String contact = regContact.getText().trim();

        if (username.length() < 2 || username.length() > 50) {
            setMessage(regMessage, "用户名长度需在 2-50 个字符之间。", false);
            return;
        }
        if (pwd1.length() < 6) {
            setMessage(regMessage, "密码至少 6 位。", false);
            return;
        }
        if (pwd1.length() > 100) {
            setMessage(regMessage, "密码最多 100 位。", false);
            return;
        }
        if (contact.length() > 100) {
            setMessage(regMessage, "联系方式最多 100 个字符。", false);
            return;
        }
        if (!pwd1.equals(pwd2)) {
            setMessage(regMessage, "两次输入的密码不一致。", false);
            return;
        }

        if (registerBtn != null) {
            registerBtn.setDisable(true);
        }
        setMessage(regMessage, "正在注册…", true);
        AccountType accountType = regUserType.getValue();
        Task<Boolean> task = new Task<>() {
            @Override
            protected Boolean call() throws Exception {
                return userDao.register(username, pwd1, contact,
                        accountType.dbUserType(), accountType.days());
            }
        };

        task.setOnSucceeded(e -> {
            if (registerBtn != null) {
                registerBtn.setDisable(false);
            }
            if (Boolean.TRUE.equals(task.getValue())) {
                String tip = accountType == AccountType.NORMAL
                        ? "注册成功，请前往「登录」页签登录。"
                        : "注册成功（" + accountType + "），请前往「登录」页签登录。";
                setMessage(regMessage, tip, true);
                loginUsername.setText(username);
                loginPassword.clear();
                regUsername.clear();
                regPassword.clear();
                regPassword2.clear();
                regContact.clear();
                regUserType.setValue(AccountType.NORMAL);
            } else {
                setMessage(regMessage, "该用户名已被占用，请更换。", false);
            }
        });

        task.setOnFailed(e -> {
            if (registerBtn != null) {
                registerBtn.setDisable(false);
            }
            setMessage(regMessage, "注册失败：" + rootMessage(task.getException()), false);
        });

        runInBackground(task);
    }

    /* =========================================================
     *  小工具
     * ========================================================= */

    /** 后台检测数据库连接，更新左侧品牌区状态（成功绿色 / 失败红色）。 */
    private void checkDatabaseAsync() {
        Task<String> task = new Task<>() {
            @Override
            protected String call() {
                return DbUtil.statusMessage();
            }
        };
        task.setOnSucceeded(e -> {
            String msg = task.getValue();
            boolean ok = msg != null && !msg.startsWith("数据库连接失败");
            String shortMsg;
            if (ok) {
                String[] parts = msg.split(" · ");
                shortMsg = "● " + parts[0] + (parts.length > 1 ? " · " + parts[1] : "");
            } else {
                shortMsg = "● 数据库连接失败 · 点击「环境诊断」查看原因";
            }
            dbStatus.setText(shortMsg);
            dbStatus.setTooltip(new Tooltip(msg));
            dbStatus.setStyle(ok
                    ? "-fx-text-fill: #b6f0c0; -fx-font-size: 11.5px;"
                    : "-fx-text-fill: #ffd0cc; -fx-font-size: 11.5px;");
        });
        task.setOnFailed(e -> {
            dbStatus.setText("● 数据库状态未知 · 点击「环境诊断」查看原因");
            dbStatus.setStyle("-fx-text-fill: #ffd0cc; -fx-font-size: 11.5px;");
        });
        Thread t = new Thread(task, "db-status-check");
        t.setDaemon(true);
        t.start();
    }

    private void runInBackground(Task<?> task) {
        Thread t = new Thread(task, "login-task");
        t.setDaemon(true);
        t.start();
    }

    private void setMessage(Label label, String text, boolean success) {
        label.setText(text);
        label.setStyle(success
                ? "-fx-text-fill: #1e7e34; -fx-font-size: 12.5px;"
                : "-fx-text-fill: #d93025; -fx-font-size: 12.5px;");
    }

    private Label label(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-text-fill: #3d4459; -fx-font-size: 12.5px; -fx-font-weight: bold;");
        return l;
    }

    private void styleField(TextField field) {
        field.setPrefHeight(40);
        field.setStyle("-fx-background-color: white;"
                + "-fx-border-color: #d7dbe6;"
                + "-fx-border-radius: 6;"
                + "-fx-background-radius: 6;"
                + "-fx-padding: 0 12 0 12;"
                + "-fx-font-size: 13.5px;");
    }

    private void stylePrimaryButton(Button btn) {
        btn.setPrefHeight(42);
        btn.getStyleClass().add("btn-primary");
    }

    private String rootMessage(Throwable ex) {
        if (ex == null) {
            return "未知错误";
        }
        Throwable cur = ex;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return (msg == null || msg.isBlank()) ? cur.getClass().getSimpleName() : msg;
    }

    /** 应用启动时把焦点放到用户名输入框。 */
    public void focusFirstField() {
        Platform.runLater(loginUsername::requestFocus);
    }
}
