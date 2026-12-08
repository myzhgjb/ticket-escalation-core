package com.myzhgjb.ticket.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 工单状态机。
 *
 * <p>把状态和合法流转写成显式白名单：既让崩溃恢复时能从状态直接判断"下一步做什么"，
 * 也让测试可以穷举非法跳步（例如 NEW 直接 RESOLVED 必须被拒绝）。</p>
 */
public enum TicketState {

    /** 客户刚提交，尚未分诊 */
    NEW,
    /** 已完成分诊、确定责任组 */
    TRIAGED,
    /** 客服处理中，SLA 计时运行 */
    IN_PROGRESS,
    /** 等待客户补充信息，SLA 计时暂停 */
    WAITING_CUSTOMER,
    /** 已升级到更高级别（SLA 超时 / 多轮未解决 / VIP） */
    ESCALATED,
    /** 已解决，等待关单确认 */
    RESOLVED,
    /** 已关单（客户超时未回复也会自动到这里） */
    CLOSED;

    private static final Map<TicketState, Set<TicketState>> ALLOWED = new EnumMap<>(TicketState.class);

    static {
        ALLOWED.put(NEW, EnumSet.of(TRIAGED, CLOSED));
        ALLOWED.put(TRIAGED, EnumSet.of(IN_PROGRESS, ESCALATED, CLOSED));
        ALLOWED.put(IN_PROGRESS, EnumSet.of(WAITING_CUSTOMER, ESCALATED, RESOLVED));
        ALLOWED.put(WAITING_CUSTOMER, EnumSet.of(IN_PROGRESS, ESCALATED, CLOSED));
        ALLOWED.put(ESCALATED, EnumSet.of(IN_PROGRESS, RESOLVED, CLOSED));
        ALLOWED.put(RESOLVED, EnumSet.of(CLOSED, IN_PROGRESS));
        ALLOWED.put(CLOSED, EnumSet.noneOf(TicketState.class));
    }

    public boolean canTransitionTo(TicketState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<TicketState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == CLOSED;
    }

    /** 未完结：还没解决也没关单（用于前端高亮和恢复扫描） */
    public boolean isOpen() {
        return this != RESOLVED && this != CLOSED;
    }

    /** 校验并返回下一个状态；非法跳步直接抛异常，不静默放过 */
    public TicketState requireTransitionTo(TicketState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }
}
