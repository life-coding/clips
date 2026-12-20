package dev.clipsplatform.platform.audit;

// platform 스키마의 마이그레이션 (ADR-0005 결정 4).
//
// **platform-job의 JobSchema와 설정이 같다. 일부러 같다.**
//
// ADR-0005 §1은 platform-* 모듈 전부가 스키마 하나(platform)를 함께 쓰게 정했고, §4는 "스키마마다 이력 표"를 둔다.
// 그래서 platform 스키마의 판 번호는 하나의 줄이다 — V1(job)과 V2(audit_outbox)가 같은 이력 표에 쌓인다.
// 두 모듈의 마이그레이션 원본이 같은 클래스패스 위치(db/platform)에 있으므로, 둘 중 **어느 쪽을 불러도 전부 적용된다.**
//
// 왜 모듈마다 위치를 가르지 않았나: 위치를 갈라 놓고 이력 표를 공유하면 Flyway가 "적용됐는데 원본이 없는 판"으로 보고
// 기동을 막는다. 이력 표를 가르면 같은 스키마에 판 번호가 두 줄이 되어 순서를 보장할 수 없다. 둘 다 나쁘다.
//
// 왜 공통 모듈로 빼지 않았나: 모듈을 하나 더 만들 만큼의 코드가 아니고, platform-audit이 platform-job에 기대면
// 같은 계층 안에 쓸데없는 방향이 생긴다. 대신 이 주석으로 "같아야 한다"를 못 박는다 —
// 한쪽만 고치면 AuditSchemaTest가 잡는다.

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/** platform 스키마를 최신 판으로 올린다. 상태가 없다. */
public final class AuditSchema {

    /** 이 모듈의 스키마(ADR-0005 표). 제품명을 쓰지 않는다(ADR-0008). */
    public static final String SCHEMA = "platform";

    /** 마이그레이션 원본의 클래스패스 위치. platform-* 모듈이 함께 쓴다(위 주석). */
    static final String LOCATION = "classpath:db/platform";

    /** 이력 표 이름. 스키마마다 하나다. */
    static final String HISTORY_TABLE = "schema_history";

    private AuditSchema() {
    }

    /**
     * 마이그레이션을 적용한다. 이미 최신이면 아무것도 하지 않는다. 여러 server가 동시에 불러도 Flyway가 이력 표를 잠가
     * 한 번만 적용한다.
     *
     * @param dataSource platform 스키마를 둘 DB
     * @throws AuditStorageException 적용 실패
     */
    public static void migrate(DataSource dataSource) {
        try {
            Flyway.configure(AuditSchema.class.getClassLoader())
                    .dataSource(dataSource)
                    .schemas(SCHEMA)
                    .createSchemas(true)
                    .table(HISTORY_TABLE)
                    .locations(LOCATION)
                    // 운영 DB를 지우는 명령을 막는다.
                    .cleanDisabled(true)
                    .load()
                    .migrate();
        } catch (FlywayException e) {
            throw new AuditStorageException("platform 스키마 마이그레이션", e);
        }
    }
}
