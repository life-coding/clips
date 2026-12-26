package dev.clipsplatform.data.store.clickhouse.retention;

// 원본 보관 기간의 ClickHouse 쪽 (작업 FX11, system.yaml §7). 표 정의는 system.tables, 일 크기는 system.parts에서 읽고, 바꾸기는
// ALTER TABLE … MODIFY TTL이다. 저장소 계정(logs_svc — 이미 로그 DB 전체 권한)으로 한다: 권한을 넓히지 않는다.
//
// TTL 식은 생성 DDL(schema/ddl/clickhouse/create.sql)과 같은 모양이어야 한다 — 보관 기준은 event_time이다(store-writer.md §6.1).
// ingest의 CREATE TABLE IF NOT EXISTS는 있는 표의 TTL을 되돌리지 않는다.

import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** 상태가 없다. 연결은 스레드 안전하다. */
public final class ClickHouseRetentionStore implements LogRetention.Store {

    /** 일 파티션 ID 형식(toYYYYMMDD). */
    private static final DateTimeFormatter PARTITION = DateTimeFormatter.BASIC_ISO_DATE;
    /** 읽기 질의 하나의 상한. system.tables·parts는 메모리 표라 빠르다 — 화면 요청이 오래 붙잡히지 않게 짧게 둔다. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    /**
     * ALTER 하나의 상한. TTL 바꾸기는 메타데이터만 바꾸고 바로 돌아온다 — 지우기(TTL 다시 계산)는 저장소가 뒤에서 하는 변형이다
     * (mutations_sync 기본 0). 넉넉히 둔다.
     */
    private static final Duration ALTER_TIMEOUT = Duration.ofSeconds(60);
    /** ALTER에 이름을 넣으므로 한 번 더 본다 — 이름은 빌드 표(허용 목록)에서만 온다. */
    private static final Pattern TABLE = Pattern.compile("^log_[a-z][a-z0-9_]{0,59}$");

    private final ClickHouseConnection connection;

    @SuppressFBWarnings(value = "EI_EXPOSE_REP2",
            justification = "연결은 공유하는 스레드 안전 객체다 — 조립이 만든 것을 그대로 쓴다(복사할 수 없다)")
    public ClickHouseRetentionStore(ClickHouseConnection connection) {
        this.connection = connection;
    }

    @Override
    public Map<String, String> definitions(Collection<String> tables) throws IOException {
        String out = connection.execute("SELECT name, engine_full FROM system.tables WHERE database = currentDatabase() "
                + "AND name IN {tables:Array(String)} FORMAT TSV", Map.of("tables", arrayParam(tables)), Map.of(),
                READ_TIMEOUT);
        Map<String, String> definitions = new TreeMap<>();
        for (String line : out.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab > 0) {
                definitions.put(line.substring(0, tab), line.substring(tab + 1));
            }
        }
        return definitions;
    }

    @Override
    public List<LogRetention.Partition> partitions(Collection<String> tables) throws IOException {
        String out = connection.execute("SELECT table, partition, sum(bytes_on_disk), sum(rows) FROM system.parts "
                + "WHERE database = currentDatabase() AND active AND table IN {tables:Array(String)} "
                + "GROUP BY table, partition ORDER BY table, partition FORMAT TSV", Map.of("tables", arrayParam(tables)),
                Map.of(), READ_TIMEOUT);
        return parsePartitions(out);
    }

    @Override
    public void modifyTtl(String table, int days) throws IOException {
        if (!TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("원본 표 이름이 아니다: " + table);
        }
        if (days < LogRetention.MIN_DAYS || days > LogRetention.MAX_DAYS) {
            throw new IllegalArgumentException("보관 일수 범위 밖: " + days);
        }
        // TTL 식에는 매개변수를 쓸 수 없다 — 검증한 이름과 정수만 문에 넣는다(docs/coding-rules.md §3.2).
        connection.execute("ALTER TABLE `" + table + "` MODIFY TTL toDateTime(`event_time`) + INTERVAL " + days + " DAY",
                Map.of(), Map.of(), ALTER_TIMEOUT);
    }

    /** system.parts 응답(표, 파티션, 바이트, 행). 일 파티션이 아닌 줄은 뺀다(제품 DDL의 원본 표에는 없다). */
    static List<LogRetention.Partition> parsePartitions(String out) throws IOException {
        List<LogRetention.Partition> parts = new ArrayList<>();
        for (String line : out.split("\n")) {
            String[] cells = line.split("\t");
            if (cells.length != 4) {
                continue; // 빈 줄(끝 줄바꿈)
            }
            LocalDate day;
            try {
                day = LocalDate.parse(cells[1], PARTITION);
            } catch (DateTimeParseException e) {
                continue;
            }
            try {
                parts.add(new LogRetention.Partition(cells[0], day, Long.parseLong(cells[2]), Long.parseLong(cells[3])));
            } catch (NumberFormatException e) {
                throw new IOException("파티션 크기 응답을 읽을 수 없다", e);
            }
        }
        return parts;
    }

    /** ClickHouse Array(String) 매개변수. 이름은 허용 목록이라 따옴표·백슬래시가 없다 — 그래도 모양을 본다. */
    private static String arrayParam(Collection<String> tables) {
        List<String> quoted = new ArrayList<>();
        for (String table : tables) {
            if (!TABLE.matcher(table).matches()) {
                throw new IllegalArgumentException("원본 표 이름이 아니다: " + table);
            }
            quoted.add("'" + table + "'");
        }
        return "[" + String.join(",", quoted) + "]";
    }
}
