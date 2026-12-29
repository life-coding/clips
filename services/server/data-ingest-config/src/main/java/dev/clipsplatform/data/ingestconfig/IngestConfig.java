package dev.clipsplatform.data.ingestconfig;

// 수신 설정 조립 한 곳: 마이그레이션(device·data) → 콘텐츠 팩 → 리비전 초기화(+ 첫 기동 씨앗) → LISTEN 시작.
// bootstrap(운영)과 통합 테스트가 같은 길을 쓴다.

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import dev.clipsplatform.data.ingestconfig.mapping.MappingContent;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.RuntimeFieldSource;
import dev.clipsplatform.device.registry.DeviceRegistry;
import dev.clipsplatform.device.registry.DeviceSchema;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * 실행 중인 수신 설정 묶음. {@link #close()}가 LISTEN 스레드를 멈춘다(DB 연결은 호출자의 데이터 소스가 가진다).
 * 서비스 객체들은 스레드 안전하다.
 */
@SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "조립 결과로 공유 서비스 객체(스레드 안전)를 나눠 준다. 값이 아니다")
public final class IngestConfig implements AutoCloseable {

    /** 기동·씨앗 같은 시스템 변경의 리비전 기록 이름. */
    public static final String SYSTEM_ACTOR = "system";

    private static final System.Logger LOG = System.getLogger(IngestConfig.class.getName());

    private final DataSource dataSource;
    private final ContentPack content;
    private final RevisionSignal signal;
    private final ConfigRevisions revisions;
    private final DeviceRegistry registry;
    private final Listeners listeners;
    private final DeviceTypes deviceTypes;
    private final DeviceTypeCodeIndex deviceTypeCodes;
    private final ConfigSnapshots snapshots;
    private final ApplyReports reports;
    private final LogTypes logTypes;
    private final InternalConfigApi internalApi;
    private final RevisionWatcher watcher;

    private IngestConfig(DataSource dataSource, Settings settings, ContentPack content, Clock clock) {
        this.dataSource = dataSource;
        this.content = content;
        this.signal = new RevisionSignal();
        this.revisions = new ConfigRevisions(content.schemaVersion(), clock, signal);
        this.registry = new DeviceRegistry(dataSource, revisions, new ReferenceCatalog(content), clock,
                settings.maxDevices());
        this.listeners = new Listeners(dataSource, revisions, clock, settings.maxListeners());
        this.deviceTypes = new DeviceTypes(dataSource, revisions, content, registry, clock);
        this.deviceTypeCodes = DeviceTypeCodeIndex.of(dataSource, content, signal);
        this.snapshots = new ConfigSnapshots(dataSource, revisions, listeners, registry, clock);
        this.reports = new ApplyReports();
        this.logTypes = new LogTypes(dataSource, revisions, MappingContent.load(), clock, content, registry);
        this.internalApi = new InternalConfigApi(snapshots, signal, reports, clock);
        this.watcher = new RevisionWatcher(dataSource, signal);
    }

    /**
     * 설정.
     *
     * @param maxDevices 장비 수 상한({@code device.registry.max_devices})
     * @param maxListeners 리스너 수 상한({@code data.ingest.listeners.max})
     * @param seedFile 첫 기동 씨앗(ingest 설정 파일). 비면 씨앗 없이 시작한다
     * @param defaultListeners 첫 기동에 기본 리스너(syslog UDP·TCP 514, 꺼 둔 TLS 6514)를 넣나
     *     (ingest-config.md §2 시나리오 1행, H26 결정 1). 제품은 넣는다
     */
    public record Settings(int maxDevices, int maxListeners, Optional<Path> seedFile, boolean defaultListeners) {

        /** 제품 설정: 첫 기동에 기본 리스너를 넣는다. */
        public Settings(int maxDevices, int maxListeners, Optional<Path> seedFile) {
            this(maxDevices, maxListeners, seedFile, true);
        }

        /**
         * 시험용 빈 시작: spec 상한, 씨앗 없음, <b>기본 리스너 없음</b>. 리스너를 직접 만들고 목록·충돌을 보는 시험이
         * 기본 리스너에 섞이지 않게 한다. 제품 기동은 {@link #Settings(int, int, Optional)}을 쓴다.
         */
        public static Settings defaults() {
            return new Settings(DeviceRegistry.DEFAULT_MAX_DEVICES, Listeners.DEFAULT_MAX_LISTENERS, Optional.empty(),
                    false);
        }
    }

    /**
     * 마이그레이션하고 리비전을 초기화하고 LISTEN을 시작한다.
     *
     * @throws ConfigStorageException DB에 닿지 못했거나 마이그레이션이 실패했다(server 기동을 멈춘다)
     */
    public static IngestConfig start(DataSource dataSource, Settings settings, Clock clock) {
        return start(dataSource, settings, ContentPack.load(), clock);
    }

    static IngestConfig start(DataSource dataSource, Settings settings, ContentPack content, Clock clock) {
        try {
            DeviceSchema.migrate(dataSource);
        } catch (RuntimeException e) {
            throw new ConfigStorageException("device 스키마 마이그레이션", e);
        }
        IngestConfigSchema.migrate(dataSource);
        IngestConfig config = new IngestConfig(dataSource, settings, content, clock);
        SeedFile seed = settings.seedFile().map(path -> readSeed(path, content)).orElseGet(SeedFile::empty);
        long revision = config.revisions.initialize(dataSource, SYSTEM_ACTOR,
                seed.step(config.listeners, config.registry, settings.defaultListeners()));
        LOG.log(System.Logger.Level.INFO, "수신 설정 리비전 {0} (콘텐츠 schema_version {1})", revision,
                content.schemaVersion());
        // v3 이관(§4.16): 옛 칸(장비 log_type_id·장비 유형 default_log_type_id)을 목록으로. 옮길 것이 없으면 아무것도 하지 않는다.
        LogTypeListMigration.start(dataSource, config.revisions, content, clock);
        config.watcher.start();
        return config;
    }

    /** 씨앗 파일을 못 읽으면 경고하고 씨앗 없이 시작한다 — 설정은 화면에서 넣을 수 있다. */
    private static SeedFile readSeed(Path path, ContentPack content) {
        try {
            return SeedFile.read(path, content);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "첫 기동 씨앗 파일을 읽지 못해 씨앗 없이 시작한다: {0}", e.getMessage());
            return SeedFile.empty();
        }
    }

    public ContentPack content() {
        return content;
    }

    public RevisionSignal signal() {
        return signal;
    }

    public DeviceRegistry registry() {
        return registry;
    }

    public Listeners listeners() {
        return listeners;
    }

    public DeviceTypes deviceTypes() {
        return deviceTypes;
    }

    /** 장비 유형 이름 → 코드 캐시(알람 룰 applies_to — H36). 감시 스레드는 쓰는 쪽(조립)이 {@link DeviceTypeCodeIndex#start}로 띄운다. */
    public DeviceTypeCodeIndex deviceTypeCodes() {
        return deviceTypeCodes;
    }

    public ConfigSnapshots snapshots() {
        return snapshots;
    }

    /** 로그 유형 등록(H11). */
    public LogTypes logTypes() {
        return logTypes;
    }

    public ApplyReports reports() {
        return reports;
    }

    public InternalConfigApi internalApi() {
        return internalApi;
    }

    /**
     * 후보 → 그 후보로 만든 로그 유형(후보 화면의 상태와 재처리 조건).
     *
     * @throws ConfigStorageException DB 실패
     */
    public java.util.Map<String, CandidateLink> candidateLinks() {
        return Tx.read(dataSource, "후보 연결 조회", LogTypeStore::candidateLinks);
    }

    /** 변경 알림(LISTEN) 연결이 붙어 있는가. DB 상태 화면이 쓴다. */
    public boolean listening() {
        return watcher.connected();
    }

    /**
     * 적용된 사용자 로그 유형의 장비 고유 칸(H13). 검색 필드 목록과 저장소 엔진의 칸 위치표에 넘긴다.
     *
     * @param model 빌드 필드 목록(질의 이름 {@code dev.<이름>} 규칙에 쓴다)
     */
    public RuntimeFieldSource fieldSource(FieldRegistry model) {
        return LogTypeFields.of(dataSource, this::serverRevision, model);
    }

    /**
     * server 리비전. 알림으로 아는 값이 있으면 그것, 없으면 DB를 읽는다.
     *
     * @throws ConfigStorageException DB 실패
     */
    public long serverRevision() {
        long known = signal.current();
        return known >= 0 ? known : snapshots.storedRevision();
    }

    @Override
    public void close() {
        deviceTypeCodes.close();
        watcher.close();
    }
}
