package dev.clipsplatform.data.store.clickhouse.writer;

import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.store.RecordBatch;
import dev.clipsplatform.data.store.RejectedRecord;
import dev.clipsplatform.data.store.RetentionResult;
import dev.clipsplatform.data.store.StoreWriteException;
import dev.clipsplatform.data.store.StoreWriter;
import dev.clipsplatform.data.store.StoreWriterInfo;
import dev.clipsplatform.data.store.StoredRecord;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import dev.clipsplatform.data.store.clickhouse.ddl.DdlApply;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Journal 배치를 ClickHouse 원본 테이블({@code log_<카테고리>})에 넣는 {@link StoreWriter} (이름 {@value #NAME}).
 *
 * <p><b>넣기.</b> 배치를 카테고리(모듈의 카테고리, 스키마 생성물 {@code Modules})별로 나눠 테이블마다 sync insert 한 번을
 * RowBinary로 보낸다. insert가 돌아오면 바로 조회되므로({@code readAfterWrite}) {@code durableNextOffset}은 배치 끝이다.
 *
 * <p><b>멱등성({@code idempotent = true}, store-writer §4).</b> 두 장치를 겹친다.
 * <ol>
 *   <li>같은 배치의 재전송(RETRY·예외): insert마다 결정적인 {@code insert_deduplication_token}
 *       ({@code 스트림:테이블:첫 offset:끝 offset:행 수})을 주고 MV까지 중복 제거를 켠다. 테이블의
 *       {@code non_replicated_deduplication_window}가 같은 토큰을 걸러 내므로 원본과 롤업에 두 번 들어가지 않는다.
 *       세 테이블 중 둘만 들어가고 실패해도, 같은 배치가 다시 오면 들어간 둘은 걸러진다.</li>
 *   <li>재시작 뒤(배치 경계가 달라 토큰이 다르다): 첫 {@code write}에서 그 배치 첫 offset 이후로 이미 들어간
 *       offset을 테이블마다 찾아({@code journal_offset} minmax 인덱스) 건너뛴다. 건너뛴 수는
 *       {@link StoreMetrics.Snapshot#duplicatesSkipped()}로 낸다.</li>
 * </ol>
 * 남는 틈: insert 도중 프로세스가 죽어 원본 파트는 들어갔는데 MV(롤업)는 못 들어간 경우, 재시작 뒤 원본은 건너뛰므로
 * 그 행은 롤업에서 빠진다. ClickHouse가 원본과 MV를 한 트랜잭션으로 묶지 않아서다(드물다).
 *
 * <p><b>거절(PARTIAL).</b> 영구히 넣을 수 없는 레코드만 거절한다: 카테고리가 없는 모듈(PoC 10개 밖 —
 * {@value #NO_TABLE}), 타입 불일치·모르는 필드, event_time이 recv_time 기준 미래 상한을 넘거나 보관 기간보다 오래됨.
 * 일시 장애(연결, 과부하, 서버 오류)는 전부 RETRY다 — 재시도 상한은 런너가 지킨다.
 *
 * <p>스레드 안전하지 않다(store-writer §2: 소비자 하나에 스레드 하나).
 */
public final class ClickHouseStoreWriter implements StoreWriter {

    /** 엔진 이름. {@code ClickHouseEngine.name()}과 같다. */
    public static final String NAME = "clickhouse";
    /** 거절 이유: 들어갈 테이블이 없는 모듈. */
    public static final String NO_TABLE = "no_category_table";

    /** 재시작 확인에서 찾을 offset 수의 상한. 이보다 많으면 커밋 주기 설정이 잘못된 것이라 멈춘다. */
    private static final int MAX_EXISTING_OFFSETS = 10_000_000;
    /** 한 insert가 만들 수 있는 파티션 수. 보관 기간(최대 180일)보다 넉넉히. */
    private static final String MAX_PARTITIONS_PER_INSERT = "400";
    private static final DateTimeFormatter PARTITION_DAY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final System.Logger LOG = System.getLogger(ClickHouseStoreWriter.class.getName());

    private final ClickHouseConnection connection;
    private final ClickHouseStoreSettings settings;
    private final StorageLayout layout;
    private final Clock clock;
    private final StoreMetrics metrics = new StoreMetrics();
    private final List<TableEncoder> encoders = new ArrayList<>();
    /** module_id → 인코더. 모듈 10개라 선형 탐색이 해시보다 싸고 박싱이 없다. */
    private final int[] moduleIds;
    private final TableEncoder[] moduleEncoders;
    /** 원문 테이블의 인코더(module_id 0). 배치에 원문 테이블이 없으면 null. */
    private final TableEncoder rawEncoder;
    private final List<RejectedRecord> rejected = new ArrayList<>();

    /** 재시작 확인 결과. 오름차순. 비었으면 확인할 것이 없다. */
    private long[] existing = new long[0];
    private boolean existingChecked;
    private int retentionCursor;

    /**
     * @param connection 쓸 DB가 기본 DB인 연결
     * @param layout     DDL과 같은 배치(보통 {@link StorageLayout#load()})
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2",
            justification = "연결은 스레드 안전한 공유 자원이다(HTTP 연결 풀). 엔진과 writer가 같은 연결을 나눠 쓴다")
    public ClickHouseStoreWriter(ClickHouseConnection connection, ClickHouseStoreSettings settings,
            StorageLayout layout, Clock clock) {
        this.connection = connection;
        this.settings = settings;
        this.layout = layout;
        this.clock = clock;
        DeviceFields devices = DeviceFields.fromSchema();
        long skew = settings.maxFutureSkew().toNanos() / 1_000L;
        Map<String, TableEncoder> byCategory = new LinkedHashMap<>();
        for (StorageLayout.Table table : layout.tables()) {
            TableEncoder encoder = new TableEncoder(table, devices, skew);
            encoders.add(encoder);
            byCategory.put(table.category(), encoder);
        }
        rawEncoder = byCategory.get(StorageLayout.RAW_CATEGORY);
        moduleIds = new int[Modules.MODULES.size()];
        moduleEncoders = new TableEncoder[Modules.MODULES.size()];
        for (int i = 0; i < Modules.MODULES.size(); i++) {
            Modules.Module module = Modules.MODULES.get(i);
            moduleIds[i] = module.id();
            moduleEncoders[i] = byCategory.get(module.category());
        }
    }

    /**
     * 설정으로 연결까지 만든다. bootstrap·ingest-java가 쓰는 생성 지점이다.
     *
     * @param properties {@code data.store.*} 키 ({@link ClickHouseStoreSettings})
     */
    public static ClickHouseStoreWriter create(Map<String, String> properties) {
        ClickHouseStoreSettings settings = ClickHouseStoreSettings.from(properties);
        ClickHouseConnection connection = new ClickHouseConnection(settings.url(), settings.database(),
                settings.user(), settings.password(), settings.connectTimeout(), settings.requestTimeout());
        StorageLayout layout = StorageLayout.load();
        if (settings.applyDdl()) {
            DdlApply.applyOnce(settings.url() + "/" + settings.database(), connection, layout);
        }
        return new ClickHouseStoreWriter(connection, settings, layout, Clock.systemUTC());
    }

    @Override
    public StoreWriterInfo info() {
        return new StoreWriterInfo(NAME, true, true, settings.maxBatchRecords(), Set.of("received"));
    }

    /** 지표. 아무 스레드에서나 읽는다. */
    public StoreMetrics.Snapshot metrics() {
        return metrics.snapshot();
    }

    @Override
    public WriteResult write(RecordBatch batch) throws StoreWriteException {
        String stream = batch.stream();
        String generation = batch.generation();
        if (!existingChecked) {
            loadExisting(stream, generation, batch.firstOffset());
            existingChecked = true;
        }
        for (TableEncoder encoder : encoders) {
            encoder.clear();
        }
        rejected.clear();
        int duplicates = 0;
        List<StoredRecord> records = batch.records();
        for (int i = 0; i < records.size(); i++) {
            StoredRecord record = records.get(i);
            if (isExisting(record.offset())) {
                duplicates++;
                continue;
            }
            TableEncoder encoder = encoderFor(record.moduleId());
            if (encoder == null) {
                rejected.add(new RejectedRecord(record.offset(), NO_TABLE));
                continue;
            }
            String reason = encoder.encode(stream, generation, record);
            if (reason != null) {
                rejected.add(new RejectedRecord(record.offset(), reason));
            }
        }
        int written = 0;
        for (TableEncoder encoder : encoders) {
            if (encoder.rowCount == 0) {
                continue;
            }
            Map<String, String> insertSettings = Map.of(
                    // 세대를 넣는다(store-writer.md §4.7) — 새 Journal의 배치가 옛 Journal의 같은 경계·건수 배치로 걸러지지 않게.
                    "insert_deduplication_token", stream + ":" + generation + ":" + encoder.tableName() + ":" + encoder.firstOffset
                            + ":" + encoder.lastOffset + ":" + encoder.rowCount,
                    "deduplicate_blocks_in_dependent_materialized_views", "1",
                    // 원본 저장이 롤업보다 우선이다(H39 PA-4): MV 오류가 INSERT를 실패시키면 같은 배치가 계속 RETRY라 원본 저장이
                    // 멈춘다. 무시하면 그 MV의 그 블록만 빠진다 — Go writer와 같다(services/ingest/go/internal/clickhouse/writer.go).
                    "materialized_views_ignore_errors", "1",
                    "max_partitions_per_insert_block", MAX_PARTITIONS_PER_INSERT,
                    "async_insert", "0");
            long started = System.nanoTime();
            try {
                connection.insert(encoder.insertSql(), insertSettings, encoder.rows.array(), encoder.rows.length());
            } catch (IOException e) {
                String cause = cause(e);
                metrics.insertFailed(cause);
                // 원인을 남긴다(E1 #66: 남기지 않아 query_log를 뒤져야 했다). 서버 메시지 본문은 찍지 않는다 —
                // 넣은 행의 일부가 섞일 수 있다(파싱 오류 등). 오류 코드·이름·HTTP 상태만 남긴다. 자격 증명은 헤더에만 있다.
                LOG.log(System.Logger.Level.WARNING, () -> "ClickHouse insert 실패, 배치를 다시 받는다(RETRY): cause="
                        + cause + " " + detail(e) + " table=" + encoder.tableName() + " rows=" + encoder.rowCount
                        + " table_first_offset=" + encoder.firstOffset + " batch_first_offset=" + batch.firstOffset()
                        + " stream=" + stream);
                // 들어간 테이블이 있어도 같은 배치가 다시 오면 토큰으로 걸러진다. 그래서 RETRY로 통째로 다시 받는다.
                return new WriteResult(WriteStatus.RETRY, batch.firstOffset(), 0, List.of(),
                        settings.retryAfter().toMillis());
            }
            metrics.insertSucceeded(encoder.rowCount, encoder.rows.length(),
                    (System.nanoTime() - started) / 1_000_000L);
            written += encoder.rowCount;
        }
        long acked = clock.millis();
        for (int i = 0; i < records.size(); i++) {
            // 표본은 배치마다 최대 64개. 지연 분포는 배치 안에서 recv_time 차이만큼만 다르다.
            if (i % Math.max(1, records.size() / 64) == 0) {
                metrics.latency(acked - records.get(i).recvTimeMicros() / 1_000L);
            }
        }
        metrics.rejected(rejected.size());
        metrics.duplicatesSkipped(duplicates);
        if (existing.length > 0 && batch.nextOffset() > existing[existing.length - 1]) {
            existing = new long[0];
        }
        return new WriteResult(rejected.isEmpty() ? WriteStatus.OK : WriteStatus.PARTIAL, batch.nextOffset(), written,
                rejected, 0);
    }

    /**
     * insert 실패의 원인 이름(지표 키). ClickHouse가 오류로 답했으면 {@code ch_<오류 이름>}(이름이 없으면
     * {@code ch_<코드>}), HTTP 오류인데 ClickHouse 본문이 아니면 {@code http_<상태>}, 시간 상한이면 {@code timeout},
     * 연결 자체가 안 되면 {@code connect}.
     */
    static String cause(IOException e) {
        if (e instanceof ClickHouseException ch) {
            if (!ch.errorName().isEmpty()) {
                return "ch_" + ch.errorName();
            }
            if (ch.code() != ClickHouseException.UNKNOWN && ch.httpStatus() != 0) {
                return "ch_" + ch.code();
            }
            if (ch.httpStatus() != 0) {
                return "http_" + ch.httpStatus();
            }
            if (ch.code() == ClickHouseException.TIMEOUT_EXCEEDED) {
                return "timeout";
            }
        }
        return "connect";
    }

    /** 로그에 붙일 세부. 메시지 본문(서버가 준 행 조각이 있을 수 있다) 대신 코드·상태·원인 예외 종류만. */
    private static String detail(IOException e) {
        if (e instanceof ClickHouseException ch) {
            Throwable root = ch.getCause();
            return "http_status=" + ch.httpStatus() + " ch_code=" + ch.code()
                    + (ch.errorName().isEmpty() ? "" : " ch_error=" + ch.errorName())
                    + (root == null ? "" : " io=" + root.getClass().getSimpleName());
        }
        return "io=" + e.getClass().getSimpleName();
    }

    @Override
    public WriteResult flush() {
        // 버퍼에 들고 있지 않는다. write가 돌아오면 이미 지속됐다. 0은 "새로 지속된 것 없음"이다(C3 R2).
        return new WriteResult(WriteStatus.OK, 0, 0, List.of(), 0);
    }

    /**
     * 보관 기간이 지난 일 단위 파티션을 지운다. 한 번에 하나만 지우고 남았으면 {@code more}로 알린다(§6.4).
     * 파티션의 마지막 날이 보관 기간보다 오래된 것만 지운다 — 기간 안의 행은 절대 지우지 않는다.
     */
    @Override
    public RetentionResult applyRetention(Instant now) throws StoreWriteException {
        List<StorageLayout.Table> tables = layout.tables();
        try {
            for (int step = 0; step < tables.size(); step++) {
                StorageLayout.Table table = tables.get((retentionCursor + step) % tables.size());
                LocalDate cutoff = now.atZone(ZoneOffset.UTC).toLocalDate().minusDays(retentionDays(table));
                List<String[]> expired = expiredPartitions(table.name(), cutoff);
                if (expired.isEmpty()) {
                    continue;
                }
                retentionCursor = (retentionCursor + step) % tables.size();
                String[] partition = expired.get(0);
                metrics.retention(true, 0);
                connection.execute("ALTER TABLE `" + table.name() + "` DROP PARTITION ID '" + partition[0] + "'");
                boolean more = expired.size() > 1 || hasMoreExpired(tables, now);
                metrics.retention(more, 1);
                return new RetentionResult(Long.parseLong(partition[1]), Long.parseLong(partition[2]), more);
            }
            metrics.retention(false, 0);
            return new RetentionResult(0, 0, false);
        } catch (IOException e) {
            metrics.retention(false, 0);
            throw new StoreWriteException("보관 기간 삭제 실패: " + e.getMessage(), e);
        }
    }

    /** 저장소 쪽 지표. ClickHouse에 묻는다(system.parts, system.merges). */
    public StorageStats storageStats() throws IOException {
        String parts = connection.execute("SELECT sum(bytes_on_disk), sum(rows) FROM system.parts "
                + "WHERE database = currentDatabase() AND active AND startsWith(table, '"
                + StorageLayout.TABLE_PREFIX + "')").strip();
        String[] values = parts.split("\t");
        long bytes = Long.parseLong(values[0]);
        long rows = Long.parseLong(values[1]);
        long merges = Long.parseLong(connection.execute(
                "SELECT count() FROM system.merges WHERE database = currentDatabase()").strip());
        return new StorageStats(bytes, rows, merges);
    }

    /**
     * 원본 테이블의 디스크 사용량.
     *
     * @param diskUsedBytes {@code io.store_disk_used_bytes}
     * @param rows          저장된 행 수
     * @param mergesRunning {@code io.store_merges_running}
     */
    public record StorageStats(long diskUsedBytes, long rows, long mergesRunning) {
        /** {@code io.bytes_per_event}. 행이 없으면 빈 값(0이 아니다). */
        public Optional<Double> bytesPerEvent() {
            return rows == 0 ? Optional.empty() : Optional.of((double) diskUsedBytes / rows);
        }
    }

    @Override
    public void close() {
        // 들고 있는 것이 없다. HTTP 연결은 JDK 클라이언트가 정리한다.
    }

    private TableEncoder encoderFor(int moduleId) {
        for (int i = 0; i < moduleIds.length; i++) {
            if (moduleIds[i] == moduleId) {
                return moduleEncoders[i];
            }
        }
        // module_id 0 = 카테고리 없는 레코드(파싱하지 않은 원문: 미등록 장비, 로그 유형 없는 장비, 파싱 실패). 원문 테이블에
        // 넣는다(F10). 모르는 모듈(실행 중 등록한 사용자 모듈 등)은 장비 칸이 있어 원문 테이블에 맞지 않는다 — 거절한다.
        return moduleId == 0 ? rawEncoder : null;
    }

    private boolean isExisting(long offset) {
        return existing.length > 0 && Arrays.binarySearch(existing, offset) >= 0;
    }

    // 세대별로 본다(store-writer.md §4.7): 이 배치 세대의 행과 빈 세대 행(이 변경 전 데이터, §4.8 이행 규칙)만 "이미 넣음"이다.
    // 다른 세대(지운 Journal)의 행은 offset이 겹쳐도 새 레코드를 가로막지 않는다(C7).
    private void loadExisting(String stream, String generation, long fromOffset) throws StoreWriteException {
        StringBuilder sql = new StringBuilder("SELECT journal_offset FROM (");
        for (int i = 0; i < encoders.size(); i++) {
            if (i > 0) {
                sql.append(" UNION ALL ");
            }
            sql.append("SELECT `").append(StorageLayout.OFFSET_COLUMN).append("` AS journal_offset FROM `")
                    .append(encoders.get(i).tableName()).append("` WHERE `").append(StorageLayout.STREAM_COLUMN)
                    .append("` = {stream:String} AND `").append(StorageLayout.GENERATION_COLUMN)
                    .append("` IN ({generation:String}, '') AND `").append(StorageLayout.OFFSET_COLUMN)
                    .append("` >= {from:UInt64}");
        }
        sql.append(") ORDER BY journal_offset LIMIT ").append(MAX_EXISTING_OFFSETS + 1);
        String body;
        try {
            body = connection.execute(sql.toString(),
                    Map.of("stream", ClickHouseConnection.escapeParam(stream),
                            "generation", ClickHouseConnection.escapeParam(generation),
                            "from", Long.toUnsignedString(fromOffset)),
                    Map.of(), settings.requestTimeout());
        } catch (IOException e) {
            throw new StoreWriteException("재시작 확인 질의 실패: " + e.getMessage(), e);
        }
        String[] lines = body.isEmpty() ? new String[0] : body.split("\n");
        if (lines.length > MAX_EXISTING_OFFSETS) {
            throw new StoreWriteException("커밋되지 않은 구간에 이미 들어간 행이 너무 많다(커밋 주기를 확인)", null);
        }
        long[] offsets = new long[lines.length];
        for (int i = 0; i < lines.length; i++) {
            offsets[i] = Long.parseLong(lines[i].strip());
        }
        existing = offsets;
    }

    private List<String[]> expiredPartitions(String table, LocalDate cutoff) throws IOException {
        String body = connection.execute("SELECT partition_id, sum(rows), sum(bytes_on_disk) FROM system.parts "
                + "WHERE database = currentDatabase() AND table = {t:String} AND active "
                + "GROUP BY partition_id ORDER BY partition_id",
                Map.of("t", table), Map.of(), Duration.ofSeconds(30));
        List<String[]> expired = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            String[] cols = line.split("\t");
            // 파티션 ID는 toYYYYMMDD의 8자리다. 꼴이 다르면 건드리지 않는다(SQL에 들어가는 값이다).
            if (!cols[0].matches("\\d{8}")) {
                continue;
            }
            LocalDate day = LocalDate.parse(cols[0], PARTITION_DAY);
            if (day.isBefore(cutoff)) {
                expired.add(cols);
            }
        }
        return expired;
    }

    /**
     * 표의 지금 보관 일수. 운영 중에 화면·API가 표의 TTL을 바꾼다(FX11, system.yaml §7) — 빌드 기본값으로 지우면 고객이 늘린 기간의 로그를
     * 지운다. 표 정의에서 읽지 못하면 빌드 기본값이다.
     */
    private int retentionDays(StorageLayout.Table table) throws IOException {
        String definition = connection.execute("SELECT engine_full FROM system.tables WHERE database = currentDatabase() "
                + "AND name = {t:String}", Map.of("t", table.name()), Map.of(), Duration.ofSeconds(30));
        return dev.clipsplatform.data.store.clickhouse.retention.LogRetention.ttlDays(definition)
                .orElse(table.retentionDays());
    }

    private boolean hasMoreExpired(List<StorageLayout.Table> tables, Instant now) throws IOException {
        for (StorageLayout.Table table : tables) {
            LocalDate cutoff = now.atZone(ZoneOffset.UTC).toLocalDate().minusDays(retentionDays(table));
            if (!expiredPartitions(table.name(), cutoff).isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
