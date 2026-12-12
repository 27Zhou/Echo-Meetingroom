package com.meeting.ui;

import com.meeting.config.AppConfig;
import com.meeting.dao.MeetingDao;
import com.meeting.model.Meeting;
import com.meeting.model.User;
import com.meeting.service.WhisperService;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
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

import java.awt.Desktop;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 会议概要查询视图。
 * <p>
 * 左侧是历史会议列表（标题 / 时间 / 时长 / 音视频 / 转写状态），
 * 右侧是选中会议的详情与纪要正文；
 * 顶部工具栏支持关键字搜索、显示全部、重新转写、导出纪要、打开文件目录。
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
    private Button searchBtn;
    private Button showAllBtn;
    private Button refreshBtn;
    private Button retranscribeBtn;
    private Button exportBtn;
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

        showAllBtn = toolbarButton("📋 显示全部", "btn-slate", () -> {
            // 清掉关键字框，否则接着点「刷新」会按残留关键字重新过滤，
            // 界面上看起来就像「刷新把列表清空了」
            keywordField.clear();
            reload(null);
        });
        showAllBtn.setTooltip(new Tooltip("清空关键字并显示全部可见会议记录"));

        refreshBtn = toolbarButton("🔄 刷新", "btn-slate", () -> reload(currentKeyword()));
        refreshBtn.setTooltip(new Tooltip("重新从数据库拉取最新会议列表"));

        retranscribeBtn = toolbarButton("🎙 重新转写", "btn-purple", this::doRetranscribe);
        exportBtn = toolbarButton("💾 导出纪要", "btn-green", this::doExport);
        openDirBtn = toolbarButton("📂 打开文件目录", "btn-amber", this::doOpenDirectory);

        setDetailActionsEnabled(false);

        busy.setPrefSize(18, 18);
        busy.setVisible(false);
        busy.setManaged(false);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox row1 = new HBox(8, keywordField, searchBtn, showAllBtn, refreshBtn,
                spacer, busy, statusLabel);
        row1.setAlignment(Pos.CENTER_LEFT);
        row1.setPadding(new Insets(0, 0, 10, 0));

        actionHintLabel.setStyle("-fx-text-fill: #646c82; -fx-font-size: 12px;");
        Region row2Spacer = new Region();
        HBox.setHgrow(row2Spacer, Priority.ALWAYS);

        HBox row2 = new HBox(8, retranscribeBtn, exportBtn, openDirBtn, row2Spacer, actionHintLabel);
        row2.setAlignment(Pos.CENTER_LEFT);

        statusLabel.setStyle("-fx-text-fill: #555d73; -fx-font-size: 12.5px;");

        VBox toolbar = new VBox(0, row1, row2);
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
        mediaCol.setPrefWidth(110);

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

        Task<List<Meeting>> task = new Task<>() {
            @Override
            protected List<Meeting> call() throws Exception {
                // 管理员可见全部用户，普通 / VIP 仅自己
                return meetingDao.searchByScope(userId, admin, keyword);
            }
        };

        task.setOnSucceeded(e -> {
            List<Meeting> list = task.getValue();
            int selectedId = selectedMeetingId();
            data.setAll(list);

            statusLabel.setText("共 " + list.size() + " 条记录"
                    + (keyword == null ? "" : "（关键字：" + keyword + "）")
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

        summaryArea.setText(m.hasTranscript()
                ? m.getSummaryText()
                : "（本次会议尚未生成纪要）\n\n可点击上方「🎙 重新转写」基于音频/视频生成。");

        refreshDetailButtons(m);
    }

    private void setDetailActionsEnabled(boolean enabled) {
        retranscribeBtn.setDisable(!enabled);
        exportBtn.setDisable(!enabled);
        openDirBtn.setDisable(!enabled);
    }

    private void refreshDetailButtons(Meeting m) {
        if (working) {
            setDetailActionsEnabled(false);
            retranscribeBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            exportBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            openDirBtn.setTooltip(new Tooltip("当前任务进行中，请稍候…"));
            actionHintLabel.setText("⏳ 正在处理当前操作，请稍候…");
            return;
        }
        if (m == null) {
            setDetailActionsEnabled(false);
            retranscribeBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            exportBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            openDirBtn.setTooltip(new Tooltip("请先在左侧选择一条会议记录"));
            actionHintLabel.setText("请在左侧选择一条会议记录，高亮按钮即可操作");
            return;
        }
        boolean hasMedia = existsRelative(m.getAudioPath()) || existsRelative(m.getVideoPath());
        boolean hasTranscript = m.hasTranscript();

        retranscribeBtn.setDisable(!hasMedia);
        exportBtn.setDisable(!hasTranscript);
        openDirBtn.setDisable(!hasMedia && !hasTranscript);

        retranscribeBtn.setTooltip(new Tooltip(hasMedia
                ? "基于本地音频/视频重新调用转写并覆盖纪要"
                : "该记录缺少本地音频或视频文件，无法重新转写"));
        exportBtn.setTooltip(new Tooltip(hasTranscript
                ? "将右侧纪要正文导出为 Markdown 文件到 data/summaries"
                : "该会议尚未生成纪要文本，无法导出"));
        openDirBtn.setTooltip(new Tooltip(hasMedia || hasTranscript
                ? "在文件管理器中定位该会议的文件目录"
                : "该记录暂无关联音视频或纪要文件"));

        if (hasMedia && hasTranscript) {
            actionHintLabel.setText("✓ 音视频与纪要均就绪 · 彩色高亮按钮均可点击");
        } else if (hasMedia) {
            actionHintLabel.setText("ℹ 已有录制文件，可点击紫色「重新转写」生成纪要（暂无纪要前导出按钮保持暗淡）");
        } else if (hasTranscript) {
            actionHintLabel.setText("✓ 已有会议纪要，可点击「导出纪要」（暂无音视频前转写按钮保持暗淡）");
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
                + "服务：" + (AppConfig.isWhisperApi()
                        ? AppConfig.whisperApiDisplayName() : "本地 whisper.cpp") + "\n\n"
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

        Task<Path> task = new Task<>() {
            @Override
            protected Path call() throws Exception {
                Path out = writeSummaryFile(title, text);
                if (out == null) {
                    throw new IllegalStateException("无法写入 data/summaries 目录。");
                }
                meetingDao.saveSummaryFile(meetingId, MeetingDao.relativize(out));
                return out;
            }
        };

        task.setOnSucceeded(e -> {
            setWorking(false, null);
            Path out = task.getValue();
            showAlert(Alert.AlertType.INFORMATION, "导出成功",
                    "纪要已保存为 Markdown 文件：\n\n" + out.toAbsolutePath());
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
            Path dir = AppConfig.summaryDir();
            Files.createDirectories(dir);
            String safe = (title == null ? "会议" : title)
                    .replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
            if (safe.isBlank()) {
                safe = "会议";
            }
            String fileName = safe + "_纪要_"
                    + LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".md";
            Path out = dir.resolve(fileName);
            Files.writeString(out, content, StandardCharsets.UTF_8);
            return out;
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
     * 跨平台尝试用桌面打开目录。**只允许在后台线程调用。**
     * <p>
     * 关键教训：{@link Desktop#open} 在 Linux 下会调用 X11 的
     * {@code gnome_url_show} 原生方法，无 GUI 环境（WSL / 无桌面发行版）时
     * 该调用会<b>永久阻塞</b>。如果放在 JavaFX 应用线程上，
     * 整个事件循环会被钉死——窗口无法重绘、无法响应点击，
     * 连右上角关闭按钮都不再响应，表现为「软件关不上」。
     * <p>
     * 因此这里的策略是：
     * <ol>
     *   <li>Linux 上完全不碰 {@link Desktop}，直接走 WSL 的 explorer.exe；</li>
     *   <li>所有外部进程都用带超时的方式等待，超时即放弃并返回 false。</li>
     * </ol>
     */
    private boolean tryOpenDirectory(Path dir) {
        String os = System.getProperty("os.name", "").toLowerCase();

        // 1) WSL / Linux：优先用 Windows 资源管理器（interop），避免 Desktop 阻塞
        if (os.contains("linux")) {
            String winPath = toWindowsPath(dir);
            if (winPath != null && runWithTimeout("explorer.exe", winPath)) {
                return true;
            }
            // Linux 原生桌面（有 X11/Wayland 且非 WSL）：仍给 Desktop 一次机会，
            // 但必须放在这个后台线程里，并依赖上层的超时保护。
            if (!isWsl()) {
                return tryDesktopOpen(dir);
            }
            return false;
        }

        // 2) Windows / macOS：Desktop 是安全的
        return tryDesktopOpen(dir);
    }

    /** 用 {@link Desktop#open} 打开，异常一律吞掉（调用方已在后台线程）。 */
    private boolean tryDesktopOpen(Path dir) {
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop desktop = Desktop.getDesktop();
                if (desktop.isSupported(Desktop.Action.OPEN)) {
                    desktop.open(dir.toFile());
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 忽略，交给调用方回退到「只展示路径」
        }
        return false;
    }

    /** 是否运行在 WSL 中（靠内核版本字符串判断）。 */
    private boolean isWsl() {
        try {
            String release = Files.readString(Path.of("/proc/sys/kernel/osrelease"),
                    StandardCharsets.UTF_8).toLowerCase();
            return release.contains("microsoft") || release.contains("wsl");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 启动外部进程并最多等 3 秒；超时则强杀并返回 false。
     * 避免 explorer.exe 之类偶尔也不返回的情况再次拖死线程。
     */
    private boolean runWithTimeout(String... command) {
        Process p = null;
        try {
            p = new ProcessBuilder(command).start();
            if (p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                return true;
            }
            p.destroyForcibly();
            return true;   // 进程已成功拉起，只是没在超时内退出，视为打开成功
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) {
                p.destroyForcibly();
            }
            return false;
        } catch (Exception e) {
            if (p != null) {
                p.destroyForcibly();
            }
            return false;
        }
    }

    /** WSL 路径转 Windows 路径（\\wsl.localhost\Ubuntu\home\...），带超时。 */
    private String toWindowsPath(Path dir) {
        try {
            Process p = new ProcessBuilder("wslpath", "-w", dir.toAbsolutePath().toString())
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return out.isEmpty() ? null : out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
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
            return "视频 + 音频";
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
        return relative + "　（文件不存在）";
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

    private boolean existsRelative(String relative) {
        Path p = toAbsolute(relative);
        return p != null && Files.exists(p);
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

    private void showAlert(Alert.AlertType type, String title, String content) {
        Alert a = new Alert(type);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(content);
        a.getDialogPane().setPrefWidth(560);
        a.showAndWait();
    }

    private boolean showConfirm(String title, String content) {
        Alert a = new Alert(Alert.AlertType.CONFIRMATION);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(content);
        a.getDialogPane().setPrefWidth(560);
        return a.showAndWait()
                .map(bt -> bt == javafx.scene.control.ButtonType.OK)
                .orElse(false);
    }
}
