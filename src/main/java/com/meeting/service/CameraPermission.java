package com.meeting.service;

import com.meeting.config.AppConfig;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Windows 摄像头隐私权限工具。
 *
 * <p>Windows 的 Java/FFmpeg 桌面程序没有运行时系统授权弹窗，摄像头访问由
 * 「设置 → 隐私和安全性 → 相机」里的两个开关控制：
 * <ul>
 *   <li>摄像头访问（{@code ConsentStore\webcam\Value}）；</li>
 *   <li>允许桌面应用访问你的相机（{@code ConsentStore\webcam\NonPackaged\Value}）。</li>
 * </ul>
 * 当这两个开关为 Deny，或组织策略 {@code LetAppsAccessCamera=2} 时，
 * FFmpeg 打开 DirectShow 摄像头会报 {@code Unable to BindToObject}。
 *
 * <p>本类负责读取权限状态、在用户确认后为当前用户开启权限，以及打开系统设置页。
 */
public final class CameraPermission {

    /** 摄像头隐私权限状态。 */
    public enum Status {
        /** 已允许桌面应用访问摄像头 */
        ALLOWED,
        /** 被系统设置或策略拒绝 */
        DENIED,
        /** 非 Windows 平台 */
        NOT_APPLICABLE,
        /** Windows 上无法读取注册表状态 */
        UNKNOWN
    }

    /** Windows「相机隐私」设置页 URI。 */
    public static final String SETTINGS_URI = "ms-settings:privacy-webcam";

    private static final String HKCU_WEBCAM =
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\webcam";
    private static final String HKCU_WEBCAM_NON_PACKAGED = HKCU_WEBCAM + "\\NonPackaged";
    private static final String POLICY_KEY =
            "HKLM\\SOFTWARE\\Policies\\Microsoft\\Windows\\AppPrivacy";

    private CameraPermission() {
    }

    /** 读取当前 Windows 摄像头隐私权限状态（不缓存，用户可能刚在设置里改过）。 */
    public static Status check() {
        if (!AppConfig.isWindows()) {
            return Status.NOT_APPLICABLE;
        }
        // 组策略强制禁止：LetAppsAccessCamera=2（0=由用户控制，1=强制允许）
        String policy = regQuery(POLICY_KEY, "LetAppsAccessCamera");
        if ("2".equals(policy)) {
            return Status.DENIED;
        }
        String webcam = regQuery(HKCU_WEBCAM, "Value");
        String nonPackaged = regQuery(HKCU_WEBCAM_NON_PACKAGED, "Value");
        if ("Deny".equalsIgnoreCase(webcam) || "Deny".equalsIgnoreCase(nonPackaged)) {
            return Status.DENIED;
        }
        if ("Allow".equalsIgnoreCase(webcam) || "Allow".equalsIgnoreCase(nonPackaged)) {
            return Status.ALLOWED;
        }
        return Status.UNKNOWN;
    }

    /** 是否被明确拒绝。 */
    public static boolean isDenied() {
        return check() == Status.DENIED;
    }

    /** 可读的状态说明，用于界面/诊断报告。 */
    public static String describe() {
        switch (check()) {
            case ALLOWED:
                return "已允许";
            case DENIED:
                return "已拒绝（系统禁止桌面应用访问摄像头）";
            case NOT_APPLICABLE:
                return "非 Windows 平台";
            default:
                return "未知（无法读取系统隐私设置）";
        }
    }

    /**
     * 在用户明确同意后，为当前用户开启摄像头隐私权限。
     * <p>
     * 电脑端不存在系统级授权弹窗，这里直接写入当前用户（HKCU）的两个隐私开关；
     * 如果键被系统策略/安全软件锁定导致写入失败，返回 {@code false}，
     * 调用方应引导用户到系统设置页手动开启。
     *
     * @return true 表示写入后检测为 ALLOWED
     */
    public static boolean grantForCurrentUser() {
        if (!AppConfig.isWindows()) {
            return false;
        }
        regAdd(HKCU_WEBCAM, "Value", "Allow");
        regAdd(HKCU_WEBCAM_NON_PACKAGED, "Value", "Allow");
        return check() == Status.ALLOWED;
    }

    /** 打开 Windows「相机隐私」系统设置页。 */
    public static boolean openSettings() {
        if (!AppConfig.isWindows()) {
            return false;
        }
        Process p = null;
        try {
            p = new ProcessBuilder("cmd", "/c", "start", "", SETTINGS_URI)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            p.waitFor(3, TimeUnit.SECONDS);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null && p.isAlive()) {
                try {
                    p.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /* ==================== 注册表工具 ==================== */

    /** 查询指定注册表值，返回去掉空白的字面值；读取失败返回空串。 */
    private static String regQuery(String key, String name) {
        Process p = null;
        try {
            p = new ProcessBuilder("reg", "query", key, "/v", name)
                    .redirectErrorStream(true)
                    .start();
            String out = readAll(p);
            p.waitFor(2, TimeUnit.SECONDS);
            for (String line : out.split("\\R")) {
                String trimmed = line.trim();
                if (!trimmed.startsWith(name)) {
                    continue;
                }
                // 输出形如：Value    REG_SZ    Allow
                String[] parts = trimmed.split("\\s{2,}");
                if (parts.length >= 3) {
                    return parts[parts.length - 1].trim();
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (p != null && p.isAlive()) {
                try {
                    p.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }
        return "";
    }

    /** 写入字符串注册表值（/f 覆盖），失败静默忽略。 */
    private static void regAdd(String key, String name, String value) {
        Process p = null;
        try {
            p = new ProcessBuilder("reg", "add", key, "/v", name,
                    "/t", "REG_SZ", "/d", value, "/f")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            p.waitFor(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        } finally {
            if (p != null && p.isAlive()) {
                try {
                    p.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String readAll(Process p) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } catch (Exception ignored) {
        }
        return sb.toString();
    }
}
