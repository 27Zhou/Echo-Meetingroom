package com.meeting.dao;

import com.meeting.config.AppConfig;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * JDBC 连接工具（不引连接池，第一天够用；后续如需可换 HikariCP）。
 * <p>
 * 约定：所有 DAO 通过 {@link #getConnection()} 拿连接，并写在 try-with-resources 里。
 */
public final class DbUtil {

    private static final String DRIVER = "com.mysql.cj.jdbc.Driver";
    private static volatile boolean driverLoaded = false;

    private DbUtil() {
    }

    /** 显式注册驱动，避免某些环境 ServiceLoader 失效导致 No suitable driver。 */
    private static void loadDriver() {
        if (driverLoaded) {
            return;
        }
        synchronized (DbUtil.class) {
            if (driverLoaded) {
                return;
            }
            try {
                Class.forName(DRIVER);
                driverLoaded = true;
            } catch (ClassNotFoundException e) {
                System.err.println("[DbUtil] 未找到 MySQL 驱动 " + DRIVER + "，请检查 pom.xml 依赖。");
            }
        }
    }

    public static Connection getConnection() throws SQLException {
        loadDriver();
        return DriverManager.getConnection(
                AppConfig.dbUrl(),
                AppConfig.dbUser(),
                AppConfig.dbPassword()
        );
    }

    /**
     * 探测数据库是否可用。
     *
     * @return true 表示能建立连接
     */
    public static boolean isAvailable() {
        try (Connection ignored = getConnection()) {
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * 返回给界面直接展示的状态文案（成功/失败原因）。
     */
    public static String statusMessage() {
        try (Connection conn = getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            return "数据库已连接 · " + meta.getDatabaseProductName()
                    + " " + meta.getDatabaseProductVersion()
                    + " · " + meta.getURL();
        } catch (SQLException e) {
            return "数据库连接失败 · " + e.getMessage();
        }
    }
}
