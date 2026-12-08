package com.myzhgjb.ticket.domain;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * 跨时区 SLA 时钟。
 *
 * <p>客服团队只在 Asia/Shanghai 的 09:00–18:00 值班，客户可能在洛杉矶或伦敦。
 * 因此 SLA 的"已消耗时长"只能累计客服在线时段——否则一个周五晚上提交的工单，
 * 到周一早上就已经"超时"了，这不公平也没有意义。</p>
 */
public final class SlaClock {

    private SlaClock() {
    }

    /**
     * 计算 [from, to] 之间落在值班窗口内的秒数。
     * 窗口按 zone 的本地日历逐日展开，跨天也能正确处理。
     */
    public static long businessSeconds(Instant from, Instant to, ZoneId zone,
                                       LocalTime open, LocalTime close) {
        if (from == null || to == null || !to.isAfter(from)) {
            return 0;
        }
        ZonedDateTime start = from.atZone(zone);
        ZonedDateTime end = to.atZone(zone);
        long total = 0;
        LocalDate day = start.toLocalDate();
        LocalDate lastDay = end.toLocalDate();
        while (!day.isAfter(lastDay)) {
            if (day.getDayOfWeek().getValue() <= 5) {
                Instant windowOpen = day.atTime(open).atZone(zone).toInstant();
                Instant windowClose = day.atTime(close).atZone(zone).toInstant();
                Instant s = start.toInstant().isAfter(windowOpen) ? start.toInstant() : windowOpen;
                Instant e = end.toInstant().isBefore(windowClose) ? end.toInstant() : windowClose;
                if (e.isAfter(s)) {
                    total += Duration.between(s, e).getSeconds();
                }
            }
            day = day.plusDays(1);
        }
        return total;
    }

    /** 客户本地时间展示（只用于说明，不参与计时） */
    public static String localTimeOf(Instant instant, ZoneId customerZone) {
        if (instant == null) {
            return "—";
        }
        ZonedDateTime z = instant.atZone(customerZone);
        return z.toLocalDate() + " " + z.toLocalTime().withNano(0)
                + " (" + z.getOffset() + ")";
    }

    /** 两个时区相对支撑时区的偏移差，例如"客户比客服晚 15 小时" */
    public static String zoneOffsetNote(ZoneId supportZone, ZoneId customerZone, Instant at) {
        int supportOffset = at.atZone(supportZone).getOffset().getTotalSeconds() / 3600;
        int customerOffset = at.atZone(customerZone).getOffset().getTotalSeconds() / 3600;
        int diff = customerOffset - supportOffset;
        if (diff == 0) {
            return "与客服同时区";
        }
        return "客户时间比客服" + (diff > 0 ? "早 " : "晚 ") + Math.abs(diff) + " 小时";
    }
}
