package dev.clipsplatform.data.ingestconfig;

// 로그 유형 저장소의 읽기 (data.log_type·log_type_version, log-onboarding.yaml LogType·MappingVersion).
//
// 이 작업(H9)은 표와 스냅샷 싣기까지다. 등록·초안·미리보기·적용 API(log-onboarding.yaml)와 매핑 문서 → 묶음 변환은
// 후속 작업이다(H9.md 결과 "남은 문제"). 그래서 여기에는 장비 검사(있는 로그 유형인가)와 스냅샷(활성판 묶음)이 쓰는 읽기만 있다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 로그 유형 읽기. 상태가 없다. */
final class LogTypeStore {

    private static final System.Logger LOG = System.getLogger(LogTypeStore.class.getName());

    private LogTypeStore() {
    }

    /**
     * 활성판 하나의 묶음.
     *
     * @param logTypeId 로그 유형
     * @param version 활성 버전
     * @param bundle {@code parser}·{@code log_schema}·{@code mappings}… 문서 묶음(JSON 객체)
     */
    record ActiveBundle(String logTypeId, int version, Json bundle) {
    }

    /**
     * 후보에서 만든 로그 유형(log-onboarding.yaml LogTypeCreate.candidate_id).
     *
     * @return 후보 ID → 연결. 활성판이 있으면 그 활성화의 설정 리비전도 담는다
     */
    static java.util.Map<String, CandidateLink> candidateLinks(Connection tx) throws SQLException {
        java.util.Map<String, CandidateLink> out = new java.util.LinkedHashMap<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT l.candidate_id, l.id, l.active_version,"
                + " (SELECT max(a.config_revision) FROM data.log_type_activation a WHERE a.log_type_id = l.id"
                + " AND a.version = l.active_version AND a.status <> 'failed')"
                + " FROM data.log_type l WHERE l.candidate_id IS NOT NULL ORDER BY l.created_at");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                int active = rows.getInt(3);
                boolean registered = !rows.wasNull();
                long revision = rows.getLong(4);
                java.util.OptionalLong activation = rows.wasNull() ? java.util.OptionalLong.empty()
                        : java.util.OptionalLong.of(revision);
                // 같은 후보로 여러 로그 유형을 만들었으면 늦게 만든 것이 이긴다.
                out.put(rows.getString(1), new CandidateLink(rows.getString(2), registered && active > 0, activation));
            }
        }
        return out;
    }

    /** 사용자 등록 로그 유형 ID 전부. */
    static Set<String> ids(Connection tx) throws SQLException {
        Set<String> out = new LinkedHashSet<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT id FROM data.log_type");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                out.add(rows.getString(1));
            }
        }
        return out;
    }

    /**
     * 활성판 중 묶음이 있는 것(로그 유형 ID 오름차순). 묶음이 JSON으로 읽히지 않는 행은 건너뛰고 경고를 남긴다 — 하나가
     * 깨졌다고 모든 ingest의 설정 반영을 멈추지 않는다. 내용 검증은 ingest 컴파일이 한다(IC-N9).
     */
    static List<ActiveBundle> activeBundles(Connection tx) throws SQLException {
        List<ActiveBundle> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT log_type_id, version, bundle::text"
                + " FROM data.log_type_version WHERE state = 'active' AND bundle IS NOT NULL ORDER BY log_type_id");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                String id = rows.getString(1);
                try {
                    out.add(new ActiveBundle(id, rows.getInt(2), Json.parse(rows.getString(3))));
                } catch (JsonParseException e) {
                    LOG.log(System.Logger.Level.WARNING, "로그 유형 {0}의 활성 묶음을 읽지 못해 스냅샷에서 뺀다", id);
                }
            }
        }
        return out;
    }
}
