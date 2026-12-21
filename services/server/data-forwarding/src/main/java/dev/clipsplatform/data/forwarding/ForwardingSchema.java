package dev.clipsplatform.data.forwarding;

// data 스키마의 전송 규칙 표 마이그레이션 (ADR-0005 결정 4: 모듈별로, 스키마마다 이력 표).

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/** 전송 규칙 표를 최신 판으로 올린다. 상태가 없다. */
final class ForwardingSchema {

    static final String SCHEMA = "data";

    /** 원본 위치. 다른 data-* 모듈(db/data, db/data-alerting)과 섞이지 않게 모듈 이름을 붙인다. */
    static final String LOCATION = "classpath:db/data-forwarding";

    /** 이력 표. data 스키마를 함께 쓰는 다른 모듈의 이력과 섞이지 않게 한다. */
    static final String HISTORY_TABLE = "forwarding_schema_history";

    private ForwardingSchema() {
    }

    /**
     * 마이그레이션을 적용한다. 이미 최신이면 아무것도 하지 않는다.
     *
     * @throws ForwardingStorageException 적용 실패
     */
    static void migrate(DataSource dataSource) {
        try {
            Flyway.configure(ForwardingSchema.class.getClassLoader())
                    .dataSource(dataSource)
                    .schemas(SCHEMA)
                    .createSchemas(true)
                    .table(HISTORY_TABLE)
                    .locations(LOCATION)
                    // data 스키마는 수신 설정·알람이 먼저 채운다. 그러면 Flyway는 "비지 않은 스키마인데 이 이력 표가 없다"로 보고
                    // 거절한다. 판 0으로 기준선을 찍고 V1부터 적용한다(AlertingSchema와 같다 — 0은 이 모듈의 어떤 판도 건너뛰지 않는다).
                    .baselineOnMigrate(true)
                    .baselineVersion("0")
                    .cleanDisabled(true)
                    .load()
                    .migrate();
        } catch (FlywayException e) {
            throw new ForwardingStorageException("data 스키마(전송 규칙) 마이그레이션", e);
        }
    }
}
