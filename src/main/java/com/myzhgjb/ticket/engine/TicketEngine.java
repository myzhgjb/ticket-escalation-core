package com.myzhgjb.ticket.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.myzhgjb.ticket.approval.ApprovalGate;
import com.myzhgjb.ticket.approval.PendingApproval;
import com.myzhgjb.ticket.audit.AuditService;
import com.myzhgjb.ticket.checkpoint.Checkpoint;
import com.myzhgjb.ticket.checkpoint.CheckpointStore;
import com.myzhgjb.ticket.domain.SlaClock;
import com.myzhgjb.ticket.domain.SlaPolicy;
import com.myzhgjb.ticket.domain.Ticket;
import com.myzhgjb.ticket.domain.TicketEvent;
import com.myzhgjb.ticket.idempotency.IdempotencyService;
import com.myzhgjb.ticket.statemachine.TicketState;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工单编排引擎。
 *
 * <p>每一步的顺序固定为：执行业务动作 → 变更状态 → 写检查点 → 记审计。
 * 自动升级与通知拆开：先算等级，再按"工单 + 等级"幂等发通知，
 * 保证同一张工单的同一级别只会通知一次。</p>
 */
@Service
public class TicketEngine {

    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();

    private final CheckpointStore checkpointStore;
    private final IdempotencyService idempotency;
    private final ApprovalGate approvalGate;
    private final AuditService audit;

    private final ZoneId supportZone;
    private final LocalTime open;
    private final LocalTime close;
    private final long autoCloseHours;

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public TicketEngine(CheckpointStore checkpointStore,
                        IdempotencyService idempotency,
                        ApprovalGate approvalGate,
                        AuditService audit,
                        @Value("${agent.support-zone:Asia/Shanghai}") String supportZone,
                        @Value("${agent.support-open:09:00}") String open,
                        @Value("${agent.support-close:18:00}") String close,
                        @Value("${agent.customer-wait-close-hours:72}") long autoCloseHours) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.approvalGate = approvalGate;
        this.audit = audit;
        this.supportZone = ZoneId.of(supportZone);
        this.open = LocalTime.parse(open);
        this.close = LocalTime.parse(close);
        this.autoCloseHours = autoCloseHours;
    }

    /** 启动时扫描未完结 run，把上下文捞回内存 */
    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                Ticket t = mapper.readValue(last.get().payload(), Ticket.class);
                if (!t.getState().isTerminal()) {
                    tickets.putIfAbsent(t.getId(), t);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 创建

    public Ticket createTicket(String subject, String customer, String customerZone,
                               boolean vip, String priority, String category) {
        return createTicketAt(subject, customer, customerZone, vip, priority, category, Instant.now());
    }

    /** 指定创建时间：测试里用来构造可控的 SLA 场景 */
    public Ticket createTicketAt(String subject, String customer, String customerZone,
                                 boolean vip, String priority, String category, Instant createdAt) {
        String id = "TK-" + createdAt.toEpochMilli() % 1_000_000
                + "-" + (int) (Math.random() * 900 + 100);
        Ticket t = new Ticket(id, subject, customer, customerZone, vip,
                SlaPolicy.Priority.of(priority).name(), category);
        t.setCreatedAt(createdAt);
        t.setLastCustomerActivity(createdAt);
        t.setGroup(routeGroup(t.getPriority(), vip));
        t.addEvent("created", "客户", "工单创建：" + subject,
                SlaClock.zoneOffsetNote(supportZone, ZoneId.of(safeZone(customerZone)), createdAt), createdAt);
        tickets.put(id, t);
        checkpoint(t, "create");
        audit.record(id, "create", "system", "create_ticket",
                "创建工单「" + subject + "」，优先级 " + t.getPriority() + "，SLA "
                        + t.targetSeconds() / 60 + " 分钟（客服在线时段）", 0, "ok");
        return t;
    }

    private String routeGroup(String priority, boolean vip) {
        if (vip) {
            return "VIP 客户成功组";
        }
        return switch (SlaPolicy.Priority.of(priority)) {
            case P1, P2 -> "技术支持组";
            case P3 -> "客户成功组";
            case P4 -> "一线服务台";
        };
    }

    // ------------------------------------------------------------ 推进

    public Ticket advance(String id) {
        return advanceAt(id, Instant.now(), null);
    }

    /**
     * 自动推进到"需要人处理"的位置：完成分诊与开工，然后评估一次升级。
     * crashAfter 不为空时，写完第 N 个检查点后模拟进程被 kill -9。
     */
    public Ticket advanceAt(String id, Instant now, Integer crashAfter) {
        Ticket t = require(id);
        synchronized (t) {
            int steps = 0;
            while (true) {
                TicketState s = t.getState();
                if (s == TicketState.NEW) {
                    triage(t, now);
                } else if (s == TicketState.TRIAGED) {
                    beginWork(t, now);
                } else if (s == TicketState.IN_PROGRESS || s == TicketState.ESCALATED
                        || s == TicketState.WAITING_CUSTOMER) {
                    evaluateEscalation(t, now);
                    return t;
                } else {
                    return t;
                }
                steps++;
                if (crashAfter != null && steps >= crashAfter) {
                    throw new CrashSimulatedException(
                            "模拟进程被强杀：第 " + steps + " 个检查点后，已写入 "
                                    + checkpointStore.count(runId(t)) + " 条");
                }
            }
        }
    }

    private void triage(Ticket t, Instant now) {
        long t0 = System.currentTimeMillis();
        t.moveTo(TicketState.TRIAGED);
        t.setAssignee(pickAssignee(t));
        t.addEvent("triaged", "系统", "分诊完成，责任组：" + t.getGroup() + "，负责人：" + t.getAssignee(), null, now);
        checkpoint(t, "triage");
        audit.record(t.getId(), "triage", "agent", "triage",
                "分诊到 " + t.getGroup() + " / " + t.getAssignee(), System.currentTimeMillis() - t0, "ok");
    }

    private void beginWork(Ticket t, Instant now) {
        long t0 = System.currentTimeMillis();
        t.moveTo(TicketState.IN_PROGRESS);
        // SLA 从客户提交那一刻开始算：工单在队列里排队的时间同样消耗承诺时长
        t.setSegmentStart(t.getCreatedAt());
        t.setWaitingSince(null);
        t.addEvent("started", "客服", "开始处理，SLA 计时启动（仅计客服在线时段）", null, now);
        checkpoint(t, "start_work");
        audit.record(t.getId(), "start_work", "agent", "start_clock",
                "客服在线时钟启动，目标 " + t.targetSeconds() / 60 + " 分钟",
                System.currentTimeMillis() - t0, "ok");
    }

    /**
     * 升级判定：三个来源取最高等级。
     * L1 超时提醒 / L2 多轮未解决或 VIP 接近超时 / L3 VIP 已超时。
     */
    private void evaluateEscalation(Ticket t, Instant now) {
        long consumed = t.consumedSeconds(now, supportZone, open, close);
        long target = t.targetSeconds();
        int level = 0;
        List<String> reasons = new ArrayList<>();

        if (consumed >= target) {
            level = 1;
            reasons.add("SLA 已超时");
        }
        if (t.getReplyRounds() >= 3 && consumed * 2 >= target) {
            level = Math.max(level, 2);
            reasons.add("已 " + t.getReplyRounds() + " 轮未解决");
        }
        if (t.isVip() && consumed * 100 >= target * 60) {
            level = Math.max(level, 2);
            reasons.add("VIP 客户消耗已达 60%");
        }
        if (t.isVip() && consumed >= target) {
            level = Math.max(level, 3);
            reasons.add("VIP 客户已超时");
        }

        if (level > t.getEscalationLevel()) {
            long t0 = System.currentTimeMillis();
            t.setEscalationLevel(level);
            t.addEvent("escalate", "系统", "自动升级到 L" + level + "：" + String.join("；", reasons), null, now);
            checkpoint(t, "escalate_L" + level);
            audit.record(t.getId(), "escalate", "agent", "auto_escalate",
                    "升级至 L" + level + "（" + String.join("；", reasons) + "）",
                    System.currentTimeMillis() - t0, "ok");
        }

        if (level >= 1 && t.getState() == TicketState.IN_PROGRESS) {
            t.moveTo(TicketState.ESCALATED);
            checkpoint(t, "state_escalated");
        }

        // 逐级补发通知：同一级别只发一次，重放时命中幂等账本直接跳过
        for (int l = 1; l <= level; l++) {
            if (!t.getNotifiedLevels().contains(l)) {
                notifyLevel(t, l, now);
            }
        }
    }

    /**
     * 发升级通知。幂等键 = 工单号 + 级别（内容指纹带优先级与客户），
     * 重复扫描同一张工单不会重复发短信。
     */
    private void notifyLevel(Ticket t, int level, Instant now) {
        String key = idempotency.key("notify:" + t.getId() + ":L" + level,
                t.getPriority() + "#" + t.getCustomer());
        String result = idempotency.execute(key,
                () -> "SMS-L" + level + "-" + t.getId(),
                x -> x, x -> x);
        t.getNotifiedLevels().add(level);
        t.addEvent("notify", "系统",
                "升级通知 L" + level + " 已发送（幂等键 " + key.substring(0, 8) + "…，回执 " + result + "）", null, now);
        checkpoint(t, "notify_L" + level);
        audit.record(t.getId(), "notify", "agent", "notify_level",
                "发送 L" + level + " 升级通知，幂等键 " + key, 0, "ok");
    }

    // ------------------------------------------------------------ 人工动作

    /** 等待客户补充信息：暂停 SLA 计时 */
    public Ticket markWaiting(String id, String reason, Instant now) {
        Ticket t = require(id);
        synchronized (t) {
            t.moveTo(TicketState.WAITING_CUSTOMER);
            t.pauseClock(now, supportZone, open, close);
            t.setWaitingSince(now);
            t.addEvent("waiting", "客服", "转等待客户：" + (reason == null ? "需补充信息" : reason),
                    "客户本地 " + SlaClock.localTimeOf(now, ZoneId.of(safeZone(t.getCustomerZone()))), now);
            checkpoint(t, "wait_customer");
            audit.record(id, "wait_customer", "客服", "pause_clock",
                    "SLA 暂停，等待客户回复", 0, "pending");
            return t;
        }
    }

    /** 客户回复：恢复计时并从等待回到处理中 */
    public Ticket customerReply(String id, String message, Instant now) {
        Ticket t = require(id);
        synchronized (t) {
            TicketState from = t.getState();
            if (from != TicketState.WAITING_CUSTOMER && from != TicketState.ESCALATED
                    && from != TicketState.IN_PROGRESS) {
                throw new IllegalStateException("当前状态不允许客户回复: " + from);
            }
            t.moveTo(TicketState.IN_PROGRESS);
            t.startClock(now);
            t.setReplyRounds(t.getReplyRounds() + 1);
            t.setLastCustomerActivity(now);
            t.addEvent("customer_reply", "客户", "客户回复第 " + t.getReplyRounds() + " 轮：" + truncate(message),
                    "客户本地时间 " + SlaClock.localTimeOf(now, ZoneId.of(safeZone(t.getCustomerZone()))), now);
            checkpoint(t, "customer_reply");
            audit.record(id, "customer_reply", "客户", "resume_clock",
                    "客户回复，SLA 恢复计时（第 " + t.getReplyRounds() + " 轮）", 0, "ok");
            return t;
        }
    }

    public Ticket resolve(String id, String resolution, String operator, Instant now) {
        Ticket t = require(id);
        synchronized (t) {
            t.pauseClock(now, supportZone, open, close);
            t.moveTo(TicketState.RESOLVED);
            t.setResolution(resolution == null || resolution.isBlank() ? "已提供解决方案" : resolution);
            t.setResolvedAt(now);
            t.setAwaitingApproval(false);
            t.addEvent("resolved", operator == null ? "客服" : operator,
                    "工单解决：" + t.getResolution(), null, now);
            checkpoint(t, "resolve");
            audit.record(id, "resolve", operator == null ? "客服" : operator, "resolve",
                    "解决工单，累计消耗 " + t.getAccumulatedSeconds() / 60 + " 分钟（SLA "
                            + t.targetSeconds() / 60 + " 分钟）", 0, "ok");
            return t;
        }
    }

    public Ticket close(String id, String reason, String operator, Instant now) {
        Ticket t = require(id);
        synchronized (t) {
            t.moveTo(TicketState.CLOSED);
            t.setClosedAt(now);
            t.setCloseReason(reason == null ? "客户确认解决" : reason);
            t.addEvent("closed", operator == null ? "系统" : operator, "关单：" + t.getCloseReason(), null, now);
            checkpoint(t, "close");
            audit.record(id, "close", operator == null ? "system" : operator, "close",
                    t.getCloseReason(), 0, "ok");
            return t;
        }
    }

    /** 客户长时间不回复：自动关单（这是长任务里最常见的"悬挂"出口） */
    public Map<String, Object> scan(Instant now) {
        List<String> closedIds = new ArrayList<>();
        int checked = 0;
        for (Ticket t : tickets.values()) {
            synchronized (t) {
                checked++;
                if (t.getState() == TicketState.WAITING_CUSTOMER && t.getWaitingSince() != null
                        && Duration.between(t.getWaitingSince(), now).toHours() >= autoCloseHours) {
                    t.moveTo(TicketState.CLOSED);
                    t.setClosedAt(now);
                    t.setCloseReason("客户 " + autoCloseHours + " 小时未回复，系统自动关单");
                    t.addEvent("auto_close", "系统",
                            "等待客户超过 " + autoCloseHours + " 小时，自动关单", null, now);
                    checkpoint(t, "auto_close");
                    audit.record(t.getId(), "auto_close", "system", "auto_close",
                            "客户超时未回复，自动关单", 0, "timeout");
                    closedIds.add(t.getId());
                } else if (t.getState() == TicketState.IN_PROGRESS || t.getState() == TicketState.ESCALATED) {
                    evaluateEscalation(t, now);
                }
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("checked", checked);
        r.put("autoClosed", closedIds);
        r.put("at", now.toString());
        return r;
    }

    // ------------------------------------------------------------ 赔付审批

    public PendingApproval requestCompensation(String id, long amountCents, String reason) {
        Ticket t = require(id);
        synchronized (t) {
            PendingApproval existing = approvalGate.findPendingOf(id, "compensation");
            if (existing != null) {
                return existing;
            }
            PendingApproval a = approvalGate.request(id, "compensation",
                    "工单 " + id + " 赔付 ¥" + String.format("%.2f", amountCents / 100.0)
                            + "（" + reason + "）", checkpointStore.count(runId(t)));
            t.setAwaitingApproval(true);
            t.addEvent("approval", "客服", "提交赔付审批 " + a.getApprovalId()
                    + "：¥" + String.format("%.2f", amountCents / 100.0), null, Instant.now());
            checkpoint(t, "approval_pending");
            audit.record(id, "approval", "客服", "request_compensation",
                    "提交赔付审批，金额 ¥" + String.format("%.2f", amountCents / 100.0), 0, "pending");
            return a;
        }
    }

    public Map<String, Object> approve(String approvalId, String operator, String comment) {
        PendingApproval a = approvalGate.get(approvalId);
        if (!a.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        Ticket t = require(a.getSubjectId());
        synchronized (t) {
            a.decide(PendingApproval.Decision.APPROVED, operator, comment);
            // 赔付入账也是外部副作用，用审批号做幂等键，重复点击不会重复打款
            String creditKey = idempotency.key("credit:" + a.getApprovalId(), a.getSummary());
            String creditNo = idempotency.execute(creditKey,
                    () -> "CR-" + a.getApprovalId().substring(3),
                    x -> x, x -> x);
            t.setAwaitingApproval(false);
            t.addEvent("approval", operator, "赔付审批通过，入账单号 " + creditNo
                    + (comment == null ? "" : "（" + comment + "）"), null, Instant.now());
            checkpoint(t, "compensation_approved");
            audit.record(t.getId(), "approval", operator, "approve_compensation",
                    "赔付通过，入账单 " + creditNo, 0, "ok");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("approval", a.toView());
            m.put("creditNo", creditNo);
            m.put("ticket", view(t, Instant.now()));
            return m;
        }
    }

    public Map<String, Object> reject(String approvalId, String operator, String comment) {
        PendingApproval a = approvalGate.get(approvalId);
        if (!a.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        Ticket t = require(a.getSubjectId());
        synchronized (t) {
            a.decide(PendingApproval.Decision.REJECTED, operator, comment);
            t.setAwaitingApproval(false);
            t.addEvent("approval", operator, "赔付审批驳回：" + (comment == null ? "未说明原因" : comment),
                    null, Instant.now());
            checkpoint(t, "compensation_rejected");
            audit.record(t.getId(), "approval", operator, "reject_compensation",
                    "赔付驳回", 0, "rejected");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("approval", a.toView());
            m.put("ticket", view(t, Instant.now()));
            return m;
        }
    }

    // ------------------------------------------------------------ 崩溃 / 恢复

    public Map<String, Object> simulateCrash(String id, int afterSteps) {
        Ticket t = require(id);
        int before = checkpointStore.count(runId(t));
        try {
            advanceAt(id, Instant.now(), afterSteps);
        } catch (CrashSimulatedException e) {
            tickets.remove(id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("crashed", true);
            m.put("message", e.getMessage());
            m.put("checkpointSeqBefore", before);
            m.put("checkpointSeqAfter", checkpointStore.count(runId(t)));
            m.put("memoryPurged", true);
            return m;
        }
        return Map.of("crashed", false, "reason", "未触发崩溃（步数小于剩余流程步数）");
    }

    public Ticket resume(String id) {
        Ticket t = tickets.get(id);
        if (t == null) {
            t = loadFromDisk(id);
            tickets.put(id, t);
            audit.record(id, "recover", "system", "load_checkpoint",
                    "内存上下文丢失，已从检查点重建（第 " + checkpointStore.count(runId(t)) + " 条）", 0, "ok");
        }
        return advanceAt(id, Instant.now(), null);
    }

    private Ticket loadFromDisk(String id) {
        Optional<Checkpoint> last = checkpointStore.loadLatest("RUN-" + id);
        if (last.isEmpty()) {
            throw new IllegalArgumentException("找不到该工单的检查点: " + id);
        }
        try {
            return mapper.readValue(last.get().payload(), Ticket.class);
        } catch (Exception e) {
            throw new IllegalStateException("检查点解析失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ 查询

    public Ticket require(String id) {
        Ticket t = tickets.get(id);
        if (t == null) {
            throw new IllegalArgumentException("工单不存在: " + id);
        }
        return t;
    }

    public List<Ticket> list() {
        return tickets.values().stream()
                .sorted(Comparator.comparing(Ticket::getCreatedAt).reversed())
                .toList();
    }

    public Map<String, Object> view(Ticket t, Instant now) {
        return t.toView(now, supportZone, open, close, autoCloseHours);
    }

    public List<Map<String, Object>> views(Instant now) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Ticket t : list()) {
            list.add(view(t, now));
        }
        return list;
    }

    public Map<String, Object> dashboard() {
        Instant now = Instant.now();
        long total = tickets.size();
        long waiting = tickets.values().stream()
                .filter(t -> t.getState() == TicketState.WAITING_CUSTOMER).count();
        long escalated = tickets.values().stream()
                .filter(t -> t.getState() == TicketState.ESCALATED).count();
        long openCount = tickets.values().stream().filter(t -> t.getState().isOpen()).count();
        long overdue = tickets.values().stream()
                .filter(t -> t.getState().isOpen()
                        && t.consumedSeconds(now, supportZone, open, close) >= t.targetSeconds())
                .count();
        long resolvedToday = tickets.values().stream()
                .filter(t -> t.getResolvedAt() != null
                        && t.getResolvedAt().atZone(supportZone).toLocalDate()
                        .equals(now.atZone(supportZone).toLocalDate()))
                .count();
        long resolved = tickets.values().stream()
                .filter(t -> t.getResolvedAt() != null).count();
        long withinSla = tickets.values().stream()
                .filter(t -> t.getResolvedAt() != null && t.getAccumulatedSeconds() <= t.targetSeconds())
                .count();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalTickets", total);
        m.put("openTickets", openCount);
        m.put("waitingCustomer", waiting);
        m.put("escalated", escalated);
        m.put("overdue", overdue);
        m.put("resolvedToday", resolvedToday);
        m.put("resolved", resolved);
        m.put("slaCompliancePct", resolved == 0 ? 100 : Math.round(withinSla * 1000.0 / resolved) / 10.0);
        m.put("pendingApprovals", approvalGate.listPending().size());
        m.put("notificationsSent", audit.viewEvents(null).stream()
                .filter(e -> "notify_level".equals(e.get("action"))).count());
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        m.put("events", audit.viewEvents(null));
        m.put("slaPolicy", SlaPolicy.table());
        return m;
    }

    public List<Map<String, Object>> checkpointsOf(String id) {
        return checkpointStore.loadAll("RUN-" + id).stream().map(cp -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", cp.seq());
            m.put("step", cp.step());
            m.put("state", cp.state());
            m.put("createdAt", cp.createdAt());
            return m;
        }).toList();
    }

    public void resetAll() {
        for (Ticket t : tickets.values()) {
            checkpointStore.clear(runId(t));
        }
        tickets.clear();
        audit.reset();
    }

    // ------------------------------------------------------------ 内部

    private void checkpoint(Ticket t, String step) {
        long seq = checkpointStore.count(runId(t)) + 1;
        try {
            checkpointStore.append(runId(t), seq, step, t.getState().name(),
                    mapper.writeValueAsString(t));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("工单序列化失败", e);
        }
    }

    private String runId(Ticket t) {
        return "RUN-" + t.getId();
    }

    private String pickAssignee(Ticket t) {
        String[] names = {"陈果", "林一", "王悦", "赵敏", "周航"};
        int idx = Math.abs(t.getId().hashCode()) % names.length;
        return names[idx];
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    private static String safeZone(String zone) {
        try {
            return ZoneId.of(zone).getId();
        } catch (RuntimeException e) {
            return "Asia/Shanghai";
        }
    }
}
