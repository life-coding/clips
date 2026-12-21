package dev.clipsplatform.data.alerting;

// 실시간 룰 스냅샷 만들기 (alerting.yaml RealtimeRuleSnapshot, realtime-alerting.md §2, 작업 R1).
// 켜진 realtime 룰 전부(모든 테넌트)를 덮어쓰기를 적용한 값으로 담는다. 장비 유형 이름은 코드로, 억제 창은 초로 푼다 —
// realtime은 PostgreSQL을 모른다. 리비전과 룰은 한 트랜잭션(REPEATABLE READ)에서 읽어 번호와 내용이 어긋나지 않게 한다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;

/** 스냅샷 만들기. 스레드 안전하다(마지막 스냅샷 하나를 기억한다). */
final class RealtimeRuleSnapshots {

    /** 키 상한 기본값(AL-N8, alerting.yaml RealtimeRuleSnapshot.key_limit "기본 10,000"). */
    static final int DEFAULT_KEY_LIMIT = 10_000;

    /** alerting.yaml RealtimeRuleSnapshot.key_limit.maximum. */
    static final int MAX_KEY_LIMIT = 1_000_000;

    /** alerting.yaml RealtimeRuleSnapshot.rules.maxItems. 넘는 룰은 싣지 않고 로그로 남긴다. */
    static final int MAX_RULES = 10_000;

    /** alerting.yaml RealtimeRule.group_by.maxItems. */
    private static final int MAX_GROUP_BY = RuleKindClassifier.REALTIME_MAX_GROUP_KEYS;

    /**
     * 온프레미스 기본 테넌트(ADR-0002). 룰·덮어쓰기 행이 없어도 기본 룰은 이 테넌트에서 평가한다. 테넌트 대장이 없어서
     * 테넌트 목록 = 기본 테넌트 + 룰·덮어쓰기 행이 있는 테넌트다(R1 PR "남은 문제").
     */
    static final long DEFAULT_TENANT = 0;

    private static final System.Logger LOG = System.getLogger(RealtimeRuleSnapshots.class.getName());

    /** 만든 스냅샷. {@code body}는 응답 본문 그대로다. */
    record Snapshot(long revision, String body, int rules, int excluded) {
    }

    private final DataSource dataSource;
    private final Rules rules;
    private final DeviceTypeCodes deviceTypes;
    private final int keyLimit;
    private final Clock clock;
    private final AtomicReference<Snapshot> last = new AtomicReference<>();

    RealtimeRuleSnapshots(DataSource dataSource, Rules rules, DeviceTypeCodes deviceTypes, int keyLimit, Clock clock) {
        if (keyLimit < 1 || keyLimit > MAX_KEY_LIMIT) {
            throw new IllegalArgumentException("key_limit은 1~" + MAX_KEY_LIMIT + "이다: " + keyLimit);
        }
        this.dataSource = dataSource;
        this.rules = rules;
        this.deviceTypes = deviceTypes;
        this.keyLimit = keyLimit;
        this.clock = clock;
    }

    /** DB의 지금 리비전. */
    long storedRevision() {
        return Tx.plain(dataSource, "알람 룰 리비전", RuleRevisionWatcher::readHead);
    }

    /**
     * 최신 스냅샷. {@code expected}와 같은 리비전을 이미 만들었으면 그것을 준다(long-poll마다 다시 만들지 않는다).
     *
     * @param expected 호출자가 아는 리비전(신호 값). 실제 리비전은 DB에서 다시 읽는다
     * @throws AlertingStorageException PostgreSQL을 읽을 수 없다(API 503)
     */
    Snapshot latest(long expected) {
        Snapshot cached = last.get();
        if (cached != null && cached.revision() == expected) {
            return cached;
        }
        Snapshot built = Tx.plain(dataSource, "실시간 룰 스냅샷", tx -> {
            tx.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            return build(tx);
        });
        last.set(built);
        if (built.excluded() > 0) {
            LOG.log(System.Logger.Level.WARNING, "실시간 룰 스냅샷 {0}: {1}개 룰을 싣지 못했다(장비 유형 이름을 모르거나 모양이 범위 밖)",
                    built.revision(), built.excluded());
        }
        return built;
    }

    private Snapshot build(Connection tx) throws SQLException {
        long revision = RuleRevisionWatcher.readHead(tx);
        List<Json> items = new ArrayList<>();
        int excluded = 0;
        for (long tenant : tenants(tx)) {
            for (RuleDefinition rule : rules.list(tx, tenant)) {
                if (rule.kind() != Wire.RuleKind.REALTIME || !rule.enabled()) {
                    continue;
                }
                Optional<JsonObject> item = toWire(rule, tenant);
                if (item.isEmpty() || items.size() >= MAX_RULES) {
                    excluded++;
                    continue;
                }
                items.add(item.get());
            }
        }
        JsonObject withoutDigest = JsonObject.builder()
                .put("revision", revision)
                .put("created_at", clock.instant().toString())
                .put("key_limit", keyLimit)
                .put("rules", JsonArray.of(items))
                .build();
        String digest = CanonicalJson.sha256(CanonicalJson.write(withoutDigest));
        JsonObject.Builder body = JsonObject.builder();
        withoutDigest.members().forEach(body::put);
        body.put("digest", digest);
        return new Snapshot(revision, body.build().toJson(), items.size(), excluded);
    }

    /** 기본 테넌트 + 룰·덮어쓰기 행이 있는 테넌트, 오름차순. */
    private static List<Long> tenants(Connection tx) throws SQLException {
        List<Long> tenants = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT ? AS tenant_id UNION SELECT tenant_id FROM "
                + "data.alert_rule UNION SELECT tenant_id FROM data.alert_rule_override ORDER BY 1")) {
            statement.setLong(1, DEFAULT_TENANT);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    tenants.add(rows.getLong(1));
                }
            }
        }
        return tenants;
    }

    /**
     * RealtimeRule 하나. 싣지 못하면 빈 값: 필터·임계가 없다, 묶음 키가 2개를 넘는다, 대상이 tenant·site·device가 아니다,
     * 장비 유형 이름을 모른다. 모르는 이름을 빼고 싣지 않는 이유: 나머지 유형만으로 세면 룰 뜻이 바뀌고, 전부 빠지면 "모든 장비"가 된다.
     */
    private Optional<JsonObject> toWire(RuleDefinition rule, long tenant) {
        if (rule.filter().isEmpty() || rule.threshold().isEmpty() || rule.groupBy().size() > MAX_GROUP_BY
                || !Wire.USER_SCOPES.contains(rule.scope())) {
            return Optional.empty();
        }
        Json codes;
        if (rule.appliesTo() instanceof JsonArray names) {
            List<Json> resolved = new ArrayList<>(names.size());
            for (Json name : names.items()) {
                if (!(name instanceof JsonString text)) {
                    return Optional.empty();
                }
                OptionalLong code = deviceTypes.codeOf(text.value());
                if (code.isEmpty() || code.getAsLong() < 1) {
                    return Optional.empty();
                }
                resolved.add(Json.of(code.getAsLong()));
            }
            codes = JsonArray.of(resolved);
        } else {
            codes = Json.ofNull();
        }
        return Optional.of(JsonObject.builder()
                .put("rule_id", rule.id())
                .put("rule_version", rule.ruleVersion())
                .put("tenant_id", tenant)
                .put("scope", rule.scope())
                .put("device_type_codes", codes)
                .put("filter", rule.filter().get())
                .put("threshold", rule.threshold().get().toJson())
                .put("group_by", Fields.textArray(rule.groupBy()))
                .put("clear_filter", Fields.nullable(rule.clearFilter()))
                .put("suppress_seconds", rule.suppressWindow().toSeconds())
                .build());
    }
}
