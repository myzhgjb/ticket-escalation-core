package com.myzhgjb.ticket;

import com.myzhgjb.ticket.approval.ApprovalGate;
import com.myzhgjb.ticket.approval.PendingApproval;
import com.myzhgjb.ticket.audit.AuditService;
import com.myzhgjb.ticket.checkpoint.Checkpoint;
import com.myzhgjb.ticket.domain.Ticket;
import com.myzhgjb.ticket.engine.TicketEngine;
import com.myzhgjb.ticket.idempotency.IdempotencyService;
import com.myzhgjb.ticket.statemachine.TicketState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 长任务核心行为：升级、幂等通知、暂停计时、崩溃恢复、审批门禁。 */
class TicketFlowTest {

    /** 周一 09:00（上海）的固定时刻，方便构造确定的 SLA 场景 */
    private static final Instant T0 = Instant.parse("2026-01-05T01:00:00Z");

    private Fixture f;

    @BeforeEach
    void setUp() {
        f = new Fixture();
    }

    @AfterEach
    void tearDown() {
        f.cleanup();
    }

    private Ticket newTicket(String priority, boolean vip) {
        return f.engine.createTicketAt("支付接口超时", "星环科技",
                "America/Los_Angeles", vip, priority, "线上故障", T0);
    }

    @Test
    @DisplayName("推进到处理中：状态与检查点齐全，序号无缺口")
    void advanceCreatesCheckpoints() {
        Ticket t = newTicket("P3", false);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(10)), null);

        Ticket cur = f.engine.require(t.getId());
        assertEquals(TicketState.IN_PROGRESS, cur.getState());
        assertNotNull(cur.getAssignee());
        List<Checkpoint> cps = f.checkpoints(t.getId());
        assertEquals(3, cps.size(), "create / triage / start_work 三条检查点");
        assertEquals(1, cps.get(0).seq());
        assertEquals(0, f.store.firstGap("RUN-" + t.getId()));
    }

    @Test
    @DisplayName("P1 超时自动升级到 L1 并进入已升级态")
    void overdueEscalates() {
        Ticket t = newTicket("P1", false);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(70)), null);

        Ticket cur = f.engine.require(t.getId());
        assertEquals(TicketState.ESCALATED, cur.getState());
        assertEquals(1, cur.getEscalationLevel());
        assertTrue(cur.getNotifiedLevels().contains(1));
    }

    @Test
    @DisplayName("同一工单同一级别只通知一次（重复扫描不重复发短信）")
    void escalationNotificationIsIdempotent() {
        Ticket t = newTicket("P1", false);
        // 同一天内反复扫描三次，每次都超过 SLA
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(90)), null);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(120)), null);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(180)), null);

        long sends = f.audit.viewEvents(t.getId()).stream()
                .filter(e -> "notify_level".equals(e.get("action"))).count();
        assertEquals(1L, sends, "L1 通知只应发送一次");
        assertEquals(1, f.engine.require(t.getId()).getNotifiedLevels().size());
    }

    @Test
    @DisplayName("VIP 客户超时升级到 L3，逐级各通知一次")
    void vipEscalatesToLevel3() {
        Ticket t = newTicket("P1", true);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(70)), null);

        Ticket cur = f.engine.require(t.getId());
        assertEquals(3, cur.getEscalationLevel());
        assertEquals(List.of(1, 2, 3), cur.getNotifiedLevels());
    }

    @Test
    @DisplayName("多轮未解决（≥3 轮且消耗过半）触发 L2")
    void multiRoundTriggersLevel2() {
        Ticket t = newTicket("P3", false);
        t.setReplyRounds(3);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(300)), null);

        Ticket cur = f.engine.require(t.getId());
        assertEquals(2, cur.getEscalationLevel());
        assertTrue(cur.getNotifiedLevels().containsAll(List.of(1, 2)));
    }

    @Test
    @DisplayName("等待客户时计时暂停，客户回复后继续累计")
    void clockPausesAndResumes() {
        Ticket t = newTicket("P2", false);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(60)), null);
        f.engine.markWaiting(t.getId(), "等客户补日志", T0.plus(Duration.ofMinutes(60)));

        long frozen = f.engine.require(t.getId())
                .consumedSeconds(T0.plus(Duration.ofHours(5)), java.time.ZoneId.of("Asia/Shanghai"),
                        java.time.LocalTime.of(9, 0), java.time.LocalTime.of(18, 0));

        f.engine.customerReply(t.getId(), "日志已上传", T0.plus(Duration.ofHours(5)));
        long resumed = f.engine.require(t.getId())
                .consumedSeconds(T0.plus(Duration.ofHours(5)), java.time.ZoneId.of("Asia/Shanghai"),
                        java.time.LocalTime.of(9, 0), java.time.LocalTime.of(18, 0));

        assertEquals(60 * 60, frozen, "等待期间不应继续计时");
        assertEquals(60 * 60, resumed, "刚回复时累计值应与暂停时一致");
        assertEquals(TicketState.IN_PROGRESS, f.engine.require(t.getId()).getState());
    }

    @Test
    @DisplayName("客户 72 小时未回复自动关单")
    void autoCloseAfterCustomerTimeout() {
        Ticket t = newTicket("P3", false);
        f.engine.advanceAt(t.getId(), T0, null);
        f.engine.markWaiting(t.getId(), "等客户确认", T0);

        f.engine.scan(T0.plus(Duration.ofHours(7)));
        assertEquals(TicketState.WAITING_CUSTOMER, f.engine.require(t.getId()).getState(),
                "未到 72 小时不能关单");

        Map<String, Object> r = f.engine.scan(T0.plus(Duration.ofHours(73)));
        assertEquals(List.of(t.getId()), r.get("autoClosed"));
        Ticket closed = f.engine.require(t.getId());
        assertEquals(TicketState.CLOSED, closed.getState());
        assertTrue(closed.getCloseReason().contains("自动关单"));
    }

    @Test
    @DisplayName("崩溃后内存丢弃，从检查点恢复不重复建单")
    void crashAndResume() {
        // 用真实当前时间创建：崩溃/恢复都发生在同一在线时段内
        Ticket t = f.engine.createTicket("支付接口超时", "星环科技",
                "America/Los_Angeles", false, "P2", "线上故障");
        Map<String, Object> crash = f.engine.simulateCrash(t.getId(), 2);

        assertEquals(Boolean.TRUE, crash.get("crashed"));
        assertEquals(Boolean.TRUE, crash.get("memoryPurged"));
        assertThrows(IllegalArgumentException.class, () -> f.engine.require(t.getId()));

        int before = f.store.count("RUN-" + t.getId());
        assertEquals(3, before, "create + triage + start_work");

        f.engine.resume(t.getId());
        assertEquals(TicketState.IN_PROGRESS, f.engine.require(t.getId()).getState());
        assertEquals(1, countTickets(), "恢复不应产生第二张工单");
        assertTrue(f.store.count("RUN-" + t.getId()) >= before, "恢复只能追加检查点，不能回退");
    }

    @Test
    @DisplayName("检查点半行损坏时跳过坏行，仍能恢复")
    void corruptedCheckpointSkipped() throws Exception {
        Ticket t = newTicket("P3", false);
        f.engine.advanceAt(t.getId(), T0, null);
        int before = f.checkpoints(t.getId()).size();

        Path file = f.store.getBaseDir().resolve("RUN-" + t.getId() + ".jsonl");
        Files.writeString(file, "{\"runId\":\"RUN-" + t.getId() + "\",\"seq\":99",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertEquals(before, f.checkpoints(t.getId()).size());
        assertTrue(f.store.loadLatest("RUN-" + t.getId()).isPresent());
    }

    @Test
    @DisplayName("赔付审批：通过后打款一次，重复审批被拒绝")
    void compensationApprovalGate() {
        Ticket t = newTicket("P1", true);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(90)), null);

        PendingApproval a = f.engine.requestCompensation(t.getId(), 50000, "超时补偿");
        assertTrue(a.isPending());
        assertTrue(f.engine.require(t.getId()).isAwaitingApproval());

        Map<String, Object> r = f.engine.approve(a.getApprovalId(), "客服主管", "同意");
        assertNotNull(r.get("creditNo"));
        assertFalse(f.engine.require(t.getId()).isAwaitingApproval());
        assertThrows(IllegalStateException.class,
                () -> f.engine.approve(a.getApprovalId(), "客服主管", "再点一次"));
    }

    @Test
    @DisplayName("审批队列持久化：重启后待审批不会丢")
    void approvalQueueSurvivesRestart() {
        Ticket t = newTicket("P1", true);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(90)), null);
        PendingApproval a = f.engine.requestCompensation(t.getId(), 20000, "VIP 补偿");

        ApprovalGate restarted = new ApprovalGate(30, f.dataDir.toString());
        restarted.load();
        assertEquals(1, restarted.listPending().size());
        assertEquals(a.getApprovalId(), restarted.listPending().get(0).getApprovalId());
    }

    @Test
    @DisplayName("重启后扫描检查点恢复未完结工单，终态工单不加载")
    void recoverUnfinishedAfterRestart() {
        Ticket open = newTicket("P2", false);
        f.engine.advanceAt(open.getId(), T0, null);

        Ticket done = f.engine.createTicketAt("旧单", "和合医疗", "Asia/Shanghai",
                false, "P3", "账单", T0);
        f.engine.advanceAt(done.getId(), T0, null);
        f.engine.resolve(done.getId(), "已处理", "客服", T0);
        f.engine.close(done.getId(), "客户确认", "客服", T0);

        TicketEngine restarted = new TicketEngine(f.store,
                new IdempotencyService(f.dataDir.toString()),
                new ApprovalGate(30, f.dataDir.toString()),
                new AuditService(f.dataDir.toString()),
                "Asia/Shanghai", "09:00", "18:00", 72);
        restarted.recoverUnfinished();

        assertNotNull(restarted.require(open.getId()));
        assertThrows(IllegalArgumentException.class, () -> restarted.require(done.getId()));
    }

    @Test
    @DisplayName("审计日志重启后可重新加载")
    void auditReloads() {
        Ticket t = newTicket("P1", false);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(90)), null);

        AuditService reloaded = new AuditService(f.dataDir.toString());
        assertFalse(reloaded.viewEvents(t.getId()).isEmpty());
        assertTrue(reloaded.count() >= 4);
    }

    @Test
    @DisplayName("时间线记录客户时区换算说明")
    void timelineHasTimezoneNote() {
        Ticket t = newTicket("P2", false);
        Map<String, Object> view = f.engine.view(t, T0);
        assertEquals("America/Los_Angeles", view.get("customerZone"));
        assertTrue(String.valueOf(view.get("customerZoneNote")).contains("晚"));
        assertTrue(String.valueOf(view.get("customerLocalTime")).contains("-08:00")
                || String.valueOf(view.get("customerLocalTime")).contains("-07:00"));
    }

    @Test
    @DisplayName("看板统计覆盖待响应 / 超时 / 今日解决")
    void dashboardFields() {
        Ticket t = newTicket("P1", false);
        f.engine.advanceAt(t.getId(), T0.plus(Duration.ofMinutes(90)), null);

        Map<String, Object> d = f.engine.dashboard();
        assertEquals(1L, ((Number) d.get("totalTickets")).longValue());
        assertEquals(1L, ((Number) d.get("escalated")).longValue());
        assertEquals(1L, ((Number) d.get("overdue")).longValue());
        assertNotNull(d.get("slaCompliancePct"));
        assertTrue(d.containsKey("slaPolicy"));
    }

    @Test
    @DisplayName("工单不存在时给出明确业务异常")
    void missingTicketRejected() {
        assertThrows(IllegalArgumentException.class, () -> f.engine.require("TK-NOT-EXIST"));
    }

    private int countTickets() {
        return f.engine.list().size();
    }
}
