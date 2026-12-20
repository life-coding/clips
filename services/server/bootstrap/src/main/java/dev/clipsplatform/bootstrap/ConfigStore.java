package dev.clipsplatform.bootstrap;

// 설정 저장소(PostgreSQL, ADR-0010) 조립: 연결 상한 → 마이그레이션·리비전 초기화·씨앗·LISTEN(IngestConfig) → 상태 검사 →
// 내부 포트(/internal/config/*). server를 닫을 때 거꾸로 닫는다.

import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.QueryEngine;
import java.io.IOException;
import java.time.Clock;
import java.util.Optional;
import org.postgresql.ds.PGSimpleDataSource;

/** 열린 설정 저장소. {@link #close()}로 닫는다. */
final class ConfigStore implements AutoCloseable {

    /** 연결 시도 하나의 시간 상한(초). 기동 때 DB가 없으면 오래 매달리지 않는다. */
    private static final int CONNECT_TIMEOUT_SECONDS = 5;

    private final IngestConfig config;
    private final DatabaseHealth health;
    private final InternalServer internal;

    private ConfigStore(IngestConfig config, DatabaseHealth health, InternalServer internal) {
        this.config = config;
        this.health = health;
        this.internal = internal;
    }

    /**
     * 연다.
     *
     * @param clickhouse 등록된 ClickHouse 조회 엔진(DB 상태 행). 없으면 not_configured
     * @throws IOException 내부 포트를 바인딩할 수 없다
     * @throws dev.clipsplatform.data.ingestconfig.ConfigStorageException DB에 닿지 못했거나 마이그레이션 실패
     */
    static ConfigStore open(ServerConfig.DatabaseSettings settings, Optional<QueryEngine> clickhouse, Clock clock)
            throws IOException {
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        postgres.setUrl(settings.url());
        if (!settings.user().isEmpty()) {
            postgres.setUser(settings.user());
        }
        settings.password().ifPresent(postgres::setPassword);
        postgres.setConnectTimeout(CONNECT_TIMEOUT_SECONDS);
        postgres.setApplicationName("server");
        BoundedDataSource bounded = new BoundedDataSource(postgres, settings.maxConnections());
        IngestConfig config = IngestConfig.start(bounded, new IngestConfig.Settings(settings.maxDevices(),
                settings.maxListeners(), settings.seedFile()), clock);
        DatabaseHealth health = new DatabaseHealth(bounded, clickhouse, clock);
        try {
            health.start();
            InternalServer internal = InternalServer.start(settings.internalPort(), config.internalApi());
            return new ConfigStore(config, health, internal);
        } catch (IOException | RuntimeException e) {
            health.close();
            config.close();
            throw e;
        }
    }

    IngestConfig config() {
        return config;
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
