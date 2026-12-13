package com.meeting.service;

import com.meeting.config.AppConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Opens a recorded video or audio file with the platform's associated media player. */
public final class MediaPlayerLauncher {

    private MediaPlayerLauncher() {
    }

    public static void open(Path media) throws IOException {
        if (media == null || !Files.isRegularFile(media)) {
            throw new IOException("媒体文件不存在：" + media);
        }

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("linux")) {
            if (isWsl()) {
                launch("explorer.exe", toWindowsPath(media));
            } else {
                launch("xdg-open", media.toAbsolutePath().toString());
            }
        } else if (os.contains("mac")) {
            launch("open", media.toAbsolutePath().toString());
        } else if (os.contains("win")) {
            launch("explorer.exe", media.toAbsolutePath().toString());
        } else {
            throw new IOException("当前系统不支持启动默认播放器：" + os);
        }
    }

    private static void launch(String... command) throws IOException {
        new ProcessBuilder(command)
                .redirectInput(AppConfig.nullInput())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    private static boolean isWsl() {
        try {
            String release = Files.readString(Path.of("/proc/sys/kernel/osrelease"),
                    StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            return release.contains("microsoft") || release.contains("wsl");
        } catch (IOException e) {
            return false;
        }
    }

    private static String toWindowsPath(Path path) throws IOException {
        String converted = AppConfig.wslPathToWindows(path);
        if (converted != null) {
            return converted;
        }
        throw new IOException("无法将录像路径转换为 Windows 路径："
                + path.toAbsolutePath());
    }
}
