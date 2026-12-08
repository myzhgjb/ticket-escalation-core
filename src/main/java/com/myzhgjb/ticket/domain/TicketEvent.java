package com.myzhgjb.ticket.domain;

/**
 * 工单时间线里的一条事件。type 用固定词表，前端按 type 上色。
 */
public record TicketEvent(String at, String type, String actor, String detail, String tzNote) {

    public static TicketEvent of(String type, String actor, String detail, String tzNote) {
        return new TicketEvent(java.time.Instant.now().toString(), type, actor, detail, tzNote);
    }
}
