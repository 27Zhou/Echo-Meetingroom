package com.meeting.dao;

import com.meeting.model.User;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 用户表 DAO（第一天只做：登录、注册、账号是否已存在）。
 */
public class UserDao {

    /**
     * 登录校验。
     *
     * @return 用户存在且密码匹配时返回用户对象，否则 empty
     * @throws SQLException 数据库异常（由界面层捕获并提示）
     */
    public Optional<User> login(String username, String password) throws SQLException {
        String sql = "SELECT id, username, password, contact, user_type, "
                + "vip_start_time, vip_end_time, created_at "
                + "FROM users WHERE username = ? AND password = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            ps.setString(2, password);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs, false));
                }
                return Optional.empty();
            }
        }
    }

    /**
     * 注册普通用户。
     *
     * @return true 注册成功；false 用户名已存在
     * @throws SQLException 其他数据库异常
     */
    public boolean register(String username, String password, String contact) throws SQLException {
        if (usernameExists(username)) {
            return false;
        }
        String sql = "INSERT INTO users (username, password, contact, user_type) VALUES (?, ?, ?, ?)";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, username);
            ps.setString(2, password);
            ps.setString(3, contact);
            ps.setString(4, User.TYPE_NORMAL);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 用户名是否已被占用。
     */
    public boolean usernameExists(String username) throws SQLException {
        String sql = "SELECT 1 FROM users WHERE username = ? LIMIT 1";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * 按 id 重新读取用户（后续做会员状态刷新时使用）。
     */
    public Optional<User> findById(int id) throws SQLException {
        String sql = "SELECT id, username, password, contact, user_type, "
                + "vip_start_time, vip_end_time, created_at FROM users WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs, true)) : Optional.empty();
            }
        }
    }

    private User mapRow(ResultSet rs, boolean includePassword) throws SQLException {
        User user = new User();
        user.setId(rs.getInt("id"));
        user.setUsername(rs.getString("username"));
        if (includePassword) {
            user.setPassword(rs.getString("password"));
        }
        user.setContact(rs.getString("contact"));
        user.setUserType(rs.getString("user_type"));
        user.setVipStartTime(toLocal(rs.getTimestamp("vip_start_time")));
        user.setVipEndTime(toLocal(rs.getTimestamp("vip_end_time")));
        user.setCreatedAt(toLocal(rs.getTimestamp("created_at")));
        return user;
    }

    private LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
