package dev.clipsplatform.data.forwarding;

// 전송 설정 스냅샷 만들기 (forwarding.yaml ForwardingSnapshot, forwarding.md §4.9).
//
// 스냅샷은 늘 전체다. 규칙·리비전·장비를 한 REPEATABLE READ 트랜잭션에서 읽고, digest 칸을 뺀 객체를 RFC 8785로 정규화한
// 바이트의 SHA-256을 digest로 붙인다(ingest-config.yaml "무결성"과 같은 방법 — forwarder snapshot.Digest가 다시 계산한다).
// 리비전마다 만든 본문을 캐시한다 — long-poll 여럿이 같은 바이트를 받는다.
// 꺼 둔 규칙도 싣는다(forwarder가 offset을 지키고 보류한다, FW-R13). 스냅샷에 없는 규칙은 지운 것이다.

import dev.clipsplatform.data.alerting.CanonicalJson;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;

/** 스냅샷 만들기와 캐시. 스레드 안전하다. */
final class ForwardSnapshots {

    private final DataSource dataSource;
    private final ForwardRevisions revisions;
    private final ForwardRules rules;
    private final IngestConfig ingest;
    private final AtomicReference<Snapshot> cache = new AtomicReference<>();

    ForwardSnapshots(DataSource dataSource, ForwardRevisions revisions, ForwardRules rules, IngestConfig ingest) {
        this.dataSource = dataSource;
        this.revisions = revisions;
        this.rules = rules;
        this.ingest = ingest;
    }

    /**
     * 만든 스냅샷.
     *
     * @param revision 리비전
     * @param body 응답 본문(RFC 8785 정규화 글자, digest 포함)
     */
    record Snapshot(long revision, String body) {
    }

    /** 지금 DB의 리비전. */
    long storedRevision() {
        return Store.read(dataSource, "전송 리비전 조회", revisions::current);
    }

    /**
     * 최신 스냅샷. {@code known}과 같은 리비전의 본문이 캐시에 있으면 DB를 읽지 않는다.
     *
     * @throws ForwardingStorageException DB 실패
     */
    Snapshot latest(long known) {
        Snapshot cached = cache.get();
        if (cached != null && known >= 0 && cached.revision() == known) {
            return cached;
        }
        Snapshot built = Store.read(dataSource, "전송 설정 스냅샷", this::build);
        cache.accumulateAndGet(built, (current, fresh) -> current == null || fresh.revision() >= current.revision()
                ? fresh : current);
        return built;
    }

    private Snapshot build(Connection tx) throws SQLException {
        long revision = revisions.current(tx);
        List<Json> items = new ArrayList<>();
        for (ForwardRules.Stored rule : ForwardRules.all(tx)) {
            items.add(RuleSpec.snapshotRule(Optional.of(rule.ruleId()), rule.tenantId(), rule.name(), rule.enabled(),
                    rule.spec(), rules.key(rule)));
        }
        NameTables names = NameTables.read(tx, ingest);
        JsonObject withoutDigest = JsonObject.builder()
                .put("revision", revision)
                .put("created_at", revisions.updatedAt(tx).toString())
                .put("max_enabled_rules", rules.maxEnabled())
                .put("rules", JsonArray.of(items))
                .put("devices", names.devices())
                .put("device_types", names.deviceTypes())
                .put("log_type_fields", names.logTypeFields())
                .build();
        String digest = CanonicalJson.sha256(CanonicalJson.write(withoutDigest));
        JsonObject.Builder full = JsonObject.builder();
        withoutDigest.members().forEach(full::put);
        full.put("digest", digest);
        return new Snapshot(revision, CanonicalJson.write(full.build()));
    }
}
