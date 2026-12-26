package dev.clipsplatform.data.forwarding;

// 전송 모듈의 입구 (작업 H32). 조립(bootstrap)은 이것 하나를 만들고 공개·내부 API를 HTTP에 잇고, 상태 평가기에 전송 입력을 넘긴다.
//
// 흐름(forwarding.md §4.1·§4.9·§4.10·§4.12):
//   콘솔 → ForwardingApi → ForwardRules(PostgreSQL data, 전송 리비전 +1, NOTIFY, 감사)
//   forwarder → InternalForwardingApi GET snapshot(long-poll) / POST applied → ApplyState
//   콘솔 → preview·test → ForwarderClient → forwarder 내부 경로(FW-D12)
//   ForwarderMonitor(1초, forwarder /internal/metrics) → 상태 API·상태 평가기(FW-D11)
//   NamesSync: 수신 설정(장비·장비 유형)이 바뀌면 이름 표 digest를 보고 전송 리비전을 올린다

import dev.clipsplatform.data.alerting.HealthReading;
import dev.clipsplatform.platform.internalauth.InternalToken;
import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.ingestconfig.RevisionSignal;
import dev.clipsplatform.data.ingestconfig.RevisionWatcher;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.audit.AuditLog;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import javax.sql.DataSource;

/** 열린 전송 모듈. 스레드 안전하다. {@link #close()}로 스레드를 멈춘다(DB는 조립한 쪽이 닫는다). */
public final class Forwarding implements AutoCloseable {

    /** FW-D4: 켜진 규칙 상한 기본 8(S 프로파일, 측정 뒤 조정 — 설정 {@code data.forwarding.max_enabled_rules}). */
    public static final int DEFAULT_MAX_ENABLED_RULES = 8;

    /** 설정 상한. 상태 지표(ForwarderMetrics.rules 64행)를 넘지 않게. */
    public static final int MAX_ENABLED_RULES_CEILING = 64;

    /** forwarding.yaml runForwardPreview servers: forwarder 내부 포트 기본 9401. */
    public static final URI DEFAULT_FORWARDER_URL = URI.create("http://127.0.0.1:9401");

    private static final System.Logger LOG = System.getLogger(Forwarding.class.getName());

    /**
     * 설정.
     *
     * @param maxEnabledRules 켜진 규칙 상한(FW-D4)
     * @param forwarderUrl forwarder 내부 포트 {@code http://host:port}. 비면 forwarder를 쓰지 않는 구성이다(미리 보기·테스트 503,
     *     상태 {@code not_configured})
     * @param secrets 클라이언트 개인 키 암호화(FW-D9 — 알람 채널 비밀 값과 같은 방식·같은 키)
     * @param knownField 범위 조건의 필드 이름(별칭 포함)이 검색 필드 목록에 있나
     * @param internalToken forwarder 내부 API(미리 보기·테스트)에 보낼 공유 토큰(FX10)
     */
    public record Settings(int maxEnabledRules, Optional<URI> forwarderUrl, SecretBox secrets,
            Predicate<String> knownField, InternalToken internalToken) {

        /** 개발 기본 토큰으로(시험). 설치물의 토큰을 꽂는 것은 조립(bootstrap)이다. */
        public Settings(int maxEnabledRules, Optional<URI> forwarderUrl, SecretBox secrets, Predicate<String> knownField) {
            this(maxEnabledRules, forwarderUrl, secrets, knownField, InternalToken.fromEnvironment(Map.of()));
        }

        public Settings {
            if (maxEnabledRules < 1 || maxEnabledRules > MAX_ENABLED_RULES_CEILING) {
                throw new IllegalArgumentException("data.forwarding.max_enabled_rules는 1~" + MAX_ENABLED_RULES_CEILING
                        + "이다: " + maxEnabledRules);
            }
        }
    }

    private final RevisionSignal signal = new RevisionSignal();
    private final ForwardRevisions revisions;
    private final ForwardRules rules;
    private final ForwardSnapshots snapshots;
    private final ApplyState applyState = new ApplyState();
    private final ForwarderMonitor monitor;
    private final InternalForwardingApi internalApi;
    private final ForwardingApi api;
    private final RevisionWatcher watcher;
    private final NamesSync namesSync;
    private final DataSource dataSource;
    private final AtomicReference<RuleIndex> index = new AtomicReference<>(new RuleIndex(-1, Map.of(), 0));

    private Forwarding(DataSource dataSource, IngestConfig ingest, AuditLog auditLog, Settings settings,
            Clock clock) {
        this.dataSource = dataSource;
        this.revisions = new ForwardRevisions(clock, signal);
        ForwardingAudit audit = new ForwardingAudit(auditLog, clock);
        this.rules = new ForwardRules(dataSource, revisions, settings.secrets(), audit, clock,
                settings.maxEnabledRules(), settings.knownField());
        this.snapshots = new ForwardSnapshots(dataSource, revisions, rules, ingest);
        Optional<ForwarderClient> client = settings.forwarderUrl()
                .map(url -> new ForwarderClient(url, settings.internalToken()));
        this.monitor = new ForwarderMonitor(client, clock);
        this.internalApi = new InternalForwardingApi(snapshots, signal, applyState, clock);
        this.api = new ForwardingApi(rules, snapshots, signal, applyState, monitor, client, audit, clock);
        this.watcher = new RevisionWatcher(dataSource, signal, ForwardRevisions.CHANNEL, ForwardRevisions.HEAD_QUERY,
                "forwarding-revision-listen");
        this.namesSync = new NamesSync(dataSource, ingest, revisions);
    }

    /**
     * 마이그레이션하고 연다: 리비전 머리 행 → 이름 표 반영 한 번 → LISTEN·이름 표 반영·forwarder 지표 스레드.
     *
     * @param dataSource 설정 저장소와 같은 PostgreSQL(연결 상한을 함께 쓴다). platform 스키마(감사)는 먼저 올려 둔다
     * @param ingest 수신 설정(이름 표의 원천)
     * @throws ForwardingStorageException 마이그레이션·초기화 실패
     */
    public static Forwarding start(DataSource dataSource, IngestConfig ingest, AuditLog auditLog, Settings settings,
            Clock clock) {
        ForwardingSchema.migrate(dataSource);
        Forwarding forwarding = new Forwarding(dataSource, ingest, auditLog, settings, clock);
        forwarding.revisions.initialize(dataSource);
        // 첫 스냅샷이 이름 표를 갖도록 기동 때 한 번 맞춘다(빈 DB는 리비전 0 → 1).
        forwarding.namesSync.syncOnce();
        LOG.log(System.Logger.Level.INFO, "전송 설정 리비전 {0}", forwarding.signal.current());
        forwarding.watcher.start();
        forwarding.namesSync.start();
        forwarding.monitor.start();
        return forwarding;
    }

    /** 공개 API(/api/v1/forwarding/*). */
    public ForwardingApi api() {
        return api;
    }

    /** 내부 API(/internal/forwarding/*). */
    public InternalForwardingApi internalApi() {
        return internalApi;
    }

    /**
     * 상태 평가기의 전송 입력(FW-D11). 평가 스레드에서 1초마다 불린다 — 규칙 표는 리비전이 바뀔 때만 다시 읽는다.
     *
     * @return forwarder를 쓰지 않는 구성이면 빈 값
     */
    public Optional<HealthReading.ForwarderReading> healthReading() {
        ForwarderMonitor.Observation observation = monitor.latest();
        if ("not_configured".equals(observation.status())) {
            return Optional.empty();
        }
        RuleIndex rules = index();
        List<HealthReading.ForwardRuleReading> readings = new ArrayList<>();
        if (observation.ok()) {
            observation.rules().forEach((ruleId, row) -> {
                RuleMeta meta = rules.byId().get(ruleId);
                if (meta != null) {
                    readings.add(reading(ruleId, meta, row));
                }
            });
        }
        return Optional.of(new HealthReading.ForwarderReading(observation.label(), rules.enabled() > 0,
                observation.lastOkAt(), observation.since(), readings));
    }

    private static HealthReading.ForwardRuleReading reading(long ruleId, RuleMeta meta, JsonObject row) {
        Optional<Double> hold = RuleMetrics.rate(row, "hold_ratio");
        Optional<Long> gaps = RuleMetrics.count(row, "gaps_total");
        return new HealthReading.ForwardRuleReading(meta.tenantId(), ruleId, meta.udp(),
                RuleMetrics.instant(row, "disconnected_since"),
                hold.map(OptionalDouble::of).orElseGet(OptionalDouble::empty),
                gaps.map(OptionalLong::of).orElseGet(OptionalLong::empty));
    }

    private RuleIndex index() {
        RuleIndex current = index.get();
        long revision = signal.current();
        if (current.revision() == revision) {
            return current;
        }
        try {
            RuleIndex fresh = Store.read(dataSource, "전송 규칙 색인", tx -> {
                Map<Long, RuleMeta> byId = new HashMap<>();
                int enabled = 0;
                for (ForwardRules.Stored rule : ForwardRules.all(tx)) {
                    byId.put(rule.ruleId(), new RuleMeta(rule.tenantId(), "udp".equals(ForwardRules.protocol(rule.spec()))));
                    enabled += rule.enabled() ? 1 : 0;
                }
                return new RuleIndex(revisions.current(tx), byId, enabled);
            });
            index.set(fresh);
            return fresh;
        } catch (ForwardingStorageException e) {
            // DB를 못 읽으면 앞 판으로 판정한다 — 저장소 장애가 전송 알람까지 멈추게 하지 않는다.
            return current;
        }
    }

    private record RuleMeta(long tenantId, boolean udp) {
    }

    private record RuleIndex(long revision, Map<Long, RuleMeta> byId, int enabled) {

        RuleIndex {
            byId = Map.copyOf(byId);
        }
    }

    /** 이름 표 반영을 지금 한 번 한다(테스트 — 스레드를 기다리지 않으려고). */
    Optional<Long> syncNames() {
        return namesSync.syncOnce();
    }

    /** forwarder 지표를 지금 한 번 모은다(테스트). */
    void collectForwarder() {
        monitor.collectOnce();
    }

    @Override
    public void close() {
        monitor.close();
        namesSync.close();
        watcher.close();
    }
}
