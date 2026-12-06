package dev.clipsplatform.data.ingestconfig;

// 장비 대장이 보는 참조 대장의 구현 (device-registry DeviceReferences): 장비 유형(콘텐츠 + data.device_type),
// 로그 유형(콘텐츠 + data.log_type), 사이트.

import dev.clipsplatform.device.registry.DeviceReferences;
import dev.clipsplatform.device.registry.DeviceTypeRef;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 참조 대장. 불변 필드만 있어 스레드 안전하다. */
public final class ReferenceCatalog implements DeviceReferences {

    private final ContentPack content;

    public ReferenceCatalog(ContentPack content) {
        this.content = content;
    }

    @Override
    public View view(Connection tx) throws SQLException {
        Map<Long, DeviceTypeRef> types = new HashMap<>();
        content.deviceTypes().values().forEach(type -> types.put(type.code(), ref(type)));
        DeviceTypes.custom(tx).forEach(type -> types.put(type.code(), ref(type)));
        Set<String> logTypes = new HashSet<>(content.logTypeIds());
        logTypes.addAll(LogTypeStore.ids(tx));
        return new Snapshot(Map.copyOf(types), Set.copyOf(logTypes));
    }

    private static DeviceTypeRef ref(DeviceType type) {
        return new DeviceTypeRef(type.code(), type.name(), type.retired(), type.defaultLogTypeId());
    }

    /**
     * 한 시점의 참조 대장.
     *
     * <p><b>사이트:</b> 조직 대장(platform, ADR-0002)이 아직 없어 사이트가 있는지 알 수 없다. 모르는 것을 "없다"로 거절하면
     * 씨앗(ingest 설정 파일의 {@code site_id})과 기존 레코드의 사이트를 쓸 수 없게 되므로 범위(uint32)만 보고 받는다
     * (TODO(H9-후속): 조직 대장이 생기면 그 대장으로 검사한다).
     */
    private record Snapshot(Map<Long, DeviceTypeRef> types, Set<String> logTypes) implements View {

        @Override
        public Optional<DeviceTypeRef> deviceType(long code) {
            return Optional.ofNullable(types.get(code));
        }

        @Override
        public boolean logTypeExists(String logTypeId) {
            return logTypes.contains(logTypeId);
        }

        @Override
        public boolean siteExists(long tenantId, long siteId) {
            return siteId >= 0;
        }
    }
}
