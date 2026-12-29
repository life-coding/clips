package dev.clipsplatform.device.registry;

// "로그 유형 N종(기본 a · 추가 b)"의 수 (spec/openapi/device-registry.yaml LogKindSummary, ingest-config.md IC-R29).

import java.util.List;

/**
 * 목록의 로그 종류 수. 불변이다.
 *
 * @param total {@code builtin + custom}
 * @param builtin 기본 제공 묶음에 든 종류(모듈) 수
 * @param custom 사용자 유형 수(유형 하나 = 종류 하나)
 */
public record LogKinds(int total, int builtin, int custom) {

    /** 목록에서 센다. */
    public static LogKinds of(List<LogTypeEntry> entries) {
        int builtin = 0;
        int custom = 0;
        for (LogTypeEntry entry : entries) {
            if (entry.origin() == LogTypeEntry.Origin.BUILTIN) {
                builtin += entry.kinds();
            } else {
                custom += entry.kinds();
            }
        }
        return new LogKinds(builtin + custom, builtin, custom);
    }
}
