package dev.clipsplatform.bootstrap;

// 알람 담당자 찾기가 계정 저장소를 본다(alerting.yaml assign 422 invalid-assignee — R2 검토 수정 FX4).
// 없는 계정·다른 테넌트는 없음, 읽기 관리자·비활성 계정은 바꿀 수 없는 사람(담당 지정 422, 이름은 보인다), 관리자는 이름과 함께.
// 공유 PostgreSQL. DB는 기본 clips_p3(AccessHttpIT와 같은 몫, 같은 작업 안에서 차례로 돈다) — IAM_DIRECTORY_IT_DATABASE로 바꿀 수 있다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.alerting.Operator;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.authz.AccountKind;
import dev.clipsplatform.platform.iam.Account;
import dev.clipsplatform.platform.iam.IamService;
import dev.clipsplatform.platform.iam.PasswordHasher;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.Optional;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("postgres")
class IamOperatorDirectoryIT {

    private static final String DATABASE = System.getenv().getOrDefault("IAM_DIRECTORY_IT_DATABASE", "clips_p3");

    @TempDir
    Path dir;

    @Test
    void assigneesComeFromAccounts() throws Exception {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(System.getenv().getOrDefault("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE));
        Optional.ofNullable(System.getenv("POSTGRES_USER")).ifPresent(source::setUser);
        Optional.ofNullable(System.getenv("POSTGRES_PASSWORD")).ifPresent(source::setPassword);
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS platform CASCADE");
        }
        IamService iam = IamService.start(source, new AuditLog(source), Clock.systemUTC(),
                new IamService.Settings(dir.resolve("initial"), PasswordHasher.PRODUCTION_ITERATIONS));
        IamService.AuditContext setup = IamService.AuditContext.system("test", "테스트 준비");
        Account admin = iam.createUser(setup, "operator1", "운영자 하나", Optional.empty(), AccountKind.ADMIN).account();
        Account viewer = iam.createUser(setup, "viewer1", "보기 하나", Optional.empty(), AccountKind.READONLY).account();
        Account leaver = iam.createUser(setup, "leaver1", "떠난 사람", Optional.empty(), AccountKind.ADMIN).account();
        iam.updateUser(setup, leaver.userId(), new IamService.UserPatch(Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.of(false)));

        IamOperatorDirectory directory = new IamOperatorDirectory(iam, Clock.systemUTC());

        Operator found = directory.find(0, admin.userId()).orElseThrow();
        assertTrue(found.canChange());
        assertEquals(Optional.of("운영자 하나"), found.displayName(), "이름을 계정에서 가져온다");
        assertFalse(directory.find(0, viewer.userId()).orElseThrow().canChange(), "읽기 관리자는 담당이 될 수 없다");
        Operator gone = directory.find(0, leaver.userId()).orElseThrow();
        assertFalse(gone.canChange(), "비활성 계정은 담당이 될 수 없다");
        assertEquals(Optional.of("떠난 사람"), gone.displayName(), "지난 기록에는 이름이 남는다(AC-R9)");
        assertTrue(directory.find(0, "nobody").isEmpty(), "없는 계정");
        assertTrue(directory.find(1, admin.userId()).isEmpty(), "다른 테넌트");
        assertTrue(directory.find(0, "bad id\n").isEmpty(), "모양이 틀린 ID는 예외 없이 없음");
    }
}
