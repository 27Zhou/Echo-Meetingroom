package com.meeting.model;

import java.time.LocalDateTime;

/**
 * 会议实体，对应数据库 meetings 表。
 * <p>
 * 时间字段为 null 表示该阶段尚未完成（例如还在录制中没有 end_time）。
 */
public class Meeting {

    private int id;
    private int userId;
    private String title;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private String videoPath;
    private String audioPath;
    private String summaryText;
    private String summaryFilePath;
    private LocalDateTime createdAt;

    public Meeting() {
    }

    public Meeting(int userId, String title) {
        this.userId = userId;
        this.title = title;
    }

    /** 会议时长（秒）；缺少任一时间为 0。 */
    public long durationSeconds() {
        if (startTime == null || endTime == null) {
            return 0;
        }
        long s = java.time.Duration.between(startTime, endTime).getSeconds();
        return Math.max(0, s);
    }

    /** 是否已完成转写（有纪要正文）。 */
    public boolean hasTranscript() {
        return summaryText != null && !summaryText.isBlank();
    }

    /** 界面展示用的时长，如 "12:34"。 */
    public String displayDuration() {
        long s = durationSeconds();
        if (s == 0) {
            return "-";
        }
        if (s >= 3600) {
            return String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
        }
        return String.format("%02d:%02d", s / 60, s % 60);
    }

    /* ==================== getter / setter ==================== */

    public int getId() {
        return id;
    }

    public void setId(int id) {
        this.id = id;
    }

    public int getUserId() {
        return userId;
    }

    public void setUserId(int userId) {
        this.userId = userId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public LocalDateTime getStartTime() {
        return startTime;
    }

    public void setStartTime(LocalDateTime startTime) {
        this.startTime = startTime;
    }

    public LocalDateTime getEndTime() {
        return endTime;
    }

    public void setEndTime(LocalDateTime endTime) {
        this.endTime = endTime;
    }

    public String getVideoPath() {
        return videoPath;
    }

    public void setVideoPath(String videoPath) {
        this.videoPath = videoPath;
    }

    public String getAudioPath() {
        return audioPath;
    }

    public void setAudioPath(String audioPath) {
        this.audioPath = audioPath;
    }

    public String getSummaryText() {
        return summaryText;
    }

    public void setSummaryText(String summaryText) {
        this.summaryText = summaryText;
    }

    public String getSummaryFilePath() {
        return summaryFilePath;
    }

    public void setSummaryFilePath(String summaryFilePath) {
        this.summaryFilePath = summaryFilePath;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    @Override
    public String toString() {
        return "Meeting{id=" + id + ", title='" + title + '\''
                + ", start=" + startTime + ", end=" + endTime
                + ", hasTranscript=" + hasTranscript() + '}';
    }
}
