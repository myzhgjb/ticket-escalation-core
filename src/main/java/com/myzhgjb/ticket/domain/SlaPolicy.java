package com.myzhgjb.ticket.domain;

import java.util.Map;

/**
 * 按优先级定义 SLA 目标时长（分钟，只计客服在线时段）。
 * 与真实项目一样，政策是配置数据而不是散落在 if-else 里的魔法数。
 */
public final class SlaPolicy {

    public enum Priority {
        P1("紧急", 60),
        P2("高", 240),
        P3("中", 480),
        P4("低", 1440);

        private final String label;
        private final int targetMinutes;

        Priority(String label, int targetMinutes) {
            this.label = label;
            this.targetMinutes = targetMinutes;
        }

        public String getLabel() {
            return label;
        }

        public int getTargetMinutes() {
            return targetMinutes;
        }

        public long targetSeconds() {
            return targetMinutes * 60L;
        }

        public static Priority of(String name) {
            if (name == null || name.isBlank()) {
                return P3;
            }
            try {
                return valueOf(name.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return P3;
            }
        }
    }

    public static Map<String, Object> table() {
        return java.util.Arrays.stream(Priority.values()).collect(java.util.stream.Collectors.toMap(
                Enum::name,
                p -> Map.of("label", p.getLabel(), "targetMinutes", p.getTargetMinutes()),
                (a, b) -> a, java.util.LinkedHashMap::new));
    }

    private SlaPolicy() {
    }
}
