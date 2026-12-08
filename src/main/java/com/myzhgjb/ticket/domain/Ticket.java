package com.myzhgjb.ticket.domain;

import com.myzhgjb.ticket.statemachine.TicketState;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 客服工单。
 *
 * <p>SLA 计时拆成"已累计秒数 + 当前计时段起点"：
 * 等待客户时暂停（把当前段折算进累计值），客户回复后从新起点继续。
 * 这样暂停/恢复不会重复计时，也不会漏计。</p>
 */
public class Ticket {

    private String id;
    private String subject;
    private String customer;
    private String customerZone = "Asia/Shanghai";
    private boolean vip;
    private String priority = "P3";
    private String category = "产品咨询";
    private TicketState state = TicketState.NEW;
    private String assignee;
    private String group;

    private Instant createdAt = Instant.now();
    private long accumulatedSeconds;
    private Instant segmentStart;
    private Instant waitingSince;
    private Instant resolvedAt;
    private Instant closedAt;
    private Instant lastCustomerActivity = Instant.now();

    private int escalationLevel;
    private List<Integer> notifiedLevels = new ArrayList<>();
    private int replyRounds;
    private int reopenCount;
    private List<TicketEvent> timeline = new ArrayList<>();

    private String resolution;
    private String closeReason;

    /** 是否有赔付审批挂起：挂起期间工单不动、计时冻结，等待人工决策 */
    private boolean awaitingApproval;
    /** 已批准的赔付金额（分） */
    private long creditCents;

    public Ticket() {
    }

    public Ticket(String id, String subject, String customer, String customerZone,
                  boolean vip, String priority, String category) {
        this.id = id;
        this.subject = subject;
        this.customer = customer;
        this.customerZone = customerZone == null ? "Asia/Shanghai" : customerZone;
        this.vip = vip;
        this.priority = priority;
        this.category = category;
        this.createdAt = Instant.now();
        this.lastCustomerActivity = this.createdAt;
    }

    // ------------------------------------------------------------ 状态与时钟

    public void moveTo(TicketState next) {
        this.state = this.state.requireTransitionTo(next);
    }

    public void startClock(Instant now) {
        if (segmentStart == null) {
            segmentStart = now;
        }
        waitingSince = null;
    }

    /** 暂停计时（等待客户 / 已解决）：把当前段折算进累计值 */
    public void pauseClock(Instant now, ZoneId zone, LocalTime open, LocalTime close) {
        if (segmentStart != null) {
            accumulatedSeconds += SlaClock.businessSeconds(segmentStart, now, zone, open, close);
            segmentStart = null;
        }
    }

    public long consumedSeconds(Instant now, ZoneId zone, LocalTime open, LocalTime close) {
        long total = accumulatedSeconds;
        if (segmentStart != null) {
            total += SlaClock.businessSeconds(segmentStart, now, zone, open, close);
        }
        return total;
    }

    public long targetSeconds() {
        return SlaPolicy.Priority.of(priority).targetSeconds();
    }

    public void addEvent(String type, String actor, String detail, String tzNote, Instant at) {
        timeline.add(new TicketEvent(at.toString(), type, actor, detail, tzNote));
    }

    // ------------------------------------------------------------ 展示

    public Map<String, Object> toView(Instant now, ZoneId supportZone,
                                      LocalTime open, LocalTime close, long autoCloseHours) {
        long consumed = consumedSeconds(now, supportZone, open, close);
        long target = targetSeconds();
        double ratio = target == 0 ? 1.0 : (double) consumed / target;
        String color = ratio >= 1.0 ? "red" : (ratio >= 0.7 ? "amber" : "green");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("subject", subject);
        m.put("customer", customer);
        m.put("customerZone", customerZone);
        m.put("customerLocalTime", SlaClock.localTimeOf(createdAt, ZoneId.of(safeZone(customerZone))));
        m.put("customerZoneNote", SlaClock.zoneOffsetNote(supportZone, ZoneId.of(safeZone(customerZone)), now));
        m.put("vip", vip);
        m.put("priority", priority);
        m.put("priorityLabel", SlaPolicy.Priority.of(priority).getLabel());
        m.put("category", category);
        m.put("state", state.name());
        m.put("stateLabel", stateLabel(state));
        m.put("assignee", assignee);
        m.put("group", group);
        m.put("createdAt", createdAt == null ? null : createdAt.toString());
        m.put("consumedMinutes", consumed / 60);
        m.put("targetMinutes", target / 60);
        m.put("remainingMinutes", Math.max(0, (target - consumed) / 60));
        m.put("slaRatio", Math.round(ratio * 1000) / 1000.0);
        m.put("slaPercent", Math.min(100, (int) Math.round(ratio * 100)));
        m.put("slaColor", color);
        m.put("paused", segmentStart == null);
        m.put("escalationLevel", escalationLevel);
        m.put("notifiedLevels", new ArrayList<>(notifiedLevels));
        m.put("replyRounds", replyRounds);
        m.put("reopenCount", reopenCount);
        m.put("lastCustomerActivity", lastCustomerActivity == null ? null : lastCustomerActivity.toString());
        m.put("waitingSince", waitingSince == null ? null : waitingSince.toString());
        m.put("autoCloseInHours", waitingSince == null ? null
                : Math.max(0, autoCloseHours - java.time.Duration.between(waitingSince, now).toHours()));
        m.put("resolution", resolution);
        m.put("closeReason", closeReason);
        m.put("awaitingApproval", awaitingApproval);
        m.put("creditYuan", String.format("%.2f", creditCents / 100.0));
        m.put("resolvedAt", resolvedAt == null ? null : resolvedAt.toString());
        m.put("closedAt", closedAt == null ? null : closedAt.toString());
        m.put("timeline", timeline);
        return m;
    }

    public static String stateLabel(TicketState s) {
        return switch (s) {
            case NEW -> "新工单";
            case TRIAGED -> "已分诊";
            case IN_PROGRESS -> "处理中";
            case WAITING_CUSTOMER -> "等待客户";
            case ESCALATED -> "已升级";
            case RESOLVED -> "已解决";
            case CLOSED -> "已关单";
        };
    }

    private static String safeZone(String zone) {
        try {
            return ZoneId.of(zone).getId();
        } catch (RuntimeException e) {
            return "Asia/Shanghai";
        }
    }

    // ------------------------------------------------------------ getter / setter

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getSubject() { return subject; }
    public void setSubject(String subject) { this.subject = subject; }

    public String getCustomer() { return customer; }
    public void setCustomer(String customer) { this.customer = customer; }

    public String getCustomerZone() { return customerZone; }
    public void setCustomerZone(String customerZone) { this.customerZone = customerZone; }

    public boolean isVip() { return vip; }
    public void setVip(boolean vip) { this.vip = vip; }

    public String getPriority() { return priority; }
    public void setPriority(String priority) { this.priority = priority; }

    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }

    public TicketState getState() { return state; }
    public void setState(TicketState state) { this.state = state; }

    public String getAssignee() { return assignee; }
    public void setAssignee(String assignee) { this.assignee = assignee; }

    public String getGroup() { return group; }
    public void setGroup(String group) { this.group = group; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public long getAccumulatedSeconds() { return accumulatedSeconds; }
    public void setAccumulatedSeconds(long accumulatedSeconds) { this.accumulatedSeconds = accumulatedSeconds; }

    public Instant getSegmentStart() { return segmentStart; }
    public void setSegmentStart(Instant segmentStart) { this.segmentStart = segmentStart; }

    public Instant getWaitingSince() { return waitingSince; }
    public void setWaitingSince(Instant waitingSince) { this.waitingSince = waitingSince; }

    public Instant getResolvedAt() { return resolvedAt; }
    public void setResolvedAt(Instant resolvedAt) { this.resolvedAt = resolvedAt; }

    public Instant getClosedAt() { return closedAt; }
    public void setClosedAt(Instant closedAt) { this.closedAt = closedAt; }

    public Instant getLastCustomerActivity() { return lastCustomerActivity; }
    public void setLastCustomerActivity(Instant lastCustomerActivity) { this.lastCustomerActivity = lastCustomerActivity; }

    public int getEscalationLevel() { return escalationLevel; }
    public void setEscalationLevel(int escalationLevel) { this.escalationLevel = escalationLevel; }

    public List<Integer> getNotifiedLevels() { return notifiedLevels; }
    public void setNotifiedLevels(List<Integer> notifiedLevels) { this.notifiedLevels = notifiedLevels; }

    public int getReplyRounds() { return replyRounds; }
    public void setReplyRounds(int replyRounds) { this.replyRounds = replyRounds; }

    public int getReopenCount() { return reopenCount; }
    public void setReopenCount(int reopenCount) { this.reopenCount = reopenCount; }

    public List<TicketEvent> getTimeline() { return timeline; }
    public void setTimeline(List<TicketEvent> timeline) { this.timeline = timeline; }

    public String getResolution() { return resolution; }
    public void setResolution(String resolution) { this.resolution = resolution; }

    public String getCloseReason() { return closeReason; }
    public void setCloseReason(String closeReason) { this.closeReason = closeReason; }

    public boolean isAwaitingApproval() { return awaitingApproval; }
    public void setAwaitingApproval(boolean awaitingApproval) { this.awaitingApproval = awaitingApproval; }

    public long getCreditCents() { return creditCents; }
    public void setCreditCents(long creditCents) { this.creditCents = creditCents; }
}
