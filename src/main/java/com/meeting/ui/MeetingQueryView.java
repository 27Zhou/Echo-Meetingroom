package com.meeting.ui;

import com.meeting.config.AppConfig;
import com.meeting.dao.MeetingDao;
import com.meeting.model.Meeting;
import com.meeting.model.User;
import com.meeting.service.MediaPlayerLauncher;
import com.meeting.service.MeetingFilter;
import com.meeting.service.SummaryStore;
import com.meeting.service.WhisperService;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.Separator;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 会议概要查询视图。
 * <p>
 * 左侧是历史会议列表（标题 / 时间 / 时长 / 音视频 / 转写状态），
 * 右侧是选中会议的详情与纪要正文；
 * 顶部工具栏支持关键字搜索、重新转写、回看、导出/删除纪要及删除会议记录。
 * <p>
 * 所有数据库查询与转写都放在后台 {@link Task} 中执行，不阻塞 JavaFX 应用线程。
 */
public class MeetingQueryView extends BorderPane {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final User currentUser;
    private final MeetingDao meetingDao = new MeetingDao();
    private final WhisperService whisperService = new WhisperService();

    private final ObservableList<Meeting> data = FXCollections.observableArrayList();
    private final TableView<Meeting> table = new TableView<>(data);

    /* 顶部工具栏 */
    private final TextField keywordField = new TextField();
    private final javafx.scene.control.ComboBox<TimeRange> timeRangeBox =
            new javafx.scene.control.ComboBox<>();

    /** 列表时间筛选范围。 */
    private enum TimeRange {
        ALL("全部时间"),
        TODAY("今天"),
        WEEK("最近 7 天"),
        MONTH("最近 30 天");

        private final String label;

        TimeRange(String label) {
            this.label = label;
        }

        /** 起始时间（含）；ALL 返回 null 表示不过滤。 */
        LocalDateTime since() {
            return switch (this) {
                case ALL -> null;
                case TODAY -> java.time.LocalDate.now().atStartOfDay();
                case WEEK -> LocalDateTime.now().minusDays(7);
                case MONTH -> LocalDateTime.now().minusDays(30);
            };
        }

        @Override
        public String toString() {
            return label;
        }
    }
    private Button searchBtn;
    private Button showAllBtn;
    private Button refreshBtn;
    private Button retranscribeBtn;
    private Button exportBtn;
    private Button playVideoBtn;
    private Button playAudioBtn;
    private Button deleteSummaryBtn;
    private Button deleteMeetingBtn;
    private Button openDirBtn;
    private final ProgressIndicator busy = new ProgressIndicator();

    /* 右侧详情 */
    private final Label detailTitle = new Label("未选择会议");
    private final Label detailTime = new Label("-");
    private final Label detailVideo = new Label("-");
    private final Label detailAudio = new Label("-");
    private final Label detailSummaryFile = new Label("-");
    private final TextArea summaryArea = new TextArea();
    private final Label statusLabel = new Label("就绪");
    private final Label actionHintLabel = new Label("请在左侧列表选择一条会议记录以查看详情与操作");

    /** 是否正在执行耗时任务（防止重复点击）。 */
    private boolean working = false;

    public MeetingQueryView(User currentUser) {
        this.currentUser = currentUser;

        setStyle("-fx-background-color: #f4f6fb;");
        setPadding(new Insets(16));
        setTop(buildToolbar());
        setCenter(buildSplit());

        // 表格选中 → 刷新右侧详情
        table.getSelectionModel().selectedItemProperty().addListener(
                (obs, oldV, newV) -> showDetail(newV));

        // 首屏自动加载
        reload(null);
    }

    /* =========================================================
     *  顶部工具栏
     * ========================================================= */

    private Region buildToolbar() {
        keywordField.setPromptText("输入标题或纪要关键字，回车搜索…");
        keywordField.setPrefWidth(260);
        keywordField.setPrefHeight(32);
        keywordField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) {
                doSearch();
            }
        });

        searchBtn = toolbarButton("🔍 搜索", "btn-blue", this::doSearch);
        searchBtn.setTooltip(new Tooltip("按标题或纪要正文关键字筛选历史会议（回车快捷搜索）"));

        timeRangeBox.getItems().setAll(TimeRange.values());
        timeRangeBox.setValue(TimeRange.ALL);
        timeRangeBox.setPrefHeight(32);
        timeRangeBox.setPrefWidth(120);
        timeRangeBox.setTooltip(new Tooltip("按会议开始时间筛选（开始时间为空时用创建时间）"));
        timeRangeBox.valueProperty().addListener((obs, oldV, newV) -> reload(currentKeyword()));

        showAllBtn = toolbarButton("📋 显示全部", "btn-slate", () -> {
            // 清掉关键字框与时间筛选，否则接着点「刷新」会按残留条件重新过滤，
            // 界面上看起来就像「刷新把列表清空了」
            keywordField.clear();
            if (timeRangeBox.getValue() != TimeRange.ALL) {
                timeRangeBox.setValue(TimeRange.ALL);   // 会触发监听器 reload
            } else {
                reload(null);
            }
        });
        showAllBtn.setTooltip(new Tooltip("清空关键字与时间筛选，显示全部可见会议记录"));

        refreshBtn = toolbarButton("🔄 刷新", "btn-slate", () -> reload(currentKeyword()));
        refreshBtn.setTooltip(new Tooltip("重新从数据库拉取最新会议列表"));

        retranscribeBtn = toolbarButton("🎙 重新转写", "btn-purple", this::doRetranscribe);
        exportBtn = toolbarButton("💾 导出纪要", "btn-green", this::doExport);
        playVideoBtn = toolbarButton("▶ 回看录像", "btn-blue", this::doPlayVideo);
        playAudioBtn = toolbarButton("🎵 播放音频", "btn-blue", this::doPlayAudio);
        deleteSummaryBtn = toolbarButton("🗑 删除纪要", "btn-red", this::doDeleteSummary);
        deleteMeetingBtn = toolbarButton("🗑 删除会议", "btn-red", this::doDeleteMeeting);
        openDirBtn = toolbarButton("📂 打开目录", "btn-amber", this::doOpenDirectory);

        setDetailActionsEnabled(false);

        busy.setPrefSize(18, 18);
        busy.setVisible(false);
        busy.setManaged(false);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox row1 = new HBox(8, keywordField, timeRangeBox, searchBtn, showAllBtn, refreshBtn,
                spacer, busy, statusLabel);
        row1.setAlignment(Pos.CENTER_LEFT);

        HBox row2 = new HBox(6, retranscribeBtn, exportBtn, playVideoBtn, playAudioBtn,
                deleteSummaryBtn, deleteMeetingBtn, openDirBtn);
        row2.setAlignment(Pos.CENTER_LEFT);

        actionHintLabel.setStyle("-fx-text-fill: #646c82; -fx-font-size: 12px;");
        actionHintLabel.setMaxWidth(Double.MAX_VALUE);
        actionHintLabel.setWrapText(true);
        HBox hintRow = new HBox(actionHintLabel);
        hintRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(actionHintLabel, Priority.ALWAYS);

        statusLabel.setStyle("-fx-text-fill: #555d73; -fx-font-size: 12.5px;");

        VBox toolbar = new VBox(8, row1, row2, hintRow);
        toolbar.setPadding(new Insets(14, 16, 14, 16));
        toolbar.setStyle("-fx-background-color: white;"
                + "-fx-background-radius: 8;"
                + "-fx-border-color: #e6e9f2;"
                + "-fx-border-radius: 8;");
        BorderPane wrap = new BorderPane(toolbar);
        wrap.setPadding(new Insets(0, 0, 12, 0));
        return wrap;
    }

    private Button toolbarButton(String text, String colorClass, Runnable action) {
        Button b = new Button(text);
        b.getStyleClass().addAll("toolbar-btn", colorClass);
        b.setOnAction(e -> action.run());
        return b;
    }

    /* =========================================================
     *  左右分栏
     * ========================================================= */

    private Region buildSplit() {
        Region left = buildTablePane();
        Region right = buildDetailPane();

        HBox split = new HBox(12, left, right);
        HBox.setHgrow(left, Priority.ALWAYS);
        HBox.setHgrow(right, Priority.ALWAYS);
        left.setPrefWidth(560);
        right.setPrefWidth(520);
        return split;
    }

    private Region buildTablePane() {
        TableColumn<Meeting, String> titleCol = new TableColumn<>("会议标题");
        titleCol.setCellValueFactory(c -> new SimpleStringProperty(
                nullTo(c.getValue().getTitle(), "(无标题)")));
        titleCol.setPrefWidth(200);

        TableColumn<Meeting, String> timeCol = new TableColumn<>("开始时间");
        timeCol.setCellValueFactory(c -> new SimpleStringProperty(
                c.getValue().getStartTime() == null
                        ? "-" : c.getValue().getStartTime().format(TIME_FMT)));
        timeCol.setPrefWidth(140);

        TableColumn<Meeting, String> durCol = new TableColumn<>("时长");
        durCol.setCellValueFactory(c -> new SimpleStringProperty(
                c.getValue().displayDuration()));
        durCol.setPrefWidth(70);

        TableColumn<Meeting, String> mediaCol = new TableColumn<>("音视频");
        mediaCol.setCellValueFactory(c -> new SimpleStringProperty(mediaText(c.getValue())));
        mediaCol.setPrefWidth(128);

        TableColumn<Meeting, String> transcCol = new TableColumn<>("转写");
        transcCol.setCellValueFactory(c -> new SimpleStringProperty(
                c.getValue().hasTranscript() ? "已生成纪要" : "待转写"));
        transcCol.setPrefWidth(90);

        table.getColumns().setAll(java.util.List.of(
                titleCol, timeCol, durCol, mediaCol, transcCol));
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        table.setPlaceholder(new Label("暂无会议记录\n完成一次「开启新会议 → 录制 → 停止」后即可在此查看"));
        table.setStyle("-fx-font-size: 13px;");

        Label head = sectionTitle("历史会议");
        VBox box = new VBox(10, head, table);
        VBox.setVgrow(table, Priority.ALWAYS);
        box.setPadding(new Insets(14, 16, 16, 16));
        box.setStyle("-fx-background-color: white;"
                + "-fx-background-radius: 8;"
                + "-fx-border-color: #e6e9f2;"
                + "-fx-border-radius: 8;");
        BorderPane wrap = new BorderPane(box);
        return wrap;
    }

    private Region buildDetailPane() {
        detailTitle.setFont(Font.font(null, FontWeight.BOLD, 18));
        detailTitle.setStyle("-fx-text-fill: #1f2437;");
        detailTitle.setWrapText(true);

        VBox info = new VBox(7,
                kv("开始时间", detailTime),
                kv("视频文件", detailVideo),
                kv("音频文件", detailAudio),
                kv("纪要文件", detailSummaryFile));

        summaryArea.setEditable(false);
        summaryArea.setWrapText(true);
        summaryArea.setPrefRowCount(16);
        summaryArea.setPromptText("选择左侧会议记录后，此处将展示完整会议纪要正文。");
        summaryArea.setStyle("-fx-font-family: 'Consolas', 'WenQuanYi Micro Hei Mono', 'Noto Sans Mono', monospace;"
                + "-fx-font-size: 13px;"
                + "-fx-control-inner-background: #fafbfe;");
        VBox.setVgrow(summaryArea, Priority.ALWAYS);

        Label sumHead = new Label("纪要正文");
        sumHead.setStyle("-fx-text-fill: #4c5369; -fx-font-size: 13px; -fx-font-weight: bold;");

        VBox box = new VBox(10, detailTitle, new Separator(), info,
                new Separator(), sumHead, summaryArea);
        box.setPadding(new Insets(16, 18, 16, 18));
        box.setStyle("-fx-background-color: white;"
                + "-fx-background-radius: 8;"
                + "-fx-border-color: #e6e9f2;"
                + "-fx-border-radius: 8;");

        BorderPane wrap = new BorderPane(box);
        return wrap;
    }

    private Region kv(String key, Label value) {
        Label k = new Label(key);
        k.setStyle("-fx-text-fill: #646c82; -fx-font-size: 12.5px;");
        k.setMinWidth(72);
        k.setPrefWidth(72);

        value.setStyle("-fx-text-fill: #2c3245; -fx-font-size: 13px;");
        value.setWrapText(true);

        HBox row = new HBox(8, k, value);
        row.setAlignment(Pos.TOP_LEFT);
        HBox.setHgrow(value, Priority.ALWAYS);
        value.setMaxWidth(Double.MAX_VALUE);
        return row;
    }

    private Label sectionTitle(String text) {
        Label l = new Label(text);
        l.setFont(Font.font(null, FontWeight.BOLD, 15));
        l.setStyle("-fx-text-fill: #1f2437;");
        return l;
    }

    /* =========================================================
     *  数据加载
     * ========================================================= */

    /** 对外入口：切到本页签时由外部调用，重新拉取列表。 */
    public void refreshList() {
        reload(currentKeyword());
    }

    private String currentKeyword() {
        String k = keywordField.getText();
        return k == null || k.isBlank() ? null : k.trim();
    }

    private void doSearch() {
        reload(currentKeyword());
    }

    /**
     * 后台查询会议列表。
     *
     * @param keyword 关键字，null / 空表示全部
     */
    private void reload(String keyword) {
        if (working) {
            return;
        }
        setWorking(true, "加载中…");

        int userId = currentUser.getId();
        boolean admin = currentUser.isAdmin();
        final TimeRange range = timeRangeBox.getValue() == null ? TimeRange.ALL : timeRangeBox.getValue();

        Task<List<Meeting>> task = new Task<>() {
            @Override
            protected List<Meeting> call() throws Exception {
                // 管理员可见全部用户，普通 / VIP 仅自己
                List<Meeting> found = meetingDao.searchByScope(userId, admin, keyword);
                found = MeetingFilter.filterSince(found, range.since());
                return reconcileMissingLocalPaths(found);
            }
        };

        task.setOnSucceeded(e -> {
            List<Meeting> list = task.getValue();
            int selectedId = selectedMeetingId();
            data.setAll(list);

            statusLabel.setText("共 " + list.size() + " 条记录"
                    + (keyword == null ? "" : "（关键字：" + keyword + "）")
                    + (range == TimeRange.ALL ? "" : "（时间：" + range + "）")
                    + (admin ? " · 管理员可见全部" : ""));

            // 尽量保持原选中项
            Meeting toSelect = null;
            if (selectedId > 0) {
                for (Meeting m : list) {
                    if (m.getId() == selectedId) {
                        toSelect = m;
                        break;
                    }
                }
            }
            if (toSelect == null && !list.isEmpty()) {
                toSelect = list.get(0);
            }
            if (toSelect != null) {
                table.getSelectionModel().select(toSelect);
            } else {
                showDetail(null);
            }
            setWorking(false, null);
        });

        task.setOnFailed(e -> {
            setWorking(false, null);
            Throwable ex = rootCause(task.getException());
            statusLabel.setText("加载失败");
            showAlert(Alert.AlertType.ERROR, "加载失败",
                    "无法读取会议列表。\n\n原因：" + msg(ex));
        });

        startDaemon(task, "meeting-query-load");
    }

    /** 右侧详情：纯 UI 刷新，必须在 FX 线程。 */
    private void showDetail(Meeting m) {
        if (m == null) {
            detailTitle.setText("未选择会议");
            detailTime.setText("-");
            detailVideo.setText("-");
            detailAudio.setText("-");
            detailSummaryFile.setText("-");
            summaryArea.setText("");
            setDetailActionsEnabled(false);
            return;
        }

        detailTitle.setText(nullTo(m.getTitle(), "(无标题)"));
        detailTime.setText(m.getStartTime() == null ? "-"
                : m.getStartTime().format(TIME_FMT)
                  + (m.getEndTime() == null ? "（未结束）"
                     : " → " + m.getEndTime().format(TIME_FMT))
                  + "　时长 " + m.displayDuration());

        detailVideo.setText(describeFile(m.getVideoPath()));
        detailAudio.setText(describeFile(m.getAudioPath()));
        detailSummaryFile.setText(describeFile(m.getSummaryFilePath()));

        updateTooltip(detailVideo, m.getVideoPath());
        updateTooltip(detailAudio, m.getAudioPath());
        updateTooltip(detailSummaryFile, m.getSummaryFilePath());
        reconcileMissingLocalFiles(m);

        summaryArea.setText(m.hasTranscript()
                ? m.getSummaryText()
                : "（本次会议尚未生成纪要）\n\n可点击上方「🎙 重新转写」基于音频/视频生成。");

        Path summaryFile = toAbsolute(m.getSummaryFilePath());
        if (isReadableSummaryFile(summaryFile) && Files.isRegularFile(summaryFile)) {
            int meetingId = m.getId();
            Task<String> readTask = new Task<>() {
                @Override
                protected String call() throws IOException {
                    return Files.readString(summaryFile, StandardCharsets.UTF_8);
                }
            };
            readTask.setOnSucceeded(e -> {
                Meeting selected = selectedMeeting();
                if (selected == null || selected.getId() != meetingId) {
                    return;
                }
                String content = readTask.getValue();
                selected.setSummaryText(content);
                summaryArea.setText(content);
                table.refresh();
                refreshDetailButtons(selected);
            });
            readTask.setOnFailed(e -> {
                Meeting selected = selectedMeeting();
                if (selected != null && selected.getId() == meetingId) {
                    statusLabel.setText("纪要文件读取失败");
                    showAlert(Alert.AlertType.ERROR, "读取纪要失败",
                            summaryFile.toAbsolutePath() + "\n\n原因："
                                    + msg(rootCause(readTask.getException())));
                }
            });
            startDaemon(readTask, "meeting-summary-read");
        }

        refreshDetailButtons(m);
    }

    private record ClearedLocalPaths(boolean video, boolean audio, boolean summary) {
    }

    private void reconcileMissingLocalFiles(Meeting meeting) {
        if (meeting.getEndTime() == null) {
            return;
        }
        int meetingId = meeting.getId();
        String videoPath = meeting.getVideoPath();
        String audioPath = meeting.getAudioPath();
        String summaryPath = meeting.getSummaryFilePath();
        if (isBlank(videoPath) && isBlank(audioPath) && isBlank(summaryPath)) {
            return;
        }

        Task<ClearedLocalPaths> task = new Task<>() {
            @Override
            protected ClearedLocalPaths call() throws Exception {
                boolean videoMissing = isMissingLocalFile(videoPath)
                        && meetingDao.clearVideoPath(meetingId, videoPath);
                boolean audioMissing = isMissingLocalFile(audioPath)
                        && meetingDao.clearAudioPath(meetingId, audioPath);
                boolean summaryMissing = isMissingLocalFile(summaryPath)
                        && meetingDao.clearSummaryForMissingFile(meetingId, summaryPath);
                return new ClearedLocalPaths(videoMissing, audioMissing, summaryMissing);
            }
        };
        task.setOnSucceeded(e -> {
            Meeting selected = selectedMeeting();
            if (selected == null || selected.getId() != meetingId) {
                return;
            }
            ClearedLocalPaths cleared = task.getValue();
            if (cleared.video()) {
                selected.setVideoPath(null);
                detailVideo.setText("（本地视频已删除，路径关联已清除）");
                updateTooltip(detailVideo, null);
            }
            if (cleared.audio()) {
                selected.setAudioPath(null);
                detailAudio.setText("（本地音频已删除，路径关联已清除）");
                updateTooltip(detailAudio, null);
            }
            if (cleared.summary()) {
                selected.setSummaryFilePath(null);
                detailSummaryFile.setText("（本地纪要文件不存在，路径关联已清除，数据库正文已保留）");
                updateTooltip(detailSummaryFile, null);
            }
            if (cleared.video() || cleared.audio() || cleared.summary()) {
                table.refresh();
                refreshDetailButtons(selected);
            }
        });
        task.setOnFailed(e -> {
            Meeting selected = selectedMeeting();
            if (selected != null && selected.getId() == meetingId) {
                statusLabel.setText("本地文件状态同步失败");
                showAlert(Alert.AlertType.ERROR, "同步本地文件状态失败",
                        msg(rootCause(task.getException())));
            }
        });
        startDaemon(task, "meeting-local-file-check");
    }

    private boolean isMissingLocalFile(String relativePath) {
        if (isBlank(relativePath)) {
            return false;
        }
        Path path = toAbsolute(relativePath);
        return path == null || Files.notExists(path);
    }

    private List<Meeting> reconcileMissingLocalPaths(List<Meeting> meetings)
            throws java.sql.SQLException {
        for (Meeting meeting : meetings) {
            if (meeting.getEndTime() == null) {
                continue;
            }
            String video = meeting.getVideoPath();
            if (isMissingLocalFile(video) && meetingDao.clearVideoPath(meeting.getId(), video)) {
                meeting.setVideoPath(null);
            }
            String audio = meeting.getAudioPath();
            if (isMissingLocalFile(audio) && meetingDao.clearAudioPath(meeting.getId(), audio)) {
                meeting.setAudioPath(null);
            }
            String summary = meeting.getSummaryFilePath();
            if (isMissingLocalFile(summary)
                    && meetingDao.clearSummaryForMissingFile(meeting.getId(), summary)) {
                meeting.setSummaryFilePath(null);
            }
        }
        return meetings;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private void setDetailActionsEnabled(boolean enabled) {
        retranscribeBtn.setDisable(!enabled);
        exportBtn.setDisable(!enabled);
        playVideoBtn.setDisable(!enabled);
        playAudioBtn.setDisable(!enabled);
        deleteSummaryBtn.setDisable(!enabled);
        deleteMeetingBtn.setDisable(!enabled);
        openDirBtn.setDisable(!enabled);
    }

    private void refreshDetailButtons(Meeting m) {
        if (working) {
            setDetailActionsEnabled(false);
            retranscribeBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            exportBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            playVideoBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            playAudioBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            deleteSummaryBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            deleteMeetingBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            openDirBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            actionHintLabel.setText("⏳ 正在处理当前操作，请稍候…");
            return;
        }
        if (m == null) {
            setDetailActionsEnabled(false);
            retranscribeBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            exportBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            playVideoBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            playAudioBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            deleteSummaryBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            deleteMeetingBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            openDirBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            actionHintLabel.setText("请在左侧选择一条会议记录，高亮按钮即可操作");
            return;
        }
        boolean hasMedia = existsRelative(m.getAudioPath()) || existsRelative(m.getVideoPath());
        boolean hasVideo = isRegularFileRelative(m.getVideoPath());
        boolean hasAudio = isRegularFileRelative(m.getAudioPath());
        boolean hasTranscript = m.hasTranscript();
        boolean hasSummary = hasTranscript || m.getSummaryFilePath() != null
                && !m.getSummaryFilePath().isBlank();

        retranscribeBtn.setDisable(!hasMedia);
        exportBtn.setDisable(!hasTranscript);
        playVideoBtn.setDisable(!hasVideo);
        playAudioBtn.setDisable(!hasAudio);
        deleteSummaryBtn.setDisable(!hasSummary);
        deleteMeetingBtn.setDisable(false);
        openDirBtn.setDisable(!hasMedia && !hasSummary);

        retranscribeBtn.setTooltip(new Tooltip(hasMedia
                ? "基于本地音频/视频重新调用转写并覆盖纪要"
                : "该记录缺少本地音频或视频文件，无法重新转写"));
        exportBtn.setTooltip(new Tooltip(hasTranscript
                ? "将右侧纪要正文导出为 Markdown 文件到 data/summaries"
                : "该会议尚未生成纪要文本，无法导出"));
        playVideoBtn.setTooltip(new Tooltip(hasVideo
                ? "使用系统默认播放器回看本次会议录像（含内嵌音轨）"
                : "该会议没有可回看的 MP4 文件"));
        playAudioBtn.setTooltip(new Tooltip(hasAudio
                ? "使用系统默认播放器打开独立保存的 WAV 音频文件"
                : "该会议没有独立保存的 WAV 音频文件"));
        deleteSummaryBtn.setTooltip(new Tooltip(hasSummary
                ? "删除该会议的纪要文件与数据库纪要内容，保留会议和音视频"
                : "该会议尚无可删除的纪要"));
        deleteMeetingBtn.setTooltip(new Tooltip("永久删除整条会议记录及其关联的本地录像、音频和纪要"));
        openDirBtn.setTooltip(new Tooltip(hasMedia || hasSummary
                ? "在文件管理器中定位该会议的文件目录"
                : "该记录暂无关联音视频或纪要文件"));

        if (hasMedia && hasSummary) {
            actionHintLabel.setText("✓ 音视频与纪要均就绪 · 彩色高亮按钮均可点击");
        } else if (hasMedia) {
            actionHintLabel.setText("ℹ 已有录制文件，可点击紫色「重新转写」生成纪要（暂无纪要前导出按钮保持暗淡）");
        } else if (hasSummary) {
            actionHintLabel.setText("✓ 已有关联纪要，可导出或删除");
        } else {
            actionHintLabel.setText("ℹ 该记录暂无本地媒体与纪要文件，操作按钮已置灰");
        }
    }

    private Meeting selectedMeeting() {
        return table.getSelectionModel().getSelectedItem();
    }

    private int selectedMeetingId() {
        Meeting m = selectedMeeting();
        return m == null ? -1 : m.getId();
    }

    /* =========================================================
     *  重新转写
     * ========================================================= */

    private void doRetranscribe() {
        Meeting m = selectedMeeting();
        if (m == null) {
            showAlert(Alert.AlertType.WARNING, "请先选择会议", "请先在左侧列表中选择一条会议记录。");
            return;
        }
        if (working) {
            return;
        }

        Path source = resolveMedia(m);
        if (source == null) {
            showAlert(Alert.AlertType.WARNING, "找不到音视频文件",
                    "该会议记录没有可用的音频或视频文件。\n\n"
                    + "视频路径：" + describeFile(m.getVideoPath()) + "\n"
                    + "音频路径：" + describeFile(m.getAudioPath()));
            return;
        }

        String availability = whisperService.checkAvailability();
        if (availability != null) {
            showAlert(Alert.AlertType.WARNING, "转写服务未就绪", availability);
            return;
        }

        boolean confirm = showConfirm("重新转写",
                "将使用以下文件重新调用语音转写服务：\n\n"
                + source.getFileName() + "（" + formatBytes(sizeOf(source)) + "）\n"
                + "服务：本地 whisper.cpp\n\n"
                + "转写结果会覆盖原有纪要并写回数据库，是否继续？");
        if (!confirm) {
            return;
        }

        setWorking(true, "正在转写，请稍候…");
        retranscribeBtn.setText("⏳ 转写中…");

        final int meetingId = m.getId();
        final String title = m.getTitle();
        Task<RetranscribeResult> task = new Task<>() {
            @Override
            protected RetranscribeResult call() throws Exception {
                WhisperService.Transcript t = whisperService.transcribe(source, null);
                String markdown = t.toMarkdown();
                Path saved = writeSummaryFile(title, markdown);
                // 数据库写回放到后台线程，失败则直接抛异常通知用户
                meetingDao.saveSummaryAndFile(meetingId, markdown,
                        saved == null ? null : MeetingDao.relativize(saved));
                return new RetranscribeResult(t, markdown, saved);
            }
        };

        task.setOnSucceeded(e -> {
            RetranscribeResult res = task.getValue();
            WhisperService.Transcript t = res.transcript;

            summaryArea.setText(res.markdown);
            statusLabel.setText("转写完成 · " + t.getProvider()
                    + " · " + String.format("%.1f", t.getElapsedMs() / 1000.0) + " 秒");

            retranscribeBtn.setText("🎙 重新转写");
            setWorking(false, null);

            showAlert(Alert.AlertType.INFORMATION, "转写完成",
                    "会议「" + title + "」纪要已更新。\n\n"
                    + "片段数：" + t.getSegments().size() + "\n"
                    + "纪要文件：" + (res.savedFile == null
                            ? "未保存" : res.savedFile.toAbsolutePath()));

            reload(currentKeyword());
        });

        task.setOnFailed(e -> {
            retranscribeBtn.setText("🎙 重新转写");
            setWorking(false, null);
            Throwable ex = rootCause(task.getException());
            showAlert(Alert.AlertType.ERROR, "转写失败", msg(ex));
        });

        startDaemon(task, "meeting-retranscribe");
    }

    /** 重新转写后台任务结果载体。 */
    private static final class RetranscribeResult {
        final WhisperService.Transcript transcript;
        final String markdown;
        final Path savedFile;

        RetranscribeResult(WhisperService.Transcript transcript, String markdown, Path savedFile) {
            this.transcript = transcript;
            this.markdown = markdown;
            this.savedFile = savedFile;
        }
    }

    /** 优先用音频，其次视频。 */
    private Path resolveMedia(Meeting m) {
        Path audio = toAbsolute(m.getAudioPath());
        if (audio != null && Files.isRegularFile(audio) && sizeOf(audio) > 0) {
            return audio;
        }
        Path video = toAbsolute(m.getVideoPath());
        if (video != null && Files.isRegularFile(video) && sizeOf(video) > 0) {
            return video;
        }
        return null;
    }

    /* =========================================================
     *  导出 / 打开目录
     * ========================================================= */

    private void doPlayVideo() {
        Meeting m = selectedMeeting();
        if (m == null) {
            return;
        }
        openMediaFile(m.getVideoPath(), "录像", "找不到该会议关联的视频文件：\n");
    }

    private void doPlayAudio() {
        Meeting m = selectedMeeting();
        if (m == null) {
            return;
        }
        openMediaFile(m.getAudioPath(), "音频", "找不到该会议关联的独立音频文件：\n");
    }

    private void openMediaFile(String storedPath, String mediaLabel, String missingPrefix) {
        Path media = toAbsolute(storedPath);
        if (media == null) {
            showAlert(Alert.AlertType.WARNING, mediaLabel + "不存在",
                    missingPrefix + nullTo(storedPath, "(未记录路径)"));
            return;
        }

        statusLabel.setText("正在启动默认播放器…");
        Thread playback = new Thread(() -> {
            if (!Files.isRegularFile(media)) {
                Platform.runLater(() -> {
                    statusLabel.setText(mediaLabel + "文件不存在");
                    showAlert(Alert.AlertType.WARNING, mediaLabel + "不存在",
                            missingPrefix + media.toAbsolutePath());
                });
                return;
            }
            try {
                MediaPlayerLauncher.open(media);
                Platform.runLater(() -> statusLabel.setText("已使用默认播放器打开" + mediaLabel));
            } catch (IOException | SecurityException ex) {
                Platform.runLater(() -> {
                    statusLabel.setText("无法打开" + mediaLabel);
                    showAlert(Alert.AlertType.ERROR, "无法打开" + mediaLabel,
                            media.toAbsolutePath() + "\n\n原因：" + msg(ex));
                });
            }
        }, "meeting-media-playback");
        playback.setDaemon(true);
        playback.start();
    }

    private void doDeleteSummary() {
        Meeting m = selectedMeeting();
        if (m == null || working) {
            return;
        }

        Path summaryFile = toAbsolute(m.getSummaryFilePath());
        Path summaryDir = AppConfig.summaryDir().toAbsolutePath().normalize();
        if (summaryFile != null && !summaryFile.normalize().startsWith(summaryDir)) {
            showAlert(Alert.AlertType.ERROR, "无法删除纪要",
                    "关联文件不在纪要目录中，已阻止删除以保护其他文件：\n"
                            + summaryFile.toAbsolutePath());
            return;
        }

        String fileDescription = summaryFile == null
                ? "没有关联的 Markdown 文件"
                : summaryFile.toAbsolutePath().toString();
        if (!showConfirm("确认删除纪要",
                "将删除该会议的纪要文件，并清空数据库中的纪要正文和文件路径：\n\n"
                        + fileDescription
                        + "\n\n会议记录以及音频、视频文件会保留。此操作不可撤销，是否继续？")) {
            return;
        }

        int meetingId = m.getId();
        setWorking(true, "正在删除纪要…");
        Task<Path> task = new Task<>() {
            @Override
            protected Path call() throws Exception {
                if (summaryFile != null && Files.exists(summaryFile)) {
                    if (!Files.isRegularFile(summaryFile)) {
                        throw new IOException("纪要路径不是普通文件，已阻止删除：" + summaryFile);
                    }
                    Files.delete(summaryFile);
                }
                if (!meetingDao.deleteSummary(meetingId)) {
                    throw new IllegalStateException("数据库中找不到该会议记录，纪要文件可能已删除。");
                }
                return summaryFile;
            }
        };

        task.setOnSucceeded(e -> {
            setWorking(false, null);
            Path deleted = task.getValue();
            showAlert(Alert.AlertType.INFORMATION, "删除完成",
                    deleted == null ? "数据库中的纪要内容已清除，会议及录音文件已保留。"
                            : "纪要文件与数据库内容已同步删除：\n\n" + deleted.toAbsolutePath()
                                    + "\n\n会议及音视频文件已保留。");
            reload(currentKeyword());
        });

        task.setOnFailed(e -> {
            setWorking(false, null);
            Throwable ex = rootCause(task.getException());
            showAlert(Alert.AlertType.ERROR, "删除纪要失败", msg(ex));
            reload(currentKeyword());
        });

        startDaemon(task, "meeting-summary-delete");
    }

    private void doDeleteMeeting() {
        Meeting meeting = selectedMeeting();
        if (meeting == null || working) {
            return;
        }

        String title = nullTo(meeting.getTitle(), "(无标题)");
        if (!showConfirm("确认删除会议记录",
                "将永久删除会议「" + title + "」的数据库记录，以及关联的本地录像、音频和纪要文件。\n\n"
                        + "此操作不可撤销，是否继续？")) {
            return;
        }

        setWorking(true, "正在删除会议记录与文件…");
        Task<MeetingDeletionResult> task = new Task<>() {
            @Override
            protected MeetingDeletionResult call() throws Exception {
                return deleteMeetingAndFiles(meeting);
            }
        };
        task.setOnSucceeded(e -> {
            MeetingDeletionResult result = task.getValue();
            setWorking(false, null);
            table.getSelectionModel().clearSelection();
            data.removeIf(row -> row.getId() == meeting.getId());
            showDetail(null);
            if (result.cleanupFailures().isEmpty()) {
                showAlert(Alert.AlertType.INFORMATION, "删除完成",
                        "会议记录及 " + result.deletedFiles() + " 个本地文件已删除。");
            } else {
                showAlert(Alert.AlertType.WARNING, "记录已删除，部分文件未清理",
                        "数据库记录已删除。以下临时文件未能自动清理，请手动删除：\n\n"
                                + String.join("\n", result.cleanupFailures()));
            }
            reload(currentKeyword());
        });
        task.setOnFailed(e -> {
            setWorking(false, null);
            showAlert(Alert.AlertType.ERROR, "删除会议失败",
                    msg(task.getException()));
        });
        startDaemon(task, "meeting-record-delete");
    }

    private record StagedFile(Path original, Path staged) {
    }

    private record MeetingDeletionResult(int deletedFiles, List<String> cleanupFailures) {
    }

    private MeetingDeletionResult deleteMeetingAndFiles(Meeting meeting) throws Exception {
        LinkedHashSet<Path> files = new LinkedHashSet<>();
        addMeetingFile(files, meeting.getVideoPath(), AppConfig.videoDir(), "录像");
        addMeetingFile(files, meeting.getAudioPath(), AppConfig.audioDir(), "音频");
        addMeetingFile(files, meeting.getSummaryFilePath(), AppConfig.summaryDir(), "纪要");

        List<StagedFile> staged = new ArrayList<>();
        try {
            for (Path file : files) {
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path temp = file.resolveSibling("." + file.getFileName()
                        + ".deleting-" + UUID.randomUUID());
                moveForDeletion(file, temp);
                staged.add(new StagedFile(file, temp));
            }
            if (!meetingDao.deleteMeeting(meeting.getId(),
                    currentUser.getId(), currentUser.isAdmin())) {
                throw new IOException("数据库中找不到该会议记录，或当前用户无权删除。");
            }
        } catch (Exception e) {
            String rollbackFailures = restoreStagedFiles(staged);
            if (!rollbackFailures.isEmpty()) {
                throw new IOException("删除失败；恢复本地文件时也遇到问题：\n"
                        + rollbackFailures + "\n原始原因：" + msg(e));
            }
            throw new IOException("删除失败，已恢复本地文件。原因：" + msg(e));
        }

        List<String> cleanupFailures = new ArrayList<>();
        int deletedFiles = 0;
        for (StagedFile file : staged) {
            try {
                Files.deleteIfExists(file.staged());
                deletedFiles++;
            } catch (IOException e) {
                cleanupFailures.add(file.staged().toAbsolutePath() + "（" + e.getMessage() + "）");
            }
        }
        return new MeetingDeletionResult(deletedFiles, List.copyOf(cleanupFailures));
    }

    private void addMeetingFile(LinkedHashSet<Path> files, String storedPath,
                                Path expectedDirectory, String description) throws IOException {
        Path file = toAbsolute(storedPath);
        if (file == null) {
            return;
        }
        Path base = expectedDirectory.toAbsolutePath().normalize();
        Path normalized = file.toAbsolutePath().normalize();
        if (!normalized.startsWith(base)) {
            throw new IOException("安全保护：拒绝删除不在应用 " + description + " 目录中的文件：\n"
                    + normalized);
        }
        if (Files.isSymbolicLink(normalized)) {
            throw new IOException("安全保护：拒绝删除符号链接：" + normalized);
        }
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("安全保护：关联路径不是普通文件：" + normalized);
            }
            Path realBase = Files.exists(base) ? base.toRealPath() : base;
            if (!normalized.toRealPath().startsWith(realBase)) {
                throw new IOException("安全保护：文件实际位置超出应用目录：" + normalized);
            }
            files.add(normalized);
        }
    }

    private void moveForDeletion(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(source, target);
        }
    }

    private String restoreStagedFiles(List<StagedFile> staged) {
        List<String> failures = new ArrayList<>();
        for (int i = staged.size() - 1; i >= 0; i--) {
            StagedFile file = staged.get(i);
            try {
                moveForDeletion(file.staged(), file.original());
            } catch (IOException e) {
                failures.add(file.staged().toAbsolutePath() + " → "
                        + file.original().toAbsolutePath() + "（" + e.getMessage() + "）");
            }
        }
        return String.join("\n", failures);
    }

    private void doExport() {
        Meeting m = selectedMeeting();
        if (m == null || !m.hasTranscript()) {
            showAlert(Alert.AlertType.WARNING, "无法导出", "当前会议还没有纪要文本。");
            return;
        }
        if (working) {
            return;
        }

        setWorking(true, "正在导出纪要…");
        final int meetingId = m.getId();
        final String title = m.getTitle();
        final String text = m.getSummaryText();
        final Path existing = toAbsolute(m.getSummaryFilePath());

        Task<Path> task = new Task<>() {
            @Override
            protected Path call() throws Exception {
                // 同一会议已有纪要文件时直接覆盖，避免每次导出都多出一份带时间戳的文件
                Path out = SummaryStore.write(AppConfig.summaryDir(), title, text, existing);
                meetingDao.saveSummaryFile(meetingId, MeetingDao.relativize(out));
                return out;
            }
        };

        task.setOnSucceeded(e -> {
            setWorking(false, null);
            Path out = task.getValue();
            boolean overwritten = existing != null
                    && out.toAbsolutePath().normalize().equals(existing.toAbsolutePath().normalize());
            showAlert(Alert.AlertType.INFORMATION, "导出成功",
                    "纪要已" + (overwritten ? "更新（覆盖原文件）" : "保存为 Markdown 文件") + "：\n\n"
                            + out.toAbsolutePath());
            reload(currentKeyword());
        });

        task.setOnFailed(e -> {
            setWorking(false, null);
            Throwable ex = rootCause(task.getException());
            showAlert(Alert.AlertType.ERROR, "导出失败", msg(ex));
        });

        startDaemon(task, "meeting-export");
    }

    /** 把纪要写入 data/summaries/*.md，返回文件路径（失败返回 null）。 */
    private Path writeSummaryFile(String title, String content) {
        try {
            return SummaryStore.write(AppConfig.summaryDir(), title, content, null);
        } catch (Exception e) {
            return null;
        }
    }

    private void doOpenDirectory() {
        Meeting m = selectedMeeting();
        Path target = null;

        if (m != null) {
            target = toAbsolute(m.getVideoPath());
            if (target == null || !Files.exists(target)) {
                target = toAbsolute(m.getAudioPath());
            }
            if (target == null || !Files.exists(target)) {
                target = toAbsolute(m.getSummaryFilePath());
            }
        }
        if (target == null || !Files.exists(target)) {
            target = AppConfig.dataDir();
        }

        Path dir = Files.isDirectory(target) ? target : target.getParent();
        if (dir == null) {
            dir = AppConfig.dataDir();
        }

        final Path targetDir = dir;
        String shown = targetDir.toAbsolutePath().toString();

        // 打开目录可能在无桌面环境的 Linux/WSL 上永久阻塞，
        // 因此放到后台线程并加超时，绝不能占用 FX 应用线程。
        openDirBtn.setDisable(true);
        Task<Boolean> openTask = new Task<>() {
            @Override
            protected Boolean call() {
                return tryOpenDirectory(targetDir);
            }
        };
        openTask.setOnSucceeded(e -> {
            refreshDetailButtons(selectedMeeting());
            boolean opened = Boolean.TRUE.equals(openTask.getValue());
            showAlert(Alert.AlertType.INFORMATION,
                    opened ? "已打开目录" : "目录路径",
                    (opened ? "已在文件管理器中打开：\n\n"
                            : "无法自动打开文件管理器，请手动前往：\n\n")
                    + shown
                    + "\n\n视频目录：" + AppConfig.videoDir().toAbsolutePath()
                    + "\n音频目录：" + AppConfig.audioDir().toAbsolutePath()
                    + "\n纪要目录：" + AppConfig.summaryDir().toAbsolutePath());
        });
        openTask.setOnFailed(e -> {
            refreshDetailButtons(selectedMeeting());
            showAlert(Alert.AlertType.INFORMATION, "目录路径",
                    "无法自动打开文件管理器，请手动前往：\n\n" + shown);
        });
        startDaemon(openTask, "open-directory");
    }

    /**
     * 跨平台尝试打开目录。**只允许在后台线程调用。**
     * <p>
     * 关键教训：{@code java.awt.Desktop.open()} 在 Linux 下会调用 X11 的
     * {@code gnome_url_show} 原生方法并持有 {@code SunToolkit.awtLock}，
     * 在无完整 GNOME 桌面环境的 Linux/WSL 下会<b>永久阻塞</b>并导致 JVM
     * 关闭钩子 {@code XToolkit-Shutdown-Thread} 死锁（界面卡死且进程关不掉）。
     * <p>
     * 因此所有平台一律通过非阻塞子进程（{@code explorer.exe} / {@code xdg-open} / {@code open}）
     * 启动文件管理器，完全不碰 {@code java.awt.Desktop}。
     */
    private boolean tryOpenDirectory(Path dir) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String abs = dir.toAbsolutePath().normalize().toString();

        if (os.contains("linux")) {
            if (isWsl()) {
                String winPath = AppConfig.wslPathToWindows(dir);
                return winPath != null && launchDetached(true, "explorer.exe", winPath);
            }
            return launchDetached(false, "xdg-open", abs);
        }
        if (os.contains("mac")) {
            return launchDetached(false, "open", abs);
        }
        if (os.contains("win")) {
            return launchDetached(true, "explorer.exe", abs);
        }
        return false;
    }

    /** 是否运行在 WSL 中（靠内核版本字符串判断）。 */
    private boolean isWsl() {
        try {
            String release = Files.readString(Path.of("/proc/sys/kernel/osrelease"),
                    StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            return release.contains("microsoft") || release.contains("wsl");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 以脱离标准输入输出流的方式拉起文件管理器，避免管道阻塞或杀死已打开的窗口。
     */
    private boolean launchDetached(boolean allowNonZeroExit, String... command) {
        try {
            Process p = new ProcessBuilder(command)
                    .redirectInput(AppConfig.nullInput())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (p.waitFor(400, TimeUnit.MILLISECONDS)) {
                return allowNonZeroExit || p.exitValue() == 0;
            }
            // 仍在运行说明文件管理器已异步拉起，不能 destroyForcibly
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /* =========================================================
     *  工具
     * ========================================================= */

    private void setWorking(boolean isWorking, String hint) {
        this.working = isWorking;
        busy.setVisible(isWorking);
        busy.setManaged(isWorking);
        if (hint != null) {
            statusLabel.setText(hint);
        }
        keywordField.setDisable(isWorking);
        searchBtn.setDisable(isWorking);
        showAllBtn.setDisable(isWorking);
        refreshBtn.setDisable(isWorking);
        if (isWorking) {
            setDetailActionsEnabled(false);
        } else {
            refreshDetailButtons(selectedMeeting());
        }
    }

    /** 为非空相对路径设置悬停绝对路径提示；为空则移除提示。 */
    private void updateTooltip(Label label, String relative) {
        Path abs = toAbsolute(relative);
        if (abs != null && !relative.isBlank()) {
            label.setTooltip(new Tooltip(abs.toString()));
        } else {
            label.setTooltip(null);
        }
    }

    private void startDaemon(Task<?> task, String name) {
        Thread t = new Thread(task, name);
        t.setDaemon(true);
        t.start();
    }

    private String mediaText(Meeting m) {
        boolean v = m.getVideoPath() != null && !m.getVideoPath().isBlank();
        boolean a = m.getAudioPath() != null && !m.getAudioPath().isBlank();
        if (v && a) {
            return "视频(含音轨)+音频";
        }
        if (v) {
            return "仅视频";
        }
        if (a) {
            return "仅音频";
        }
        return "无";
    }

    private String describeFile(String relative) {
        if (relative == null || relative.isBlank()) {
            return "（未生成）";
        }
        Path abs = toAbsolute(relative);
        if (abs != null && Files.exists(abs)) {
            return relative + "　(" + formatBytes(sizeOf(abs)) + ")";
        }
        if (abs != null && Files.notExists(abs)) {
            return relative + "　（文件不存在）";
        }
        return relative + "　（无法确认文件状态）";
    }

    private Path toAbsolute(String relative) {
        if (relative == null || relative.isBlank()) {
            return null;
        }
        try {
            Path p = Path.of(relative);
            if (p.isAbsolute()) {
                return p.normalize();
            }
            return Path.of("").toAbsolutePath().resolve(p).normalize();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isReadableSummaryFile(Path file) {
        if (file == null || Files.isSymbolicLink(file)) {
            return false;
        }
        Path summaryDir = AppConfig.summaryDir().toAbsolutePath().normalize();
        if (!file.toAbsolutePath().normalize().startsWith(summaryDir)) {
            return false;
        }
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".md") || name.endsWith(".txt");
    }

    private boolean existsRelative(String relative) {
        Path p = toAbsolute(relative);
        return p != null && Files.exists(p);
    }

    private boolean isRegularFileRelative(String relative) {
        Path p = toAbsolute(relative);
        return p != null && Files.isRegularFile(p);
    }

    private long sizeOf(Path p) {
        try {
            return Files.size(p);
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

    private String nullTo(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }

    private Throwable rootCause(Throwable t) {
        Throwable cur = t;
        while (cur != null && cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur;
    }

    private String msg(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        return t.getMessage() == null ? t.toString() : t.getMessage();
    }

    private boolean isHostWindowClosed() {
        return getScene() != null
                && getScene().getWindow() != null
                && !getScene().getWindow().isShowing();
    }

    private void showAlert(Alert.AlertType type, String title, String content) {
        if (isHostWindowClosed()) {
            return;
        }
        Alert a = new Alert(type);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(content);
        a.getDialogPane().setPrefWidth(560);
        DialogUtil.show(this, a);
    }

    private boolean showConfirm(String title, String content) {
        if (isHostWindowClosed()) {
            return false;
        }
        Alert a = new Alert(Alert.AlertType.CONFIRMATION);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(content);
        a.getDialogPane().setPrefWidth(560);
        return DialogUtil.show(this, a)
                .map(bt -> bt == javafx.scene.control.ButtonType.OK)
                .orElse(false);
    }
}
