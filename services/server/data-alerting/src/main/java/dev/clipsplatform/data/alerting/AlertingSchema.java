package dev.clipsplatform.data.alerting;

// data 스키마의 알람 표 마이그레이션 (ADR-0005 결정 4: 모듈별로, 스키마마다 이력 표).
//
// data 스키마는 data-ingest-config도 쓴다. 그 모듈의 원본 위치(db/data)·이력 표(ingest_config_schema_history)와 섞이지 않게
// 위치를 db/data-alerting으로, 이력 표를 alerting_schema_history로 가른다 — 같은 위치를 쓰면 한쪽 Flyway가 남의 판을
// "원본 없는 판"으로 보고 기동을 막는다.

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/** 알람 표를 최신 판으로 올린다. 상태가 없다. */
public final class AlertingSchema {

    /** 이 모듈이 쓰는 스키마(ADR-0005 표). */
    public static final String SCHEMA = "data";

    static final String LOCATION = "classpath:db/data-alerting";

    static final String HISTORY_TABLE = "alerting_schema_history";

    private AlertingSchema() {
    }

    /**
     * 마이그레이션을 적용한다. 이미 최신이면 아무것도 하지 않는다. 여러 server가 동시에 불러도 Flyway가 이력 표를 잠근다.
     *
     * @throws AlertingStorageException 적용 실패
     */
    public static void migrate(DataSource dataSource) {
        try {
            Flyway.configure(AlertingSchema.class.getClassLoader())
                    .dataSource(dataSource)
                    .schemas(SCHEMA)
                    .createSchemas(true)
                    .table(HISTORY_TABLE)
                    .locations(LOCATION)
                    // data 스키마는 수신 설정(data-ingest-config)이 먼저 채운다. 그러면 Flyway는 "비지 않은 스키마인데 이 이력 표가
                    // 없다"로 보고 거절한다. 판 0으로 기준선을 찍고 V1부터 적용한다 — 기준선 0은 이 모듈의 어떤 판도 건너뛰지 않는다.
                    .baselineOnMigrate(true)
                    .baselineVersion("0")
                    .cleanDisabled(true)
                    .load()
                    .migrate();
        } catch (FlywayException e) {
            throw new AlertingStorageException("data 스키마(알람) 마이그레이션", e);
        }
    }
}
