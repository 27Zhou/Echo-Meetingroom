package com.meeting.service;

import com.meeting.model.Meeting;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 会议列表筛选工具（纯 Java，便于单元测试）。
 */
public final class MeetingFilter {

    private MeetingFilter() {
    }

    /**
     * 按「开始时间不早于 since」筛选会议。
     * <p>
     * 开始时间为空的记录用创建时间兜底；两者都为空时，在启用时间筛选的情况下视为不匹配。
     *
     * @param meetings 原列表，可为 null
     * @param since    起始时间（含）；null 表示不过滤
     */
    public static List<Meeting> filterSince(List<Meeting> meetings, LocalDateTime since) {
        if (meetings == null) {
            return new ArrayList<>();
        }
        if (since == null) {
            return new ArrayList<>(meetings);
        }
        List<Meeting> out = new ArrayList<>();
        for (Meeting m : meetings) {
            LocalDateTime t = m.getStartTime() != null ? m.getStartTime() : m.getCreatedAt();
            if (t != null && !t.isBefore(since)) {
                out.add(m);
            }
        }
        return out;
    }
}
