package com.meeting.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 会议纪要文件的落盘工具。
 * <p>
 * 供「会议室自动保存」与「会议概要查询导出」共用，保证命名规则一致：
 * <ul>
 *   <li>标题中的 {@code \ / : * ? " < > |} 与空白替换为 {@code _}；</li>
 *   <li>默认新文件名为 {@code <标题>_纪要_<yyyyMMdd_HHmmss>.md}；</li>
 *   <li>若调用方给出了已存在的纪要文件路径（且位于纪要目录内），则**覆盖**它，
 *       避免同一会议每导出一次就多出一份带时间戳的重复文件。</li>
 * </ul>
 */
public final class SummaryStore {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private SummaryStore() {
    }

    /**
     * 写入纪要 Markdown。
     *
     * @param dir      纪要目录（{@code data/summaries}）
     * @param title    会议标题，用于生成文件名
     * @param content  纪要正文（完整 Markdown）
     * @param existing 已有纪要文件路径；非空且位于 {@code dir} 内时覆盖它
     * @return 实际写入的文件路径
     * @throws IOException 目录/文件创建或写入失败
     */
    public static Path write(Path dir, String title, String content, Path existing) throws IOException {
        Files.createDirectories(dir);
        Path base = dir.toAbsolutePath().normalize();
        if (existing != null) {
            Path abs = existing.toAbsolutePath().normalize();
            if (abs.startsWith(base) && !abs.equals(base)) {
                return overwrite(abs, content);
            }
        }
        String safe = sanitizeTitle(title);
        String stamp = LocalDateTime.now().format(STAMP);
        Path target = base.resolve(safe + "_纪要_" + stamp + ".md");
        int suffix = 2;
        while (Files.exists(target)) {
            target = base.resolve(safe + "_纪要_" + stamp + "_" + suffix + ".md");
            suffix++;
        }
        Files.writeString(target, content, StandardCharsets.UTF_8);
        return target;
    }

    private static Path overwrite(Path target, String content) throws IOException {
        if (Files.isDirectory(target)) {
            throw new IOException("纪要路径是一个目录，无法写入：" + target);
        }
        Files.writeString(target, content, StandardCharsets.UTF_8);
        return target;
    }

    /** 把标题处理成可安全用作文件名的片段（空标题回落为「会议」）。 */
    public static String sanitizeTitle(String title) {
        String safe = title == null ? "会议" : title.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        while (safe.startsWith("_")) {
            safe = safe.substring(1);
        }
        while (safe.endsWith("_")) {
            safe = safe.substring(0, safe.length() - 1);
        }
        return safe.isBlank() ? "会议" : safe;
    }
}
