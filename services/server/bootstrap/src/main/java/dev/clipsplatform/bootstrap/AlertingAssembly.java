package dev.clipsplatform.bootstrap;

// 알람 모듈 조립 (작업 H30): 감사 표 → 알람 표 마이그레이션 → 기본 룰·비밀 값 키·화면 알림 자리 → 공개·내부 API.
//
// 왜 여기인가: data-alerting은 HTTP를 모르고, 인증(요청한 사람)·내부 포트는 조립의 몫이다. 인증이 아직 없으므로 공개 API는
// 개발용 사용자(Operator.development())로 부른다 — TODO(H30-후속): access 명세 확정 뒤 로그인한 사용자를 넘긴다.

import dev.clipsplatform.data.alerting.Alerting;
import dev.clipsplatform.data.alerting.AlertingApi;
import dev.clipsplatform.data.alerting.BuiltinRules;
import dev.clipsplatform.data.alerting.ConsoleChannel;
import dev.clipsplatform.data.alerting.OperatorDirectory;
import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditSchema;
import java.time.Clock;
import javax.sql.DataSource;

/** 열린 알람 모듈. {@link #close()}로 통지 발송을 멈춘다. */
final class AlertingAssembly implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(AlertingAssembly.class.getName());

    private final Alerting alerting;

    private AlertingAssembly(Alerting alerting) {
        this.alerting = alerting;
    }

    /**
     * @param dataSource 설정 저장소와 같은 DB(연결 상한을 함께 쓴다)
     * @throws dev.clipsplatform.data.alerting.AlertingStorageException 마이그레이션 실패
     */
    static AlertingAssembly start(DataSource dataSource, ServerConfig.AlertingSettings settings, Clock clock) {
        // 룰·채널 변경 감사가 같은 트랜잭션에 platform.audit_outbox를 쓴다. 작업 조립(JobAssembly)과 순서가 바뀌어도 되게
        // 여기서도 올린다(Flyway는 멱등이다).
        AuditSchema.migrate(dataSource);
        SecretBox secrets;
        if (settings.secretKey().isPresent()) {
            secrets = SecretBox.of(settings.secretKey().get());
        } else {
            LOG.log(System.Logger.Level.WARNING, "{0}가 없다. 채널 비밀 값을 이 프로세스 동안만 쓰는 임시 키로 암호화한다 — "
                    + "재기동하면 메일 비밀번호·Webhook 서명 키를 다시 넣어야 한다", ServerConfig.ALERTING_SECRET_KEY);
            secrets = SecretBox.ephemeral();
        }
        // 기본 알람 콘텐츠(schema/content/alerts, alerting.md §5.2 #3)가 아직 없다. 생기면 여기서 읽어 넘긴다.
        // TODO(H30-후속): A의 기본 알람 콘텐츠가 들어오면 BuiltinRules.parse로 싣는다.
        Alerting alerting = Alerting.start(dataSource, new AuditLog(dataSource), new Alerting.Settings(
                BuiltinRules.none(), secrets, ConsoleChannel.NONE, OperatorDirectory.development(), settings.publicUrl()),
                clock);
        return new AlertingAssembly(alerting);
    }

    AlertingApi api() {
        return alerting.api();
    }

    @Override
    public void close() {
        alerting.close();
    }
}
