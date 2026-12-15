package com.meeting.service;

import com.meeting.config.AppConfig;
import com.meeting.dao.DbUtil;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * 运行环境诊断报告（纯 Java，不依赖 JavaFX，方便单元测试与命令行复用）。
 * <p>
 * 汇总：应用版本、Java/系统版本、数据库连接、FFmpeg 版本与路径、Whisper 程序与模型、
 * 摄像头/麦克风设备探测结果、数据目录。
 */
public final class Diagnostics {

    private Diagnostics() {
    }

    /** 收集完整诊断文本（可能运行 ffmpeg / git，耗时约 1~3 秒，调用方应放后台线程）。 */    public static String collectReport() {
        StringBuilder sb = new StringBuilder();
        line(sb, "应用", AppConfig.APP_NAME + " v" + AppConfig.APP_VERSION);
        line(sb, "运行环境", System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " · " + System.getProperty("os.arch"));
        line(sb, "Java", System.getProperty("java.version") + " · "
                + System.getProperty("java.vendor"));
        line(sb, "工作目录", Path.of("").toAbsolutePath().toString());
        line(sb, "版本管理", "git " + gitCommit());
        sb.append('\n');

        sb.append("【数据库】\n");
        try {
            line(sb, "  URL", AppConfig.dbUrl());
            line(sb, "  用户", AppConfig.dbUser());
            line(sb, "  状态", DbUtil.statusMessage());
        } catch (Throwable t) {
            line(sb, "  状态", "检查失败：" + t.getMessage());
        }
        sb.append('\n');

        sb.append("【FFmpeg】\n");
        line(sb, "  ffmpeg", AppConfig.ffmpegPath());
        line(sb, "  ffprobe", AppConfig.ffprobePath());
        line(sb, "  版本", firstLine(runForOutput(800, 1600, AppConfig.ffmpegPath(), "-version")));
        line(sb, "  采集格式", AppConfig.videoInputFormat() + " / " + AppConfig.audioInputFormat());
        sb.append('\n');

        sb.append("【Whisper】\n");
        line(sb, "  模式", AppConfig.whisperMode().name());
        line(sb, "  程序", AppConfig.whisperBinaryPath());
        line(sb, "  模型", AppConfig.whisperModelPath().toString());
        String availability = new WhisperService().checkAvailability();
        line(sb, "  状态", availability == null ? "就绪" : availability.replace('\n', ' '));
        sb.append('\n');

        sb.append("【采集设备】\n");
        try {
            FfmpegService.DeviceProbe probe = new FfmpegService().probeDevices();
            if (!probe.detected()) {
                line(sb, "  ", "无法枚举设备（FFmpeg 未安装或当前平台不支持）");
            } else {
                line(sb, "  摄像头(" + probe.videoDevices().size() + ")",
                        probe.videoDevices().isEmpty() ? "未检测到" : String.join(" | ", probe.videoDevices()));
                line(sb, "  麦克风(" + probe.audioDevices().size() + ")",
                        probe.audioDevices().isEmpty() ? "未检测到" : String.join(" | ", probe.audioDevices()));
                if (!probe.unusableDevices().isEmpty()) {
                    line(sb, "  不可用(" + probe.unusableDevices().size() + ")",
                            String.join(" | ", probe.unusableDevices()));
                }
                line(sb, "  当前使用", "摄像头=" + FfmpegService.effectiveCameraDevice()
                        + " · 麦克风=" + (AppConfig.hasMicConfigured()
                            ? FfmpegService.effectiveMicDevice() : "<未启用>"));
                if (AppConfig.isWindows()) {
                    line(sb, "  摄像头权限", CameraPermission.describe());
                }
            }
        } catch (Throwable t) {
            line(sb, "  ", "探测失败：" + t.getMessage());
        }
        sb.append('\n');

        sb.append("【Java Sound 音频兜底】\n");
        try {
            java.util.List<String> jdev = JavaSoundRecorder.listCaptureDevices();
            line(sb, "  可用性", JavaSoundRecorder.isAvailable() ? "可用" : "不可用");
            line(sb, "  录音设备(" + jdev.size() + ")",
                    jdev.isEmpty() ? "未检测到" : String.join(" | ", jdev));
        } catch (Throwable t) {
            line(sb, "  ", "检查失败：" + t.getMessage());
        }
        sb.append('\n');

        sb.append("【数据目录】\n");
        line(sb, "  根目录", AppConfig.dataDir().toString());
        line(sb, "  录像", AppConfig.videoDir().toString());
        line(sb, "  音频", AppConfig.audioDir().toString());
        line(sb, "  纪要", AppConfig.summaryDir().toString());
        line(sb, "  临时", AppConfig.tempDir().toString());
        return sb.toString();
    }

    /**
     * 麦克风自检：用 Java Sound 录 {@code seconds} 秒，计算峰值电平并返回可读结果。
     * 用于界面上的「测试麦克风」按钮（在后台线程调用）。
     */
    public static String testMicrophone(int seconds) {
        if (!JavaSoundRecorder.isAvailable()) {
            return "Java Sound 不可用：当前系统不支持 16 kHz 单声道录音。";
        }
        java.nio.file.Path tmp = null;
        try {
            tmp = java.nio.file.Files.createTempFile("echo-mic-test-", ".wav");
            JavaSoundRecorder rec = new JavaSoundRecorder();
            if (!rec.start(tmp, m -> { })) {
                return "测试失败：无法打开录音设备（可能被其他程序占用）。";
            }
            Thread.sleep(Math.max(500L, seconds * 1000L));
            rec.stop();
            byte[] data = java.nio.file.Files.readAllBytes(tmp);
            int peak = 0;
            for (int i = 44; i + 1 < data.length; i += 2) {
                short s = (short) ((data[i] & 0xFF) | (data[i + 1] << 8));
                peak = Math.max(peak, Math.abs((int) s));
            }
            String level = peak < 100
                    ? "基本静音（峰值 " + peak + "/32767）—— 请检查麦克风是否静音、系统录音权限，或对着麦克风说话后重试"
                    : "检测到声音（峰值 " + peak + "/32767）";
            return "录音设备：" + rec.getDeviceName()
                    + "\n时长：" + seconds + " 秒，有效数据 " + Math.max(0, data.length - 44) + " 字节"
                    + "\n" + level;
        } catch (Exception e) {
            return "测试失败：" + e.getMessage();
        } finally {
            if (tmp != null) {
                try {
                    java.nio.file.Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void line(StringBuilder sb, String k, String v) {
        sb.append(String.format("%-10s", k)).append(v == null ? "" : v).append('\n');
    }

    private static String gitCommit() {
        String out = runForOutput(600, 1200, "git", "rev-parse", "--short", "HEAD");
        return out.isBlank() || out.startsWith("执行失败") ? "unknown" : out.trim();
    }

    /** 执行一个命令并返回 stdout+stderr 合并文本；超时返回可读说明。 */
    private static String runForOutput(long waitMs, int timeoutMs, String... cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            String out = readAll(p, timeoutMs);
            p.waitFor(Math.max(100, waitMs), TimeUnit.MILLISECONDS);
            return out;
        } catch (Exception e) {
            return "执行失败：" + e.getMessage();
        } finally {
            if (p != null) {
                try {
                    p.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String readAll(Process p, int timeoutMs) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (r.ready()) {
                    int c = r.read();
                    if (c < 0) {
                        break;
                    }
                    sb.append((char) c);
                } else {
                    Thread.sleep(30);
                    if (!p.isAlive()) {
                        int c;
                        while ((c = r.read()) >= 0) {
                            sb.append((char) c);
                        }
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return sb.toString().trim();
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace("\r", "").trim();
        int i = t.indexOf('\n');
        return i < 0 ? t : t.substring(0, i);
    }
}
