package dev.clipsplatform.data.ingestconfig;

// 장비 대장이 보는 참조 대장의 구현 (device-registry DeviceReferences): 장비 유형(콘텐츠 + data.device_type),
// 로그 유형(콘텐츠 + data.log_type), 사이트.

import dev.clipsplatform.device.registry.DeviceReferences;
import dev.clipsplatform.device.registry.DeviceTypeRef;
import dev.clipsplatform.device.registry.LogTypeEntry;
import dev.clipsplatform.device.registry.SelectionIssue;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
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
        return new Snapshot(Map.copyOf(types), Set.copyOf(logTypes), LogTypeLists.load(tx, content));
    }

    private static DeviceTypeRef ref(DeviceType type) {
        return new DeviceTypeRef(type.code(), type.name(), type.retired(), type.defaultLogTypeId());
    }

    /** 온프레미스 기본 사이트 번호 (ADR-0002 §5). 조직 트리가 서기 전까지 유일하게 받는 값이다. */
    private static final long ON_PREMISE_SITE_ID = 0L;

    /**
     * 한 시점의 참조 대장.
     *
     * <p><b>사이트:</b> 조직 대장(platform, ADR-0002)이 아직 없어 어떤 사이트가 있는지 대조할 수 없다. 전에는 범위(uint32)만
     * 보고 받았는데, 그 조건은 타입상 늘 참이라 <b>아무것도 거르지 못했다</b>. 그래서 온프레미스 기본 사이트 하나만 받는다
     * (H27, {@code docs/adr/status-review-2026-12-20.md} §2 · 결정 4b).
     *
     * <p>ADR-0002 §5는 온프레미스에도 사이트 N개를 허용하지만, <b>사이트를 만들 길이 아직 없다</b> — 조직 대장이 없으므로
     * 실제로 존재할 수 있는 사이트는 0 하나뿐이다. 즉 이 제한은 ADR과 어긋나는 것이 아니라 지금 현실과 맞춘 것이다.
     * 조직 대장이 생기면 {@code siteExists}만 그 대장 조회로 바꾸고, 부르는 쪽과 오류 코드는 그대로 둔다.
     */
    private record Snapshot(Map<Long, DeviceTypeRef> types, Set<String> logTypes, LogTypeLists lists) implements View {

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
            // 온프레미스는 기본 사이트 하나뿐이다(ADR-0002 §5: provider 1 + customer 1 + site, 기본 0).
            // 조직 트리(ADR-0002 §3 platform.org_node)가 아직 없어서 대조할 대장이 없다.
            //
            // 왜 범위 검사(siteId >= 0)로 두지 않나: 그 조건은 타입상 늘 참이라 아무것도 거르지 못했다.
            // 오타로 site_id: 99999가 통과하면 그 장비의 로그가 레코드에 그 값으로 실려 ClickHouse에
            // 쌓이고, 아무도 보지 않는 사이트에 쌓여 조용히 사라진다. 거절하는 쪽이 낫다
            // (docs/adr/status-review-2026-12-20.md §2, 결정 4b).
            //
            // 조직 트리가 서면 여기만 테이블 조회로 바꾼다. 부르는 쪽(NormalizedSpec.checkReferences)과
            // 오류 코드(device.registry.unknown-reference)는 그대로다.
            return siteId == ON_PREMISE_SITE_ID;
        }

        @Override
        public Optional<String> canonicalLogTypeId(String logTypeId) {
            return lists.canonical(logTypeId);
        }

        @Override
        public boolean inDeviceTypeList(long deviceTypeCode, String canonicalLogTypeId) {
            return lists.inDeviceTypeList(deviceTypeCode, canonicalLogTypeId);
        }

        @Override
        public List<LogTypeEntry> deviceTypeLogTypes(long deviceTypeCode) {
            return lists.deviceType(deviceTypeCode);
        }

        @Override
        public List<LogTypeEntry> effectiveLogTypes(long deviceTypeCode, boolean useDeviceTypeLogTypes,
                List<String> deviceLogTypeIds) {
            return lists.device(deviceTypeCode, useDeviceTypeLogTypes, deviceLogTypeIds);
        }

        @Override
        public List<SelectionIssue> selectionIssues(List<String> effectiveLogTypeIds) {
            return lists.issues(effectiveLogTypeIds);
        }
    }
}
