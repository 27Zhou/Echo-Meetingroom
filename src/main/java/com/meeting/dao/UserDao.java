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
 * 用户表 DAO：登录、注册（可指定会员类型）、会员充值。
 */
public class UserDao {

    /** 选择 VIP 但未填天数时的默认值（月会员）。 */
    private static final int DEFAULT_VIP_DAYS = 30;

    /** 会员套餐：月 / 季 / 年（年会员按老师 PPT 标注为 120 天）。 */
    public static final int PLAN_MONTH_DAYS = 30;
    public static final int PLAN_QUARTER_DAYS = 90;
    public static final int PLAN_YEAR_DAYS = 120;

    /** 合法用户类型收敛，其他值一律当普通用户。 */
    private static String normalizeType(String userType) {
        if (userType == null) {
            return User.TYPE_NORMAL;
        }
        String t = userType.trim().toUpperCase();
        if (User.TYPE_ADMIN.equals(t) || User.TYPE_VIP.equals(t) || User.TYPE_NORMAL.equals(t)) {
            return t;
        }
        return User.TYPE_NORMAL;
    }

    private static Timestamp toTimestamp(LocalDateTime dt) {
        return dt == null ? null : Timestamp.valueOf(dt);
    }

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
     * 注册普通用户（保持向后兼容，等价于以 NORMAL 类型注册）。
     *
     * @return true 注册成功；false 用户名已存在
     * @throws SQLException 其他数据库异常
     */
    public boolean register(String username, String password, String contact) throws SQLException {
        return register(username, password, contact, User.TYPE_NORMAL, 0);
    }

    /**
     * 注册用户，并可直接指定用户类型与会员天数。
     * <p>
     * 会员天数规则（与充值保持一致）：
     * <ul>
     *   <li>{@code vipDays <= 0} 且类型为 NORMAL → 不写会员时间字段</li>
     *   <li>{@code vipDays > 0} → 会员自当前时间起算，{@code vip_end_time = now + vipDays}</li>
     * </ul>
     * 若选择 VIP 类型但未填天数，默认按 30 天处理，避免出现"VIP 却没有有效期"的脏数据。
     *
     * @param username 登录账号
     * @param password 登录密码
     * @param contact  联系方式
     * @param userType 用户类型：NORMAL / VIP（ADMIN 建议只在初始化脚本里创建）
     * @param vipDays  会员天数，NORMAL 传 0
     * @return true 注册成功；false 用户名已存在
     */
    public boolean register(String username, String password, String contact,
                            String userType, int vipDays) throws SQLException {
        if (usernameExists(username)) {
            return false;
        }

        String type = normalizeType(userType);
        LocalDateTime vipStart = null;
        LocalDateTime vipEnd = null;

        if (User.TYPE_VIP.equals(type)) {
            int days = vipDays > 0 ? vipDays : DEFAULT_VIP_DAYS;
            vipStart = LocalDateTime.now();
            vipEnd = vipStart.plusDays(days);
        }

        String sql = "INSERT INTO users (username, password, contact, user_type, "
                + "vip_start_time, vip_end_time) VALUES (?, ?, ?, ?, ?, ?)";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, username);
            ps.setString(2, password);
            ps.setString(3, contact);
            ps.setString(4, type);
            ps.setTimestamp(5, toTimestamp(vipStart));
            ps.setTimestamp(6, toTimestamp(vipEnd));
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * 会员充值（模拟支付，直接写库）。
     * <p>
     * 续费规则：
     * <ul>
     *   <li>当前仍是有效会员 → 在原 {@code vip_end_time} 上累加天数</li>
     *   <li>已过期或从未开通 → 从当前时间起算</li>
     * </ul>
     * 充值成功后会把新的会员信息同步回传入的 {@link User} 对象（含 id 时），
     * 方便界面直接刷新而无需重新登录。
     *
     * @param user     目标用户（必须已有 id）
     * @param planName 套餐名，仅用于返回值/日志，如"月会员"
     * @param days     增加天数（30 / 90 / 120）
     * @return 充值后的到期时间；失败返回 empty
     * @throws SQLException 数据库异常
     */
    public Optional<LocalDateTime> rechargeVip(User user, String planName, int days)
            throws SQLException {
        if (user == null || user.getId() <= 0) {
            throw new IllegalArgumentException("充值需要已登录的用户（缺少 id）");
        }
        return rechargeVip(user.getId(), planName, days);
    }

    /**
     * 会员充值（按 userId，模拟支付，直接写库）。
     * <p>
     * 续费规则：
     * <ul>
     *   <li>当前仍是有效会员 → 在原 {@code vip_end_time} 上累加天数</li>
     *   <li>已过期或从未开通 → 从当前时间起算</li>
     * </ul>
     * 权限规则：已是 ADMIN 的账号保持 ADMIN，不被降级为 VIP。
     *
     * @param userId   用户主键
     * @param planName 套餐名，仅用于日志，如"月会员"
     * @param days     增加天数（30 / 90 / 120）
     * @return 充值后的到期时间；用户不存在时返回 empty
     * @throws SQLException 数据库异常
     */
    public Optional<LocalDateTime> rechargeVip(int userId, String planName, int days)
            throws SQLException {
        if (userId <= 0) {
            throw new IllegalArgumentException("充值需要有效的用户 id");
        }
        if (days <= 0) {
            throw new IllegalArgumentException("充值天数必须大于 0");
        }

        LocalDateTime now = LocalDateTime.now();

        // 1) 读当前类型与到期时间，决定累加还是从今天起算
        String currentType;
        LocalDateTime currentStart;
        LocalDateTime currentEnd;
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT user_type, vip_start_time, vip_end_time FROM users WHERE id = ?")) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                currentType = rs.getString("user_type");
                currentStart = toLocal(rs.getTimestamp("vip_start_time"));
                currentEnd = toLocal(rs.getTimestamp("vip_end_time"));
            }
        }

        boolean stillValid = currentEnd != null && currentEnd.isAfter(now);
        LocalDateTime newStart = stillValid ? currentEnd : now;
        LocalDateTime newEnd = newStart.plusDays(days);

        // 管理员充值后仍是 ADMIN
        String newType = User.TYPE_ADMIN.equalsIgnoreCase(currentType)
                ? User.TYPE_ADMIN : User.TYPE_VIP;
        // 会员起始时间：首次开通用 now，续费时保留原起始时间
        LocalDateTime effectiveStart = (stillValid && currentStart != null) ? currentStart : now;

        // 2) 写回数据库
        String sql = "UPDATE users SET user_type = ?, vip_start_time = ?, vip_end_time = ? WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, newType);
            ps.setTimestamp(2, toTimestamp(effectiveStart));
            ps.setTimestamp(3, toTimestamp(newEnd));
            ps.setInt(4, userId);
            if (ps.executeUpdate() != 1) {
                return Optional.empty();
            }
        }

        System.out.println("[UserDao] userId=" + userId + " 充值「" + planName
                + "」" + days + " 天 → 类型 " + newType + "，到期 " + newEnd);
        return Optional.of(newEnd);
    }

    /**
     * 充值成功后把结果同步回内存 User 对象（供界面立即刷新）。
     *
     * @return 新的到期时间
     */
    public Optional<LocalDateTime> rechargeVipAndSync(User user, String planName, int days)
            throws SQLException {
        if (user == null) {
            throw new IllegalArgumentException("用户不能为空");
        }
        Optional<LocalDateTime> newEnd = rechargeVip(user.getId(), planName, days);
        newEnd.ifPresent(end -> {
            // 重新从数据库读一次，保证界面显示与库内完全一致
            try {
                findById(user.getId()).ifPresent(fresh -> {
                    user.setUserType(fresh.getUserType());
                    user.setVipStartTime(fresh.getVipStartTime());
                    user.setVipEndTime(fresh.getVipEndTime());
                });
            } catch (SQLException e) {
                // 读回失败时按计算结果兜底，不阻断充值成功的结果
                user.setVipEndTime(end);
                if (user.getVipStartTime() == null) {
                    user.setVipStartTime(LocalDateTime.now());
                }
            }
        });
        return newEnd;
    }

    /**
     * 直接设置用户类型与会员有效期（管理员/测试用）。
     */
    public boolean updateVip(String username, String userType,
                             LocalDateTime vipStart, LocalDateTime vipEnd) throws SQLException {
        String sql = "UPDATE users SET user_type = ?, vip_start_time = ?, vip_end_time = ? "
                + "WHERE username = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalizeType(userType));
            ps.setTimestamp(2, toTimestamp(vipStart));
            ps.setTimestamp(3, toTimestamp(vipEnd));
            ps.setString(4, username);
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
     * 按 id 重新读取用户。
     * <p>
     * 注意：**不读回 password**，避免密码在内存/界面上扩散。
     */
    public Optional<User> findById(int id) throws SQLException {
        String sql = "SELECT id, username, contact, user_type, "
                + "vip_start_time, vip_end_time, created_at FROM users WHERE id = ?";
        try (Connection conn = DbUtil.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs, false)) : Optional.empty();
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
