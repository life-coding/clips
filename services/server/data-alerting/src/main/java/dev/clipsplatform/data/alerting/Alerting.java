package dev.clipsplatform.data.alerting;

// 알람 모듈의 입구 (작업 H30). 조립(bootstrap)은 이것 하나를 만들고 API 두 개(공개·내부)를 HTTP에 잇는다.
//
// 실시간 룰 스냅샷(GET /internal/alerting/rules/snapshot, 작업 R1)은 RealtimeRuleSnapshots + LISTEN 리비전 신호다.
// 흐름(alerting.md §4.1): 발동(realtime POST /internal/alerting/firings, 같은 프로세스의 상태 평가기·스케줄러는 submit) →
// FiringIntake(묶기·억제·유지보수 창·저장, 커밋) → Notifier(화면·메일·Webhook, 재시도, 통지 기록, 지연 계측).

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.job.JobService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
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
     * @param deviceTypeCodes 룰의 {@code applies_to}를 코드로 푼다 — 실시간 스냅샷·주기 평가·미리보기·근거 구간(DeviceTypeCodes 주석)
     * @param realtimeKeyLimit 룰 하나가 기억하는 묶음 키 수 상한({@code data.alerting.realtime.key_limit}, AL-N8)
     */
    public record Settings(BuiltinRules builtin, SecretBox secrets, ConsoleChannel console, OperatorDirectory operators,
            Optional<String> publicUrl, DeviceTypeCodes deviceTypeCodes, int realtimeKeyLimit) {

        public Settings {
            if (realtimeKeyLimit < 1 || realtimeKeyLimit > RealtimeRuleSnapshots.MAX_KEY_LIMIT) {
                throw new IllegalArgumentException("data.alerting.realtime.key_limit은 1~"
                        + RealtimeRuleSnapshots.MAX_KEY_LIMIT + "이다: " + realtimeKeyLimit);
            }
        }

        /** 장비 유형 풀이만 바꾼 설정. 조립이 수신 설정 모듈의 장비 유형 표를 잇는다(H35). */
        public Settings withDeviceTypeCodes(DeviceTypeCodes codes) {
            return new Settings(builtin, secrets, console, operators, publicUrl, codes, realtimeKeyLimit);
        }

        /**
         * 장비 유형 풀이 없이(아직 조립이 잇지 않았다 — {@code "*"} 룰만 realtime에 간다) 키 상한 기본값으로 만든다.
         * H30 조립과 시험이 쓰던 모양이다.
         */
        public Settings(BuiltinRules builtin, SecretBox secrets, ConsoleChannel console, OperatorDirectory operators,
                Optional<String> publicUrl) {
            this(builtin, secrets, console, operators, publicUrl, DeviceTypeCodes.unresolved(),
                    RealtimeRuleSnapshots.DEFAULT_KEY_LIMIT);
        }
    }

    private final DataSource dataSource;
    private final Clock clock;
    private final AuditTrail audit;
    private final Rules rules;
    private final Channels channels;
    private final TypedConditions conditions;
    /** 장비 유형 이름 → 코드(조립이 준다). 실시간 스냅샷·주기 평가·미리보기·근거 구간이 같은 것을 쓴다(H35). */
    private final DeviceTypeCodes deviceTypes;
    private final FiringIntake intake;
    private final AlertHandling handling;
    private final AlertQueries queries;
    private final MaintenanceWindows maintenance;
    private final AlertingMetrics metrics = new AlertingMetrics();
    private final Notifier notifier;
    private final AlertingApi api;
    private final RuleRevisionSignal ruleRevisions = new RuleRevisionSignal();
    private final RuleRevisionWatcher ruleWatcher;
    private final RealtimeRuleSnapshots realtimeSnapshots;
    /** 장비 로그 끊김 학습(MO-R2, H33). 배우기는 주기 룰 작업, 읽기는 상태 평가기. */
    private final DeviceGapBaselines gapBaselines;
    /** 작업 실행(주기 룰·미리보기, H33). 조립이 {@link #attachJobs}로 잇기 전에는 빈 값 — 미리보기는 503이다. */
    private final AtomicReference<JobService> jobs = new AtomicReference<>();
    private final AtomicReference<PeriodicJob> periodic = new AtomicReference<>();
    /** 알람 상세의 주의 문장(S30). 질의 경로가 이어지기 전({@link #attachJobs} 전)에는 빈 값 — 주의 문장은 늘 {@code null}이다. */
    private final AtomicReference<AlertCautions> cautions = new AtomicReference<>();

    private Alerting(DataSource dataSource, AuditLog auditLog, Settings settings, Clock clock, AddressPolicy addresses,
            List<Duration> retryDelays) {
        this.dataSource = dataSource;
        this.clock = clock;
        this.audit = new AuditTrail(auditLog, clock);
        this.deviceTypes = settings.deviceTypeCodes();
        this.rules = new Rules(dataSource, settings.builtin(), audit, deviceTypes, clock);
        this.channels = new Channels(dataSource, settings.secrets(), addresses, audit, clock);
        // 묶음 키 값 → 필드 타입 리터럴(H34): 근거 구간 필터·상세 읽기·주의 문장이 같은 함수를 쓴다. 타입은 스키마 필드 레지스트리
        // (:schema:model 생성물)가 준다 — 한 번 읽어 공유한다(불변이다).
        SchemaFieldRegistry fields = SchemaFieldRegistry.load();
        this.conditions = new TypedConditions(field -> fields.find(field).map(definition -> definition.type()
                .literalType()));
        this.intake = new FiringIntake(dataSource, rules, clock, conditions, deviceTypes);
        this.handling = new AlertHandling(dataSource, settings.operators(), clock);
        this.queries = new AlertQueries(dataSource, settings.operators(), conditions);
        this.maintenance = new MaintenanceWindows(dataSource, audit, settings.operators(), clock);
        this.notifier = new Notifier(dataSource, channels, new WebhookSender(addresses, clock), new SmtpSender(),
                settings.console(), metrics, clock, settings.publicUrl(), this::notifyFailure, intake::purgeSeen,
                retryDelays);
        this.api = new AlertingApi(this);
        this.ruleWatcher = new RuleRevisionWatcher(dataSource, ruleRevisions);
        this.realtimeSnapshots = new RealtimeRuleSnapshots(dataSource, rules, deviceTypes,
                settings.realtimeKeyLimit(), clock);
        this.gapBaselines = new DeviceGapBaselines(dataSource, clock);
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
        alerting.ruleWatcher.start();
        return alerting;
    }

    /** 공개·내부 API. */
    public AlertingApi api() {
        return api;
    }

    /** 유지보수 창(HTTP는 {@link #api()}의 /api/v1/maintenance-windows). */
    MaintenanceWindows maintenance() {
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

    /**
     * 상태 평가기(alerting.md §5.2 #5, 작업 H32)를 만든다. 시작·닫기는 조립한 쪽이 한다({@link HealthEvaluator#start()}).
     * 룰은 이 모듈의 health 룰(덮어쓰기 적용), 발동은 {@link #submit}과 같은 경로다.
     *
     * @param source 1초마다 읽을 입력(수집기·전송 상태를 조립이 옮긴다)
     */
    public HealthEvaluator healthEvaluator(HealthEvaluator.Source source) {
        return new HealthEvaluator(source, tenantId -> rules.list(tenantId).stream()
                .filter(rule -> rule.kind() == Wire.RuleKind.HEALTH).toList(), this::submit, clock,
                gapBaselines::threshold);
    }

    /**
     * 작업 실행에 주기 룰(alerting.md §5.2 #9)과 7일 미리보기(§4.7)를 잇는다(작업 H33). 돌려준 핸들러를 실행기에 등록하고(각 동시 1개)
     * {@link PeriodicJob#ensureScheduled}로 주기 룰 작업을 큐에 넣는 것은 조립의 몫이다. 한 번만 부른다.
     *
     * @param jobService 작업 저장소(미리보기 API가 작업을 만든다)
     * @param queries 질의 경로. 테넌트는 여기서 {@link QueryCaller}로 주입한다(ADR-0002)
     * @param storeLag 저장 지연(store 소비자 lag_seconds의 최대). 모르면 빈 값
     * @return [주기 룰 작업, 미리보기 작업]
     */
    public List<JobHandler> attachJobs(JobService jobService, QueryExecutor queries,
            Supplier<Optional<Duration>> storeLag) {
        PeriodicEvaluator.Queries runner = (tenantId, query, timeout) -> {
            if (tenantId > Integer.MAX_VALUE) {
                // 질의 경로의 테넌트는 int다(QueryCaller). 그보다 큰 테넌트의 룰은 평가하지 못한다 — 그 룰만 건너뛴다.
                throw new dev.clipsplatform.data.query.QueryException(
                        dev.clipsplatform.data.query.ProblemTypes.BAD_REQUEST, "질의 경로가 받지 않는 테넌트 번호다");
            }
            return queries.aggregate(query, new QueryCaller((int) tenantId, Set.of(),
                    "alerting-" + Long.toString(clock.millis(), 36)),
                    new ExecutionOptions(Optional.empty(), Optional.of(timeout))).outcome();
        };
        // 주의 문장(S30): 같은 질의 경로로 센다. 묶음 키 값의 리터럴 타입은 근거 구간 필터와 같은 함수다(TypedConditions, H34).
        AlertCautions.Counter counter = (tenantId, query, timeout) -> {
            if (tenantId > Integer.MAX_VALUE) {
                throw new dev.clipsplatform.data.query.QueryException(
                        dev.clipsplatform.data.query.ProblemTypes.BAD_REQUEST, "질의 경로가 받지 않는 테넌트 번호다");
            }
            return queries.count(query, new QueryCaller((int) tenantId, Set.of(),
                    "alerting-caution-" + Long.toString(clock.millis(), 36)),
                    new ExecutionOptions(Optional.empty(), Optional.of(timeout))).outcome().count();
        };
        AlertCautions attached = new AlertCautions(counter, conditions);
        PeriodicJob periodicJob = new PeriodicJob(new PeriodicEvaluator(runner, rules::enabledPeriodic, this::submit,
                deviceTypes, clock), () -> gapBaselines.learnIfDue(runner), storeLag);
        if (!jobs.compareAndSet(null, jobService) || !periodic.compareAndSet(null, periodicJob)
                || !cautions.compareAndSet(null, attached)) {
            throw new IllegalStateException("작업 실행을 이미 이었다");
        }
        return List.of(periodicJob, new PreviewJob(rules::draft, runner, deviceTypes, clock));
    }

    /**
     * 장비 유형(사용자 정의)의 이름·코드가 바뀌었다 — 알람 룰 리비전을 올려 실시간 룰 스냅샷을 다시 만들게 한다(H36 lead 결정 ①). 스냅샷은
     * 리비전으로 캐시하고 realtime도 리비전으로 다시 받으므로, 룰보다 나중에 만든 장비 유형이 다음 룰 변경까지 빠지지 않게 한다. 조립이
     * 장비 유형 코드표를 새로 읽은 <b>뒤</b> 부른다(server 기동 때도 한 번 — 장비 유형 저장 직후·리비전 올리기 전에 죽은 틈을 메운다, lead
     * 2026-12-22) — 먼저 부르면 새 리비전 스냅샷이 옛 표로 만들어져 그대로 캐시된다.
     * 룰 변경이 아니라 감사는 남기지 않는다. 스레드 안전하다.
     *
     * @throws AlertingStorageException PostgreSQL에 쓸 수 없다(호출자가 다시 한다)
     */
    public void deviceTypesChanged() {
        Tx.plain(dataSource, "장비 유형 변경 — 알람 룰 리비전", tx -> {
            Rules.bumpRevision(tx);
            return null;
        });
    }

    /** 주기 룰 평가를 멈춘다. 저장 지연 원천(운영 수집기)을 닫기 전에 부른다. 여러 번 불러도 된다. */
    public void stopPeriodic() {
        Optional.ofNullable(periodic.get()).ifPresent(PeriodicJob::stop);
    }

    Optional<JobService> jobs() {
        return Optional.ofNullable(jobs.get());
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
                failure.channelId(), List.of(), 1, now, now, now, false, Optional.empty(), Optional.empty());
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

    /**
     * 알람 상세(alerting.yaml AlertDetail) + 주의 문장(AlertCaution, S30). 주의 문장은 저장소 트랜잭션이 끝난 뒤 센다 — 질의(최대 2초)
     * 동안 PostgreSQL 연결을 잡지 않게.
     *
     * @throws Rejection 404
     */
    JsonObject alertDetail(Operator operator, String alertId) throws Rejection {
        JsonObject detail = queries.detail(operator, alertId);
        JsonObject.Builder out = JsonObject.builder();
        detail.members().forEach(out::put);
        return out.put("caution", caution(operator.tenantId(), detail)).build();
    }

    /** 상세 JSON에서 근거 범위를 읽어 센다. 룰에 주의 질문이 없거나 무엇이든 틀리면 JSON {@code null}. */
    private Json caution(long tenantId, JsonObject detail) {
        AlertCautions counter = cautions.get();
        Optional<String> ruleId = Fields.text(detail, "rule_id");
        Optional<JsonObject> range = Fields.object(detail, "evidence").flatMap(e -> Fields.object(e, "time_range"));
        if (counter == null || ruleId.isEmpty() || range.isEmpty()) {
            return Json.ofNull();
        }
        Optional<RuleDefinition.Caution> caution;
        try {
            caution = rules.find(tenantId, ruleId.get()).flatMap(RuleDefinition::caution);
        } catch (AlertingStorageException e) {
            // 룰을 못 읽으면 주의 문장만 비운다 — 상세의 나머지는 이미 읽었다(alerting.yaml AlertCaution #3).
            LOG.log(System.Logger.Level.WARNING, "주의 문장용 룰 조회 실패 — 빈 칸으로 둔다", e);
            return Json.ofNull();
        }
        if (caution.isEmpty()) {
            return Json.ofNull();
        }
        List<Firing.GroupValue> groups = new java.util.ArrayList<>();
        for (Json item : Fields.array(detail, "group_values").map(JsonArray::items).orElse(List.of())) {
            if (!(item instanceof JsonObject value)) {
                return Json.ofNull();
            }
            Optional<String> field = Fields.text(value, "field");
            Optional<String> text = Fields.text(value, "value");
            if (field.isEmpty() || text.isEmpty()) {
                return Json.ofNull();
            }
            groups.add(new Firing.GroupValue(field.get(), text.get()));
        }
        Instant from;
        Instant to;
        try {
            from = Instant.parse(Fields.text(range.get(), "from").orElse(""));
            to = Instant.parse(Fields.text(range.get(), "to").orElse(""));
        } catch (java.time.format.DateTimeParseException e) {
            // 이 모듈이 방금 쓴 시각이라 오지 않는 경로다. 그래도 주의 문장 때문에 상세를 깨지 않는다.
            return Json.ofNull();
        }
        return counter.compute(caution.get(), new AlertCautions.Scope(tenantId, Fields.text(detail, "scope_type").orElse(""),
                Fields.text(detail, "scope_id").orElse(""), groups, from, to));
    }

    AlertQueries queries() {
        return queries;
    }

    Notifier notifier() {
        return notifier;
    }

    RealtimeRuleSnapshots realtimeSnapshots() {
        return realtimeSnapshots;
    }

    RuleRevisionSignal ruleRevisions() {
        return ruleRevisions;
    }

    @Override
    public void close() {
        stopPeriodic();
        ruleWatcher.close();
        notifier.close();
    }
}
