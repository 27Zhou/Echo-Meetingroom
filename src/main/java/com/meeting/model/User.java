package com.meeting.model;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 用户实体，对应数据库 users 表。
 * <p>
 * 登录成功后 {@code password} 字段保持为 null（不把密码留在内存/界面上）。
 */
public class User {

    public static final String TYPE_ADMIN = "ADMIN";
    public static final String TYPE_VIP = "VIP";
    public static final String TYPE_NORMAL = "NORMAL";

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private int id;
    private String username;
    private String password;
    private String contact;
    private String userType = TYPE_NORMAL;
    private LocalDateTime vipStartTime;
    private LocalDateTime vipEndTime;
    private LocalDateTime createdAt;

    public User() {
    }

    public User(String username, String password, String contact) {
        this.username = username;
        this.password = password;
        this.contact = contact;
    }

    /* ==================== 业务辅助方法 ==================== */

    public boolean isAdmin() {
        return TYPE_ADMIN.equalsIgnoreCase(userType);
    }

    /**
     * 是否处于有效会员期内。
     * ADMIN 视为永久会员；VIP 需要 vip_end_time 晚于当前时间。
     */
    public boolean isVipActive() {
        if (isAdmin()) {
            return true;
        }
        return TYPE_VIP.equalsIgnoreCase(userType)
                && vipEndTime != null
                && vipEndTime.isAfter(LocalDateTime.now());
    }

    /** 界面展示用的中文用户类型。 */
    public String displayUserType() {
        if (isAdmin()) {
            return "管理员";
        }
        if (isVipActive()) {
            return "会员";
        }
        return "普通用户";
    }

    /** 界面展示用的会员状态文案。 */
    public String displayVipStatus() {
        if (isAdmin()) {
            return "管理员 · 无限制";
        }
        if (vipEndTime == null) {
            return "未开通会员";
        }
        if (isVipActive()) {
            return "会员有效期至 " + vipEndTime.format(DATE_FMT);
        }
        return "会员已于 " + vipEndTime.format(DATE_FMT) + " 到期";
    }

    /* ==================== getter / setter ==================== */

    public int getId() {
        return id;
    }

    public void setId(int id) {
        this.id = id;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getContact() {
        return contact;
    }

    public void setContact(String contact) {
        this.contact = contact;
    }

    public String getUserType() {
        return userType;
    }

    public void setUserType(String userType) {
        this.userType = (userType == null || userType.isBlank()) ? TYPE_NORMAL : userType;
    }

    public LocalDateTime getVipStartTime() {
        return vipStartTime;
    }

    public void setVipStartTime(LocalDateTime vipStartTime) {
        this.vipStartTime = vipStartTime;
    }

    public LocalDateTime getVipEndTime() {
        return vipEndTime;
    }

    public void setVipEndTime(LocalDateTime vipEndTime) {
        this.vipEndTime = vipEndTime;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    @Override
    public String toString() {
        return "User{id=" + id + ", username='" + username + '\''
                + ", userType='" + userType + '\''
                + ", vipEndTime=" + vipEndTime + '}';
    }
}
