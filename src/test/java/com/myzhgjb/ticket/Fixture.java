package com.myzhgjb.ticket;

import com.myzhgjb.ticket.approval.ApprovalGate;
import com.myzhgjb.ticket.audit.AuditService;
import com.myzhgjb.ticket.checkpoint.Checkpoint;
import com.myzhgjb.ticket.checkpoint.CheckpointStore;
import com.myzhgjb.ticket.engine.TicketEngine;
import com.myzhgjb.ticket.idempotency.IdempotencyService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** 手工装配的测试夹具：不启动 Spring，测试秒级完成。 */
class Fixture {

    final Path dataDir;
    final CheckpointStore store;
    final IdempotencyService idem;
    final ApprovalGate approvals;
    final AuditService audit;
    final TicketEngine engine;

    Fixture() {
        try {
            this.dataDir = Files.createTempDirectory("ticket-test-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        this.store = new CheckpointStore(dataDir.toString());
        this.idem = new IdempotencyService(dataDir.toString());
        this.approvals = new ApprovalGate(30, dataDir.toString());
        this.approvals.load();
        this.audit = new AuditService(dataDir.toString());
        this.engine = new TicketEngine(store, idem, approvals, audit,
                "Asia/Shanghai", "09:00", "18:00", 72);
    }

    List<Checkpoint> checkpoints(String ticketId) {
        return store.loadAll("RUN-" + ticketId);
    }

    void cleanup() {
        try (Stream<Path> walk = Files.walk(dataDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignore) {
                }
            });
        } catch (IOException ignore) {
        }
    }
}
