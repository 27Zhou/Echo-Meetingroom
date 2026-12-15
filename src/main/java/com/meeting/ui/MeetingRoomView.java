package com.meeting.ui;

import com.meeting.config.AppConfig;
import com.meeting.dao.MeetingDao;
import com.meeting.model.User;
import com.meeting.service.CameraPermission;
import com.meeting.service.FfmpegCameraPreview;
import com.meeting.service.FfmpegService;
import com.meeting.service.JavaSoundRecorder;
import com.meeting.service.MediaPlayerLauncher;
import com.meeting.service.ScreenCapturer;
import com.meeting.service.SummaryStore;
import com.meeting.service.WhisperService;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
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

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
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
    private TextArea transcriptArea;
    private TabPane sideTabs;
    private Label transcribeStatus = new Label();
    private volatile boolean transcribing = false;
    /** 最近一次转写结果。 */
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
    private volatile boolean screenShareReady = false;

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
    private final Object cameraPreviewLock = new Object();
    /** 摄像头权限申请弹窗是否已提示，避免每次失败都弹（用户重新开启摄像头或成功出帧后复位）。 */
    private final AtomicBoolean cameraPermissionPrompted = new AtomicBoolean(false);
    /** 上次弹出摄像头权限申请的时间，防止同一轮失败集中触发多次弹窗。 */
    private volatile long lastCameraPermissionPromptAt = 0L;

    /**
     * 视图是否已进入关闭流程。
     * <p>
     * 关闭时必须阻断「停止共享 → 自动重启摄像头预览」这条回路，
     * 否则会出现「关窗时又拉起一个 FFmpeg」的僵尸进程。
     */
    private volatile boolean disposing = false;
    private final AtomicBoolean exitedRoom = new AtomicBoolean(false);
    private final AtomicBoolean shutdownStarted = new AtomicBoolean(false);
    private final CompletableFuture<Void> shutdownFuture = new CompletableFuture<>();
    private volatile FfmpegService.RecordingSession shuttingDownSession;
    private volatile ScreenCapturer shuttingDownCapturer;
    /** 预览状态角标（左下角小标签）。 */
    private final Label previewBadge = new Label();

    /* ---------- 录制 ---------- */
    private volatile FfmpegService.RecordingSession session;
    private volatile boolean startingRecording = false;
    private volatile boolean savingRecording = false;
    private volatile boolean lastRecordingSilent = false;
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

    /** 本次会议的会议号（进入会议室时生成，可点击复制）。 */
    private final String meetingNumber = buildMeetingId();
    private final Label meetingIdLabel = new Label();

    /** 设备探测结果：是否存在可用摄像头/麦克风（探测失败时保持 true，避免误关）。 */
    private volatile boolean cameraAvailable = true;
    private volatile boolean micAvailable = true;
    /** 录制失败后选了「开启屏幕共享并重试」：共享就绪后自动开始仅屏幕录制。 */
    private volatile boolean pendingRecordAfterShare = false;

    /* ---------- 聊天 ---------- */
    private final TextArea chatArea = new TextArea();
    private final TextArea chatInput = new TextArea();

    public MeetingRoomView(User currentUser, String meetingTitle,
                           int totalMinutes, Runnable onExit) {
        this.currentUser = currentUser;
        String safeTitle = (meetingTitle == null || meetingTitle.isBlank())
                ? "未命名会议" : meetingTitle.trim();
        if (safeTitle.length() > 200) {
            safeTitle = safeTitle.substring(0, 200);
        }
        this.meetingTitle = safeTitle;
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

        // 进入会议后在后台探测摄像头/麦克风：没有设备就自动关闭并提示，
        // 避免「按钮亮着、一录就失败」的体验；探测完成前不急着启动摄像头预览。
        startDeviceProbe();
    }

    /**
     * 后台探测本机摄像头/麦克风是否可用。
     * <p>
     * 仅在 FFmpeg 成功枚举设备时据此调整开关；探测失败（例如非 Windows 平台、
     * FFmpeg 不可用）时保持原状，交给后续操作按原有错误提示处理。
     */
    private void startDeviceProbe() {
        Thread t = new Thread(() -> {
            FfmpegService.DeviceProbe probe;
            try {
                probe = ffmpegService.probeDevices();
            } catch (Throwable ex) {
                probe = null;
            }
            final FfmpegService.DeviceProbe p = probe;
            Platform.runLater(() -> {
                if (disposing) {
                    return;
                }
                // FFmpeg 8+/9 的 -list_devices 会实际尝试绑定设备来判定类型：
                // 摄像头被其它程序占用时会输出 (none)，不能据此直接判定“没有摄像头”，
                // 否则进入会议时会把摄像头永久关闭，看起来就像“摄像头被占用/不可用”。
                boolean videoUncertain = p != null && p.detected() && !p.hasVideo()
                        && !p.unusableDevices().isEmpty();
                boolean hasVideo = p == null || !p.detected() || p.hasVideo() || videoUncertain;
                boolean ffmpegAudio = p == null || !p.detected() || p.hasAudio();
                // FFmpeg 看不到声卡时，Java Sound 仍可能访问系统录音端点（本机就是这样）
                boolean javaAudio = !ffmpegAudio && AppConfig.hasMicConfigured()
                        && JavaSoundRecorder.isAvailable();
                boolean hasAudio = ffmpegAudio || javaAudio;
                System.out.println("[设备探测] detected=" + (p != null && p.detected())
                        + " video=" + hasVideo + " videoUncertain=" + videoUncertain
                        + " ffmpegAudio=" + ffmpegAudio
                        + " javaAudio=" + javaAudio + " hasMicConfigured=" + AppConfig.hasMicConfigured()
                        + " javaSoundAvailable=" + JavaSoundRecorder.isAvailable());
                cameraAvailable = hasVideo;
                micAvailable = hasAudio;
                boolean changed = false;
                if (videoUncertain) {
                    appendChatOnFxThread("系统",
                            "摄像头当前可能被其它程序占用，将自动重试打开；如持续失败请关闭占用摄像头的程序。");
                }
                if (!hasVideo && camOn) {
                    camOn = false;
                    changed = true;
                    appendChatOnFxThread("系统", "未检测到可用摄像头设备，已自动关闭摄像头预览。");
                }
                if (!hasAudio && micOn) {
                    micOn = false;
                    changed = true;
                    appendChatOnFxThread("系统", "未检测到可用麦克风设备，已自动静音。"
                            + "可点击「共享屏幕」后开始录制，仅录制屏幕画面。");
                }
                if (javaAudio) {
                    appendChatOnFxThread("系统",
                            "FFmpeg 未检测到声卡采集设备，已启用 Java Sound 录音兜底，麦克风仍可用。");
                }
                if (!hasVideo && !hasAudio && p != null && p.detected()) {
                    appendChatOnFxThread("系统", "当前没有可用的摄像头/麦克风："
                            + "开启「共享屏幕」后即可仅录屏幕。");
                }
                if (changed) {
                    updateCanvasPlaceholder();
                }
                refreshControlBarVisuals();
                if (hasVideo && camOn) {
                    startCameraPreview();
                }
            });
        }, "device-probe");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 重新探测设备（由麦克风/摄像头按钮在“当前不可用”时触发，支持热插拔后重试）。
     */
    private void reprobeDevices(boolean wantVideo, boolean wantAudio) {
        Thread t = new Thread(() -> {
            FfmpegService.DeviceProbe probe;
            try {
                probe = ffmpegService.probeDevices();
            } catch (Throwable ex) {
                probe = null;
            }
            final FfmpegService.DeviceProbe p = probe;
            Platform.runLater(() -> {
                if (disposing) {
                    return;
                }
                // 同 startDeviceProbe：枚举到 (none) 只表示暂时无法绑定（可能被占用），
                // 仍允许开启并交给预览/录制自动重试打开。
                boolean okVideo = p == null || !p.detected() || p.hasVideo()
                        || !p.unusableDevices().isEmpty();
                boolean okAudio = p == null || !p.detected() || p.hasAudio()
                        || (AppConfig.hasMicConfigured() && JavaSoundRecorder.isAvailable());
                cameraAvailable = okVideo;
                micAvailable = okAudio;
                if (wantAudio) {
                    if (okAudio) {
                        micOn = true;
                        appendChatOnFxThread("系统", "已检测到麦克风，麦克风已开启。");
                    } else {
                        appendChatOnFxThread("系统",
                                "仍未检测到麦克风设备。请插入麦克风或修复声卡驱动后重试。");
                    }
                }
                if (wantVideo) {
                    if (okVideo) {
                        camOn = true;
                        appendChatOnFxThread("系统", "已检测到摄像头，摄像头已开启。");
                        refreshControlBarVisuals();
                        startCameraPreview();
                    } else {
                        appendChatOnFxThread("系统",
                                "仍未检测到摄像头设备。请检查设备连接，或是否被其他程序占用。");
                    }
                }
                refreshControlBarVisuals();
                updateCanvasPlaceholder();
            });
        }, "device-reprobe");
        t.setDaemon(true);
        t.start();
    }

    private void handleScreenShareFailure(String message) {
        pendingRecordAfterShare = false;
        FfmpegService.RecordingSession activeSession = session;
        if (activeSession == null || !activeSession.isScreenCaptured()) {
            stopScreenShare();
            if (!disposing) {
                showError("屏幕共享中断", message);
            }
            return;
        }

        setRecordingControlsBusy(true, "屏幕共享中断，正在保存录制…");
        Thread t = new Thread(() -> {
            String paths = stopRecordingInternal();
            Path video = lastVideoPath;
            Path audio = lastAudioPath;
            Platform.runLater(() -> {
                stopScreenShare();
                if (!disposing) {
                    showRecordingSaved("屏幕共享中断", message + "\n\n为保护隐私，屏幕录制已自动停止。",
                            paths, video, audio);
                }
            });
        }, "ffmpeg-stop-screen-share-failure");
        t.setDaemon(true);
        t.start();
    }

    /* =========================================================
     *  顶部栏
     * ========================================================= */

    private Region buildTopBar() {
        Label titleLabel = new Label(meetingTitle);
        titleLabel.setFont(Font.font(null, FontWeight.BOLD, 17));
        titleLabel.setStyle("-fx-text-fill: #f4f6fc;");

        Label meetingId = meetingIdLabel;
        meetingId.setText("会议 ID: " + meetingNumber);
        meetingId.setStyle("-fx-text-fill: #98a0b5; -fx-font-size: 12px;");
        meetingId.setTooltip(new Tooltip("点击复制会议号"));
        meetingId.setOnMouseClicked(e -> {
            javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
            cc.putString(meetingNumber);
            javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
            meetingId.setText("已复制会议号: " + meetingNumber);
            appendChat("系统", "会议号已复制到剪贴板：" + meetingNumber);
        });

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
        transcriptArea.setPromptText("会议录制结束并保存后，将自动生成转写纪要并显示在此处。");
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

    /** 本地转写状态提示（本地 whisper.cpp / 未就绪）。 */
    private String describeTranscribeStatus() {
        String availability = whisperService.checkAvailability();
        if (availability != null) {
            return "⚠ " + availability.split("\n")[0];
        }
        return "本地转写就绪 · whisper.cpp · "
                + AppConfig.whisperModelPath().getFileName();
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

        leaveBtn = new Button("结束会议");
        leaveBtn.getStyleClass().add("room-btn-leave");
        leaveBtn.setOnAction(e -> confirmLeave());

        HBox bar = new HBox(10, micBtn, camBtn, shareBtn, recordBtn,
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
        boolean canCapture = camOn || micOn || sharing;
        boolean hasAudio = lastAudioPath != null && Files.exists(lastAudioPath)
                && safeSize(lastAudioPath) > 0;
        boolean serviceReady = whisperService.checkAvailability() == null;
        boolean hasTranscript = lastTranscript != null;
        String captureSources = sharing ? "屏幕共享" : "";
        if (camOn) {
            captureSources += (captureSources.isEmpty() ? "" : " + ")
                    + (sharing ? "摄像头画中画" : "摄像头");
        }
        if (micOn) {
            captureSources += (captureSources.isEmpty() ? "" : " + ") + "麦克风";
        }

        if (micBtn != null) {
            micBtn.setDisable(recording || startingRecording || savingRecording || disposing);
            micBtn.setText(micOn ? "🎤 麦克风" : "🎤 已静音");
            applyRoomBtnClass(micBtn, micOn ? "room-btn-on" : "room-btn-idle");
            micBtn.setTooltip(new Tooltip(micBtn.isDisabled()
                    ? "录制启动/进行中已锁定麦克风，停止录制后可切换"
                    : (!micAvailable && !micOn
                        ? "未检测到可用麦克风设备"
                        : (micOn ? "麦克风已开启，点击静音" : "麦克风已静音，点击开启"))));
        }

        if (camBtn != null) {
            camBtn.setDisable(recording || startingRecording || savingRecording || disposing);
            camBtn.setText(camOn ? "📷 摄像头" : "📷 已关闭");
            applyRoomBtnClass(camBtn, camOn ? "room-btn-on" : "room-btn-idle");
            camBtn.setTooltip(new Tooltip(camBtn.isDisabled()
                    ? "录制启动/进行中已锁定摄像头，停止录制后可切换"
                    : (!cameraAvailable && !camOn
                        ? "未检测到可用摄像头设备"
                        : (camOn ? "摄像头已开启，点击关闭预览" : "摄像头已关闭，点击开启预览"))));
        }

        if (shareBtn != null) {
            boolean shareLocked = recording || startingRecording || savingRecording || disposing;
            shareBtn.setDisable(shareLocked);
            shareBtn.setText(sharing ? "🖥 停止共享" : "🖥 共享屏幕");
            applyRoomBtnClass(shareBtn, sharing ? "room-btn-active-teal" : "room-btn-idle");
            shareBtn.setTooltip(new Tooltip(shareLocked
                    ? "录制期间锁定屏幕共享状态；停止录制后才能更改"
                    : (sharing ? "屏幕共享中，录制前停止共享将不录入桌面画面"
                            : "开始共享当前电脑桌面；录制时将同时录入共享画面")));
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
                recordBtn.setTooltip(new Tooltip(!cameraAvailable && !micAvailable
                        ? "未检测到摄像头/麦克风：请先开启屏幕共享，即可仅录制屏幕"
                        : "请开启摄像头、麦克风或屏幕共享后再录制"));
            } else if (transcribing) {
                recordBtn.setTooltip(new Tooltip("正在转写会议纪要，请等待转写结束后再录制"));
            } else if (recording) {
                recordBtn.setTooltip(new Tooltip("正在录制中，点击停止并保存 MP4/WAV 文件"));
            } else {
                recordBtn.setTooltip(new Tooltip("开始录制（将采集：" + captureSources + "）"));
            }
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
            hintText = "● 录制进行中：采集画面已锁定 · 停止录制后自动生成纪要";
            hintColor = "#fca5a5";
        } else if (!canCapture) {
            hintText = (!cameraAvailable && !micAvailable)
                    ? "⚠ 未检测到摄像头/麦克风：点击「共享屏幕」后即可仅录制屏幕"
                    : "⚠ 摄像头、麦克风和屏幕共享均已关闭，请至少开启一项";
            hintColor = "#fbbf24";
        } else if (hasTranscript) {
            hintText = "✅ 会议纪要已生成并自动保存，可在右侧「纪要」页或「会议概要查询」查看";
            hintColor = "#4ade80";
        } else if (hasAudio && lastRecordingSilent) {
            hintText = "⚠ 录制音频几乎静音，未生成纪要 · 请检查麦克风开关（如 Fn+F4）";
            hintColor = "#fbbf24";
        } else if (hasAudio && serviceReady) {
            hintText = "✅ 音视频已保存 · 会议纪要将在录制结束后自动生成";
            hintColor = "#c4b5fd";
        } else if (hasAudio) {
            hintText = "ℹ 音视频已保存 · 转写服务未就绪，可在会议概要查询中补转";
            hintColor = "#fbbf24";
        } else {
            hintText = "就绪 · 彩色高亮按钮可点击，暗淡按钮需先满足前置条件";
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

        if (disposing) {
            return;
        }
        // 录制停止可能阻塞（FFmpeg 收尾），必须放后台线程，不能阻塞 UI
        if (session == null) {
            Platform.runLater(() -> {
                if (disposing) {
                    return;
                }
                Alert alert = new Alert(Alert.AlertType.INFORMATION);
                alert.setTitle("会议时间到");
                alert.setHeaderText("本次会议已到达设定时长，会议自动结束");
                DialogUtil.show(this, alert);
                if (!disposing) {
                    exitRoom();
                }
            });
            return;
        }

        setRecordingControlsBusy(true, "正在保存录制文件…");
        Thread t = new Thread(() -> {
            String recordInfo = stopRecordingInternal();
            // 按钮状态已由 stopRecordingInternal 在 FX 线程恢复，这里只负责弹窗与退出
            Platform.runLater(() -> {
                if (disposing) {
                    return;
                }
                showRecordingSaved("会议时间到", "本次会议已到达设定时长，会议自动结束",
                        recordInfo, lastVideoPath, lastAudioPath);
                if (!disposing) {
                    exitRoom();
                }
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
        if (session != null || startingRecording || savingRecording) {
            showError("录制期间不能更改屏幕共享",
                    "为避免共享画面与录制内容不一致，录制期间请先停止录制，再开始或停止屏幕共享。");
            return;
        }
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
        screenShareReady = false;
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
                    handleScreenShareFailure(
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
                screenShareReady = true;
                previewBadge.setText("🖥 屏幕共享 · " + capturer.backendDescription());
                previewBadge.setVisible(true);
                applyStageLayout();
                appendChat("系统", "屏幕共享中。");
                if (pendingRecordAfterShare && !disposing) {
                    pendingRecordAfterShare = false;
                    startRecording();
                }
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
                            handleScreenShareFailure("当前环境无法抓取屏幕画面。");
                        });
                        return;
                    }
                    scheduleCanvasFrame(frame, true);
                } catch (Throwable ex) {
                    Platform.runLater(() -> {
                        appendChat("系统", "抓屏失败：" + ex.getMessage());
                        handleScreenShareFailure("抓屏失败：" + ex.getMessage());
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
        screenShareReady = false;
        pendingRecordAfterShare = false;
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
        // 共享切换期间预览流可能已断开但仍保留 running 状态，先回收旧进程再重启。
        Platform.runLater(() -> {
            if (sharing) {
                return;
            }
            canvas.setImage(null);
            pipCanvas.setImage(null);
            updateShareButton(false);
            updateCanvasPlaceholder();
            if (camOn && !disposing) {
                restartCameraPreview();
            }
        });
    }
    private void restartCameraPreview() {
        previewActive = false;
        Thread restart = new Thread(() -> {
            if (AppConfig.isWindowsFfmpeg() && CameraPermission.isDenied()) {
                maybePromptCameraPermission("系统当前禁止桌面应用访问摄像头");
                return;
            }
            synchronized (cameraPreviewLock) {
                if (disposing || !camOn || startingRecording || session != null
                        || savingRecording) {
                    return;
                }
                cameraPreview.stop();
                if (disposing || !camOn || startingRecording || session != null
                        || savingRecording) {
                    return;
                }
                try {
                    cameraPreview.start(this::onPreviewFrame, this::onPreviewLog);
                } catch (Exception e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    Platform.runLater(() -> {
                        if (disposing || !camOn || sharing) {
                            return;
                        }
                        previewActive = false;
                        previewBadge.setVisible(false);
                        canvasPlaceholder.setText("摄像头不可用");
                        updateCanvasPlaceholder();
                        appendChat("系统", "恢复摄像头预览失败：" + firstLine(msg));
                    });
                    maybePromptCameraPermission(msg);
                }
            }
        }, "camera-preview-restart");
        restart.setDaemon(true);
        restart.start();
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
     * 为兼容独占摄像头的驱动，正式录制时会先停止预览。
     */
    private void startCameraPreview() {
        // 关闭流程中不得再拉起新进程
        if (disposing || startingRecording || session != null || savingRecording) {
            return;
        }
        if (cameraPreview.isRunning()) {
            return;
        }
        // Windows 桌面应用访问摄像头需先获得系统隐私授权；被拒绝时先发起权限申请。
        if (AppConfig.isWindowsFfmpeg() && CameraPermission.isDenied()) {
            appendChat("系统", "系统当前禁止桌面应用访问摄像头，正在申请摄像头权限…");
            updateCanvasPlaceholder();
            maybePromptCameraPermission("系统未授予摄像头权限");
            return;
        }
        if (!sharing && !previewActive) {
            previewBadge.setText("📹 正在连接…");
            previewBadge.setVisible(true);
            canvasPlaceholder.setText("正在连接摄像头…");
        }

        Thread t = new Thread(() -> {
            synchronized (cameraPreviewLock) {
                if (disposing || startingRecording || session != null
                        || savingRecording || !camOn) {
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
                    maybePromptCameraPermission(msg);
                }
            }
        }, "camera-preview-start");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 摄像头打开失败/权限被拒时，向用户发起摄像头权限申请（节流，避免重复弹窗）。
     * <p>
     * 可在任意线程调用；对话框在 FX 线程弹出。同一轮失败只弹一次，
     * 用户重新打开摄像头或成功收到画面后复位。
     */
    private void maybePromptCameraPermission(String reason) {
        if (disposing || !camOn) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastCameraPermissionPromptAt < 1500L) {
            return;
        }
        if (!cameraPermissionPrompted.compareAndSet(false, true)) {
            return;
        }
        lastCameraPermissionPromptAt = now;
        Platform.runLater(() -> {
            if (disposing || !camOn) {
                return;
            }
            promptCameraPermission(reason);
        });
    }

    /** 弹出摄像头权限申请对话框（必须在 FX 线程调用）。 */
    private void promptCameraPermission(String reason) {
        CameraPermission.Status status = CameraPermission.check();
        boolean allowed = status == CameraPermission.Status.ALLOWED;
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        alert.setTitle("摄像头权限申请");
        alert.setHeaderText("EchoMeetingRoom 申请访问您的摄像头");

        StringBuilder text = new StringBuilder();
        if (status == CameraPermission.Status.DENIED) {
            text.append("系统当前未允许桌面应用访问摄像头。\n")
                    .append("摄像头预览、录制与回看都需要此权限。\n\n");
        } else {
            text.append("摄像头未能打开");
            if (reason != null && !reason.isBlank()) {
                text.append("：").append(firstLine(reason));
            }
            text.append("\n\n");
            if (allowed) {
                text.append("系统权限已开启，失败通常是摄像头正被其它程序占用")
                        .append("（微信 / QQ / OBS / 浏览器等），请先关闭它们再重试。\n\n");
            } else {
                text.append("也可能是 Windows 摄像头权限未开启。\n\n");
            }
        }
        text.append("当前权限状态：").append(CameraPermission.describe()).append("\n\n")
                .append("「允许并开启」会为本应用开启系统摄像头权限；若写入失败将自动打开 Windows 摄像头隐私设置页。");
        alert.setContentText(text.toString());
        alert.getDialogPane().setPrefWidth(560);

        ButtonType primary = new ButtonType(
                allowed ? "重试打开摄像头" : "允许并开启", ButtonBar.ButtonData.OK_DONE);
        ButtonType settings = new ButtonType("打开系统权限设置", ButtonBar.ButtonData.LEFT);
        ButtonType cancel = new ButtonType("暂不", ButtonBar.ButtonData.CANCEL_CLOSE);
        alert.getButtonTypes().setAll(primary, settings, cancel);

        java.util.Optional<ButtonType> chosen = DialogUtil.show(this, alert);
        if (disposing || chosen.isEmpty() || chosen.get() == cancel) {
            return;
        }
        if (chosen.get() == settings) {
            boolean opened = CameraPermission.openSettings();
            appendChat("系统", opened
                    ? "已打开 Windows 摄像头隐私设置，请开启「摄像头访问」与「允许桌面应用访问你的相机」，"
                      + "然后点击摄像头开关重新开启。"
                    : "无法自动打开系统设置，请手动进入：设置 > 隐私和安全性 > 相机，"
                      + "允许桌面应用访问摄像头后点击摄像头开关重试。");
            return;
        }

        // 「允许并开启」/「重试打开摄像头」
        if (!allowed) {
            boolean granted = CameraPermission.grantForCurrentUser();
            if (!granted) {
                CameraPermission.openSettings();
                appendChat("系统", "无法自动开启摄像头权限（可能被系统策略锁定），已打开 Windows 摄像头隐私设置，"
                        + "请手动允许后点击摄像头开关重试。");
                return;
            }
            appendChat("系统", "已开启摄像头权限，正在重新打开摄像头…");
        } else {
            appendChat("系统", "正在重试打开摄像头…");
        }
        startCameraPreview();
    }

    /** 收到一帧画面（后台线程）→ 合并最新帧并在 FX 线程贴图（防止积压）。 */
    private void onPreviewFrame(BufferedImage frame) {
        if (disposing || !camOn || frame == null) {
            return;
        }
        // 出帧说明摄像头已成功打开（权限正常），允许下次失败时再次发起权限申请
        cameraPermissionPrompted.set(false);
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
        if (line == null) {
            return;
        }
        // 预览日志量大且价值低，只在有明显错误/占用提示时显示到聊天区
        if (line.contains("error") || line.contains("Error")
                || line.contains("failed") || line.contains("Failed")
                || line.contains("No such") || line.contains("Bind")
                || line.contains("busy") || line.contains("占用")
                || line.contains("摄像头")) {
            appendChat("系统", line);
        }
        // 摄像头打开失败（权限被拒/被占用/驱动异常）→ 发起摄像头权限申请
        String lower = line.toLowerCase(java.util.Locale.ROOT);
        if (line.contains("摄像头打开失败") || line.contains("启动失败")
                || lower.contains("bindtoobject")
                || lower.contains("access is denied")
                || lower.contains("permission denied")) {
            maybePromptCameraPermission(line);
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
            stopCameraPreviewProcess();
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

    private void stopCameraPreviewProcess() {
        synchronized (cameraPreviewLock) {
            cameraPreview.stop();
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
                    if (!disposing) {
                        showRecordingSaved("录制已停止", "文件已保存", paths, lastVideoPath, lastAudioPath);
                    }
                });
            }, "ffmpeg-stop");
            t.setDaemon(true);
            t.start();
        } else {
            startRecording();
        }
    }

    private void showRecordingSaved(String title, String header, String paths,
                                    Path videoPath, Path audioPath) {
        if (disposing) {
            return;
        }
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle(title);
        alert.setHeaderText(header);
        alert.setContentText(paths == null || paths.isBlank()
                ? "未生成有效录制文件。" : "录制文件：\n" + paths);

        ButtonType replayVideo = new ButtonType("立即回看录像", ButtonBar.ButtonData.OK_DONE);
        ButtonType replayAudio = new ButtonType("播放独立音频", ButtonBar.ButtonData.OTHER);
        java.util.List<ButtonType> buttons = new java.util.ArrayList<>();
        boolean hasVid = videoPath != null && Files.isRegularFile(videoPath);
        boolean hasAud = audioPath != null && Files.isRegularFile(audioPath);
        if (hasVid) {
            buttons.add(replayVideo);
        }
        if (hasAud) {
            buttons.add(replayAudio);
        }
        if (!buttons.isEmpty()) {
            buttons.add(ButtonType.CLOSE);
            alert.getButtonTypes().setAll(buttons);
        }
        java.util.Optional<ButtonType> chosen = DialogUtil.show(this, alert);
        if (disposing || chosen.isEmpty()) {
            return;
        }
        if (replayVideo.equals(chosen.get())) {
            openMedia(videoPath, "视频");
        } else if (replayAudio.equals(chosen.get())) {
            openMedia(audioPath, "音频");
        }
    }

    private void openMedia(Path mediaPath, String label) {
        if (mediaPath == null) {
            showError("无法打开", "找不到已保存的" + label + "文件。");
            return;
        }
        Thread playback = new Thread(() -> {
            if (!Files.isRegularFile(mediaPath)) {
                Platform.runLater(() -> {
                    if (!disposing) {
                        showError("无法打开", "找不到已保存的" + label + "文件：\n"
                                + mediaPath.toAbsolutePath());
                    }
                });
                return;
            }
            try {
                MediaPlayerLauncher.open(mediaPath);
            } catch (IOException | SecurityException e) {
                Platform.runLater(() -> {
                    if (!disposing) {
                        showError("无法打开", "启动默认播放器失败：\n"
                                + mediaPath.toAbsolutePath() + "\n\n原因：" + e.getMessage());
                    }
                });
            }
        }, "meeting-media-playback");
        playback.setDaemon(true);
        playback.start();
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
        this.lastRecordingSilent = false;
        this.summarySaveFuture = null;
        this.meetingCreateFuture = new java.util.concurrent.CompletableFuture<>();
        if (transcriptArea != null) {
            transcriptArea.clear();
        }
        refreshControlBarVisuals();

        // 把当前开关状态作为录制参数，不再无条件同时采集
        final boolean useCam = camOn;
        final boolean useMic = micOn && AppConfig.hasMicConfigured();
        if (sharing && !screenShareReady) {
            startingRecording = false;
            refreshControlBarVisuals();
            showError("屏幕共享尚未就绪", "请等待共享画面显示后再开始录制。");
            return;
        }
        final boolean useScreen = sharing && screenShareReady;
        // Windows 摄像头权限被拒时，录制前先发起权限申请
        if (useCam && AppConfig.isWindowsFfmpeg() && CameraPermission.isDenied()) {
            startingRecording = false;
            refreshControlBarVisuals();
            appendChat("系统", "系统当前禁止桌面应用访问摄像头，正在申请摄像头权限…");
            maybePromptCameraPermission("系统未授予摄像头权限");
            return;
        }
        if (!useCam && !useMic && !useScreen) {
            startingRecording = false;
            refreshControlBarVisuals();
            showError("无法开始录制", "请至少开启摄像头、麦克风或屏幕共享后再开始录制。");
            return;
        }

        String what = (useScreen ? "屏幕共享" : "")
                + (useCam ? (useScreen ? " + 摄像头画中画" : "摄像头") : "")
                + (useMic ? (useScreen || useCam ? " + 麦克风" : "麦克风") : "");
        if (micOn && !useMic) {
            appendChat("系统", "麦克风未配置；本次录制不会有音轨，也无法自动转写。"
                    + "请检查 ECHO_MIC_DEVICE 或使用 WSL 启动脚本自动探测 Windows 麦克风。");
        }
        appendChat("系统", "正在启动 FFmpeg 采集（" + what + "）…");
        // 预览是独立 FFmpeg 进程；先关闭它，避免 Windows DirectShow 等后端
        // 不允许预览与录制同时打开同一摄像头。
        stopCameraPreview();

        Thread t = new Thread(() -> {
            try {
                stopCameraPreviewProcess();
                if (disposing) {
                    Platform.runLater(() -> {
                        startingRecording = false;
                        refreshControlBarVisuals();
                    });
                    return;
                }
                FfmpegService.RecordingSession s =
                        ffmpegService.startRecording(meetingTitle, useCam, useMic, useScreen, line -> {
                            // FFmpeg 输出节流展示，避免刷屏
                            if (line != null && !line.isBlank()
                                    && (line.contains("Error") || line.contains("error")
                                    || line.contains("Input") || line.contains("Output")
                                    || line.contains("降级") || line.contains("设备探测"))) {
                                Platform.runLater(() -> appendChat("FFmpeg", line));
                            }
                        });
                if (disposing) {
                    ffmpegService.abort(s);
                    return;
                }
                Platform.runLater(() -> onRecordingStarted(s));
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    startingRecording = false;
                    refreshControlBarVisuals();
                    if (!disposing) {
                        showRecordingFailure(ex);
                    }
                    if (camOn && !disposing) {
                        startCameraPreview();
                    }
                });
            }
        }, "ffmpeg-start");
        t.setDaemon(true);
        t.start();
    }

    private void onRecordingStarted(FfmpegService.RecordingSession s) {
        if (disposing) {
            this.startingRecording = false;
            Thread abortThread = new Thread(() -> ffmpegService.abort(s), "ffmpeg-abort-late-start");
            abortThread.setDaemon(true);
            abortThread.start();
            return;
        }
        this.startingRecording = false;
        this.session = s;
        this.recordedSeconds = 0;
        // 记住本次录制的产物路径（转写与入库都要用）
        this.lastVideoPath = s.getVideoPath();
        this.lastAudioPath = s.getAudioPath();

        refreshControlBarVisuals();
        recordBadge.setText("● 录制中 00:00");
        recordBadge.setStyle(recordBadgeStyle(true));

        String modeText = switch (s.getMode()) {
            case CAMERA_AND_MIC -> "摄像头 + 麦克风";
            case CAMERA_AND_MIC_SEPARATE -> "摄像头 + 麦克风";
            case MIC_ONLY -> "仅麦克风（摄像头不可用，已自动降级）";
            case CAMERA_ONLY -> "仅摄像头（麦克风不可用，已自动降级）";
            case SCREEN_ONLY -> "仅屏幕共享";
        };
        if (s.isScreenCaptured()) {
            modeText = "屏幕共享" + switch (s.getMode()) {
                case CAMERA_AND_MIC, CAMERA_AND_MIC_SEPARATE ->
                        " + 摄像头画中画 + 麦克风";
                case CAMERA_ONLY -> " + 摄像头画中画";
                case MIC_ONLY -> " + 麦克风（摄像头不可用）";
                case SCREEN_ONLY -> "";
            };
        }
        if (s.isAudioFallback()) {
            modeText += "（音频：Java Sound 兼容模式）";
        }
        appendChat("系统", "录制中（" + modeText + "）");
        if (micOn && !s.isAudioFallback() && s.getMode() != FfmpegService.CaptureMode.CAMERA_AND_MIC
                && s.getMode() != FfmpegService.CaptureMode.CAMERA_AND_MIC_SEPARATE
                && s.getMode() != FfmpegService.CaptureMode.MIC_ONLY) {
            appendChat("系统", "⚠ 麦克风未能采集（已自动降级为无音轨录制），结束录制后无法生成转写纪要。");
        }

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

        FfmpegService.RecordingSession stoppedSession = session;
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
        final Path videoPath = stoppedSession != null && stoppedSession.hasVideo()
                ? stoppedSession.getVideoPath() : null;
        final Path audioPath = stoppedSession != null && stoppedSession.hasAudio()
                ? stoppedSession.getAudioPath() : null;
        lastVideoPath = videoPath;
        lastAudioPath = audioPath;

        // 等待「会议记录创建」完成，拿到 id 后再 UPDATE，避免出现
        // 创建还没落库就 finishRecording 导致影响 0 行的竞态。
        final int mId = awaitMeetingId();
        this.meetingId = mId;

        final FfmpegService.WavLevel audioLevel = (audioPath != null && Files.exists(audioPath))
                ? FfmpegService.inspectWavLevel(audioPath) : null;
        final boolean silentAudio = audioLevel != null && audioLevel.isEffectivelySilent();
        this.lastRecordingSilent = silentAudio;

        // 停录彻底完成后，一次性在 FX 线程恢复全部界面状态。
        // 单次 runLater 保证「徽章 + 按钮 + 开关」原子更新，
        // 不会与调用方的 setRecordingControlsBusy 产生中间态。
        final String recordResult = result;
        Platform.runLater(() -> {
            stopRecordClock();
            savingRecording = false;

            recordBadge.setText("● 未录制");
            recordBadge.setStyle(recordBadgeStyle(false));

            // 有音频且非纯静音且本地模型就绪才能转写
            boolean hasAudioFile = audioPath != null && Files.exists(audioPath)
                    && safeSize(audioPath) > 0;
            boolean canTranscribe = hasAudioFile && !silentAudio;
            boolean serviceReady = whisperService.checkAvailability() == null;
            if (!hasAudioFile) {
                transcribeStatus.setText("本次没有可用音频，未启动转写");
                transcribeStatus.setStyle(transcribeStatusStyle("WARN"));
            } else if (silentAudio) {
                transcribeStatus.setText("⚠ 麦克风录制静音，已跳过转写（请检查麦克风静音）");
                transcribeStatus.setStyle(transcribeStatusStyle("WARN"));
            } else if (!serviceReady) {
                transcribeStatus.setText("本地 whisper.cpp 未就绪，可检查程序和模型文件后重试");
                transcribeStatus.setStyle(transcribeStatusStyle("WARN"));
            } else {
                transcribeStatus.setText(describeTranscribeStatus());
                transcribeStatus.setStyle(transcribeStatusStyle("READY"));
            }

            refreshControlBarVisuals();

            appendChatOnFxThread("系统", "录制已停止。\n" + recordResult);

            // 录制产物已保存，给出下一步引导
            if (canTranscribe && serviceReady && !disposing) {
                String levelDesc = audioLevel != null
                        ? String.format("（音频峰值 %.1f dB）", audioLevel.maxDb()) : "";
                appendChatOnFxThread("系统",
                        "视频 MP4 已嵌入音轨，独立 WAV 音频已保存" + levelDesc
                                + "，正在自动生成会议纪要…");
            } else if (!hasAudioFile) {
                appendChatOnFxThread("系统",
                        "本次录制没有生成 WAV 音频，因此未启动转写。请确认会议中的麦克风开关已开启，"
                                + "并检查录制开始时的 FFmpeg 设备/降级日志。WSL 下请使用 ./start.sh "
                                + "启动，以调用 Windows FFmpeg 采集麦克风。");
            } else if (silentAudio) {
                appendChatOnFxThread("系统",
                        String.format("⚠ 检测到独立音频 WAV 几乎完全静音（峰值 %.1f dB），"
                                + "已跳过自动转写以免产生误识别。请检查 Windows 麦克风权限、机身静音开关（如 Fn+F4）"
                                + "或录入音量后再试。", audioLevel.maxDb()));
            } else if (!serviceReady) {
                appendChatOnFxThread("系统",
                        "音视频已保存，可在会议概要查询中安装本地 Whisper 程序和模型后重新转写。");
            }
            if (canTranscribe && serviceReady && !disposing) {
                startTranscription();
            }
            if (camOn && !disposing) {
                startCameraPreview();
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
     * 录制文件保存后自动转写最近一次录制的音频。
     * <p>
     * 音频可能较长，转写完全在后台线程执行；期间录制操作保持锁定并显示进度提示。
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
        refreshControlBarVisuals();
        transcriptArea.setText("正在转写 " + audio.getFileName() + " …\n\n"
                + "音频大小：" + formatBytes(safeSize(audio)) + "\n"
                + "转写服务：本地 whisper.cpp\n\n"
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
        if (disposing) {
            return;
        }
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

        refreshControlBarVisuals();

        // 自动落盘：转写成功即写入 data/summaries/*.md
        Path savedFile = writeSummaryFile(markdown);
        if (savedFile != null) {
            appendChatOnFxThread("系统", "纪要已自动保存：" + savedFile.toAbsolutePath());
        }

        appendChat("系统", "转写完成，共 " + transcript.getText().length()
                + " 字，纪要已自动保存至本地与历史会议记录。");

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
            return SummaryStore.write(AppConfig.summaryDir(), meetingTitle, content, null);
        } catch (Exception e) {
            return null;
        }
    }

    private void onTranscriptionFailure(Exception ex) {
        transcribing = false;
        if (disposing) {
            return;
        }
        refreshControlBarVisuals();

        String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        transcriptArea.setText("❌ 转写失败\n\n" + msg);
        transcribeStatus.setText("❌ 转写失败");
        transcribeStatus.setStyle(transcribeStatusStyle("ERROR"));
        appendChat("系统", "自动转写失败：" + firstLine(msg)
                + "（可在会议概要查询中重新转写）");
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

    /** 录制启动失败提示（展示完整原因与可执行的排查建议；可一键改为仅共享屏幕录制）。 */
    private void showRecordingFailure(Exception ex) {
        String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        appendChat("系统", "录制启动失败：" + firstLine(msg));

        Alert alert = new Alert(Alert.AlertType.WARNING);
        alert.setTitle("无法开始录制");
        alert.setHeaderText("音视频设备启动失败");
        alert.setContentText(msg + "\n\n"
                + "请检查：\n"
                + "· 摄像头 / 麦克风是否被其他程序占用\n"
                + "· 设备是否已在系统中启用\n"
                + "· 也可以只开启其中一个设备后再试\n"
                + "· 没有麦克风/摄像头时，可开启「共享屏幕」后仅录制屏幕");
        alert.getDialogPane().setPrefWidth(600);

        boolean screenOnlyAlready = sharing && screenShareReady && !camOn && !micOn;
        ButtonType retryScreen = new ButtonType("开启屏幕共享并重试", ButtonBar.ButtonData.OK_DONE);
        if (screenOnlyAlready) {
            alert.getButtonTypes().setAll(ButtonType.CLOSE);
        } else {
            alert.getButtonTypes().setAll(retryScreen, ButtonType.CLOSE);
        }

        java.util.Optional<ButtonType> chosen = DialogUtil.show(this, alert);
        if (disposing || chosen.isEmpty()) {
            return;
        }
        if (chosen.get() == retryScreen) {
            // 用户选择仅录屏幕：关闭摄像头/麦克风，必要时开启共享，共享就绪后自动开始录制
            camOn = false;
            micOn = false;
            refreshControlBarVisuals();
            updateCanvasPlaceholder();
            if (sharing && screenShareReady) {
                startRecording();
            } else if (sharing) {
                pendingRecordAfterShare = true;
            } else {
                pendingRecordAfterShare = true;
                startScreenShare();
            }
        }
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
        if (!micOn && !micAvailable) {
            appendChat("系统", "未检测到可用的麦克风设备，正在重新检测…");
            reprobeDevices(false, true);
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
        if (!camOn && !cameraAvailable) {
            appendChat("系统", "未检测到可用的摄像头设备，正在重新检测…");
            reprobeDevices(true, false);
            // 重新开启摄像头时允许再次弹出权限申请
            cameraPermissionPrompted.set(false);
            lastCameraPermissionPromptAt = 0L;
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
        System.out.print(line);   // 同步写入控制台/启动日志，方便排查界面问题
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
        } else if (lastVideoPath == null && lastAudioPath == null) {
            confirm.setContentText("本次会议尚未录制，结束后不会保存会议记录。确定返回主界面？");
        } else {
            confirm.setContentText("结束后将返回主界面。");
        }
        DialogUtil.show(this, confirm).ifPresent(bt -> {
            if (bt == javafx.scene.control.ButtonType.OK && !disposing) {
                exitRoom();
            }
        });
    }

    /** 释放所有资源并回到主界面。 */
    private void exitRoom() {
        if (!exitedRoom.compareAndSet(false, true)) {
            return;
        }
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
     * <b>关键设计</b>：
     * <ol>
     *   <li>在 FX 线程上做纯 UI 的同步停止（计时器、定时任务），若从非 FX 线程调用
     *       则投递到 FX 线程而不抛出线程检查异常，避免阻断后续子进程清理；</li>
     *   <li>把耗时的子进程收尾并发丢到后台守护线程，不阻塞调用方线程。</li>
     * </ol>
     * 返回用于等待后台收尾完成的 Future，供 {@code MainApp} 在强制 halt 前确保子进程已退出。
     */
    public CompletableFuture<Void> shutdown() {
        // 标记进入关闭流程：阻断「停共享 → 重启预览」这条回路
        disposing = true;
        exitedRoom.set(true);
        pendingCanvasFrame.set(null);
        pendingPipFrame.set(null);

        Runnable fxCleanup = () -> {
            try {
                stopCountdown();
            } catch (Exception ignored) {
            }
            try {
                stopRecordClock();
            } catch (Exception ignored) {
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
        };

        if (Platform.isFxApplicationThread()) {
            fxCleanup.run();
        } else {
            try {
                Platform.runLater(fxCleanup);
            } catch (IllegalStateException ignored) {
                // FX 平台已关闭时忽略 UI 动画停止
            }
            if (shareFuture != null) {
                shareFuture.cancel(true);
            }
            if (shareExecutor != null) {
                shareExecutor.shutdownNow();
            }
            sharing = false;
        }

        return startBackgroundShutdown();
    }

    /**
     * 仅执行后台子进程清理（供 JVM SIGTERM/SIGINT ShutdownHook 调用，不触碰 JavaFX 控件/定时器）。
     */
    public CompletableFuture<Void> shutdownBackgroundOnly() {
        disposing = true;
        exitedRoom.set(true);
        sharing = false;
        pendingCanvasFrame.set(null);
        pendingPipFrame.set(null);
        if (shareFuture != null) {
            shareFuture.cancel(true);
        }
        if (shareExecutor != null) {
            shareExecutor.shutdownNow();
        }
        return startBackgroundShutdown();
    }

    private CompletableFuture<Void> startBackgroundShutdown() {
        if (!shutdownStarted.compareAndSet(false, true)) {
            return shutdownFuture;
        }

        final FfmpegService.RecordingSession s = this.session;
        final ScreenCapturer capturer = this.activeCapturer;
        this.session = null;
        this.activeCapturer = null;
        this.previewActive = false;
        this.shuttingDownSession = s;
        this.shuttingDownCapturer = capturer;

        Thread cleanup = new Thread(() -> {
            try {
                CompletableFuture<Void> stopCapturer = CompletableFuture.runAsync(() -> {
                    if (capturer != null) {
                        try {
                            capturer.close();
                        } catch (Exception ignored) {
                        }
                    }
                }, r -> startDaemonThread(r, "room-stop-capturer"));

                CompletableFuture<Void> stopPreview = CompletableFuture.runAsync(() -> {
                    try {
                        stopCameraPreviewProcess();
                    } catch (Exception ignored) {
                    }
                }, r -> startDaemonThread(r, "room-stop-preview"));

                CompletableFuture<Void> stopRec = CompletableFuture.runAsync(() -> {
                    if (s != null) {
                        try {
                            ffmpegService.stopRecording(s, 3);
                        } catch (Exception e) {
                            try {
                                ffmpegService.abort(s);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    try {
                        ffmpegService.abortAll();
                    } catch (Exception ignored) {
                    }
                }, r -> startDaemonThread(r, "room-stop-recording"));

                CompletableFuture<Void> stopWhisper = CompletableFuture.runAsync(() -> {
                    try {
                        whisperService.abortActiveProcesses();
                    } catch (Exception ignored) {
                    }
                }, r -> startDaemonThread(r, "room-stop-whisper"));

                CompletableFuture.allOf(stopCapturer, stopPreview, stopRec, stopWhisper).join();
            } finally {
                shutdownFuture.complete(null);
            }
        }, "room-shutdown-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
        return shutdownFuture;
    }

    /** 在 Runtime.halt 前兜底强杀仍未退出的外部进程，防止残留孤儿 FFmpeg / PowerShell。 */
    public void forceAbortProcesses() {
        disposing = true;
        exitedRoom.set(true);
        if (shareFuture != null) {
            shareFuture.cancel(true);
        }
        if (shareExecutor != null) {
            shareExecutor.shutdownNow();
        }
        ScreenCapturer capturer = this.activeCapturer != null
                ? this.activeCapturer : this.shuttingDownCapturer;
        if (capturer != null) {
            try {
                capturer.close();
            } catch (Exception ignored) {
            }
        }
        try {
            cameraPreview.forceAbort();
        } catch (Exception ignored) {
        }
        FfmpegService.RecordingSession s = this.session != null
                ? this.session : this.shuttingDownSession;
        if (s != null) {
            try {
                ffmpegService.abort(s);
            } catch (Exception ignored) {
            }
        }
        try {
            ffmpegService.abortAll();
        } catch (Exception ignored) {
        }
        try {
            whisperService.abortActiveProcesses();
        } catch (Exception ignored) {
        }
    }

    private void startDaemonThread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private void showError(String title, String content) {
        if (disposing) {
            return;
        }
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(content);
        DialogUtil.show(this, alert);
    }

    public String getMeetingTitle() {
        return meetingTitle;
    }
}
