package dev.clipsplatform.data.alerting;

// 알람 모듈의 입구 (작업 H30). 조립(bootstrap)은 이것 하나를 만들고 API 두 개(공개·내부)를 HTTP에 잇는다.
//
// 흐름(alerting.md §4.1): 발동(realtime POST /internal/alerting/firings, 같은 프로세스의 상태 평가기·스케줄러는 submit) →
// FiringIntake(묶기·억제·유지보수 창·저장, 커밋) → Notifier(화면·메일·Webhook, 재시도, 통지 기록, 지연 계측).

import dev.clipsplatform.platform.audit.AuditLog;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import javax.sql.DataSource;

/** 열린 알람 모듈. 스레드 안전하다. {@link #close()}로 통지 발송을 멈춘다(DB는 조립한 쪽이 닫는다). */
public final class Alerting implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(Alerting.class.getName());

    /**
     * 설정.
     *
     * @param builtin 기본 룰(콘텐츠)
     * @param secrets 채널 비밀 값 암호화
     * @param console 화면 알림 자리
     * @param operators 담당자 찾기
     * @param publicUrl 콘솔 주소({@code platform.http.public_url}) — 통지 본문의 console_url
     */
    public record Settings(BuiltinRules builtin, SecretBox secrets, ConsoleChannel console, OperatorDirectory operators,
            Optional<String> publicUrl) {
    }

    private final Clock clock;
    private final AuditTrail audit;
    private final Rules rules;
    private final Channels channels;
    private final FiringIntake intake;
    private final AlertHandling handling;
    private final AlertQueries queries;
    private final MaintenanceWindows maintenance;
    private final AlertingMetrics metrics = new AlertingMetrics();
    private final Notifier notifier;
    private final AlertingApi api;

    private Alerting(DataSource dataSource, AuditLog auditLog, Settings settings, Clock clock, AddressPolicy addresses,
            List<Duration> retryDelays) {
        this.clock = clock;
        this.audit = new AuditTrail(auditLog, clock);
        this.rules = new Rules(dataSource, settings.builtin(), audit, clock);
        this.channels = new Channels(dataSource, settings.secrets(), addresses, audit, clock);
        this.intake = new FiringIntake(dataSource, rules, clock);
        this.handling = new AlertHandling(dataSource, settings.operators(), clock);
        this.queries = new AlertQueries(dataSource, settings.operators());
        this.maintenance = new MaintenanceWindows(dataSource, audit, clock);
        this.notifier = new Notifier(dataSource, channels, new WebhookSender(addresses, clock), new SmtpSender(),
                settings.console(), metrics, clock, settings.publicUrl(), this::notifyFailure, intake::purgeSeen,
                retryDelays);
        this.api = new AlertingApi(this);
    }

    /**
     * 마이그레이션하고 연다.
     *
     * @param dataSource 설정 저장소와 같은 PostgreSQL(연결 상한을 함께 쓴다). platform 스키마(감사)는 먼저 올려 둔다
     * @param auditLog 감사 아웃박스
     * @throws AlertingStorageException 마이그레이션 실패
     */
    public static Alerting start(DataSource dataSource, AuditLog auditLog, Settings settings, Clock clock) {
        return start(dataSource, auditLog, settings, clock, AddressPolicy.standard(), Notifier.RETRY_DELAYS);
    }

    /** 주소 규칙·재시도 간격을 바꿔 연다. 루프백 시험 수신기를 쓰는 테스트만 부른다. */
    static Alerting start(DataSource dataSource, AuditLog auditLog, Settings settings, Clock clock,
            AddressPolicy addresses, List<Duration> retryDelays) {
        AlertingSchema.migrate(dataSource);
        Alerting alerting = new Alerting(dataSource, auditLog, settings, clock, addresses, retryDelays);
        alerting.notifier.start();
        return alerting;
    }

    /** 공개·내부 API. */
    public AlertingApi api() {
        return api;
    }

    /** 유지보수 창(계약에 HTTP 경로가 아직 없다 — MaintenanceWindows 주석). */
    public MaintenanceWindows maintenance() {
        return maintenance;
    }

    /** 지연·건수 지표. */
    public AlertingMetrics metrics() {
        return metrics;
    }

    /**
     * 같은 프로세스의 판정기(상태 평가기 #5, 주기 룰 #9)가 발동을 넘긴다. 내부 HTTP 경로와 같은 처리다.
     *
     * @return 발동마다 결과 이름(FiringBatchResult outcome)
     * @throws AlertingStorageException 저장 실패 — 판정기가 다음 평가에서 다시 보낸다
     */
    public List<String> submit(List<Firing> firings) {
        return accept(firings, System.nanoTime()).stream().map(FiringIntake.Outcome::outcome).toList();
    }

    List<FiringIntake.Outcome> accept(List<Firing> firings, long receivedNanos) {
        metrics.firingsReceived(firings.size());
        FiringIntake.Accepted accepted = intake.accept(firings, receivedNanos);
        notifier.dispatch(accepted.notices());
        return accepted.outcomes();
    }

    /**
     * 끝내 실패한 통지 → 통지 실패 장애 알람(AL-R14). 이 알람은 화면으로만 간다(RuleDefinition.consoleOnly) — 실패가
     * 실패를 낳지 않는다. 기본 룰(sys.notify_failure)이 콘텐츠에 없으면 발동이 ignored가 되고 로그만 남는다.
     */
    private void notifyFailure(Notifier.Failure failure) {
        Instant now = clock.instant();
        Optional<RuleDefinition> rule = rules.find(failure.tenantId(), RuleDefinition.NOTIFY_FAILURE_RULE);
        if (rule.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "통지 실패 알람 룰({0})이 없어 장애 알람을 내지 못한다: channel_id={1}",
                    RuleDefinition.NOTIFY_FAILURE_RULE, failure.channelId());
            return;
        }
        Firing firing = new Firing("notify-" + failure.alertId() + "-" + failure.channelId(), Firing.Kind.FIRE,
                rule.get().id(), rule.get().ruleVersion(), failure.tenantId(), OptionalLong.empty(),
                failure.channelId(), List.of(), 1, now, now, now, false, Optional.empty());
        try {
            accept(List.of(firing), System.nanoTime());
        } catch (AlertingStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "통지 실패 알람을 저장하지 못했다: channel_id={0}", failure.channelId());
        }
    }

    Clock clock() {
        return clock;
    }

    AuditTrail audit() {
        return audit;
    }

    Rules rules() {
        return rules;
    }

    Channels channels() {
        return channels;
    }

    AlertHandling handling() {
        return handling;
    }

    AlertQueries queries() {
        return queries;
    }

    Notifier notifier() {
        return notifier;
    }

    @Override
    public void close() {
        notifier.close();
    }
}
