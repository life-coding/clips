package dev.clipsplatform.data.ingestconfig;

// data 스키마의 수신 설정 표 마이그레이션 (ADR-0005 결정 4: 모듈별로, 스키마마다 이력 표).

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/** 수신 설정 표를 최신 판으로 올린다. 상태가 없다. */
public final class IngestConfigSchema {

    /** 이 모듈이 쓰는 스키마(ADR-0005 표). */
    public static final String SCHEMA = "data";

    static final String LOCATION = "classpath:db/data";

    /**
     * 이력 표 이름. data 스키마는 다른 data-* 모듈(저장·전송 설정 등)도 쓸 것이므로 모듈 이름을 붙여 이력이 섞이지 않게 한다.
     */
    static final String HISTORY_TABLE = "ingest_config_schema_history";

    private IngestConfigSchema() {
    }

    /**
     * 마이그레이션을 적용한다. 이미 최신이면 아무것도 하지 않는다.
     *
     * @throws ConfigStorageException 적용 실패
     */
    public static void migrate(DataSource dataSource) {
        try {
            Flyway.configure(IngestConfigSchema.class.getClassLoader())
                    .dataSource(dataSource)
                    .schemas(SCHEMA)
                    .createSchemas(true)
                    .table(HISTORY_TABLE)
                    .locations(LOCATION)
                    .cleanDisabled(true)
                    .load()
                    .migrate();
        } catch (FlywayException e) {
            throw new ConfigStorageException("data 스키마(수신 설정) 마이그레이션", e);
        }
    }
}
