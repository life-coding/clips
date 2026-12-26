package dev.clipsplatform.bootstrap;

// 설정 저장소(PostgreSQL, ADR-0010) 조립: 연결 상한 → 마이그레이션·리비전 초기화·씨앗·LISTEN(IngestConfig) → 상태 검사 →
// 내부 포트(/internal/config/*). server를 닫을 때 거꾸로 닫는다.

import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.platform.internalauth.InternalToken;
import dev.clipsplatform.data.query.QueryEngine;
import java.io.IOException;
import java.time.Clock;
import java.util.Optional;
import org.postgresql.ds.PGSimpleDataSource;

/** 열린 설정 저장소. {@link #close()}로 닫는다. */
final class ConfigStore implements AutoCloseable {

    /** 연결 시도 하나의 시간 상한(초). 기동 때 DB가 없으면 오래 매달리지 않는다. */
    private static final int CONNECT_TIMEOUT_SECONDS = 5;

    private final javax.sql.DataSource bounded;
    private final IngestConfig config;
    private final DatabaseHealth health;
    private final InternalServer internal;

    private ConfigStore(javax.sql.DataSource bounded, IngestConfig config, DatabaseHealth health,
            InternalServer internal) {
        this.bounded = bounded;
        this.config = config;
        this.health = health;
        this.internal = internal;
    }

    /**
     * 연다.
     *
     * @param clickhouse 등록된 ClickHouse 조회 엔진(DB 상태 행). 없으면 not_configured
     * @param internalToken 내부 포트가 요구할 공유 토큰(FX10)
     * @throws IOException 내부 포트를 바인딩할 수 없다
     * @throws dev.clipsplatform.data.ingestconfig.ConfigStorageException DB에 닿지 못했거나 마이그레이션 실패
     */
    static ConfigStore open(ServerConfig.DatabaseSettings settings, Optional<QueryEngine> clickhouse,
            InternalToken internalToken, Clock clock) throws IOException {
        BoundedDataSource bounded = new BoundedDataSource(postgres(settings, "server"), settings.maxConnections());
        IngestConfig config = IngestConfig.start(bounded, new IngestConfig.Settings(settings.maxDevices(),
                settings.maxListeners(), settings.seedFile()), clock);
        DatabaseHealth health = new DatabaseHealth(bounded, clickhouse, clock);
        try {
            health.start();
            InternalServer internal = InternalServer.start(settings.internalPort(), config.internalApi(), internalToken);
            return new ConfigStore(bounded, config, health, internal);
        } catch (IOException | RuntimeException e) {
            health.close();
            config.close();
            throw e;
        }
    }

    /**
     * 연결 상한 없는 데이터 소스. 서버 밖에서 잠깐 붙는 관리 명령(복구, ServerMain)도 쓴다.
     *
     * @param applicationName PostgreSQL에 보일 이름(누가 붙었는지 가른다)
     */
    static PGSimpleDataSource postgres(ServerConfig.DatabaseSettings settings, String applicationName) {
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        postgres.setUrl(settings.url());
        if (!settings.user().isEmpty()) {
            postgres.setUser(settings.user());
        }
        settings.password().ifPresent(postgres::setPassword);
        postgres.setConnectTimeout(CONNECT_TIMEOUT_SECONDS);
        postgres.setApplicationName(applicationName);
        return postgres;
    }

    /** 내부 포트에 알람 발동 경로(/internal/alerting/firings)를 꽂는다. */
    void useAlerting(dev.clipsplatform.data.alerting.AlertingApi alerting) {
        internal.useAlerting(alerting);
    }

    /** 내부 포트에 전송 경로(/internal/forwarding/*, H32)를 꽂는다. */
    void useForwarding(dev.clipsplatform.data.forwarding.InternalForwardingApi forwarding) {
        internal.useForwarding(forwarding);
    }

    IngestConfig config() {
        return config;
    }

    /**
     * 이 저장소가 쓰는 PostgreSQL 데이터 소스.
     *
     * <p>작업 실행(ADR-0007)과 감사(ADR-0006)가 같은 DB를 쓴다 — 스키마만 다르다(ADR-0005: data·device·platform).
     * 연결 수 상한을 함께 쓰려고 같은 {@link BoundedDataSource}를 넘긴다. 따로 만들면 상한이 두 배가 된다.
     */
    javax.sql.DataSource dataSource() {
        return bounded;
    }

    DatabaseHealth health() {
        return health;
    }

    /** 실제로 바인딩한 내부 포트. */
    int internalPort() {
        return internal.port();
    }

    @Override
    public void close() {
        internal.close();
        health.close();
        config.close();
    }
}
