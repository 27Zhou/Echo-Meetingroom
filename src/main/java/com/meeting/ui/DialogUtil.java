package com.meeting.ui;

import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.util.Optional;

/**
 * 统一对话框工具。
 * <p>
 * 解决的问题：JavaFX 的 {@link Alert}/{@link Dialog} 默认不总是抢到前台，
 * 当用户正开着其它程序时，弹窗可能被盖住，看起来像「点了没反应 / 程序卡死」。
 * 这里统一做两件事：
 * <ol>
 *   <li>把主窗口设为 owner（居中、跟随主窗口、任务栏正确归组）；</li>
 *   <li>显示时 {@code toFront()} 并短暂置顶，确保用户能看见。</li>
 * </ol>
 */
public final class DialogUtil {

    private DialogUtil() {
    }

    /* ==================== Alert 快捷方法 ==================== */

    public static Optional<ButtonType> alert(Node owner, Alert.AlertType type,
                                             String title, String header, String content) {
        return alert(windowOf(owner), type, title, header, content);
    }

    public static Optional<ButtonType> alert(Window owner, Alert.AlertType type,
                                             String title, String header, String content) {
        Alert alert = new Alert(type);
        alert.setTitle(title);
        alert.setHeaderText(header);
        alert.setContentText(content);
        attach(alert, owner);
        return alert.showAndWait();
    }

    public static boolean confirm(Node owner, String title, String header, String content) {
        return alert(owner, Alert.AlertType.CONFIRMATION, title, header, content)
                .map(bt -> bt == ButtonType.OK)
                .orElse(false);
    }

    /** 显示任意 Dialog（Alert 也是 Dialog 的子类），返回结果。 */
    public static <T> Optional<T> show(Node owner, Dialog<T> dialog) {
        return show(windowOf(owner), dialog);
    }

    public static <T> Optional<T> show(Window owner, Dialog<T> dialog) {
        attach(dialog, owner);
        return dialog.showAndWait();
    }

    /* ==================== 内部实现 ==================== */

    private static Window windowOf(Node node) {
        if (node == null) {
            return null;
        }
        try {
            return node.getScene() == null ? null : node.getScene().getWindow();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 绑定 owner，并在对话框显示后置顶。
     * <p>
     * 所有步骤都吞掉异常：置顶失败不应该影响对话框本身的功能。
     */
    private static void attach(Dialog<?> dialog, Window owner) {
        try {
            if (owner != null && dialog.getOwner() == null) {
                dialog.initOwner(owner);
            }
        } catch (Exception ignored) {
            // 已显示过 / 没有 owner 能力
        }
        dialog.setOnShown(e -> {
            try {
                Window w = dialog.getDialogPane().getScene().getWindow();
                if (w instanceof Stage st) {
                    st.toFront();
                    st.setAlwaysOnTop(true);
                    st.setAlwaysOnTop(false);
                } else if (w != null) {
                    w.requestFocus();
                }
            } catch (Exception ignored) {
                // 置顶失败不影响对话框功能
            }
        });
    }
}
