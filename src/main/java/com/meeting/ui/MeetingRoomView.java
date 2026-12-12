package com.meeting.ui;

import com.meeting.config.AppConfig;
import com.meeting.model.User;
import com.meeting.service.FfmpegService;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.TextArea;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.util.Duration;

import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Zoom 风格会议室界面。
 * <p>
 * 布局：
 * <pre>
 * ┌─────────────────────────────────────────────────────┐
 * │ 顶部栏：会议主题 | 会议ID | ⏺录制中 | 倒计时 04:59   │
 * ├──────────────────────────────────────┬──────────────┤
 * │                                      │  参会成员     │
 * │        中央画布（屏幕共享预览）        ├──────────────┤
 * │                                      │  文字聊天     │
 * ├──────────────────────────────────────┴──────────────┤
 * │        底部悬浮控制栏：麦克风 摄像头 共享 录制 结束   │
 * └─────────────────────────────────────────────────────┘
 * </pre>
 * <p>
 * 第 2 天范围：本地单机演示。屏幕共享用 {@link Robot} 抓屏，录制用
 * {@link FfmpegService} 采集本机摄像头与麦克风，不做跨机 TCP 传输。
 */
public class MeetingRoomView extends BorderPane {

    /** 共享帧率（抓屏 + 编码），过高会卡顿。 */
    private static final int SHARE_FPS = 6;
    /** 共享画面最长边像素，超出则等比缩小以降低内存占用。 */
    private static final int SHARE_MAX_EDGE = 1280;

    private final User currentUser;
    private final String meetingTitle;
    private final int totalMinutes;
    private final Runnable onExit;

    private final FfmpegService ffmpegService = new FfmpegService();

    /* ---------- 倒计时 ---------- */
    private Timeline countdownTimeline;
    private int remainingSeconds;

    /* ---------- 屏幕共享 ---------- */
    private ScheduledExecutorService shareExecutor;
    private ScheduledFuture<?> shareFuture;
    private volatile boolean sharing = false;
    private final ImageView canvas = new ImageView();
    private final StackPane canvasHost = new StackPane();
    private final Label canvasPlaceholder = new Label("屏幕共享已关闭");

    /* ---------- 录制 ---------- */
    private FfmpegService.RecordingSession session;
    private Timeline recordClockTimeline;
    private int recordedSeconds = 0;
    private final Label recordBadge = new Label();

    /* ---------- 顶部控件 ---------- */
    private final Label countdownLabel = new Label();
    private final Label memberCountLabel = new Label();

    /* ---------- 底部按钮 ---------- */
    private Button micBtn;
    private Button camBtn;
    private Button shareBtn;
    private Button recordBtn;
    private Button leaveBtn;

    private boolean micOn = true;
    private boolean camOn = true;

    /* ---------- 聊天 ---------- */
    private final TextArea chatArea = new TextArea();
    private final TextArea chatInput = new TextArea();

    public MeetingRoomView(User currentUser, String meetingTitle,
                           int totalMinutes, Runnable onExit) {
        this.currentUser = currentUser;
        this.meetingTitle = (meetingTitle == null || meetingTitle.isBlank())
                ? "未命名会议" : meetingTitle.trim();
        this.totalMinutes = Math.max(1, totalMinutes);
        this.onExit = onExit;

        this.remainingSeconds = this.totalMinutes * 60;

        setStyle("-fx-background-color: #1a1a1e;");
        setTop(buildTopBar());
        setCenter(buildCenter());
        setBottom(buildControlBar());

        startCountdown();
        appendChat("系统", "会议已创建，倒计时 " + this.totalMinutes + " 分钟。");

        Platform.runLater(this::updateCanvasPlaceholder);
    }

    /* =========================================================
     *  顶部栏
     * ========================================================= */

    private Region buildTopBar() {
        Label titleLabel = new Label(meetingTitle);
        titleLabel.setFont(Font.font("System", FontWeight.BOLD, 16));
        titleLabel.setStyle("-fx-text-fill: #f2f2f5;");

        Label meetingId = new Label("会议 ID: " + buildMeetingId());
        meetingId.setStyle("-fx-text-fill: #8a8a95; -fx-font-size: 11px;");

        VBox titleBox = new VBox(1, titleLabel, meetingId);
        titleBox.setAlignment(Pos.CENTER_LEFT);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        // 录制红点
        recordBadge.setText("● 未录制");
        recordBadge.setStyle(recordBadgeStyle(false));

        // 倒计时
        countdownLabel.setFont(Font.font("Consolas", FontWeight.BOLD, 18));
        countdownLabel.setStyle("-fx-text-fill: #7ee787;");
        countdownLabel.setText(formatTime(remainingSeconds));

        Label countdownHint = new Label("剩余时间");
        countdownHint.setStyle("-fx-text-fill: #6b6b76; -fx-font-size: 10px;");

        VBox countdownBox = new VBox(0, countdownLabel, countdownHint);
        countdownBox.setAlignment(Pos.CENTER_RIGHT);

        HBox bar = new HBox(16, titleBox, spacer, recordBadge, new Separator(
                javafx.geometry.Orientation.VERTICAL), countdownBox);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(12, 20, 12, 20));
        bar.setStyle("-fx-background-color: #252529;"
                + "-fx-border-color: transparent transparent #33333a transparent;"
                + "-fx-border-width: 0 0 1 0;");
        return bar;
    }

    private String recordBadgeStyle(boolean recording) {
        if (recording) {
            return "-fx-text-fill: #ff5c5c; -fx-font-size: 12px; -fx-font-weight: bold;"
                    + "-fx-background-color: rgba(255,92,92,0.14);"
                    + "-fx-background-radius: 10; -fx-padding: 3 10 3 10;";
        }
        return "-fx-text-fill: #7a7a85; -fx-font-size: 12px;"
                + "-fx-background-color: rgba(255,255,255,0.05);"
                + "-fx-background-radius: 10; -fx-padding: 3 10 3 10;";
    }

    /* =========================================================
     *  中央：画布 + 右侧边栏
     * ========================================================= */

    private Region buildCenter() {
        canvas.setPreserveRatio(true);
        canvas.setSmooth(true);
        canvas.fitWidthProperty().bind(canvasHost.widthProperty().subtract(32));
        canvas.fitHeightProperty().bind(canvasHost.heightProperty().subtract(32));

        canvasPlaceholder.setStyle("-fx-text-fill: #5a5a66; -fx-font-size: 14px;");
        canvasPlaceholder.setWrapText(true);
        canvasPlaceholder.setMaxWidth(420);
        canvasPlaceholder.setAlignment(Pos.CENTER);

        canvasHost.getChildren().addAll(canvas, canvasPlaceholder);
        canvasHost.setAlignment(Pos.CENTER);
        canvasHost.setStyle("-fx-background-color: #121216; -fx-background-radius: 8;");
        canvasHost.setPadding(new Insets(16));

        BorderPane main = new BorderPane(canvasHost);
        BorderPane.setMargin(canvasHost, new Insets(14, 8, 8, 14));

        HBox row = new HBox(main, buildSideBar());
        HBox.setHgrow(main, Priority.ALWAYS);
        return row;
    }

    private Region buildSideBar() {
        // ---------- 成员列表 ----------
        Label membersTitle = new Label("参会成员");
        membersTitle.setStyle("-fx-text-fill: #c9c9d1; -fx-font-size: 12px; -fx-font-weight: bold;");

        memberCountLabel.setText("1 人");
        memberCountLabel.setStyle("-fx-text-fill: #7a7a85; -fx-font-size: 11px;");

        Region membersSpacer = new Region();
        HBox.setHgrow(membersSpacer, Priority.ALWAYS);

        HBox membersHeader = new HBox(8, membersTitle, membersSpacer, memberCountLabel);
        membersHeader.setAlignment(Pos.CENTER_LEFT);

        VBox memberList = new VBox(6);
        memberList.getChildren().addAll(
                buildMemberRow(currentUser.getUsername() + "（我）",
                        currentUser.displayUserType(), true),
                buildMemberRow("等待其他参会者加入…", "", false));
        memberList.setPadding(new Insets(8, 0, 0, 0));

        // ---------- 聊天 ----------
        Label chatTitle = new Label("文字聊天");
        chatTitle.setStyle("-fx-text-fill: #c9c9d1; -fx-font-size: 12px; -fx-font-weight: bold;");

        chatArea.setEditable(false);
        chatArea.setWrapText(true);
        chatArea.setStyle("-fx-control-inner-background: #1e1e23;"
                + "-fx-text-fill: #d5d5dd;"
                + "-fx-font-size: 12px;"
                + "-fx-background-color: #1e1e23;"
                + "-fx-border-color: #33333a;"
                + "-fx-border-radius: 6;");
        VBox.setVgrow(chatArea, Priority.ALWAYS);

        chatInput.setPromptText("输入消息，Enter 发送");
        chatInput.setPrefRowCount(2);
        chatInput.setWrapText(true);
        chatInput.setStyle("-fx-control-inner-background: #26262c;"
                + "-fx-text-fill: #e4e4ea;"
                + "-fx-font-size: 12px;"
                + "-fx-background-color: #26262c;"
                + "-fx-border-color: #3a3a44;"
                + "-fx-border-radius: 6;");
        chatInput.setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ENTER && !e.isShiftDown()) {
                e.consume();
                sendChat();
            }
        });

        Button sendBtn = new Button("发送");
        sendBtn.setStyle("-fx-background-color: #4f7cf7; -fx-text-fill: white;"
                + "-fx-font-size: 12px; -fx-background-radius: 5; -fx-cursor: hand;");
        sendBtn.setOnAction(e -> sendChat());

        Region sendSpacer = new Region();
        HBox.setHgrow(sendSpacer, Priority.ALWAYS);

        HBox sendRow = new HBox(8, sendSpacer, sendBtn);
        sendRow.setAlignment(Pos.CENTER_RIGHT);

        VBox chatBox = new VBox(8, chatTitle, chatArea, chatInput, sendRow);
        VBox.setVgrow(chatArea, Priority.ALWAYS);

        ScrollPane scroll = new ScrollPane(chatBox);
        scroll.setFitToWidth(true);
        scroll.setFitToHeight(true);
        scroll.setStyle("-fx-background-color: transparent; -fx-background: transparent;");

        VBox side = new VBox(14, membersHeader, memberList, new Separator(), scroll);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        side.setPadding(new Insets(14, 14, 8, 10));
        side.setPrefWidth(300);
        side.setMinWidth(260);
        side.setMaxWidth(340);
        side.setStyle("-fx-background-color: #202024; -fx-background-radius: 8;");
        BorderPane.setMargin(side, new Insets(14, 14, 8, 8));
        return side;
    }

    private Region buildMemberRow(String name, String tag, boolean isHost) {
        Label dot = new Label(isHost ? "👤" : "·");
        dot.setStyle("-fx-text-fill: #8a8a95; -fx-font-size: 12px;");

        Label nameLabel = new Label(name);
        nameLabel.setStyle("-fx-text-fill: " + (isHost ? "#e4e4ea" : "#5a5a66")
                + "; -fx-font-size: 12px;");

        HBox row = new HBox(6, dot, nameLabel);
        if (tag != null && !tag.isBlank()) {
            Label tagLabel = new Label(tag);
            tagLabel.setStyle("-fx-text-fill: #7ee787; -fx-font-size: 10px;"
                    + "-fx-background-color: rgba(126,231,135,0.12);"
                    + "-fx-background-radius: 8; -fx-padding: 1 6 1 6;");
            row.getChildren().add(tagLabel);
        }
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    /* =========================================================
     *  底部控制栏
     * ========================================================= */

    private Region buildControlBar() {
        micBtn = buildToolButton("🎤 麦克风", true);
        micBtn.setOnAction(e -> toggleMic());

        camBtn = buildToolButton("📷 摄像头", true);
        camBtn.setOnAction(e -> toggleCamera());

        shareBtn = buildToolButton("🖥 共享屏幕", false);
        shareBtn.setOnAction(e -> toggleScreenShare());

        recordBtn = buildToolButton("⏺ 开始录制", false);
        recordBtn.setStyle(toolButtonStyle(false).replace("#33333d", "#3d2a2a"));
        recordBtn.setOnAction(e -> toggleRecording());

        leaveBtn = new Button("结束会议");
        leaveBtn.setStyle("-fx-background-color: #e2465c;"
                + "-fx-text-fill: white;"
                + "-fx-font-size: 13px;"
                + "-fx-font-weight: bold;"
                + "-fx-background-radius: 22;"
                + "-fx-cursor: hand;"
                + "-fx-padding: 10 22 10 22;");
        leaveBtn.setOnAction(e -> confirmLeave());

        HBox bar = new HBox(10, micBtn, camBtn, shareBtn, recordBtn,
                new Separator(javafx.geometry.Orientation.VERTICAL), leaveBtn);
        bar.setAlignment(Pos.CENTER);
        bar.setPadding(new Insets(10, 24, 10, 24));
        bar.setStyle("-fx-background-color: rgba(37,37,41,0.96);"
                + "-fx-background-radius: 26;"
                + "-fx-border-color: #3a3a44;"
                + "-fx-border-radius: 26;");
        bar.setMaxWidth(Region.USE_PREF_SIZE);

        HBox host = new HBox(bar);
        host.setAlignment(Pos.CENTER);
        host.setPadding(new Insets(6, 20, 16, 20));
        host.setStyle("-fx-background-color: #1a1a1e;");
        return host;
    }

    private Button buildToolButton(String text, boolean active) {
        Button b = new Button(text);
        b.setStyle(toolButtonStyle(active));
        b.setFont(Font.font("System", 12));
        b.setCursor(javafx.scene.Cursor.HAND);
        return b;
    }

    private String toolButtonStyle(boolean active) {
        String bg = active ? "#3d5a8c" : "#33333d";
        String fg = active ? "#ffffff" : "#9a9aa5";
        return "-fx-background-color: " + bg + ";"
                + "-fx-text-fill: " + fg + ";"
                + "-fx-font-size: 12px;"
                + "-fx-background-radius: 20;"
                + "-fx-cursor: hand;"
                + "-fx-padding: 9 16 9 16;";
    }

    /* =========================================================
     *  倒计时
     * ========================================================= */

    private void startCountdown() {
        countdownTimeline = new Timeline(new KeyFrame(Duration.seconds(1), e -> {
            remainingSeconds--;
            countdownLabel.setText(formatTime(Math.max(0, remainingSeconds)));

            // 最后 60 秒变红提醒
            if (remainingSeconds <= 60) {
                countdownLabel.setStyle("-fx-text-fill: #ff5c5c;");
            } else if (remainingSeconds <= 300) {
                countdownLabel.setStyle("-fx-text-fill: #ffb020;");
            }

            if (remainingSeconds <= 0) {
                onCountdownFinished();
            }
        }));
        countdownTimeline.setCycleCount(Animation.INDEFINITE);
        countdownTimeline.play();
    }

    private void onCountdownFinished() {
        stopCountdown();
        stopScreenShare();

        // 录制停止可能阻塞（FFmpeg 收尾），必须放后台线程，不能阻塞 UI
        if (session == null) {
            Platform.runLater(() -> {
                Alert alert = new Alert(Alert.AlertType.INFORMATION);
                alert.setTitle("会议时间到");
                alert.setHeaderText("本次会议已到达设定时长，会议自动结束");
                alert.showAndWait();
                exitRoom();
            });
            return;
        }

        setRecordingControlsBusy(true, "正在保存录制文件…");
        Thread t = new Thread(() -> {
            String recordInfo = stopRecordingInternal();
            // 按钮状态已由 stopRecordingInternal 在 FX 线程恢复，这里只负责弹窗与退出
            Platform.runLater(() -> {
                Alert alert = new Alert(Alert.AlertType.INFORMATION);
                alert.setTitle("会议时间到");
                alert.setHeaderText("本次会议已到达设定时长，会议自动结束");
                alert.setContentText(recordInfo.isBlank()
                        ? "未生成录制文件。" : "录制文件：\n" + recordInfo);
                alert.showAndWait();
                exitRoom();
            });
        }, "ffmpeg-stop-countdown");
        t.setDaemon(true);
        t.start();
    }

    private void stopCountdown() {
        if (countdownTimeline != null) {
            countdownTimeline.stop();
            countdownTimeline = null;
        }
    }

    private String formatTime(int totalSeconds) {
        int s = Math.max(0, totalSeconds);
        return String.format("%02d:%02d", s / 60, s % 60);
    }

    private String buildMeetingId() {
        // 用当前时间生成一个 9 位会议号，便于演示时口头报读
        long ts = System.currentTimeMillis();
        return String.format("%03d-%03d-%03d",
                ts / 1000000 % 1000, ts / 1000 % 1000, ts % 1000);
    }

    /* =========================================================
     *  屏幕共享（Robot 抓屏 → ImageView 刷新）
     * ========================================================= */

    private void toggleScreenShare() {
        if (sharing) {
            stopScreenShare();
        } else {
            startScreenShare();
        }
    }

    private void startScreenShare() {
        try {
            Robot robot = new Robot();
            Rectangle screen = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());

            sharing = true;
            updateShareButton(true);
            canvasPlaceholder.setVisible(false);
            canvas.setVisible(true);
            appendChat("系统", "屏幕共享已开启。");

            shareExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "screen-share");
                t.setDaemon(true);
                return t;
            });

            shareFuture = shareExecutor.scheduleAtFixedRate(() -> {
                if (!sharing) {
                    return;
                }
                try {
                    BufferedImage raw = robot.createScreenCapture(screen);
                    BufferedImage scaled = scaleDown(raw, SHARE_MAX_EDGE);
                    Platform.runLater(() ->
                            canvas.setImage(SwingFXUtils.toFXImage(scaled, null)));
                } catch (Throwable ex) {
                    Platform.runLater(() -> {
                        appendChat("系统", "抓屏失败：" + ex.getMessage());
                        stopScreenShare();
                    });
                }
            }, 0, 1000L / SHARE_FPS, TimeUnit.MILLISECONDS);

        } catch (Exception e) {
            sharing = false;
            updateShareButton(false);
            showError("无法开启屏幕共享",
                    "抓屏初始化失败：" + e.getMessage()
                    + "\n\n可能原因：\n"
                    + "· Linux 下缺少图形会话权限（Wayland 需 X11 会话）\n"
                    + "· 系统禁止程序截屏");
        }
    }

    private void stopScreenShare() {
        sharing = false;
        if (shareFuture != null) {
            shareFuture.cancel(true);
            shareFuture = null;
        }
        if (shareExecutor != null) {
            shareExecutor.shutdownNow();
            shareExecutor = null;
        }
        Platform.runLater(() -> {
            canvas.setImage(null);
            updateShareButton(false);
            updateCanvasPlaceholder();
        });
    }

    /** 等比缩小，避免 4K 屏幕产生超大 BufferedImage。 */
    private BufferedImage scaleDown(BufferedImage src, int maxEdge) {
        int w = src.getWidth();
        int h = src.getHeight();
        int longer = Math.max(w, h);
        if (longer <= maxEdge) {
            return src;
        }
        double ratio = (double) maxEdge / longer;
        int nw = (int) (w * ratio);
        int nh = (int) (h * ratio);

        BufferedImage dst = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, nw, nh, null);
        g.dispose();
        return dst;
    }

    private void updateShareButton(boolean active) {
        shareBtn.setText(active ? "🖥 停止共享" : "🖥 共享屏幕");
        shareBtn.setStyle(toolButtonStyle(active));
    }

    private void updateCanvasPlaceholder() {
        boolean hasImage = canvas.getImage() != null;
        canvasPlaceholder.setVisible(!hasImage);
        canvas.setVisible(hasImage);
        if (!sharing) {
            canvasPlaceholder.setText("屏幕共享已关闭\n\n点击下方「共享屏幕」开始演示");
        }
    }

    /* =========================================================
     *  录制（FFmpeg 采集摄像头 + 麦克风）
     * ========================================================= */

    private void toggleRecording() {
        if (session != null) {
            // 停止录制可能耗时（等 FFmpeg 写完 MP4 moov / WAV header），
            // 必须放后台线程，否则界面会假死。
            setRecordingControlsBusy(true, "正在保存录制文件…");
            Thread t = new Thread(() -> {
                String paths = stopRecordingInternal();
                // 注意：按钮状态已由 stopRecordingInternal 在 FX 线程恢复，
                // 这里只弹窗提示，避免重复设置造成竞态。
                Platform.runLater(() -> {
                    Alert alert = new Alert(Alert.AlertType.INFORMATION);
                    alert.setTitle("录制已停止");
                    alert.setHeaderText("文件已保存");
                    alert.setContentText(paths.isBlank() ? "未生成有效文件。" : paths);
                    alert.showAndWait();
                });
            }, "ffmpeg-stop");
            t.setDaemon(true);
            t.start();
        } else {
            startRecording();
        }
    }

    /**
     * 录制期间锁定采集设备开关，避免用户中途切换造成音画不一致；
     * 同时禁用录制按钮防止重复点击。
     *
     * @param busy true 表示正在录制或正在保存
     * @param hint 非空时写入录制按钮文字
     */
    private void setRecordingControlsBusy(boolean busy, String hint) {
        if (micBtn != null) {
            micBtn.setDisable(busy);
        }
        if (camBtn != null) {
            camBtn.setDisable(busy);
        }
        if (recordBtn != null) {
            recordBtn.setDisable(busy);
            if (busy && hint != null) {
                recordBtn.setText(hint);
            }
        }
    }

    private void startRecording() {
        recordBtn.setDisable(true);
        recordBtn.setText("⏳ 启动中…");

        // 把当前开关状态作为录制参数，不再无条件同时采集
        final boolean useCam = camOn;
        final boolean useMic = micOn;
        if (!useCam && !useMic) {
            recordBtn.setDisable(false);
            recordBtn.setText("⏺ 开始录制");
            recordBtn.setStyle(toolButtonStyle(false).replace("#33333d", "#3d2a2a"));
            showError("无法开始录制", "请至少开启摄像头或麦克风后再开始录制。");
            return;
        }

        String what = useCam && useMic ? "摄像头 + 麦克风"
                : (useCam ? "仅摄像头" : "仅麦克风");
        appendChat("系统", "正在启动 FFmpeg 采集（" + what + "）…");

        Thread t = new Thread(() -> {
            try {
                FfmpegService.RecordingSession s =
                        ffmpegService.startRecording(meetingTitle, useCam, useMic, line -> {
                            // FFmpeg 输出节流展示，避免刷屏
                            if (line != null && !line.isBlank()
                                    && (line.contains("Error") || line.contains("error")
                                    || line.contains("Input") || line.contains("Output"))) {
                                Platform.runLater(() -> appendChat("FFmpeg", line));
                            }
                        });
                Platform.runLater(() -> onRecordingStarted(s));
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    recordBtn.setDisable(false);
                    recordBtn.setText("⏺ 开始录制");
                    recordBtn.setStyle(toolButtonStyle(false).replace("#33333d", "#3d2a2a"));
                    showRecordingFailure(ex);
                });
            }
        }, "ffmpeg-start");
        t.setDaemon(true);
        t.start();
    }

    private void onRecordingStarted(FfmpegService.RecordingSession s) {
        this.session = s;
        this.recordedSeconds = 0;

        recordBtn.setDisable(false);
        recordBtn.setText("⏹ 停止录制");
        recordBtn.setStyle(toolButtonStyle(true).replace("#3d5a8c", "#a33a3a"));

        // 录制期间不允许切换采集设备
        if (micBtn != null) {
            micBtn.setDisable(true);
        }
        if (camBtn != null) {
            camBtn.setDisable(true);
        }

        recordBadge.setStyle(recordBadgeStyle(true));

        String modeText = switch (s.getMode()) {
            case CAMERA_AND_MIC -> "摄像头 + 麦克风";
            case MIC_ONLY -> "仅麦克风（摄像头不可用，已自动降级）";
            case CAMERA_ONLY -> "仅摄像头（麦克风不可用，已自动降级）";
        };
        appendChat("系统", "录制已开始，采集模式：" + modeText
                + "\n（录制期间不可切换麦克风/摄像头）");

        startRecordClock();
    }

    private void startRecordClock() {
        recordClockTimeline = new Timeline(new KeyFrame(Duration.seconds(1), e -> {
            recordedSeconds++;
            recordBadge.setText("● 录制中 " + formatTime(recordedSeconds));
        }));
        recordClockTimeline.setCycleCount(Animation.INDEFINITE);
        recordClockTimeline.play();
    }

    /**
     * 停止录制并返回文件路径描述。
     * <p>
     * <b>线程说明</b>：本方法可能被后台线程调用（{@code ffmpeg-stop}、
     * {@code ffmpeg-stop-countdown}、{@code ffmpeg-stop-exit}），
     * 因此其中所有 JavaFX 控件操作（含 {@code Timeline.stop()}）统一通过
     * {@link Platform#runLater(Runnable)} 调度到 FX 应用线程执行，
     * 避免 "Not on FX application thread" 异常。
     * <p>
     * FFmpeg 收尾本身可能阻塞十几秒，所以必须留在调用方线程（后台）执行。
     */
    private String stopRecordingInternal() {
        // 录制计时器必须在 FX 线程停止
        Platform.runLater(this::stopRecordClock);

        if (session == null) {
            Platform.runLater(() -> {
                recordBadge.setText("● 未录制");
                recordBadge.setStyle(recordBadgeStyle(false));
            });
            return "";
        }

        String result;
        try {
            // 这里是耗时操作（等 FFmpeg 写完 MP4 moov / WAV header），
            // 故意放在后台线程执行，不占用 FX 线程。
            result = ffmpegService.stopRecording(session);
        } catch (Exception e) {
            result = "停止录制时出错：" + e.getMessage();
        } finally {
            session = null;
        }

        // 停录彻底完成后，一次性在 FX 线程恢复全部界面状态。
        // 单次 runLater 保证「徽章 + 按钮 + 开关」原子更新，
        // 不会与调用方的 setRecordingControlsBusy 产生中间态。
        final String recordResult = result;
        Platform.runLater(() -> {
            stopRecordClock();

            recordBadge.setText("● 未录制");
            recordBadge.setStyle(recordBadgeStyle(false));

            if (recordBtn != null) {
                recordBtn.setDisable(false);
                recordBtn.setText("⏺ 开始录制");
                recordBtn.setStyle(toolButtonStyle(false).replace("#33333d", "#3d2a2a"));
            }
            // 录制结束后恢复麦克风/摄像头开关
            if (micBtn != null) {
                micBtn.setDisable(false);
            }
            if (camBtn != null) {
                camBtn.setDisable(false);
            }

            appendChatOnFxThread("系统", "录制已停止。\n" + recordResult);
        });

        return result;
    }

    /** 停止录制计时器（只能在 FX 线程调用）。 */
    private void stopRecordClock() {
        if (recordClockTimeline != null) {
            recordClockTimeline.stop();
            recordClockTimeline = null;
        }
    }

    /** 在当前已是 FX 线程的上下文里追加聊天（避免再套一层 runLater）。 */
    private void appendChatOnFxThread(String who, String text) {
        String line = "[" + java.time.LocalTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                + "] " + who + "：" + text + "\n";
        chatArea.appendText(line);
        chatArea.setScrollTop(Double.MAX_VALUE);
    }

    /** 录制启动失败时的友好提示（含设备名排查命令）。 */
    private void showRecordingFailure(Exception ex) {
        String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        String detail = msg + "\n\n────────────────────\n"
                + "【本机设备名排查命令】\n"
                + AppConfig.deviceListCommand() + "\n\n"
                + "【配置方法】\n"
                + "Windows（CMD）：\n"
                + "  set ECHO_CAMERA_DEVICE=你的摄像头名称\n"
                + "  set ECHO_MIC_DEVICE=你的麦克风名称\n\n"
                + "Windows（PowerShell）：\n"
                + "  $env:ECHO_CAMERA_DEVICE=\"你的摄像头名称\"\n"
                + "  $env:ECHO_MIC_DEVICE=\"你的麦克风名称\"\n\n"
                + "当前配置值：\n"
                + "  摄像头 = " + FfmpegService.effectiveCameraDevice() + "\n"
                + "  麦克风 = " + (FfmpegService.effectiveMicDevice().isBlank()
                        ? "<未启用>" : FfmpegService.effectiveMicDevice()) + "\n"
                + "  FFmpeg = " + AppConfig.ffmpegPath();

        appendChat("系统", "录制启动失败：" + firstLine(msg));

        Alert alert = new Alert(Alert.AlertType.WARNING);
        alert.setTitle("无法开始录制");
        alert.setHeaderText("FFmpeg 采集启动失败");
        alert.setContentText(detail);
        alert.getDialogPane().setPrefWidth(620);
        alert.showAndWait();
    }

    private String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }

    /* =========================================================
     *  麦克风 / 摄像头 / 聊天 / 离开
     * ========================================================= */

    private void toggleMic() {
        if (session != null) {
            appendChat("系统", "录制中不可切换采集设备，请先停止录制。");
            return;
        }
        micOn = !micOn;
        micBtn.setText(micOn ? "🎤 麦克风" : "🎤 已静音");
        micBtn.setStyle(toolButtonStyle(micOn));
        appendChat("系统", micOn ? "麦克风已开启" : "麦克风已静音");
    }

    private void toggleCamera() {
        if (session != null) {
            appendChat("系统", "录制中不可切换采集设备，请先停止录制。");
            return;
        }
        camOn = !camOn;
        camBtn.setText(camOn ? "📷 摄像头" : "📷 已关闭");
        camBtn.setStyle(toolButtonStyle(camOn));
        appendChat("系统", camOn ? "摄像头已开启" : "摄像头已关闭");
    }

    private void sendChat() {
        String text = chatInput.getText() == null ? "" : chatInput.getText().trim();
        if (text.isEmpty()) {
            return;
        }
        chatInput.clear();
        appendChat(currentUser.getUsername(), text);
    }

    private void appendChat(String who, String text) {
        String line = "[" + java.time.LocalTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                + "] " + who + "：" + text + "\n";
        Platform.runLater(() -> {
            chatArea.appendText(line);
            chatArea.setScrollTop(Double.MAX_VALUE);
        });
    }

    private void confirmLeave() {
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
        confirm.setTitle("结束会议");
        confirm.setHeaderText("确认结束本次会议？");
        confirm.setContentText(session != null
                ? "当前正在录制，结束后录制会自动停止并保存文件（大约需要几秒）。"
                : "结束后将返回主界面。");
        confirm.showAndWait().ifPresent(bt -> {
            if (bt == javafx.scene.control.ButtonType.OK) {
                exitRoom();
            }
        });
    }

    /** 释放所有资源并回到主界面。 */
    private void exitRoom() {
        stopCountdown();
        stopScreenShare();
        if (recordClockTimeline != null) {
            recordClockTimeline.stop();
            recordClockTimeline = null;
        }

        if (session == null) {
            if (onExit != null) {
                onExit.run();
            }
            return;
        }

        // 有录制在跑：先提示并在后台等待 FFmpeg 收尾，再回主界面
        setRecordingControlsBusy(true, "正在保存录制文件…");
        if (leaveBtn != null) {
            leaveBtn.setDisable(true);
        }
        Thread t = new Thread(() -> {
            stopRecordingInternal();
            // 按钮/开关已由 stopRecordingInternal 在 FX 线程恢复，这里只负责放行离开按钮与跳转
            Platform.runLater(() -> {
                if (leaveBtn != null) {
                    leaveBtn.setDisable(false);
                }
                if (onExit != null) {
                    onExit.run();
                }
            });
        }, "ffmpeg-stop-exit");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 窗口意外关闭时的兜底清理（由 MainApp 调用）。
     * <p>
     * 这里必须尽量快，因为窗口正在关闭，不能无限等 FFmpeg；
     * 给一段有限的优雅停止时间，超时就 abort。
     */
    public void shutdown() {
        stopCountdown();
        stopScreenShare();
        if (recordClockTimeline != null) {
            recordClockTimeline.stop();
            recordClockTimeline = null;
        }
        if (session != null) {
            try {
                ffmpegService.stopRecording(session);
            } catch (Exception e) {
                ffmpegService.abort(session);
            } finally {
                session = null;
            }
        }
    }

    private void showError(String title, String content) {
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(content);
        alert.showAndWait();
    }

    public String getMeetingTitle() {
        return meetingTitle;
    }
}
