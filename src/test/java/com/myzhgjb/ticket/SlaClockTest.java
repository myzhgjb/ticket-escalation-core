package com.myzhgjb.ticket;

import com.myzhgjb.ticket.domain.SlaClock;
import com.myzhgjb.ticket.domain.SlaPolicy;
import com.myzhgjb.ticket.statemachine.TicketState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

/** 状态机与跨时区 SLA 时钟的纯单元测试。 */
class SlaClockTest {

    private static final ZoneId SH = ZoneId.of("Asia/Shanghai");
    private static final LocalTime OPEN = LocalTime.of(9, 0);
    private static final LocalTime CLOSE = LocalTime.of(18, 0);

    @Test
    @DisplayName("同一工作日内只累计值班时段的秒数")
    void countsOnlyBusinessWindow() {
        // 周一 08:00 → 20:00（上海），只有 09:00-18:00 算 9 小时
        Instant from = Instant.parse("2026-01-05T00:00:00Z");
        Instant to = Instant.parse("2026-01-05T12:00:00Z");
        assertEquals(9 * 3600, SlaClock.businessSeconds(from, to, SH, OPEN, CLOSE));
    }

    @Test
    @DisplayName("跨周末只累计工作日，周六周日整段跳过")
    void skipsWeekend() {
        // 周五 17:00 → 周一 10:00，只算周五 1h + 周一 1h
        Instant from = Instant.parse("2026-01-09T09:00:00Z");
        Instant to = Instant.parse("2026-01-12T02:00:00Z");
        assertEquals(2 * 3600, SlaClock.businessSeconds(from, to, SH, OPEN, CLOSE));
    }

    @Test
    @DisplayName("夜间提交的工单不会在非在线时段被算成超时")
    void nightSubmissionDoesNotBurnSla() {
        // 周一 22:00 → 周二 09:30，只有周二 30 分钟
        Instant from = Instant.parse("2026-01-05T14:00:00Z");
        Instant to = Instant.parse("2026-01-06T01:30:00Z");
        assertEquals(30 * 60, SlaClock.businessSeconds(from, to, SH, OPEN, CLOSE));
    }

    @Test
    @DisplayName("反序时间区间返回 0，不会出现负计时")
    void reverseRangeIsZero() {
        Instant from = Instant.parse("2026-01-05T05:00:00Z");
        Instant to = Instant.parse("2026-01-05T01:00:00Z");
        assertEquals(0, SlaClock.businessSeconds(from, to, SH, OPEN, CLOSE));
    }

    @Test
    @DisplayName("客户时区换算说明能正确指出时差方向")
    void timezoneNote() {
        Instant at = Instant.parse("2026-01-05T02:00:00Z");
        String la = SlaClock.zoneOffsetNote(SH, ZoneId.of("America/Los_Angeles"), at);
        assertTrue(la.contains("晚"), "洛杉矶应比上海晚，实际: " + la);
        String same = SlaClock.zoneOffsetNote(SH, SH, at);
        assertEquals("与客服同时区", same);
    }

    @Test
    @DisplayName("SLA 政策按优先级给出不同目标时长")
    void priorityTargets() {
        assertEquals(60, SlaPolicy.Priority.P1.getTargetMinutes());
        assertEquals(240, SlaPolicy.Priority.P2.getTargetMinutes());
        assertEquals(480, SlaPolicy.Priority.P3.getTargetMinutes());
        assertEquals(1440, SlaPolicy.Priority.P4.getTargetMinutes());
        assertEquals(SlaPolicy.Priority.P3, SlaPolicy.Priority.of("未知"));
    }

    @Test
    @DisplayName("非法状态跳步被拒绝：NEW 不能直接 RESOLVED")
    void illegalStateShortcutRejected() {
        assertFalse(TicketState.NEW.canTransitionTo(TicketState.RESOLVED));
        assertThrows(IllegalStateException.class,
                () -> TicketState.NEW.requireTransitionTo(TicketState.RESOLVED));
        assertThrows(IllegalStateException.class,
                () -> TicketState.CLOSED.requireTransitionTo(TicketState.IN_PROGRESS));
        assertTrue(TicketState.CLOSED.isTerminal());
    }

    @Test
    @DisplayName("合法链路：NEW → TRIAGED → IN_PROGRESS → WAITING_CUSTOMER → CLOSED")
    void legalPath() {
        TicketState s = TicketState.NEW;
        for (TicketState next : new TicketState[]{TicketState.TRIAGED, TicketState.IN_PROGRESS,
                TicketState.WAITING_CUSTOMER, TicketState.CLOSED}) {
            s = s.requireTransitionTo(next);
        }
        assertEquals(TicketState.CLOSED, s);
    }
}
