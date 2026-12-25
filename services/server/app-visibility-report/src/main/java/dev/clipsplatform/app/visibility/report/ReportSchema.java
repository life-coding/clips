package dev.clipsplatform.app.visibility.report;

// visibility 스키마의 보고서 표 마이그레이션 (ADR-0005 결정 4: 모듈별로, 스키마마다 이력 표).
// visibility 스키마의 다른 주인이 생겨도 섞이지 않게 위치를 db/visibility, 이력 표를 report_schema_history로 가른다.

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/** 보고서 표를 최신 판으로 올린다. 상태가 없다. */
public final class ReportSchema {

    /** 이 모듈이 쓰는 스키마(ADR-0005 표 — 제품 앱 visibility). */
    public static final String SCHEMA = "visibility";

    static final String LOCATION = "classpath:db/visibility";
    static final String HISTORY_TABLE = "report_schema_history";

    private ReportSchema() {
    }

    /**
     * 마이그레이션을 적용한다. 이미 최신이면 아무것도 하지 않는다. 여러 server가 동시에 불러도 Flyway가 이력 표를 잠근다.
     *
     * @throws ReportStorageException 적용 실패
     */
    public static void migrate(DataSource dataSource) {
        try {
            Flyway.configure(ReportSchema.class.getClassLoader())
                    .dataSource(dataSource)
                    .schemas(SCHEMA)
                    .createSchemas(true)
                    .table(HISTORY_TABLE)
                    .locations(LOCATION)
                    // 다른 visibility 주인이 먼저 표를 만들었어도 이 모듈의 V1부터 적용하게 기준선을 판 0으로 찍는다(data-alerting과 같다).
                    .baselineOnMigrate(true)
                    .baselineVersion("0")
                    .cleanDisabled(true)
                    .load()
                    .migrate();
        } catch (FlywayException e) {
            throw new ReportStorageException("visibility 스키마(보고서) 마이그레이션", e);
        }
    }
}
