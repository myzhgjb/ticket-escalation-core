package com.myzhgjb.ticket.idempotency;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 幂等账本：保证升级通知、站内信这类外部副作用"只发生一次"。
 *
 * <p>升级通知最怕重复：工单每被扫描一次就发一条，客户会收到几十条同样的短信。
 * 做法是执行前把 key 以 RUNNING 落盘、执行后落 DONE；重放时命中 DONE 直接返回历史结果。</p>
 */
@Service
public class IdempotencyService {

    public enum Status { RUNNING, DONE, FAILED }

    public record Entry(String key, String status, String result, String updatedAt) {
        public Entry withStatus(Status s, String res) {
            return new Entry(key, s.name(), res, java.time.Instant.now().toString());
        }
    }

    private final Path ledgerPath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Entry> ledger = new ConcurrentHashMap<>();

    public IdempotencyService(@Value("${agent.data-dir:./data}") String dataDir) {
        this.ledgerPath = Path.of(dataDir, "idempotency", "ledger.json");
        try {
            Files.createDirectories(ledgerPath.getParent());
            if (Files.exists(ledgerPath)) {
                Map<String, Entry> loaded = mapper.readValue(ledgerPath.toFile(),
                        new TypeReference<LinkedHashMap<String, Entry>>() {
                        });
                ledger.putAll(loaded);
            }
        } catch (IOException e) {
            throw new IllegalStateException("幂等账本加载失败", e);
        }
    }

    /** 稳定幂等键：业务键 + 内容摘要，参数变化时 key 会变，不会被误判为重复 */
    public String key(String businessKey, String contentFingerprint) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((businessKey + "|" + contentFingerprint)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException("幂等键生成失败", e);
        }
    }

    public synchronized <T> T execute(String key,
                                      Supplier<T> action,
                                      Function<T, String> serialize,
                                      Function<String, T> deserialize,
                                      Supplier<T> reconcile) {
        Entry existing = ledger.get(key);
        if (existing != null) {
            if (Status.DONE.name().equals(existing.status())) {
                return deserialize.apply(existing.result());
            }
            if (Status.RUNNING.name().equals(existing.status())) {
                T reconciled = reconcile == null ? null : reconcile.get();
                if (reconciled != null) {
                    ledger.put(key, existing.withStatus(Status.DONE, serialize.apply(reconciled)));
                    persist();
                    return reconciled;
                }
            }
        }
        ledger.put(key, new Entry(key, Status.RUNNING.name(), null,
                java.time.Instant.now().toString()));
        persist();

        T result = action.get();

        ledger.put(key, new Entry(key, Status.DONE.name(), serialize.apply(result),
                java.time.Instant.now().toString()));
        persist();
        return result;
    }

    public synchronized <T> T execute(String key,
                                      Supplier<T> action,
                                      Function<T, String> serialize,
                                      Function<String, T> deserialize) {
        return execute(key, action, serialize, deserialize, null);
    }

    public Entry get(String key) {
        return ledger.get(key);
    }

    public boolean isDone(String key) {
        Entry e = ledger.get(key);
        return e != null && Status.DONE.name().equals(e.status());
    }

    public Map<String, Entry> snapshot() {
        return Map.copyOf(ledger);
    }

    private void persist() {
        try {
            Files.createDirectories(ledgerPath.getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(ledgerPath.toFile(), ledger);
        } catch (IOException e) {
            throw new IllegalStateException("幂等账本写入失败，已中止外部动作", e);
        }
    }
}
