package com.meeting.ui;

import com.meeting.config.AppConfig;
import com.meeting.dao.MeetingDao;
import com.meeting.model.User;
import com.meeting.service.FfmpegCameraPreview;
import com.meeting.service.FfmpegService;
import com.meeting.service.ScreenCapturer;
import com.meeting.service.WhisperService;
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
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.Tooltip;
import javafx.scene.image.ImageView;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.util.Duration;

import java.awt.Robot;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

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
    /**
     * 共享帧率。
     * <p>
     * 原生桌面（Robot 后端）抓一帧只要几毫秒，6 FPS 很轻松；
     * 但 WSL 下会回退到「PowerShell 抓屏」，单帧约 800ms，
     * 6 FPS 会严重排队。因此这里按后端区分：
     * 由 {@link #effectiveShareFps} 在运行时决定实际间隔。
     */
    private static final int SHARE_FPS = 6;
    /** 常驻 PowerShell 抓屏后端可承受的帧率（单帧约 80~150ms）。 */
    private static final int SHARE_FPS_SLOW = 3;

    /** 画中画（共享时的摄像头小窗）尺寸。 */
    private static final double PIP_WIDTH = 200;
    private static final double PIP_HEIGHT = 150;
    /** 共享画面最长边像素，超出则等比缩小以降低内存占用。 */
    private static final int SHARE_MAX_EDGE = 1280;

    private final User currentUser;
    private final String meetingTitle;
    private final int totalMinutes;
    private final Runnable onExit;

    private final FfmpegService ffmpegService = new FfmpegService();
    private final WhisperService whisperService = new WhisperService();
    private final MeetingDao meetingDao = new MeetingDao();

    /** 当前会议在数据库中的 id（录制开始时创建）。 */
    private int meetingId = -1;
    /**
     * 会议记录创建任务的结果。
     * <p>
     * 录制开始时在后台创建数据库记录，停止录制时必须先拿到这个 id 才能回填路径，
     * 否则会出现「创建尚未完成就执行 UPDATE」的竞态（UPDATE 影响 0 行）。
     */
    private java.util.concurrent.CompletableFuture<Integer> meetingCreateFuture;

    /* ---------- 转写 ---------- */
    private Button transcribeBtn;
    private Button exportBtn;
    private TextArea transcriptArea;
    private TabPane sideTabs;
    private Label transcribeStatus = new Label();
    private volatile boolean transcribing = false;
    /** 最近一次转写结果（用于导出）。 */
    private WhisperService.Transcript lastTranscript;
    /** 最近一次录制的音频文件（转写输入）。 */
    private Path lastAudioPath;
    private Path lastVideoPath;
    /** 转写结果异步写库 Future，防止未写完就离开页面。 */
    private volatile java.util.concurrent.CompletableFuture<Void> summarySaveFuture;

    /* ---------- 倒计时 ---------- */
    private Timeline countdownTimeline;
    private int remainingSeconds;

    /* ---------- 屏幕共享 ---------- */
    private ScheduledExecutorService shareExecutor;
    private ScheduledFuture<?> shareFuture;
    private volatile ScreenCapturer activeCapturer;
    private volatile boolean sharing = false;

    /* ---------- 画面帧合并与图像缓冲复用（防止 FX 队列积压与频繁 GC） ---------- */
    private final AtomicReference<BufferedImage> pendingCanvasFrame = new AtomicReference<>();
    private final AtomicBoolean canvasUiScheduled = new AtomicBoolean(false);
    private WritableImage reusableCanvasImage;

    private final AtomicReference<BufferedImage> pendingPipFrame = new AtomicReference<>();
    private final AtomicBoolean pipUiScheduled = new AtomicBoolean(false);
    private WritableImage reusablePipImage;

    /**
     * 主画面（大区域）。
     * <p>
     * 三种来源按优先级复用这一块：
     * 屏幕共享 → 摄像头预览 → 占位提示。
     */
    private final ImageView canvas = new ImageView();
    private final StackPane canvasHost = new StackPane();
    private final Label canvasPlaceholder = new Label("摄像头未开启");

    /**
     * 画中画（小窗）：屏幕共享时用来显示自己的摄像头。
     * <p>
     * 只在共享期间可见，停共享后自动隐藏，主画面回到摄像头。
     */
    private final ImageView pipCanvas = new ImageView();
    private final StackPane pipHost = new StackPane();

    /** 舞台容器：主画面 / 多人网格 / 画中画 三层叠放。 */
    private final StackPane stageHolder = new StackPane();

    /** 多人画面的网格容器（1 人时隐藏，用主画面代替）。 */
    private final javafx.scene.layout.GridPane participantGrid =
            new javafx.scene.layout.GridPane();

    /**
     * 需要显示画面的参会者列表。
     * <p>
     * 单机演示目前只有自己；接入多人后把远端画面加进来即可，
     * 列表变化会触发 {@link #rebuildParticipantGrid()} 自动重排列数。
     */
    private final javafx.collections.ObservableList<String> currentParticipants =
            javafx.collections.FXCollections.observableArrayList();

    /* ---------- 摄像头预览 ---------- */
    /** 摄像头实时预览（FFmpeg → MJPEG → TCP → BufferedImage）。 */
    private final FfmpegCameraPreview cameraPreview = new FfmpegCameraPreview();
    /** 预览是否已就绪（收到第一帧）。 */
    private volatile boolean previewActive = false;

    /**
     * 视图是否已进入关闭流程。
     * <p>
     * 关闭时必须阻断「停止共享 → 自动重启摄像头预览」这条回路，
     * 否则会出现「关窗时又拉起一个 FFmpeg」的僵尸进程。
     */
    private volatile boolean disposing = false;
    /** 预览状态角标（左下角小标签）。 */
    private final Label previewBadge = new Label();

    /* ---------- 录制 ---------- */
    private volatile FfmpegService.RecordingSession session;
    private volatile boolean startingRecording = false;
    private volatile boolean savingRecording = false;
    private Timeline recordClockTimeline;
    private int recordedSeconds = 0;
    private final Label recordBadge = new Label();

    /* ---------- 顶部控件 ---------- */
    private final Label countdownLabel = new Label();
    private final Label memberCountLabel = new Label();

    /* ---------- 底部按钮与提示条 ---------- */
    private Button micBtn;
    private Button camBtn;
    private Button shareBtn;
    private Button recordBtn;
    private Button leaveBtn;
    private final Label controlHintLabel = new Label();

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

        // 初始化参会者列表（单机演示只有自己）
        currentParticipants.setAll(currentUser.getUsername() + "（我）");
        memberCountLabel.setText("1 人");

        appendChat("系统", "会议已开始，剩余 " + this.totalMinutes + " 分钟。");

        Platform.runLater(() -> {
            updateCanvasPlaceholder();
            refreshControlBarVisuals();
        });

        // 进入会议即开启摄像头预览（摄像头开关默认开启）
        if (camOn) {
            startCameraPreview();
        }
    }

    /* =========================================================
     *  顶部栏
     * ========================================================= */

    private Region buildTopBar() {
        Label titleLabel = new Label(meetingTitle);
        titleLabel.setFont(Font.font(null, FontWeight.BOLD, 17));
        titleLabel.setStyle("-fx-text-fill: #f4f6fc;");

        Label meetingId = new Label("会议 ID: " + buildMeetingId());
        meetingId.setStyle("-fx-text-fill: #98a0b5; -fx-font-size: 12px;");

        VBox titleBox = new VBox(2, titleLabel, meetingId);
        titleBox.setAlignment(Pos.CENTER_LEFT);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        // 录制红点
        recordBadge.setText("● 未录制");
        recordBadge.setStyle(recordBadgeStyle(false));

        // 倒计时
        countdownLabel.setFont(Font.font("Consolas", FontWeight.BOLD, 19));
        countdownLabel.setStyle("-fx-text-fill: #7ee787;");
        countdownLabel.setText(formatTime(remainingSeconds));

        Label countdownHint = new Label("会议剩余时长");
        countdownHint.setStyle("-fx-text-fill: #98a0b5; -fx-font-size: 11.5px;");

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
            return "-fx-text-fill: #ff6b78; -fx-font-size: 12.5px; -fx-font-weight: bold;"
                    + "-fx-background-color: rgba(255,92,92,0.18);"
                    + "-fx-border-color: rgba(255,92,92,0.45);"
                    + "-fx-border-radius: 12; -fx-background-radius: 12; -fx-padding: 4 12 4 12;";
        }
        return "-fx-text-fill: #a2aab8; -fx-font-size: 12.5px; -fx-font-weight: bold;"
                + "-fx-background-color: rgba(255,255,255,0.07);"
                + "-fx-border-color: rgba(255,255,255,0.12);"
                + "-fx-border-radius: 12; -fx-background-radius: 12; -fx-padding: 4 12 4 12;";
    }

    /* =========================================================
     *  中央：画布 + 右侧边栏
     * ========================================================= */

    private Region buildCenter() {
        // ---------- 主画面 ----------
        canvas.setPreserveRatio(true);
        canvas.setSmooth(false);
        canvas.fitWidthProperty().bind(canvasHost.widthProperty().subtract(32));
        canvas.fitHeightProperty().bind(canvasHost.heightProperty().subtract(32));

        canvasPlaceholder.setStyle("-fx-text-fill: #9aa2b6; -fx-font-size: 15px;");
        canvasPlaceholder.setWrapText(true);
        canvasPlaceholder.setMaxWidth(480);
        canvasPlaceholder.setAlignment(Pos.CENTER);

        // 左下角状态角标：显示当前画面来源
        previewBadge.setStyle("-fx-text-fill: #eef2fb;"
                + "-fx-font-size: 12px;"
                + "-fx-font-weight: bold;"
                + "-fx-background-color: rgba(16,18,24,0.78);"
                + "-fx-border-color: rgba(255,255,255,0.16);"
                + "-fx-border-radius: 6;"
                + "-fx-background-radius: 6;"
                + "-fx-padding: 4 10 4 10;");
        previewBadge.setVisible(false);
        StackPane.setAlignment(previewBadge, Pos.BOTTOM_LEFT);
        StackPane.setMargin(previewBadge, new Insets(0, 0, 10, 12));

        canvasHost.getChildren().addAll(canvas, canvasPlaceholder, previewBadge);
        canvasHost.setAlignment(Pos.CENTER);
        canvasHost.setStyle("-fx-background-color: #121216; -fx-background-radius: 8;");
        canvasHost.setPadding(new Insets(16));

        // ---------- 画中画（共享时显示自己的摄像头） ----------
        pipCanvas.setPreserveRatio(true);
        pipCanvas.setSmooth(false);
        pipCanvas.fitWidthProperty().bind(pipHost.widthProperty().subtract(8));
        pipCanvas.fitHeightProperty().bind(pipHost.heightProperty().subtract(8));

        pipHost.getChildren().add(pipCanvas);
        pipHost.setStyle("-fx-background-color: #1c1c22;"
                + "-fx-background-radius: 8;"
                + "-fx-border-color: #4f5468;"
                + "-fx-border-radius: 8;"
                + "-fx-border-width: 1.5;");
        pipHost.setVisible(false);
        pipHost.setManaged(false);
        // 右下角悬浮，尺寸固定，避免抢占主画面空间
        StackPane.setAlignment(pipHost, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(pipHost, new Insets(0, 26, 26, 0));
        pipHost.setPrefSize(PIP_WIDTH, PIP_HEIGHT);
        pipHost.setMinSize(PIP_WIDTH, PIP_HEIGHT);
        pipHost.setMaxSize(PIP_WIDTH, PIP_HEIGHT);

        // 多人网格：单机演示时为空（只有自己，用 canvasHost 显示），
        // 后续接入多路画面时按 recommendedColumns 自动排布
        participantGrid.setHgap(10);
        participantGrid.setVgap(10);
        participantGrid.setAlignment(Pos.CENTER);
        participantGrid.setVisible(false);
        participantGrid.setManaged(false);

        stageHolder.getChildren().addAll(canvasHost, participantGrid, pipHost);
        stageHolder.setAlignment(Pos.CENTER);

        // 参与人数变化时重建网格列数
        currentParticipants.addListener(
                (javafx.collections.ListChangeListener<String>) c ->
                        rebuildParticipantGrid());
        StackPane stage = stageHolder;
        stage.setAlignment(Pos.CENTER);

        BorderPane main = new BorderPane(stage);
        BorderPane.setMargin(stage, new Insets(14, 8, 8, 14));

        HBox row = new HBox(main, buildSideBar());
        HBox.setHgrow(main, Priority.ALWAYS);
        return row;
    }

    /**
     * 按当前画面来源决定「主画面 + 画中画」的显示组合。
     * <p>
     * 规则（优先级从高到低）：
     * <ol>
     *   <li><b>屏幕共享中</b>：主画面 = 共享内容，画中画 = 摄像头（若开启），
     *       这样既能看到演示内容，也保留自己的画面；</li>
     *   <li><b>未共享 + 摄像头开</b>：主画面 = 摄像头，画中画隐藏；</li>
     *   <li><b>都没有</b>：只显示占位提示，画中画隐藏。</li>
     * </ol>
     * 相关控件在 FX 线程更新，本方法只在 FX 线程调用。
     */
    private void applyStageLayout() {
        // 共享时把摄像头缩到右下角画中画；未共享则不显示画中画
        boolean showPip = sharing && camOn && pipCanvas.getImage() != null;
        pipHost.setVisible(showPip);
        pipHost.setManaged(showPip);

        // 只有 1 位参会者时用主画面，多人则走网格
        if (currentParticipants.size() <= 1) {
            canvasHost.setVisible(true);
            canvasHost.setManaged(true);
            participantGrid.setVisible(false);
            participantGrid.setManaged(false);
        }
    }

    /**
     * 按参会人数重建网格布局。
     * <p>
     * 单机演示只有自己一个人，因此网格保持隐藏，主画面直接用 canvasHost；
     * 一旦 {@link #currentParticipants} 超过 1 人，则切换到网格模式。
     */
    private void rebuildParticipantGrid() {
        int count = currentParticipants.size();
        participantGrid.getChildren().clear();

        if (count <= 1) {
            // 1 人：不用网格，主画面即可
            participantGrid.setVisible(false);
            participantGrid.setManaged(false);
            canvasHost.setVisible(true);
            canvasHost.setManaged(true);
            return;
        }

        int cols = recommendedColumns(count);
        canvasHost.setVisible(false);
        canvasHost.setManaged(false);
        participantGrid.setVisible(true);
        participantGrid.setManaged(true);

        for (int i = 0; i < count; i++) {
            javafx.scene.layout.StackPane cell = new javafx.scene.layout.StackPane();
            cell.setStyle("-fx-background-color: #121216;"
                    + "-fx-background-radius: 8;");
            javafx.scene.control.Label name =
                    new javafx.scene.control.Label(currentParticipants.get(i));
            name.setStyle("-fx-text-fill: #cfd3dc; -fx-font-size: 12px;");
            cell.getChildren().add(name);
            participantGrid.add(cell, i % cols, i / cols);
        }
    }

    /**
     * 多人参会时的画面布局分配。
     * <p>
     * 当前为单机演示（只有自己一人），但仍按真实会议室的分配思路预留：
     * <ul>
     *   <li><b>1 人</b>：单个大画面铺满主区域；</li>
     *   <li><b>2 人</b>：左右各占一半；</li>
     *   <li><b>3~4 人</b>：2×2 网格；</li>
     *   <li><b>5~9 人</b>：3×3 网格；</li>
     *   <li><b>更多</b>：4 列等宽网格，纵向滚动。</li>
     * </ul>
     * 有屏幕共享时，共享内容始终占据主区域，摄像头画面统一收进画中画，
     * 不为每人都开小窗（否则主内容会被压缩到看不清）。
     *
     * @param participantCount 需要显示画面的参会人数（不含仅语音者）
     * @return 推荐的网格列数
     */
    private int recommendedColumns(int participantCount) {
        if (participantCount <= 1) {
            return 1;
        }
        if (participantCount == 2) {
            return 2;
        }
        if (participantCount <= 4) {
            return 2;
        }
        if (participantCount <= 9) {
            return 3;
        }
        return 4;
    }

    private Region buildSideBar() {
        // ---------- 成员列表 ----------
        Label membersTitle = new Label("参会成员");
        membersTitle.setStyle("-fx-text-fill: #e4e7f0; -fx-font-size: 13px; -fx-font-weight: bold;");

        memberCountLabel.setText("1 人");
        memberCountLabel.setStyle("-fx-text-fill: #98a0b5; -fx-font-size: 12px;");

        Region membersSpacer = new Region();
        HBox.setHgrow(membersSpacer, Priority.ALWAYS);

        HBox membersHeader = new HBox(8, membersTitle, membersSpacer, memberCountLabel);
        membersHeader.setAlignment(Pos.CENTER_LEFT);

        VBox memberList = new VBox(8);
        memberList.getChildren().addAll(
                buildMemberRow(currentUser.getUsername() + "（我）",
                        currentUser.displayUserType(), true),
                buildMemberRow("等待其他参会者加入…", "", false));
        memberList.setPadding(new Insets(10, 0, 0, 0));

        // ---------- 聊天 ----------
        Label chatTitle = new Label("文字聊天");
        chatTitle.setStyle("-fx-text-fill: #e4e7f0; -fx-font-size: 13px; -fx-font-weight: bold;");

        chatArea.setEditable(false);
        chatArea.setWrapText(true);
        chatArea.setStyle("-fx-control-inner-background: #1c1d23;"
                + "-fx-text-fill: #e4e7f0;"
                + "-fx-font-size: 13px;"
                + "-fx-background-color: #1c1d23;"
                + "-fx-border-color: #343744;"
                + "-fx-border-radius: 6;");
        VBox.setVgrow(chatArea, Priority.ALWAYS);

        chatInput.setPromptText("输入消息，Enter 发送（Shift+Enter 换行）…");
        chatInput.setPrefRowCount(2);
        chatInput.setWrapText(true);
        chatInput.setStyle("-fx-control-inner-background: #262831;"
                + "-fx-text-fill: #f0f2f8;"
                + "-fx-font-size: 13px;"
                + "-fx-background-color: #262831;"
                + "-fx-border-color: #3c4050;"
                + "-fx-border-radius: 6;");
        chatInput.setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ENTER && !e.isShiftDown()) {
                e.consume();
                sendChat();
            }
        });

        Button sendBtn = new Button("发送");
        sendBtn.getStyleClass().add("room-send-btn");
        sendBtn.setDisable(true);
        sendBtn.setTooltip(new Tooltip("输入文字后点此发送，或直接按 Enter 键"));
        sendBtn.setOnAction(e -> sendChat());
        chatInput.textProperty().addListener((obs, oldV, newV) ->
                sendBtn.setDisable(newV == null || newV.isBlank()));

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

        // ---------- 纪要（转写结果） ----------
        transcriptArea = new TextArea();
        transcriptArea.setEditable(false);
        transcriptArea.setWrapText(true);
        transcriptArea.setPromptText("录制并停止后，底部紫色「📝 生成纪要」将亮起，点击即可转写并在此显示正文。");
        transcriptArea.setStyle("-fx-control-inner-background: #1c1d23;"
                + "-fx-text-fill: #e4e7f0;"
                + "-fx-font-size: 13px;"
                + "-fx-font-family: 'Consolas','WenQuanYi Micro Hei Mono','Noto Sans Mono',monospace;"
                + "-fx-background-color: #1c1d23;"
                + "-fx-border-color: #343744;"
                + "-fx-border-radius: 6;");
        VBox.setVgrow(transcriptArea, Priority.ALWAYS);

        transcribeStatus.setText(describeTranscribeStatus());
        transcribeStatus.setStyle(transcribeStatusStyle(whisperService.checkAvailability() == null ? "READY" : "WARN"));
        transcribeStatus.setWrapText(true);

        VBox transcriptBox = new VBox(8, transcriptArea, transcribeStatus);
        VBox.setVgrow(transcriptArea, Priority.ALWAYS);

        // ---------- 右侧 Tab：成员 / 聊天 / 纪要 ----------
        Tab membersTab = new Tab("成员", membersBox(membersHeader, memberList));
        Tab chatTab = new Tab("聊天", scroll);
        Tab transcriptTab = new Tab("纪要", transcriptBox);
        styleSideTab(membersTab);
        styleSideTab(chatTab);
        styleSideTab(transcriptTab);
        chatTab.setClosable(false);
        membersTab.setClosable(false);
        transcriptTab.setClosable(false);

        sideTabs = new TabPane(membersTab, chatTab, transcriptTab);
        sideTabs.getStyleClass().add("room-side-tabs");
        sideTabs.setTabMinWidth(66);
        sideTabs.setStyle("-fx-background-color: transparent;");
        sideTabs.getSelectionModel().select(chatTab);
        VBox.setVgrow(sideTabs, Priority.ALWAYS);

        VBox side = new VBox(10, sideTabs);
        side.setPadding(new Insets(10, 10, 8, 10));
        side.setPrefWidth(315);
        side.setMinWidth(275);
        side.setMaxWidth(360);
        side.setStyle("-fx-background-color: #202026; -fx-background-radius: 8;");
        BorderPane.setMargin(side, new Insets(14, 14, 8, 8));
        return side;
    }

    /** 成员面板容器（Tab 内容）。 */
    private Region membersBox(Region header, Region list) {
        VBox box = new VBox(8, header, list);
        box.setPadding(new Insets(10, 4, 4, 4));
        ScrollPane sp = new ScrollPane(box);
        sp.setFitToWidth(true);
        sp.setStyle("-fx-background-color: transparent; -fx-background: transparent;");
        return sp;
    }

    /** 深色主题下的侧边 Tab 样式。 */
    private void styleSideTab(Tab tab) {
        tab.setClosable(false);
    }

    /** 桌面端转写状态提示（未录制/可转写/未配置密钥等）。 */
    private String describeTranscribeStatus() {
        String availability = whisperService.checkAvailability();
        if (availability != null) {
            return "⚠ " + availability.split("\n")[0];
        }
        return "就绪 · " + AppConfig.whisperMode()
                + (AppConfig.isWhisperApi() ? "（" + AppConfig.whisperApiDisplayName() + "）" : "");
    }

    private Region buildMemberRow(String name, String tag, boolean isHost) {
        Label dot = new Label(isHost ? "👤" : "·");
        dot.setStyle("-fx-text-fill: #98a0b5; -fx-font-size: 13px;");

        Label nameLabel = new Label(name);
        nameLabel.setStyle("-fx-text-fill: " + (isHost ? "#edf0f7" : "#7e8599")
                + "; -fx-font-size: 13px;");

        HBox row = new HBox(6, dot, nameLabel);
        if (tag != null && !tag.isBlank()) {
            Label tagLabel = new Label(tag);
            tagLabel.setStyle("-fx-text-fill: #7ee787; -fx-font-size: 11px; -fx-font-weight: bold;"
                    + "-fx-background-color: rgba(126,231,135,0.14);"
                    + "-fx-background-radius: 8; -fx-padding: 2 8 2 8;");
            row.getChildren().add(tagLabel);
        }
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private String transcribeStatusStyle(String level) {
        String color = switch (level) {
            case "READY" -> "#4ade80";
            case "ERROR" -> "#f87171";
            default -> "#fbbf24";
        };
        return "-fx-text-fill: " + color + "; -fx-font-size: 12px;";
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
        recordBtn.setOnAction(e -> toggleRecording());

        transcribeBtn = buildToolButton("📝 生成纪要", false);
        transcribeBtn.setOnAction(e -> startTranscription());

        exportBtn = buildToolButton("💾 导出纪要", false);
        exportBtn.setOnAction(e -> exportTranscript());

        leaveBtn = new Button("结束会议");
        leaveBtn.getStyleClass().add("room-btn-leave");
        leaveBtn.setOnAction(e -> confirmLeave());

        HBox bar = new HBox(10, micBtn, camBtn, shareBtn, recordBtn,
                transcribeBtn, exportBtn,
                new Separator(javafx.geometry.Orientation.VERTICAL), leaveBtn);
        bar.setAlignment(Pos.CENTER);
        bar.setPadding(new Insets(10, 22, 10, 22));
        bar.setStyle("-fx-background-color: rgba(34,35,42,0.96);"
                + "-fx-background-radius: 26;"
                + "-fx-border-color: #3f4352;"
                + "-fx-border-radius: 26;");
        bar.setMaxWidth(Region.USE_PREF_SIZE);

        controlHintLabel.setStyle("-fx-text-fill: #9aa3b8; -fx-font-size: 12px;");
        controlHintLabel.setAlignment(Pos.CENTER);

        VBox host = new VBox(6, controlHintLabel, bar);
        host.setAlignment(Pos.CENTER);
        host.setPadding(new Insets(4, 20, 14, 20));
        host.setStyle("-fx-background-color: #1a1a1e;");

        refreshControlBarVisuals();
        return host;
    }

    private Button buildToolButton(String text, boolean active) {
        Button b = new Button(text);
        applyRoomBtnClass(b, active ? "room-btn-on" : "room-btn-idle");
        return b;
    }

    private void applyRoomBtnClass(Button btn, String variantClass) {
        if (btn == null) {
            return;
        }
        btn.getStyleClass().removeIf(c -> c.startsWith("room-btn-"));
        if (!btn.getStyleClass().contains("room-tool-btn")) {
            btn.getStyleClass().add("room-tool-btn");
        }
        if (variantClass != null) {
            btn.getStyleClass().add(variantClass);
        }
    }

    /**
     * 统一同步底部控制栏全部按钮的「高亮 / 暗淡不可点」样式、提示文案与提示条。
     * 所有状态变化后调用即可，确保视觉反馈始终一致。
     */
    private void refreshControlBarVisuals() {
        boolean recording = session != null;
        boolean canCapture = camOn || micOn;
        boolean hasAudio = lastAudioPath != null && Files.exists(lastAudioPath)
                && safeSize(lastAudioPath) > 0;
        boolean serviceReady = whisperService.checkAvailability() == null;
        boolean hasTranscript = lastTranscript != null;

        if (micBtn != null) {
            micBtn.setDisable(recording || startingRecording || savingRecording || disposing);
            micBtn.setText(micOn ? "🎤 麦克风" : "🎤 已静音");
            applyRoomBtnClass(micBtn, micOn ? "room-btn-on" : "room-btn-idle");
            micBtn.setTooltip(new Tooltip(micBtn.isDisabled()
                    ? "录制启动/进行中已锁定麦克风，停止录制后可切换"
                    : (micOn ? "麦克风已开启，点击静音" : "麦克风已静音，点击开启")));
        }

        if (camBtn != null) {
            camBtn.setDisable(recording || startingRecording || savingRecording || disposing);
            camBtn.setText(camOn ? "📷 摄像头" : "📷 已关闭");
            applyRoomBtnClass(camBtn, camOn ? "room-btn-on" : "room-btn-idle");
            camBtn.setTooltip(new Tooltip(camBtn.isDisabled()
                    ? "录制启动/进行中已锁定摄像头，停止录制后可切换"
                    : (camOn ? "摄像头已开启，点击关闭预览" : "摄像头已关闭，点击开启预览")));
        }

        if (shareBtn != null) {
            shareBtn.setDisable(disposing);
            shareBtn.setText(sharing ? "🖥 停止共享" : "🖥 共享屏幕");
            applyRoomBtnClass(shareBtn, sharing ? "room-btn-active-teal" : "room-btn-idle");
            shareBtn.setTooltip(new Tooltip(sharing
                    ? "屏幕共享中，点击停止共享"
                    : "开始共享当前电脑桌面"));
        }

        if (recordBtn != null) {
            boolean disableRecord = startingRecording || savingRecording || transcribing
                    || (!recording && !canCapture) || disposing;
            recordBtn.setDisable(disableRecord);
            if (savingRecording) {
                recordBtn.setText("⏳ 正在保存…");
            } else if (startingRecording) {
                recordBtn.setText("⏳ 启动中…");
            } else if (recording) {
                recordBtn.setText("⏹ 停止录制");
            } else {
                recordBtn.setText("⏺ 开始录制");
            }
            applyRoomBtnClass(recordBtn, recording ? "room-btn-recording" : "room-btn-record-ready");
            if (!recording && !canCapture) {
                recordBtn.setTooltip(new Tooltip("摄像头与麦克风均已关闭，请至少开启一项后才可录制"));
            } else if (transcribing) {
                recordBtn.setTooltip(new Tooltip("正在转写会议纪要，请等待转写结束后再录制"));
            } else if (recording) {
                recordBtn.setTooltip(new Tooltip("正在录制中，点击停止并保存 MP4 与 WAV 文件"));
            } else {
                recordBtn.setTooltip(new Tooltip("开始录制（将采集："
                        + (camOn && micOn ? "摄像头 + 麦克风" : (camOn ? "仅摄像头" : "仅麦克风")) + "）"));
            }
        }

        if (transcribeBtn != null) {
            boolean canClickTranscribe = hasAudio && !recording && !startingRecording
                    && !savingRecording && !transcribing && !disposing;
            transcribeBtn.setDisable(!canClickTranscribe);
            transcribeBtn.setText(transcribing ? "⏳ 转写中…" : "📝 生成纪要");
            applyRoomBtnClass(transcribeBtn, serviceReady
                    ? "room-btn-highlight-purple" : "room-btn-highlight-amber");
            if (!hasAudio) {
                transcribeBtn.setTooltip(new Tooltip("请先完成一次录制生成 WAV 音频，该按钮才会亮起"));
            } else if (recording || savingRecording || startingRecording) {
                transcribeBtn.setTooltip(new Tooltip("请等待录制停止并保存完成"));
            } else if (transcribing) {
                transcribeBtn.setTooltip(new Tooltip("正在调用转写服务生成纪要…"));
            } else if (!serviceReady) {
                transcribeBtn.setTooltip(new Tooltip("音频已保存，但尚未配置转写密钥（点击可查看配置指引）"));
            } else {
                transcribeBtn.setTooltip(new Tooltip("音频已就绪，点击一键转写生成会议纪要"));
            }
        }

        if (exportBtn != null) {
            boolean canClickExport = hasTranscript && !transcribing && !disposing;
            exportBtn.setDisable(!canClickExport);
            applyRoomBtnClass(exportBtn, "room-btn-highlight-green");
            exportBtn.setTooltip(new Tooltip(canClickExport
                    ? "导出当前会议纪要为 Markdown 文件（data/summaries）"
                    : "生成会议纪要后，此按钮会亮起并支持一键导出"));
        }

        if (leaveBtn != null) {
            leaveBtn.setDisable(savingRecording || disposing);
            leaveBtn.setTooltip(new Tooltip("结束本次会议并返回主大厅"));
        }

        // 底部单行状态提示，明确告诉用户为什么某些按键当前暗着或亮着
        String hintText;
        String hintColor;
        if (savingRecording) {
            hintText = "⏳ 正在保存录制文件（写入 MP4/WAV），请稍候…";
            hintColor = "#fbbf24";
        } else if (startingRecording) {
            hintText = "⏳ 正在初始化 FFmpeg 音视频采集…";
            hintColor = "#93c5fd";
        } else if (transcribing) {
            hintText = "⏳ 正在语音转写生成会议纪要，请稍候…";
            hintColor = "#c4b5fd";
        } else if (recording) {
            hintText = "● 录制进行中：采集开关已锁定 · 点击「⏹ 停止录制」后「📝 生成纪要」将亮起";
            hintColor = "#fca5a5";
        } else if (!canCapture) {
            hintText = "⚠ 麦克风与摄像头均已关闭（录制按钮已暗淡），请至少开启一项才可录制";
            hintColor = "#fbbf24";
        } else if (hasTranscript) {
            hintText = "✅ 会议纪要已生成 · 可在右侧「纪要」页查看，或点击绿色「💾 导出纪要」另存";
            hintColor = "#4ade80";
        } else if (hasAudio && serviceReady) {
            hintText = "✅ 音视频已保存 · 紫色「📝 生成纪要」已亮起，点击即可转写文字";
            hintColor = "#c4b5fd";
        } else if (hasAudio) {
            hintText = "ℹ 音视频已保存 · 尚未配置 API 密钥，可点「📝 生成纪要」看说明或回大厅查询页补转";
            hintColor = "#fbbf24";
        } else {
            hintText = "就绪 · 彩色高亮按钮可点击，暗淡按钮需先完成录制或转写后亮起";
            hintColor = "#9aa3b8";
        }
        controlHintLabel.setText(hintText);
        controlHintLabel.setStyle("-fx-text-fill: " + hintColor + "; -fx-font-size: 12px;");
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
        // 抓屏后端自动选择：原生桌面用 Robot，WSL 下自动切 Windows 侧抓屏。
        // 直接用 Robot 在 WSLg 里会拿到全黑图（ScreencastHelper 加载失败），
        // 所以统一走 ScreenCapturer 屏蔽差异。
        ScreenCapturer prev = this.activeCapturer;
        if (prev != null) {
            Thread prevClose = new Thread(prev::close, "screen-share-prev-close");
            prevClose.setDaemon(true);
            prevClose.start();
        }
        ScreenCapturer capturer = new ScreenCapturer();
        this.activeCapturer = capturer;

        sharing = true;
        pendingCanvasFrame.set(null);
        updateShareButton(true);
        applyStageLayout();
        canvasPlaceholder.setVisible(false);
        canvas.setVisible(true);
        // 摄像头画面不停止，转移到画中画继续显示（Zoom 的常见做法）
        if (camOn && !cameraPreview.isRunning()) {
            startCameraPreview();
        }
        previewBadge.setText("🖥 屏幕共享 · 正在初始化…");
        previewBadge.setVisible(true);
        appendChat("系统", "开始共享屏幕。");

        shareExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "screen-share");
            t.setDaemon(true);
            return t;
        });

        // 后端探测必须发生在「定帧率」之前：WSL 下会回退到 PowerShell 抓屏，
        // 先探测实际后端，再以 scheduleWithFixedDelay 定间隔，避免排队堆积。
        Thread bootstrap = new Thread(() -> {
            BufferedImage first = capturer.capture(SHARE_MAX_EDGE);

            if (!sharing || disposing) {
                capturer.close();
                return;
            }

            if (first == null) {
                capturer.close();
                Platform.runLater(() -> {
                    if (!sharing) {
                        return;
                    }
                    previewBadge.setVisible(false);
                    stopScreenShare();
                    showError("无法开启屏幕共享",
                            "当前环境抓不到屏幕画面。\n\n"
                            + "可能原因：\n"
                            + "· WSL 下无法访问 Windows 桌面（需启用 WSLg 与 interop）\n"
                            + "· Linux 桌面缺少抓屏权限（Wayland 通常禁止截屏）\n"
                            + "· 纯终端运行，没有图形会话\n\n"
                            + "提示：摄像头预览不受影响，可继续用它演示画面。");
                });
                return;
            }

            // 首帧直接上屏，用户立刻能看到内容
            Platform.runLater(() -> {
                if (!sharing || disposing) {
                    return;
                }
                showOnCanvas(first);
                previewBadge.setText("🖥 屏幕共享 · " + capturer.backendDescription());
                previewBadge.setVisible(true);
                applyStageLayout();
                appendChat("系统", "屏幕共享中。");
            });

            // 探测完成后再按真实后端启动周期任务（FixedDelay 保证上一帧处理完才拍下一帧）
            long interval = shareIntervalMs(capturer);
            ScheduledExecutorService exec = this.shareExecutor;
            if (exec == null || exec.isShutdown() || !sharing || disposing) {
                return;
            }
            shareFuture = exec.scheduleWithFixedDelay(() -> {
                if (!sharing || disposing) {
                    return;
                }
                try {
                    BufferedImage frame = capturer.capture(SHARE_MAX_EDGE);
                    if (!sharing || disposing) {
                        return;
                    }
                    if (frame == null) {
                        Platform.runLater(() -> {
                            appendChat("系统", "当前环境无法抓取屏幕画面，已停止共享。");
                            stopScreenShare();
                        });
                        return;
                    }
                    scheduleCanvasFrame(frame, true);
                } catch (Throwable ex) {
                    Platform.runLater(() -> {
                        appendChat("系统", "抓屏失败：" + ex.getMessage());
                        stopScreenShare();
                    });
                }
            }, interval, interval, TimeUnit.MILLISECONDS);
        }, "screen-share-bootstrap");
        bootstrap.setDaemon(true);
        bootstrap.start();
    }

    /**
     * 根据抓屏后端决定帧间隔。
     * <p>
     * Robot 后端几毫秒就能出图，用 {@link #SHARE_FPS}；
     * PowerShell 常驻后端降到 {@link #SHARE_FPS_SLOW}，配合 FixedDelay 防止堆积。
     */
    private long shareIntervalMs(ScreenCapturer capturer) {
        int fps = capturer.backend() == ScreenCapturer.Backend.WINDOWS_POWERSHELL
                ? SHARE_FPS_SLOW : SHARE_FPS;
        return Math.max(200L, 1000L / Math.max(1, fps));
    }

    private void stopScreenShare() {
        sharing = false;
        pendingCanvasFrame.set(null);
        pendingPipFrame.set(null);
        if (shareFuture != null) {
            shareFuture.cancel(true);
            shareFuture = null;
        }
        if (shareExecutor != null) {
            shareExecutor.shutdownNow();
            shareExecutor = null;
        }
        ScreenCapturer c = this.activeCapturer;
        this.activeCapturer = null;
        if (c != null) {
            Thread closeCapturer = new Thread(c::close, "screen-share-close");
            closeCapturer.setDaemon(true);
            closeCapturer.start();
        }
        // 共享结束后，若摄像头仍开启则恢复预览
        // 注意：关闭流程中不能恢复，否则会重新拉起 FFmpeg
        if (camOn && !disposing) {
            Platform.runLater(this::startCameraPreview);
        }
        Platform.runLater(() -> {
            if (sharing) {
                return;
            }
            canvas.setImage(null);
            pipCanvas.setImage(null);
            updateShareButton(false);
            updateCanvasPlaceholder();
        });
    }

    private void updateShareButton(boolean active) {
        refreshControlBarVisuals();
    }

    private void updateCanvasPlaceholder() {
        applyStageLayout();
        boolean hasImage = canvas.getImage() != null;
        canvasPlaceholder.setVisible(!hasImage);
        canvas.setVisible(hasImage);

        if (sharing) {
            previewBadge.setText("🖥 屏幕共享中");
            previewBadge.setVisible(true);
            return;
        }
        if (previewActive && camOn) {
            previewBadge.setText("📹 本地摄像头" + (micOn ? "" : " · 已静音"));
            previewBadge.setVisible(true);
            return;
        }

        previewBadge.setVisible(false);
        if (!camOn) {
            canvasPlaceholder.setText("📷 摄像头已关闭\n可点击下方「📷 已关闭」开启，或点击「🖥 共享屏幕」");
        } else {
            canvasPlaceholder.setText("正在连接摄像头画面，请稍候…");
        }
    }

    /* =========================================================
     *  摄像头实时预览
     * ========================================================= */

    /**
     * 启动摄像头预览。
     * <p>
     * 用独立 FFmpeg 进程把摄像头编码成 MJPEG 推到本地 TCP 端口，
     * {@link FfmpegCameraPreview} 在另一端切帧解码后回调到此处。
     * 与录制互不干扰，可同时运行。
     */
    private void startCameraPreview() {
        // 关闭流程中不得再拉起新进程
        if (disposing) {
            return;
        }
        if (cameraPreview.isRunning()) {
            return;
        }
        if (!AppConfig.hasCameraConfigured()) {
            appendChat("系统", "未检测到摄像头。");
            updateCanvasPlaceholder();
            return;
        }
        if (!sharing && !previewActive) {
            previewBadge.setText("📹 正在连接…");
            previewBadge.setVisible(true);
            canvasPlaceholder.setText("正在连接摄像头…");
        }

        Thread t = new Thread(() -> {
            if (disposing || !camOn) {
                return;
            }
            try {
                cameraPreview.start(this::onPreviewFrame, this::onPreviewLog);
            } catch (Exception e) {
                if (disposing || !camOn) {
                    return;
                }
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                Platform.runLater(() -> {
                    previewActive = false;
                    previewBadge.setVisible(false);
                    canvasPlaceholder.setText("摄像头不可用");
                    updateCanvasPlaceholder();
                    appendChat("系统", "摄像头启动失败：" + firstLine(msg));
                });
            }
        }, "camera-preview-start");
        t.setDaemon(true);
        t.start();
    }

    /** 收到一帧画面（后台线程）→ 合并最新帧并在 FX 线程贴图（防止积压）。 */
    private void onPreviewFrame(BufferedImage frame) {
        if (disposing || !camOn || frame == null) {
            return;
        }
        if (sharing) {
            schedulePipFrame(frame);
        } else {
            scheduleCanvasFrame(frame, false);
        }
    }

    /** 将画面投递到主画布（同一时间最多排队 1 次 runLater，旧帧自动覆盖）。 */
    private void scheduleCanvasFrame(BufferedImage frame, boolean fromShare) {
        pendingCanvasFrame.set(frame);
        if (!canvasUiScheduled.compareAndSet(false, true)) {
            return;
        }
        Platform.runLater(() -> {
            canvasUiScheduled.set(false);
            BufferedImage latest = pendingCanvasFrame.getAndSet(null);
            if (latest == null || disposing) {
                return;
            }
            if (fromShare != sharing) {
                return;
            }
            if (!fromShare && !camOn) {
                return;
            }
            showOnCanvas(latest);
            if (!fromShare && !previewActive) {
                previewActive = true;
                updateCanvasPlaceholder();
            }
        });
    }

    /** 将摄像头画面投递到画中画（同一时间最多排队 1 次 runLater）。 */
    private void schedulePipFrame(BufferedImage frame) {
        pendingPipFrame.set(frame);
        if (!pipUiScheduled.compareAndSet(false, true)) {
            return;
        }
        Platform.runLater(() -> {
            pipUiScheduled.set(false);
            BufferedImage latest = pendingPipFrame.getAndSet(null);
            if (latest == null || disposing || !sharing || !camOn) {
                return;
            }
            reusablePipImage = toReusableFxImage(latest, reusablePipImage);
            if (pipCanvas.getImage() != reusablePipImage) {
                pipCanvas.setImage(reusablePipImage);
            }
            if (!previewActive || !pipHost.isVisible()) {
                previewActive = true;
                updateCanvasPlaceholder();
            }
        });
    }

    private void showOnCanvas(BufferedImage frame) {
        reusableCanvasImage = toReusableFxImage(frame, reusableCanvasImage);
        if (canvas.getImage() != reusableCanvasImage) {
            canvas.setImage(reusableCanvasImage);
        }
    }

    private WritableImage toReusableFxImage(BufferedImage src, WritableImage reusable) {
        if (reusable != null
                && (int) reusable.getWidth() == src.getWidth()
                && (int) reusable.getHeight() == src.getHeight()) {
            return SwingFXUtils.toFXImage(src, reusable);
        }
        return SwingFXUtils.toFXImage(src, null);
    }

    private void onPreviewLog(String line) {
        // 预览日志量大且价值低，只在有明显错误时提示到聊天区
        if (line != null && (line.contains("error") || line.contains("Error")
                || line.contains("failed") || line.contains("No such"))) {
            appendChat("系统", line);
        }
    }

    /** 停止摄像头预览并清空画面（异步回收 FFmpeg，绝不阻塞 FX 线程）。 */
    private void stopCameraPreview() {
        previewActive = false;
        pendingPipFrame.set(null);
        if (!sharing) {
            pendingCanvasFrame.set(null);
        }
        Thread stopThread = new Thread(() -> {
            try {
                cameraPreview.stop();
            } catch (Exception ignored) {
            }
        }, "camera-preview-stop");
        stopThread.setDaemon(true);
        stopThread.start();

        Platform.runLater(() -> {
            pipCanvas.setImage(null);
            if (!sharing) {
                canvas.setImage(null);
            }
            updateCanvasPlaceholder();
        });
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
        this.savingRecording = busy;
        refreshControlBarVisuals();
        if (busy && hint != null && recordBtn != null) {
            recordBtn.setText(hint);
        }
    }

    private void startRecording() {
        startingRecording = true;

        // 新一轮录制：清空上一轮的状态，避免纪要/路径串到错误的会议记录
        this.meetingId = -1;
        this.lastVideoPath = null;
        this.lastAudioPath = null;
        this.lastTranscript = null;
        this.summarySaveFuture = null;
        this.meetingCreateFuture = new java.util.concurrent.CompletableFuture<>();
        if (transcriptArea != null) {
            transcriptArea.clear();
        }
        refreshControlBarVisuals();

        // 把当前开关状态作为录制参数，不再无条件同时采集
        final boolean useCam = camOn;
        final boolean useMic = micOn;
        if (!useCam && !useMic) {
            startingRecording = false;
            refreshControlBarVisuals();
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
                    startingRecording = false;
                    refreshControlBarVisuals();
                    showRecordingFailure(ex);
                });
            }
        }, "ffmpeg-start");
        t.setDaemon(true);
        t.start();
    }

    private void onRecordingStarted(FfmpegService.RecordingSession s) {
        this.startingRecording = false;
        this.session = s;
        this.recordedSeconds = 0;
        // 记住本次录制的产物路径（转写与入库都要用）
        this.lastVideoPath = s.getVideoPath();
        this.lastAudioPath = s.getAudioPath();

        refreshControlBarVisuals();
        recordBadge.setStyle(recordBadgeStyle(true));

        String modeText = switch (s.getMode()) {
            case CAMERA_AND_MIC -> "摄像头 + 麦克风";
            case MIC_ONLY -> "仅麦克风（摄像头不可用，已自动降级）";
            case CAMERA_ONLY -> "仅摄像头（麦克风不可用，已自动降级）";
        };
        appendChat("系统", "录制中（" + modeText + "）");

        startRecordClock();

        // 在数据库创建会议记录（后台），拿到 id 供后续回填路径与纪要
        final java.util.concurrent.CompletableFuture<Integer> future = this.meetingCreateFuture;
        Thread t = new Thread(() -> {
            int created = -1;
            String error = null;
            try {
                created = meetingDao.create(currentUser.getId(), meetingTitle);
            } catch (Exception e) {
                error = firstLine(e.getMessage());
            }

            // 先完成 future，让停止录制的一方可以继续（避免 UPDATE 竞态）
            if (future != null) {
                future.complete(created);
            }

            final int id = created;
            final String err = error;
            Platform.runLater(() -> {
                meetingId = id;
                appendChat("系统", err != null
                        ? "会议记录创建失败：" + err + "（录制不受影响）"
                        : (id > 0 ? "会议记录已保存。"
                                  : "会议记录保存失败。"));
            });
        }, "meeting-create");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 等待会议记录创建完成并返回 id。
     * <p>
     * 停止录制时调用，最多等 10 秒；超时或失败则返回已缓存的 {@link #meetingId}。
     */
    private int awaitMeetingId() {
        java.util.concurrent.CompletableFuture<Integer> future = this.meetingCreateFuture;
        if (future == null) {
            return meetingId;
        }
        try {
            int id = future.get(10, java.util.concurrent.TimeUnit.SECONDS);
            return id > 0 ? id : meetingId;
        } catch (Exception e) {
            return meetingId;
        }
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

        // 记录产物路径，供转写与入库使用
        final Path videoPath = lastVideoPath;
        final Path audioPath = lastAudioPath;

        // 等待「会议记录创建」完成，拿到 id 后再 UPDATE，避免出现
        // 创建还没落库就 finishRecording 导致影响 0 行的竞态。
        final int mId = awaitMeetingId();
        this.meetingId = mId;

        // 停录彻底完成后，一次性在 FX 线程恢复全部界面状态。
        // 单次 runLater 保证「徽章 + 按钮 + 开关」原子更新，
        // 不会与调用方的 setRecordingControlsBusy 产生中间态。
        final String recordResult = result;
        Platform.runLater(() -> {
            stopRecordClock();
            savingRecording = false;

            recordBadge.setText("● 未录制");
            recordBadge.setStyle(recordBadgeStyle(false));

            // 有音频且转写服务就绪才能转写（兼容 API 与 LOCAL 模式）
            boolean canTranscribe = audioPath != null && Files.exists(audioPath)
                    && safeSize(audioPath) > 0;
            boolean serviceReady = whisperService.checkAvailability() == null;
            if (!canTranscribe) {
                transcribeStatus.setText("未找到本次录制的音频文件");
                transcribeStatus.setStyle(transcribeStatusStyle("WARN"));
            } else if (!serviceReady) {
                transcribeStatus.setText("音视频已保存，可配置 API 密钥或在会议概要查询中补转");
                transcribeStatus.setStyle(transcribeStatusStyle("WARN"));
            } else {
                transcribeStatus.setText(describeTranscribeStatus());
                transcribeStatus.setStyle(transcribeStatusStyle("READY"));
            }

            refreshControlBarVisuals();

            appendChatOnFxThread("系统", "录制已停止。\n" + recordResult);

            // 录制产物已保存，给出下一步引导
            if (canTranscribe && serviceReady) {
                appendChatOnFxThread("系统",
                        "已检测到转写服务就绪，可点击「📝 生成纪要」一键转写本次音频。");
            } else if (!serviceReady) {
                appendChatOnFxThread("系统",
                        "音视频已保存，可在会议概要查询中配置密钥/模型后重新转写。");
            }
        });

        // 回填数据库：结束时间 + 视频/音频路径。
        // 本方法的所有调用点（ffmpeg-stop / ffmpeg-stop-countdown / ffmpeg-stop-exit）
        // 都在后台线程，因此这里同步执行——方法返回时数据库已更新，
        // 保证 exitRoom() 跳回主界面后列表能立刻看到正确的 end_time 与文件路径。
        if (mId > 0) {
            try {
                boolean updated = meetingDao.finishRecording(mId,
                        MeetingDao.relativize(videoPath),
                        MeetingDao.relativize(audioPath));
                final String dbMsg = updated
                        ? "会议记录已更新。"
                        : "会议记录更新失败。";
                Platform.runLater(() -> appendChatOnFxThread("系统", dbMsg));
            } catch (Exception e) {
                final String err = firstLine(e.getMessage());
                Platform.runLater(() -> appendChatOnFxThread("系统",
                        "会议记录回填失败：" + err + "（录制文件已保存）"));
            }
        }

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

    /* =========================================================
     *  语音转写与纪要导出
     * ========================================================= */

    /**
     * 开始转写最近一次录制的音频。
     * <p>
     * 音频可能较长，转写完全在后台线程执行；期间按钮禁用并显示进度提示。
     */
    private void startTranscription() {
        if (transcribing) {
            return;
        }
        if (session != null) {
            showError("无法转写", "请先停止录制，再进行语音转写。");
            return;
        }

        Path audio = resolveAudioForTranscription();
        if (audio == null) {
            showError("无法转写",
                    "没有找到可转写的音频文件，请先完成一次录制。");
            return;
        }

        String availability = whisperService.checkAvailability();
        if (availability != null) {
            showError("转写服务未就绪", availability);
            return;
        }

        transcribing = true;
        setTranscribeBusy(true, "⏳ 转写中…");
        transcriptArea.setText("正在转写 " + audio.getFileName() + " …\n\n"
                + "音频大小：" + formatBytes(safeSize(audio)) + "\n"
                + "转写服务：" + (AppConfig.isWhisperApi()
                        ? AppConfig.whisperApiDisplayName() : "本地 whisper.cpp") + "\n\n"
                + "首次请求可能较慢，请耐心等待。");
        if (sideTabs != null) {
            sideTabs.getSelectionModel().select(2);   // 切到「纪要」页
        }
        appendChat("系统", "开始语音转写：" + audio.getFileName());

        Thread t = new Thread(() -> {
            try {
                WhisperService.Transcript transcript = whisperService.transcribe(audio, line -> {
                    if (line != null && !line.isBlank()) {
                        Platform.runLater(() -> transcribeStatus.setText(line));
                    }
                });
                Platform.runLater(() -> onTranscriptionSuccess(transcript, audio));
            } catch (Exception ex) {
                Platform.runLater(() -> onTranscriptionFailure(ex));
            }
        }, "whisper-transcribe");
        t.setDaemon(true);
        t.start();
    }

    private void onTranscriptionSuccess(WhisperService.Transcript transcript, Path audio) {
        transcribing = false;
        this.lastTranscript = transcript;

        String markdown = transcript.toMarkdown();
        transcriptArea.setText(markdown);
        transcriptArea.setScrollTop(0);

        transcribeStatus.setText("✅ 完成 · " + transcript.getProvider()
                + " · 耗时 " + String.format("%.1f", transcript.getElapsedMs() / 1000.0) + " 秒"
                + (transcript.hasSegments()
                    ? " · " + transcript.getSegments().size() + " 个片段"
                    : " · 无时间戳"));
        transcribeStatus.setStyle(transcribeStatusStyle("READY"));

        setTranscribeBusy(false, "📝 生成纪要");
        refreshControlBarVisuals();

        // 自动落盘：转写成功即写入 data/summaries/*.md
        Path savedFile = writeSummaryFile(markdown);
        if (savedFile != null) {
            appendChatOnFxThread("系统", "纪要已自动保存：" + savedFile.toAbsolutePath());
        }

        appendChat("系统", "转写完成，共 " + transcript.getText().length()
                + " 字。可点击「💾 导出纪要」另存或确认文件位置。");

        // 落库（后台）：纪要正文 + 纪要文件路径
        final int mId = meetingId;
        if (mId > 0) {
            final String toSave = markdown;
            final String relFile = savedFile == null
                    ? null : MeetingDao.relativize(savedFile);
            final java.util.concurrent.CompletableFuture<Void> saveDone =
                    new java.util.concurrent.CompletableFuture<>();
            this.summarySaveFuture = saveDone;
            Thread save = new Thread(() -> {
                try {
                    meetingDao.saveSummaryAndFile(mId, toSave, relFile);
                    Platform.runLater(() -> appendChatOnFxThread("系统",
                            "纪要已保存到数据库（会议 id=" + mId + "）。"));
                } catch (Exception e) {
                    final String err = firstLine(e.getMessage());
                    Platform.runLater(() -> appendChatOnFxThread("系统",
                            "纪要入库失败：" + err));
                } finally {
                    saveDone.complete(null);
                }
            }, "meeting-save-summary");
            save.setDaemon(true);
            save.start();
        }
    }

    /**
     * 把纪要写入 data/summaries/*.md，返回文件路径（失败返回 null）。
     * <p>
     * 文件名形如 {@code 周会_纪要_20261212_153000.md}，标题中的非法字符会被替换。
     */
    private Path writeSummaryFile(String content) {
        try {
            Path dir = AppConfig.summaryDir();
            Files.createDirectories(dir);
            String safe = meetingTitle == null ? "会议"
                    : meetingTitle.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
            if (safe.isBlank()) {
                safe = "会议";
            }
            String fileName = safe + "_纪要_"
                    + java.time.LocalDateTime.now().format(
                            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                    + ".md";
            Path out = dir.resolve(fileName);
            Files.writeString(out, content, java.nio.charset.StandardCharsets.UTF_8);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private void onTranscriptionFailure(Exception ex) {
        transcribing = false;
        setTranscribeBusy(false, "📝 生成纪要");

        String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        transcriptArea.setText("❌ 转写失败\n\n" + msg);
        transcribeStatus.setText("❌ 转写失败");
        transcribeStatus.setStyle(transcribeStatusStyle("ERROR"));
        appendChat("系统", "转写失败：" + firstLine(msg));

        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle("转写失败");
        alert.setHeaderText("语音转写未能完成");
        alert.setContentText(msg);
        alert.getDialogPane().setPrefWidth(560);
        alert.showAndWait();
    }

    /** 转写期间锁定相关按钮，避免重复点击。 */
    private void setTranscribeBusy(boolean busy, String text) {
        refreshControlBarVisuals();
        if (busy && text != null && transcribeBtn != null) {
            transcribeBtn.setText(text);
        }
    }

    /** 导出纪要（保存到 data/summaries 并写回数据库路径）。 */
    private void exportTranscript() {
        if (lastTranscript == null) {
            showError("无法导出", "还没有转写结果，请先点击「📝 生成纪要」。");
            return;
        }

        try {
            Path dir = AppConfig.summaryDir();
            Files.createDirectories(dir);
            String safeTitle = meetingTitle.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
            String fileName = safeTitle + "_纪要_"
                    + java.time.LocalDateTime.now().format(
                            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                    + ".md";
            Path out = dir.resolve(fileName);
            Files.writeString(out, lastTranscript.toMarkdown(), java.nio.charset.StandardCharsets.UTF_8);

            appendChat("系统", "纪要已导出：" + out.toAbsolutePath());

            if (meetingId > 0) {
                String rel = MeetingDao.relativize(out);
                Thread t = new Thread(() -> {
                    try {
                        meetingDao.saveSummaryFile(meetingId, rel);
                    } catch (Exception ignored) {
                    }
                }, "meeting-save-file");
                t.setDaemon(true);
                t.start();
            }

            Alert ok = new Alert(Alert.AlertType.INFORMATION);
            ok.setTitle("导出成功");
            ok.setHeaderText("纪要已保存为 Markdown");
            ok.setContentText(out.toAbsolutePath().toString());
            ok.showAndWait();

        } catch (Exception e) {
            showError("导出失败", e.getMessage());
        }
    }

    /**
     * 找出可转写的音频：
     * 1. 优先用最近一次录制生成的 WAV
     * 2. 否则扫描 data/audio 目录取最新一个 WAV
     */
    private Path resolveAudioForTranscription() {
        if (lastAudioPath != null && Files.exists(lastAudioPath) && safeSize(lastAudioPath) > 0) {
            return lastAudioPath;
        }
        try {
            Path dir = AppConfig.audioDir();
            if (!Files.isDirectory(dir)) {
                return null;
            }
            try (var stream = Files.list(dir)) {
                return stream
                        .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".wav"))
                        .filter(p -> safeSize(p) > 0)
                        .max(java.util.Comparator.comparingLong(this::lastModified))
                        .orElse(null);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private long safeSize(Path p) {
        try {
            return Files.size(p);
        } catch (Exception e) {
            return 0;
        }
    }

    private long lastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (Exception e) {
            return 0;
        }
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /** 录制启动失败提示（只保留用户能操作的关键信息）。 */
    private void showRecordingFailure(Exception ex) {
        String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        appendChat("系统", "录制启动失败：" + firstLine(msg));

        Alert alert = new Alert(Alert.AlertType.WARNING);
        alert.setTitle("无法开始录制");
        alert.setHeaderText("音视频设备启动失败");
        alert.setContentText(firstLine(msg) + "\n\n"
                + "请检查：\n"
                + "· 摄像头 / 麦克风是否被其他程序占用\n"
                + "· 设备是否已在系统中启用\n"
                + "· 也可以只开启其中一个设备后再试");
        alert.getDialogPane().setPrefWidth(520);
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
        refreshControlBarVisuals();
        appendChat("系统", micOn ? "麦克风已开启" : "麦克风已静音");
        if (!sharing && previewActive) {
            updateCanvasPlaceholder();
        }
    }

    private void toggleCamera() {
        if (session != null) {
            appendChat("系统", "录制中不可切换采集设备，请先停止录制。");
            return;
        }
        camOn = !camOn;
        refreshControlBarVisuals();
        appendChat("系统", camOn ? "摄像头已开启" : "摄像头已关闭");

        // 预览跟随开关：开启则重新起预览，关闭则停掉并回到占位提示
        if (camOn) {
            startCameraPreview();
        } else {
            stopCameraPreview();
        }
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
        if (session != null) {
            confirm.setContentText("当前正在录制，结束后录制会自动停止并保存文件（大约需要几秒）。");
        } else if (transcribing) {
            confirm.setContentText("当前正在进行语音转写，现在离开将不会等待转写完成入库（可稍后在「会议概要查询」重新转写）。确定离开？");
        } else {
            confirm.setContentText("结束后将返回主界面。");
        }
        confirm.showAndWait().ifPresent(bt -> {
            if (bt == javafx.scene.control.ButtonType.OK) {
                exitRoom();
            }
        });
    }

    /** 释放所有资源并回到主界面。 */
    private void exitRoom() {
        // 先标记关闭中：阻断 stopScreenShare -> startCameraPreview 回路
        disposing = true;
        stopCountdown();
        stopScreenShare();
        stopCameraPreview();
        if (recordClockTimeline != null) {
            recordClockTimeline.stop();
            recordClockTimeline = null;
        }

        final java.util.concurrent.CompletableFuture<Void> pendingSave = this.summarySaveFuture;
        boolean needWaitSave = pendingSave != null && !pendingSave.isDone();

        if (session == null && !needWaitSave) {
            if (onExit != null) {
                onExit.run();
            }
            return;
        }

        // 有录制或纪要落库未完：先提示并在后台等待收尾，再回主界面。
        setRecordingControlsBusy(true, session != null ? "⏳ 保存录制中…" : "⏳ 保存纪要中…");
        refreshControlBarVisuals();
        Thread t = new Thread(() -> {
            if (session != null) {
                stopRecordingInternal();
            }
            if (pendingSave != null && !pendingSave.isDone()) {
                try {
                    pendingSave.get(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
            Platform.runLater(() -> {
                savingRecording = false;
                refreshControlBarVisuals();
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
     * <b>关键设计</b>：本方法通常在 <b>JavaFX 应用线程</b>上被调用
     * （{@code stage.setOnCloseRequest} 的回调就是这个线程）。
     * 而下面每一步都可能耗时：
     * <ul>
     *   <li>{@code cameraPreview.stop()} 要等 FFmpeg 退出，最多 3 秒；</li>
     *   <li>{@code ffmpegService.stopRecording()} 要等 MP4 写完 moov，可能十几秒；</li>
     * </ul>
     * 如果在 FX 线程上直接执行，用户点了窗口右上角的 × 之后，
     * 窗口会「卡住不消失」——表现就是「关不掉」。
     * <p>
     * 因此这里拆成两步：
     * <ol>
     *   <li>先在 FX 线程上做纯 UI 的同步停止（计时器、定时任务），这些是毫秒级的；</li>
     *   <li>把所有耗时的子进程收尾丢到后台守护线程，<b>不等待</b>它完成。</li>
     * </ol>
     * 进程退出由 {@code MainApp.stop()} 里的看门狗兜底，
     * 即使 FFmpeg 收尾没跑完，JVM 也会在 2 秒后被强制结束。
     */
    public void shutdown() {
        // 标记进入关闭流程：阻断「停共享 → 重启预览」这条回路
        disposing = true;
        pendingCanvasFrame.set(null);
        pendingPipFrame.set(null);

        // ---------- 1. 毫秒级的同步停止（必须在 FX 线程） ----------
        stopCountdown();
        if (recordClockTimeline != null) {
            recordClockTimeline.stop();
            recordClockTimeline = null;
        }
        if (shareFuture != null) {
            shareFuture.cancel(true);
            shareFuture = null;
        }
        if (shareExecutor != null) {
            shareExecutor.shutdownNow();
            shareExecutor = null;
        }
        sharing = false;

        // ---------- 2. 耗时的子进程收尾丢到后台，不阻塞 FX 线程 ----------
        final FfmpegService.RecordingSession s = this.session;
        final ScreenCapturer capturer = this.activeCapturer;
        this.session = null;
        this.activeCapturer = null;
        this.previewActive = false;

        Thread cleanup = new Thread(() -> {
            // 先停抓屏与预览（释放摄像头），再停录制（写完 moov）
            if (capturer != null) {
                try {
                    capturer.close();
                } catch (Exception ignored) {
                }
            }
            try {
                cameraPreview.stop();
            } catch (Exception ignored) {
            }
            if (s != null) {
                try {
                    ffmpegService.stopRecording(s);
                } catch (Exception e) {
                    try {
                        ffmpegService.abort(s);
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "room-shutdown-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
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
