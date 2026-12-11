-- =============================================================
-- EchoMeetingRoom 数据库初始化脚本
-- 适用：MySQL 8.0+ / MariaDB 10.5+
-- 用法：mysql -u root -p < sql/init.sql
-- 脚本可重复执行（幂等）
-- =============================================================

CREATE DATABASE IF NOT EXISTS meeting_lite
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_general_ci;

USE meeting_lite;

-- -------------------------------------------------------------
-- 用户表
-- -------------------------------------------------------------
CREATE TABLE IF NOT EXISTS users (
    id              INT             NOT NULL AUTO_INCREMENT COMMENT '主键',
    username        VARCHAR(50)     NOT NULL                COMMENT '会员名称（登录账号，唯一）',
    password        VARCHAR(100)    NOT NULL                COMMENT '登录密码（第一天为明文，后续升级为 BCrypt/SHA-256）',
    contact         VARCHAR(100)    DEFAULT NULL            COMMENT '联系方式（手机号/邮箱）',
    user_type       VARCHAR(20)     NOT NULL DEFAULT 'NORMAL' COMMENT '用户类型：ADMIN / VIP / NORMAL',
    vip_start_time  DATETIME        DEFAULT NULL            COMMENT '会员生效时间',
    vip_end_time    DATETIME        DEFAULT NULL            COMMENT '会员到期时间',
    created_at      DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '注册时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_username (username)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT = '用户/会员信息表';

-- -------------------------------------------------------------
-- 会议表
-- -------------------------------------------------------------
CREATE TABLE IF NOT EXISTS meetings (
    id                 INT             NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id            INT             NOT NULL                COMMENT '所属用户（users.id）',
    title              VARCHAR(200)    NOT NULL                COMMENT '会议标题',
    start_time         DATETIME        DEFAULT NULL            COMMENT '会议开始时间',
    end_time           DATETIME        DEFAULT NULL            COMMENT '会议结束时间',
    video_path         VARCHAR(500)    DEFAULT NULL            COMMENT '录制视频文件相对路径',
    audio_path         VARCHAR(500)    DEFAULT NULL            COMMENT '抽取出的音频文件相对路径',
    summary_text       MEDIUMTEXT      DEFAULT NULL            COMMENT '会议纪要正文（Whisper 转写 + 整理）',
    summary_file_path  VARCHAR(500)    DEFAULT NULL            COMMENT '纪要导出文件路径（.txt/.md/.docx）',
    created_at         DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录创建时间',
    PRIMARY KEY (id),
    KEY idx_meetings_user_created (user_id, created_at),
    KEY idx_meetings_start_time (start_time),
    CONSTRAINT fk_meetings_user
        FOREIGN KEY (user_id) REFERENCES users (id)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_general_ci COMMENT = '会议记录与纪要表';

-- -------------------------------------------------------------
-- 测试数据
-- -------------------------------------------------------------
INSERT INTO users (username, password, contact, user_type, vip_start_time, vip_end_time)
VALUES ('admin', '123456', 'admin@echo.local', 'ADMIN',
        '2026-12-11 00:00:00', '2099-12-31 23:59:59')
ON DUPLICATE KEY UPDATE contact      = VALUES(contact),
                        user_type    = VALUES(user_type),
                        vip_end_time = VALUES(vip_end_time);

-- 校验
SELECT id, username, user_type, vip_start_time, vip_end_time, created_at
FROM users
WHERE username = 'admin';
