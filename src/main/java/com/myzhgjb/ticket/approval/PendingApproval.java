package com.myzhgjb.ticket.approval;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条待审批记录（例如：VIP 工单额外赔付、升级到三级支持）。
 * 决策只能做一次，重复决策抛异常。
 */
public class PendingApproval {

    public enum Decision { PENDING, APPROVED, REJECTED }

    private String approvalId;
    private String subjectId;
    private String action;
    private String summary;
    private int checkpointSeq;
    private String createdAt = Instant.now().toString();

    private String decision = Decision.PENDING.name();
    private String operator;
    private String comment;
    private String decidedAt;

    public PendingApproval() {
    }

    public PendingApproval(String approvalId, String subjectId, String action,
                           String summary, int checkpointSeq) {
        this.approvalId = approvalId;
        this.subjectId = subjectId;
        this.action = action;
        this.summary = summary;
        this.checkpointSeq = checkpointSeq;
    }

    /** 做决策；非 PENDING 状态一律拒绝 */
    public void decide(Decision d, String operator, String comment) {
        if (!isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策: " + approvalId);
        }
        this.decision = d.name();
        this.operator = operator;
        this.comment = comment;
        this.decidedAt = Instant.now().toString();
    }

    public boolean isPending() {
        return Decision.PENDING.name().equals(decision);
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approvalId", approvalId);
        m.put("subjectId", subjectId);
        m.put("action", action);
        m.put("summary", summary);
        m.put("checkpointSeq", checkpointSeq);
        m.put("createdAt", createdAt);
        m.put("decision", decision);
        m.put("operator", operator);
        m.put("comment", comment);
        m.put("decidedAt", decidedAt);
        return m;
    }

    public String getApprovalId() { return approvalId; }
    public void setApprovalId(String approvalId) { this.approvalId = approvalId; }

    public String getSubjectId() { return subjectId; }
    public void setSubjectId(String subjectId) { this.subjectId = subjectId; }

    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }

    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }

    public int getCheckpointSeq() { return checkpointSeq; }
    public void setCheckpointSeq(int checkpointSeq) { this.checkpointSeq = checkpointSeq; }

    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }

    public String getDecision() { return decision; }
    public void setDecision(String decision) { this.decision = decision; }

    public String getOperator() { return operator; }
    public void setOperator(String operator) { this.operator = operator; }

    public String getComment() { return comment; }
    public void setComment(String comment) { this.comment = comment; }

    public String getDecidedAt() { return decidedAt; }
    public void setDecidedAt(String decidedAt) { this.decidedAt = decidedAt; }
}
