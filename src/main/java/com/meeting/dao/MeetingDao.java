package com.meeting.dao;

import com.meeting.model.Meeting;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 会议表 DAO：创建会议记录、回填录制路径、保存转写纪要、查询历史。
 * <p>
 * 路径字段统一存**相对项目根**的字符串（如 {@code data/videos/xxx.mp4}），
 * 避免换机器后绝对路径失效；大文件本身不入库。
 */
public class MeetingDao {

    /* ==================== 写入 ==================== */

    /**
     * 新建会议记录（会议开始录制时调用）。
     *
     * @return 新记录的 id；失败返回 -1
     */
    public int create(int userId, String title) throws SQLException {
        String sql = "INSERT INTO meetings (user_id, title, start_time) VALUES (?, ?, ?)";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setInt(1, userId);
            ps.setString(2, title);
            ps.setTimestamp(3, Timestamp.valueOf(LocalDateTime.now()));
            if (ps.executeUpdate() != 1) {
                return -1;
            }
            try (ResultSet rs = ps.getGeneratedKeys()) {
                return rs.next() ? rs.getInt(1) : -1;
            }
        }
    }

    /**
     * 回填录制产物的路径与结束时间（录制结束时调用）。
     *
     * @param meetingId 会议 id
     * @param videoPath 视频相对路径，可为 null
     * @param audioPath 音频相对路径，可为 null
     */
    public boolean finishRecording(int meetingId, String videoPath, String audioPath)
            throws SQLException {
        String sql = "UPDATE meetings SET end_time = ?, video_path = ?, audio_path = ? WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.valueOf(LocalDateTime.now()));
            setNullableString(ps, 2, videoPath);
            setNullableString(ps, 3, audioPath);
            ps.setInt(4, meetingId);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 保存转写文本（纪要正文）。
     *
     * @param meetingId   会议 id
     * @param summaryText 转写/纪要文本（MEDIUMTEXT，可较长）
     */
    public boolean saveSummary(int meetingId, String summaryText) throws SQLException {
        String sql = "UPDATE meetings SET summary_text = ? WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, summaryText);
            ps.setInt(2, meetingId);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 保存纪要导出文件路径（导出 .md/.txt 后调用）。
     */
    public boolean saveSummaryFile(int meetingId, String filePath) throws SQLException {
        String sql = "UPDATE meetings SET summary_file_path = ? WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            ps.setInt(2, meetingId);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 一次性写回纪要正文与纪要文件路径（重新转写后调用）。
     *
     * @param meetingId   会议 id
     * @param summaryText 纪要正文，可为 null
     * @param filePath    纪要文件相对路径，可为 null
     */
    public boolean saveSummaryAndFile(int meetingId, String summaryText, String filePath)
            throws SQLException {
        String sql = "UPDATE meetings SET summary_text = ?, summary_file_path = ? WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, summaryText);
            setNullableString(ps, 2, filePath);
            ps.setInt(3, meetingId);
            return ps.executeUpdate() == 1;
        }
    }

    /** 删除纪要正文与纪要文件关联，不删除会议记录或音视频路径。 */
    public boolean deleteSummary(int meetingId) throws SQLException {
        String sql = "UPDATE meetings SET summary_text = NULL, summary_file_path = NULL WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, meetingId);
            if (ps.executeUpdate() > 0) {
                return true;
            }
            try (PreparedStatement check = conn.prepareStatement(
                    "SELECT 1 FROM meetings WHERE id = ?")) {
                check.setInt(1, meetingId);
                try (ResultSet rs = check.executeQuery()) {
                    return rs.next();
                }
            }
        }
    }

    public boolean deleteMeeting(int meetingId, int userId, boolean admin) throws SQLException {
        String sql = "DELETE FROM meetings WHERE id = ?" + (admin ? "" : " AND user_id = ?");
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, meetingId);
            if (!admin) {
                ps.setInt(2, userId);
            }
            return ps.executeUpdate() == 1;
        }
    }

    public boolean clearVideoPath(int meetingId, String expectedPath) throws SQLException {
        return clearExpectedPath("video_path", meetingId, expectedPath);
    }

    public boolean clearAudioPath(int meetingId, String expectedPath) throws SQLException {
        return clearExpectedPath("audio_path", meetingId, expectedPath);
    }

    /** 仅清理失效的本地纪要文件路径关联，保留数据库中的 summary_text 正文供查询与再次导出。 */
    public boolean clearSummaryForMissingFile(int meetingId, String expectedPath)
            throws SQLException {
        return clearExpectedPath("summary_file_path", meetingId, expectedPath);
    }

    private boolean clearExpectedPath(String column, int meetingId, String expectedPath)
            throws SQLException {
        String sql = "UPDATE meetings SET " + column + " = NULL WHERE id = ? AND "
                + column + " = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, meetingId);
            ps.setString(2, expectedPath);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 一步完成「回填路径 + 保存转写」，适合录制结束后立即转写的流程。
     */
    public boolean completeMeeting(int meetingId, Path video, Path audio, String summaryText)
            throws SQLException {
        String sql = "UPDATE meetings SET end_time = ?, video_path = ?, audio_path = ?, "
                + "summary_text = ? WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.valueOf(LocalDateTime.now()));
            setNullableString(ps, 2, relativize(video));
            setNullableString(ps, 3, relativize(audio));
            ps.setString(4, summaryText);
            ps.setInt(5, meetingId);
            return ps.executeUpdate() == 1;
        }
    }

    /* ==================== 查询 ==================== */

    public Optional<Meeting> findById(int id) throws SQLException {
        String sql = SELECT_COLS + " WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        }
    }

    /**
     * 查询某用户的历史会议，按开始时间倒序。
     *
     * @param userId 用户 id
     * @param limit  最多返回条数（&lt;=0 表示不限）
     */
    public List<Meeting> findByUser(int userId, int limit) throws SQLException {
        String sql = SELECT_COLS + " WHERE user_id = ? ORDER BY COALESCE(start_time, created_at) DESC"
                + (limit > 0 ? " LIMIT ?" : "");
        List<Meeting> list = new ArrayList<>();
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, userId);
            if (limit > 0) {
                ps.setInt(2, limit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
            }
        }
        return list;
    }

    /**
     * 按标题 / 纪要正文关键字检索（大小写不敏感的模糊匹配）。
     *
     * @param userId  用户 id
     * @param keyword 关键字，为空则返回全部
     */
    public List<Meeting> search(int userId, String keyword) throws SQLException {
        return searchByScope(userId, false, keyword);
    }

    /**
     * 按权限范围检索：管理员看全部用户，普通/VIP 只看自己。
     *
     * @param userId  当前用户 id
     * @param admin   是否管理员
     * @param keyword 关键字，为空则返回全部
     */
    public List<Meeting> searchByScope(int userId, boolean admin, String keyword)
            throws SQLException {
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        StringBuilder sql = new StringBuilder(SELECT_COLS).append(" WHERE 1=1 ");
        if (!admin) {
            sql.append("AND user_id = ? ");
        }
        if (hasKeyword) {
            sql.append("AND (title LIKE ? OR summary_text LIKE ?) ");
        }
        sql.append("ORDER BY COALESCE(start_time, created_at) DESC");

        List<Meeting> list = new ArrayList<>();
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            if (!admin) {
                ps.setInt(idx++, userId);
            }
            if (hasKeyword) {
                String like = "%" + keyword.trim() + "%";
                ps.setString(idx++, like);
                ps.setString(idx, like);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
            }
        }
        return list;
    }

    /* ==================== 内部 ==================== */

    private static final String SELECT_COLS =
            "SELECT id, user_id, title, start_time, end_time, video_path, audio_path, "
                    + "summary_text, summary_file_path, created_at FROM meetings";

    private Meeting mapRow(ResultSet rs) throws SQLException {
        Meeting m = new Meeting();
        m.setId(rs.getInt("id"));
        m.setUserId(rs.getInt("user_id"));
        m.setTitle(rs.getString("title"));
        m.setStartTime(toLocal(rs.getTimestamp("start_time")));
        m.setEndTime(toLocal(rs.getTimestamp("end_time")));
        m.setVideoPath(rs.getString("video_path"));
        m.setAudioPath(rs.getString("audio_path"));
        m.setSummaryText(rs.getString("summary_text"));
        m.setSummaryFilePath(rs.getString("summary_file_path"));
        m.setCreatedAt(toLocal(rs.getTimestamp("created_at")));
        return m;
    }

    private LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null || value.isBlank()) {
            ps.setNull(idx, java.sql.Types.VARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    /**
     * 把绝对路径转成相对项目根的路径（{@code data/videos/x.mp4}）。
     * 若不在项目下则原样返回。
     */
    public static String relativize(Path p) {
        if (p == null) {
            return null;
        }
        try {
            Path base = Path.of("").toAbsolutePath().normalize();
            Path abs = p.toAbsolutePath().normalize();
            if (abs.startsWith(base)) {
                return base.relativize(abs).toString().replace('\\', '/');
            }
            return abs.toString();
        } catch (Exception e) {
            return p.toString();
        }
    }
}
