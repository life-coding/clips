package dev.clipsplatform.bootstrap;

// 알람 모듈 조립 (작업 H30·H32·H33): 감사 표 → 알람 표 마이그레이션 → 기본 룰(콘텐츠 묶음)·비밀 값 키·화면 알림 자리 → 공개·내부 API,
// 상태 평가기(장애·전송 알람 판정, H32), 주기 룰·7일 미리보기 작업(H33).
//
// 왜 여기인가: data-alerting은 HTTP·수집기를 모르고, 인증(요청한 사람)·내부 포트·지표 원천을 잇는 것은 조립의 몫이다.

import dev.clipsplatform.data.alerting.Alerting;
import dev.clipsplatform.data.alerting.AlertingApi;
import dev.clipsplatform.data.alerting.AlertingStorageException;
import dev.clipsplatform.data.alerting.BuiltinRules;
import dev.clipsplatform.data.alerting.ConsoleChannel;
import dev.clipsplatform.data.alerting.DeviceTypeCodes;
import dev.clipsplatform.data.alerting.HealthEvaluator;
import dev.clipsplatform.data.alerting.OperatorDirectory;
import dev.clipsplatform.data.alerting.PeriodicJob;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.data.ingestconfig.ConfigStorageException;
import dev.clipsplatform.data.ingestconfig.DeviceTypeCodeIndex;
import dev.clipsplatform.data.schema.SchemaResources;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditSchema;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.sql.DataSource;

/** 열린 알람 모듈. {@link #close()}로 상태 평가와 통지 발송을 멈춘다. */
final class AlertingAssembly implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(AlertingAssembly.class.getName());

    private final Alerting alerting;
    private final SecretBox secrets;
    private final AtomicReference<HealthEvaluator> health = new AtomicReference<>();

    private AlertingAssembly(Alerting alerting, SecretBox secrets) {
        this.alerting = alerting;
        this.secrets = secrets;
    }

    /**
     * @param dataSource 설정 저장소와 같은 DB(연결 상한을 함께 쓴다)
     * @param deviceTypes 장비 유형 코드표(수신 설정 모듈의 캐시) — 룰의 {@code applies_to}를 코드로 푼다(H35). 사용자 정의 유형이 바뀌면
     *     알람 룰 리비전을 올리게 감시 스레드를 여기서 띄운다(H36 lead 결정 ①). 스레드는 수신 설정 모듈이 닫힐 때 멈춘다
     * @param operators 담당자 찾기 — 계정 저장소(AccessAssembly.operators)
     * @throws dev.clipsplatform.data.alerting.AlertingStorageException 마이그레이션 실패
     * @throws IllegalArgumentException 기본 룰 묶음이 틀렸다(빌드 산출물 결함 — 기동을 멈춘다)
     */
    static AlertingAssembly start(DataSource dataSource, ServerConfig.AlertingSettings settings,
            DeviceTypeCodeIndex deviceTypes, OperatorDirectory operators, Clock clock) {
        // 룰·채널 변경 감사가 같은 트랜잭션에 platform.audit_outbox를 쓴다. 작업 조립(JobAssembly)과 순서가 바뀌어도 되게
        // 여기서도 올린다(Flyway는 멱등이다).
        AuditSchema.migrate(dataSource);
        SecretBox secrets;
        if (settings.secretKey().isPresent()) {
            secrets = SecretBox.of(settings.secretKey().get());
        } else {
            LOG.log(System.Logger.Level.WARNING, "{0}가 없다. 채널 비밀 값·전송 TLS 개인 키를 이 프로세스 동안만 쓰는 임시 키로 "
                    + "암호화한다 — 재기동하면 메일 비밀번호·Webhook 서명 키·클라이언트 키를 다시 넣어야 한다",
                    ServerConfig.ALERTING_SECRET_KEY);
            secrets = SecretBox.ephemeral();
        }
        Alerting alerting = Alerting.start(dataSource, new AuditLog(dataSource), new Alerting.Settings(
                builtinRules(), secrets, ConsoleChannel.NONE, operators, settings.publicUrl())
                .withDeviceTypeCodes(deviceTypeCodes(deviceTypes)), clock);
        // 코드표를 새로 읽은 뒤에 리비전을 올린다(Alerting.deviceTypesChanged 주석) — 감시 스레드가 그 순서를 지킨다. 기동 때 한 번 올리고
        // 그 뒤로는 사용자 정의 유형이 바뀔 때 올린다(lead 2026-12-22).
        deviceTypes.start(alerting::deviceTypesChanged);
        return new AlertingAssembly(alerting, secrets);
    }

    /**
     * 장비 유형 이름 → 코드를 알람 모듈에 잇는다(H35 — 전에는 잇지 않아 {@code "*"} 룰만 realtime에 갔고 주기 평가·근거 구간에 장비 유형이
     * 빠졌다). 알람 모듈이 수신 설정 모듈에 직접 의존하지 않게 여기서 함수로 건넨다(DeviceTypeCodes 주석). 표를 읽지 못하면 알람 저장소
     * 실패와 같게 다룬다(API 503, realtime·주기 평가는 다시 한다) — 빈 값으로 답하면 그 룰이 스냅샷에서 조용히 빠진다.
     */
    static DeviceTypeCodes deviceTypeCodes(DeviceTypeCodeIndex deviceTypes) {
        return name -> {
            try {
                return deviceTypes.codeOf(name);
            } catch (ConfigStorageException e) {
                throw new AlertingStorageException("장비 유형 코드 조회", e);
            }
        };
    }

    /** 기본 알람 룰(A24 묶음). 원천 디렉터리가 아니라 생성물 하나를 클래스패스에서 읽는다(spec/content/README.md §7). */
    static BuiltinRules builtinRules() {
        try (InputStream in = SchemaResources.open(SchemaResources.ALERT_RULES)) {
            return BuiltinRules.fromBundle(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("기본 알람 룰 묶음을 읽지 못했다", e);
        }
    }

    /** 알림 채널 메일 — 보고서가 쓴다(H38, RP-D11). */
    dev.clipsplatform.data.alerting.ChannelMail mail() {
        return alerting.mail();
    }

    /** 기간 알람 요약(FX12) — 보고서의 alert_summary 항목이 화면과 같은 계산을 쓴다. */
    dev.clipsplatform.data.alerting.AlertPeriodSummary summarizeAlerts(long tenantId, java.time.Instant from,
            java.time.Instant to) {
        return alerting.summarizeAlerts(tenantId, from, to, java.util.Set.of(), java.util.Set.of());
    }

    /** 보고서 시스템 알람(H38, RP-D10). */
    void reportAlarm(long tenantId, String ruleId, String scopeId, boolean firing, String memo) {
        alerting.reportAlarm(tenantId, ruleId, scopeId, firing, memo);
    }

    AlertingApi api() {
        return alerting.api();
    }

    /** 장비별 끊김 기준 — 알람의 학습 문턱을 화면 수신 상태·끊김 기록에 같게 쓴다(device-registry.yaml "끊김 기준"). */
    dev.clipsplatform.app.visibility.ops.DeviceStaleThreshold deviceStaleThreshold() {
        return alerting::deviceGapThreshold;
    }

    /** 채널 비밀 값과 같은 키. 전송 규칙의 클라이언트 개인 키도 이것으로 둔다(FW-D9 "server 비밀 저장 방식"). */
    SecretBox secrets() {
        return secrets;
    }

    /**
     * 상태 평가기를 시작한다(alerting.md §5.2 #5). 한 번만 부른다.
     *
     * @param source 1초마다 읽을 입력(운영 수집기 + 전송 상태)
     */
    void startHealth(HealthEvaluator.Source source) {
        HealthEvaluator evaluator = alerting.healthEvaluator(source);
        if (!health.compareAndSet(null, evaluator)) {
            throw new IllegalStateException("상태 평가기를 이미 시작했다");
        }
        evaluator.start();
    }

    /**
     * 주기 룰·7일 미리보기를 작업 실행에 잇는다(alerting.md §5.2 #9, §4.7 — 작업 H33). 각 종류 동시 1개(미리보기 "부하" §4.7, 주기 룰은 작업
     * 하나가 모든 룰을 돈다). 주기 룰 작업이 큐에 없으면 넣는다. 한 번만 부른다.
     *
     * @param queries 질의 경로(ClickHouse)
     * @param storeLag 저장 지연(운영 수집기의 store 소비자 lag 최대). 모르면 빈 값
     */
    void startJobs(JobAssembly jobs, QueryExecutor queries, Supplier<Optional<Duration>> storeLag) {
        for (JobHandler handler : alerting.attachJobs(jobs.jobs(), queries, storeLag)) {
            jobs.register(handler, 1);
        }
        PeriodicJob.ensureScheduled(jobs.jobs());
    }

    /**
     * 상태 평가와 주기 룰 평가를 멈춘다. 입력 원천(운영 수집기 — 장비 수신·저장 지연)을 닫기 전에 부른다. 여러 번 불러도 된다.
     * 주기 룰 작업은 큐로 돌아가 다음 기동이 이어 돈다.
     */
    void stopHealth() {
        Optional.ofNullable(health.getAndSet(null)).ifPresent(HealthEvaluator::close);
        alerting.stopPeriodic();
    }

    @Override
    public void close() {
        // 평가기가 먼저다 — 닫힌 발송기에 발동을 넘기지 않게.
        stopHealth();
        alerting.close();
    }
}
