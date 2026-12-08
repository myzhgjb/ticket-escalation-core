package com.myzhgjb.ticket.approval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 人工审批门禁（升级赔付 / 强制升级）。
 *
 * <p>审批队列必须落盘：只放内存的话，重启后检查点还写着"待审批"，审批记录却没了，
 * 工单就永远卡死。这里每次请求、每次决策都同步写 approvals.json。</p>
 */
@Service
public class ApprovalGate {

    private final Duration escalateAfter;
    private final Path storePath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, PendingApproval> approvals = new ConcurrentHashMap<>();

    public ApprovalGate(@Value("${agent.approval-escalate-minutes:30}") long escalateMinutes,
                        @Value("${agent.data-dir:./data}") String dataDir) {
        this.escalateAfter = Duration.ofMinutes(escalateMinutes > 0 ? escalateMinutes : 30);
        this.storePath = Path.of(dataDir, "approvals", "approvals.json");
    }

    @PostConstruct
    public void load() {
        if (!Files.exists(storePath)) {
            return;
        }
        try {
            List<Map<String, Object>> list = mapper.readValue(storePath.toFile(),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            for (Map<String, Object> m : list) {
                PendingApproval a = new PendingApproval(
                        str(m.get("approvalId")), str(m.get("subjectId")),
                        str(m.get("action")), str(m.get("summary")),
                        m.get("checkpointSeq") == null ? 0 : ((Number) m.get("checkpointSeq")).intValue());
                a.setCreatedAt(str(m.get("createdAt")));
                a.setDecision(str(m.get("decision")));
                a.setOperator(str(m.get("operator")));
                a.setComment(str(m.get("comment")));
                a.setDecidedAt(str(m.get("decidedAt")));
                approvals.put(a.getApprovalId(), a);
            }
        } catch (IOException e) {
            System.err.println("[审批] 历史加载失败: " + e.getMessage());
        }
    }

    public PendingApproval request(String subjectId, String action, String summary, int checkpointSeq) {
        String id = "AP-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        PendingApproval a = new PendingApproval(id, subjectId, action, summary, checkpointSeq);
        approvals.put(id, a);
        persist();
        return a;
    }

    public PendingApproval get(String approvalId) {
        PendingApproval a = approvals.get(approvalId);
        if (a == null) {
            throw new IllegalArgumentException("审批不存在: " + approvalId);
        }
        return a;
    }

    public PendingApproval decide(String approvalId, PendingApproval.Decision d,
                                  String operator, String comment) {
        PendingApproval a = get(approvalId);
        a.decide(d, operator, comment);
        persist();
        return a;
    }

    public PendingApproval findPendingOf(String subjectId, String action) {
        return approvals.values().stream()
                .filter(a -> a.isPending() && a.getSubjectId().equals(subjectId)
                        && (action == null || a.getAction().equals(action)))
                .findFirst().orElse(null);
    }

    public List<PendingApproval> listPending() {
        return approvals.values().stream()
                .filter(PendingApproval::isPending)
                .sorted(Comparator.comparing(PendingApproval::getCreatedAt).reversed())
                .toList();
    }

    public boolean needsEscalation(PendingApproval a) {
        if (!a.isPending()) {
            return false;
        }
        try {
            return Duration.between(Instant.parse(a.getCreatedAt()), Instant.now())
                    .compareTo(escalateAfter) > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public List<Map<String, Object>> viewPending() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (PendingApproval a : listPending()) {
            Map<String, Object> v = new LinkedHashMap<>(a.toView());
            v.put("escalated", needsEscalation(a));
            list.add(v);
        }
        return list;
    }

    public List<Map<String, Object>> viewAll() {
        List<Map<String, Object>> list = new ArrayList<>();
        approvals.values().stream()
                .sorted(Comparator.comparing(PendingApproval::getCreatedAt).reversed())
                .forEach(a -> list.add(a.toView()));
        return list;
    }

    private void persist() {
        try {
            Files.createDirectories(storePath.getParent());
            List<Map<String, Object>> list = new ArrayList<>();
            approvals.values().forEach(a -> list.add(a.toView()));
            mapper.writerWithDefaultPrettyPrinter().writeValue(storePath.toFile(), list);
        } catch (IOException e) {
            throw new IllegalStateException("审批队列持久化失败", e);
        }
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
