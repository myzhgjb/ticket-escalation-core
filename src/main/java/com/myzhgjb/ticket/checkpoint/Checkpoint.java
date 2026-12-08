package com.myzhgjb.ticket.checkpoint;

/** 一条检查点：append-only JSONL 中的一行，payload 是完整上下文快照。 */
public record Checkpoint(String runId, long seq, String step, String state,
                         String payload, String createdAt) {
}
