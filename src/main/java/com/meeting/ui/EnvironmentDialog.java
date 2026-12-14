package com.meeting.ui;

import com.meeting.service.Diagnostics;
import javafx.concurrent.Task;
import javafx.event.ActionEvent;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

/**
 * 「环境诊断」对话框。
 * <p>
 * 展示运行所需的数据库、FFmpeg、Whisper、采集设备、数据目录，支持「重新检测」与「复制诊断信息」，
 * 方便换机器部署时快速定位问题。
 */
public final class EnvironmentDialog {

    private EnvironmentDialog() {
    }

    public static void show(Window owner) {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("环境诊断");
        dialog.setHeaderText("EchoMeetingRoom 运行环境自检");

        TextArea info = new TextArea();
        info.setEditable(false);
        info.setWrapText(false);
        info.setPrefWidth(640);
        info.setPrefHeight(380);
        info.setStyle("-fx-font-family: 'Consolas','Microsoft YaHei',monospace; -fx-font-size: 12.5px;");

        Label tip = new Label("检测中…");
        tip.setStyle("-fx-text-fill: #5c647a; -fx-font-size: 12px;");

        VBox box = new VBox(8, info, tip);
        VBox.setVgrow(info, Priority.ALWAYS);
        box.setPrefWidth(660);
        dialog.getDialogPane().setContent(box);

        ButtonType refreshType = new ButtonType("重新检测", ButtonBar.ButtonData.OTHER);
        ButtonType micTestType = new ButtonType("测试麦克风（2秒）", ButtonBar.ButtonData.OTHER);
        ButtonType copyType = new ButtonType("复制诊断信息", ButtonBar.ButtonData.OTHER);
        ButtonType closeType = new ButtonType("关闭", ButtonBar.ButtonData.CANCEL_CLOSE);
        dialog.getDialogPane().getButtonTypes().addAll(refreshType, micTestType, copyType, closeType);

        Runnable refresh = () -> {
            tip.setText("检测中…");
            Task<String> task = new Task<>() {
                @Override
                protected String call() {
                    return Diagnostics.collectReport();
                }
            };
            task.setOnSucceeded(e -> {
                info.setText(task.getValue());
                tip.setText("检测完成 · " + java.time.LocalTime.now().withNano(0));
            });
            task.setOnFailed(e -> {
                info.setText("检测失败：" + task.getException());
                tip.setText("检测失败");
            });
            Thread t = new Thread(task, "env-diagnostics");
            t.setDaemon(true);
            t.start();
        };

        if (dialog.getDialogPane().lookupButton(refreshType) instanceof Button b) {
            b.addEventFilter(ActionEvent.ACTION, e -> {
                refresh.run();
                e.consume();
            });
        }
        if (dialog.getDialogPane().lookupButton(copyType) instanceof Button b) {
            b.addEventFilter(ActionEvent.ACTION, e -> {
                ClipboardContent cc = new ClipboardContent();
                cc.putString(info.getText());
                Clipboard.getSystemClipboard().setContent(cc);
                tip.setText("已复制到剪贴板");
                e.consume();
            });
        }
        if (dialog.getDialogPane().lookupButton(micTestType) instanceof Button b) {
            b.addEventFilter(ActionEvent.ACTION, e -> {
                tip.setText("正在测试麦克风（请说话）…");
                Task<String> task = new Task<>() {
                    @Override
                    protected String call() {
                        return Diagnostics.testMicrophone(2);
                    }
                };
                task.setOnSucceeded(ev -> {
                    String result = task.getValue();
                    info.appendText("\n【测试麦克风】\n" + result + "\n");
                    // 追加到长文本末尾后滚动到末尾，否则结果藏在视野外
                    info.positionCaret(info.getLength());
                    info.setScrollTop(Double.MAX_VALUE);
                    String level = result.lines()
                            .filter(l -> l.contains("检测到声音") || l.contains("基本静音")
                                    || l.startsWith("测试失败"))
                            .findFirst().orElse("完成，详情见上方文本末尾");
                    tip.setText("麦克风自检：" + level);
                });
                task.setOnFailed(ev -> tip.setText("麦克风测试失败：" + task.getException()));
                Thread t = new Thread(task, "mic-self-test");
                t.setDaemon(true);
                t.start();
                e.consume();
            });
        }

        refresh.run();
        DialogUtil.show(owner, dialog);
    }
}
