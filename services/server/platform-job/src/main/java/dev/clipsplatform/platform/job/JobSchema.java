package dev.clipsplatform.platform.job;

// platform 스키마의 마이그레이션 (ADR-0005 결정 4: 모듈별로, 스키마마다 이력 표).
// device-registry의 DeviceSchema와 같은 모양이다 — 모듈마다 자기 스키마만 올린다.

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/** platform 스키마를 최신 판으로 올린다. 상태가 없다. */
public final class JobSchema {

    /** 이 모듈의 스키마(ADR-0005 표). 제품명을 쓰지 않는다(ADR-0008). */
    public static final String SCHEMA = "platform";

    /** 마이그레이션 원본의 클래스패스 위치. 다른 스키마의 것과 섞이지 않게 모듈마다 다르다. */
    static final String LOCATION = "classpath:db/platform";

    /** 이력 표 이름. 스키마마다 하나다(그래서 이름이 같아도 겹치지 않는다). */
    static final String HISTORY_TABLE = "schema_history";

    private JobSchema() {
    }

    /**
     * 마이그레이션을 적용한다. 이미 최신이면 아무것도 하지 않는다. 여러 server가 동시에 불러도 Flyway가 이력 표를 잠가
     * 한 번만 적용한다.
     *
     * @param dataSource platform 스키마를 둘 DB
     * @throws JobStorageException 적용 실패(DB에 닿지 못함, SQL 오류, 적용된 판의 내용이 바뀜)
     */
    public static void migrate(DataSource dataSource) {
        try {
            Flyway.configure(JobSchema.class.getClassLoader())
                    .dataSource(dataSource)
                    .schemas(SCHEMA)
                    .createSchemas(true)
                    .table(HISTORY_TABLE)
                    .locations(LOCATION)
                    // 운영 DB를 지우는 명령을 막는다. 테스트도 이 경로를 쓰지 않는다.
                    .cleanDisabled(true)
                    .load()
                    .migrate();
        } catch (FlywayException e) {
            throw new JobStorageException("platform 스키마 마이그레이션", e);
        }
    }
}
