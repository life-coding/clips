package dev.clipsplatform.bootstrap;

// 일별 저장 사용량 — ClickHouse (작업 H39 할 일 5, ST-K6, ops-metrics.yaml getStorageDailyUsage).
// 원본 테이블(log_*)은 event_time의 UTC 날로 파티션된다(schema/ddl/clickhouse/create.sql PARTITION BY toYYYYMMDD) — 파티션 하나 = 그
// 날 로그다. 활성 part의 bytes_on_disk를 날마다 더한다. 롤업·상태 표는 연 단위 파티션이라 날로 나누지 않고 합만 준다.

import dev.clipsplatform.app.visibility.ops.StorageUsage;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 상태가 없다. 연결은 스레드 안전하다. */
final class ClickHouseStorageUsage implements StorageUsage {

    /** 일 파티션 ID 형식(toYYYYMMDD). */
    private static final DateTimeFormatter PARTITION = DateTimeFormatter.BASIC_ISO_DATE;
    /** 질의 하나의 상한. system.parts는 메모리 표라 빠르다 — 화면 요청이 오래 붙잡히지 않게 짧게 둔다. */
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final ClickHouseConnection connection;

    ClickHouseStorageUsage(ClickHouseConnection connection) {
        this.connection = connection;
    }

    @Override
    public Measured since(LocalDate from) throws IOException {
        String days = connection.execute("SELECT partition, sum(bytes_on_disk), sum(rows) FROM system.parts "
                + "WHERE database = currentDatabase() AND active AND startsWith(table, 'log_') "
                + "AND partition >= {from:String} GROUP BY partition ORDER BY partition FORMAT TSV",
                Map.of("from", from.format(PARTITION)), Map.of(), TIMEOUT);
        List<Day> out = new ArrayList<>();
        for (String line : days.split("\n")) {
            String[] cells = line.split("\t");
            if (cells.length != 3) {
                continue; // 빈 줄(끝 줄바꿈)
            }
            try {
                out.add(new Day(LocalDate.parse(cells[0], PARTITION), Long.parseLong(cells[1]), Long.parseLong(cells[2])));
            } catch (DateTimeParseException | NumberFormatException e) {
                // 날 파티션이 아닌 것(제품 DDL에는 없다)은 날로 나눌 수 없어 뺀다.
                continue;
            }
        }
        String rollup = connection.execute("SELECT sum(bytes_on_disk) FROM system.parts WHERE database = currentDatabase() "
                + "AND active AND (startsWith(table, 'rollup_') OR table IN ('ddos_attack_state', 'entity_seen_daily')) "
                + "FORMAT TSV", Map.of(), Map.of(), TIMEOUT).strip();
        long rollupBytes;
        try {
            rollupBytes = rollup.isEmpty() ? 0 : Long.parseLong(rollup);
        } catch (NumberFormatException e) {
            throw new IOException("롤업 크기 응답을 읽을 수 없다", e);
        }
        return new Measured(out, rollupBytes);
    }
}
