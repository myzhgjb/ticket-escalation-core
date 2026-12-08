package com.myzhgjb.ticket.api;

import com.myzhgjb.ticket.approval.ApprovalGate;
import com.myzhgjb.ticket.approval.PendingApproval;
import com.myzhgjb.ticket.audit.AuditService;
import com.myzhgjb.ticket.domain.SlaPolicy;
import com.myzhgjb.ticket.domain.Ticket;
import com.myzhgjb.ticket.engine.TicketEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 客服工单工作台 REST 接口。
 */
@RestController
@RequestMapping("/api")
public class TicketController {

    private final TicketEngine engine;
    private final ApprovalGate approvalGate;
    private final AuditService audit;

    public TicketController(TicketEngine engine, ApprovalGate approvalGate, AuditService audit) {
        this.engine = engine;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard();
    }

    @GetMapping("/tickets")
    public List<Map<String, Object>> tickets() {
        return engine.views(Instant.now());
    }

    @GetMapping("/tickets/{id}")
    public Map<String, Object> ticket(@PathVariable String id) {
        Ticket t = engine.require(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ticket", engine.view(t, Instant.now()));
        m.put("checkpoints", engine.checkpointsOf(id));
        m.put("audit", audit.viewEvents(id));
        m.put("approval", approvalGate.findPendingOf(id, null) == null
                ? null : approvalGate.findPendingOf(id, null).toView());
        return m;
    }

    public record CreateRequest(String subject, String customer, String customerZone,
                                Boolean vip, String priority, String category) {
    }

    @PostMapping("/tickets")
    public Map<String, Object> create(@RequestBody CreateRequest req) {
        Ticket t = engine.createTicket(
                blank(req.subject()) ? "客户反馈系统响应缓慢" : req.subject(),
                blank(req.customer()) ? "示例客户" : req.customer(),
                blank(req.customerZone()) ? "Asia/Shanghai" : req.customerZone(),
                req.vip() != null && req.vip(),
                blank(req.priority()) ? "P3" : req.priority(),
                blank(req.category()) ? "技术问题" : req.category());
        return Map.of("ticket", engine.view(t, Instant.now()));
    }

    @PostMapping("/tickets/{id}/advance")
    public Map<String, Object> advance(@PathVariable String id) {
        return Map.of("ticket", engine.view(engine.advance(id), Instant.now()));
    }

    public record TextRequest(String text, String operator) {
    }

    @PostMapping("/tickets/{id}/wait")
    public Map<String, Object> waitCustomer(@PathVariable String id,
                                            @RequestBody(required = false) TextRequest req) {
        String reason = req == null ? "等待客户补充截图" : req.text();
        return Map.of("ticket", engine.view(
                engine.markWaiting(id, reason, Instant.now()), Instant.now()));
    }

    @PostMapping("/tickets/{id}/reply")
    public Map<String, Object> reply(@PathVariable String id,
                                     @RequestBody(required = false) TextRequest req) {
        String text = req == null ? "客户已提供补充信息" : req.text();
        return Map.of("ticket", engine.view(
                engine.customerReply(id, text, Instant.now()), Instant.now()));
    }

    @PostMapping("/tickets/{id}/resolve")
    public Map<String, Object> resolve(@PathVariable String id,
                                       @RequestBody(required = false) TextRequest req) {
        String text = req == null ? "已提供解决方案并确认恢复" : req.text();
        String operator = req == null || req.operator() == null ? "客服-陈果" : req.operator();
        return Map.of("ticket", engine.view(
                engine.resolve(id, text, operator, Instant.now()), Instant.now()));
    }

    @PostMapping("/tickets/{id}/close")
    public Map<String, Object> close(@PathVariable String id,
                                     @RequestBody(required = false) TextRequest req) {
        String reason = req == null ? "客户确认解决" : req.text();
        return Map.of("ticket", engine.view(
                engine.close(id, reason, "客服-陈果", Instant.now()), Instant.now()));
    }

    public record CompensationRequest(Long amountYuan, String reason) {
    }

    @PostMapping("/tickets/{id}/compensation")
    public Map<String, Object> compensation(@PathVariable String id,
                                            @RequestBody(required = false) CompensationRequest req) {
        long yuan = req == null || req.amountYuan() == null ? 100 : req.amountYuan();
        String reason = req == null || req.reason() == null ? "SLA 超时补偿" : req.reason();
        PendingApproval a = engine.requestCompensation(id, yuan * 100, reason);
        return Map.of("approval", a.toView());
    }

    @PostMapping("/tickets/{id}/crash")
    public Map<String, Object> crash(@PathVariable String id,
                                     @RequestParam(defaultValue = "2") int after) {
        return engine.simulateCrash(id, after);
    }

    @PostMapping("/tickets/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id) {
        return Map.of("ticket", engine.view(engine.resume(id), Instant.now()));
    }

    @PostMapping("/scan")
    public Map<String, Object> scan() {
        return engine.scan(Instant.now());
    }

    @GetMapping("/approvals")
    public List<Map<String, Object>> approvals() {
        return approvalGate.viewPending();
    }

    public record DecisionRequest(String operator, String comment) {
    }

    @PostMapping("/approvals/{id}/approve")
    public Map<String, Object> approve(@PathVariable String id,
                                       @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "客服主管" : req.operator();
        return engine.approve(id, operator, req == null ? null : req.comment());
    }

    @PostMapping("/approvals/{id}/reject")
    public Map<String, Object> reject(@PathVariable String id,
                                      @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "客服主管" : req.operator();
        return engine.reject(id, operator, req == null ? "超出赔付权限" : req.comment());
    }

    @GetMapping("/audit")
    public Map<String, Object> auditLog(@RequestParam(required = false) String ticketId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("events", audit.viewEvents(ticketId));
        m.put("total", audit.count());
        return m;
    }

    @GetMapping("/policy")
    public Map<String, Object> policy() {
        return SlaPolicy.table();
    }

    /**
     * 演示数据：一次性造出"超时升级 / 多轮未解决 / 等待客户 / 已解决 / 自动关单"五种形态。
     * 累计时长直接用历史工时的折算值，便于界面在任意时间点都能看到完整形态。
     */
    @PostMapping("/demo")
    public Map<String, Object> demo() {
        if (!engine.views(Instant.now()).isEmpty()) {
            return Map.of("ok", true, "message", "已有工单，未重复生成", "count", engine.views(Instant.now()).size());
        }
        Instant now = Instant.now();

        Ticket t1 = engine.createTicket("支付成功率骤降 12%，影响结算", "星环科技",
                "America/Los_Angeles", true, "P1", "线上故障");
        t1.setAccumulatedSeconds(75 * 60);
        engine.advanceAt(t1.getId(), now, null);

        Ticket t2 = engine.createTicket("控制台登录偶发 502", "云图数据",
                "Europe/London", false, "P1", "技术问题");
        t2.setAccumulatedSeconds(35 * 60);
        engine.advanceAt(t2.getId(), now, null);

        Ticket t3 = engine.createTicket("发票抬头与税号需要修改", "和合医疗",
                "Asia/Shanghai", false, "P3", "账单问题");
        t3.setAccumulatedSeconds(300 * 60);
        t3.setReplyRounds(3);
        engine.advanceAt(t3.getId(), now, null);

        Ticket t4 = engine.createTicket("自定义报表导出中文乱码", "蓝鲸零售",
                "Asia/Tokyo", false, "P2", "技术问题");
        t4.setAccumulatedSeconds(45 * 60);
        engine.advanceAt(t4.getId(), now, null);
        engine.markWaiting(t4.getId(), "需要客户提供出错报表文件", now.minus(Duration.ofHours(2)));

        Ticket t5 = engine.createTicket("如何批量导入历史订单", "明德教育",
                "Asia/Shanghai", false, "P4", "产品咨询");
        t5.setAccumulatedSeconds(30 * 60);
        engine.advanceAt(t5.getId(), now, null);

        Ticket t6 = engine.createTicket("API 调用被限流，业务误单", "启明软件",
                "Asia/Shanghai", false, "P2", "技术问题");
        t6.setAccumulatedSeconds(90 * 60);
        engine.advanceAt(t6.getId(), now, null);
        engine.resolve(t6.getId(), "已提升配额至 200 QPS 并复盘限流策略", "客服-林一", now);

        Ticket t7 = engine.createTicket("账号权限申请（旧工单）", "远洋物流",
                "Asia/Shanghai", false, "P4", "账号问题");
        t7.setAccumulatedSeconds(60 * 60);
        engine.advanceAt(t7.getId(), now, null);
        engine.markWaiting(t7.getId(), "等待客户确认授权人", now.minus(Duration.ofHours(80)));
        engine.scan(now);

        engine.requestCompensation(t1.getId(), 50000, "P1 故障超时，按合同补偿 5 天服务费");

        return Map.of("ok", true, "count", engine.views(now).size(), "message", "演示数据已生成");
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.resetAll();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    /** 统一异常出口：业务异常翻译成可读 JSON */
    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
