package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 장비 종류 코드 사전 (미결정 J4). {@code schema/dictionaries/device-type.json}을 읽는다.
 * JournalRecord.device_type에 들어가는 값이며 0은 쓰지 않는다 (spec/journal/record.proto).
 */
public final class DeviceTypes {

    private final int version;
    private final List<DeviceType> deviceTypes;

    private DeviceTypes(int version, List<DeviceType> deviceTypes) {
        this.version = version;
        this.deviceTypes = List.copyOf(deviceTypes);
    }

    public static DeviceTypes load(Path deviceTypeJson) {
        String where = deviceTypeJson.toString();
        JsonNode root = Content.read(deviceTypeJson);
        List<DeviceType> loaded = new ArrayList<>();
        Set<Integer> codes = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode node : Content.requireNode(root, "device_types", where)) {
            int code = Content.requireNode(node, "code", where).asInt();
            if (code <= 0) {
                throw new IllegalStateException("device_type 코드 0은 '미지정'이라 쓸 수 없다: " + node);
            }
            String name = Content.requireText(node, "name", where);
            if (!codes.add(code) || !names.add(name)) {
                throw new IllegalStateException(where + ": device_type 코드나 이름이 겹친다: " + node);
            }
            // sort_order는 화면 정렬 순서다(docs/ui/search.md §4.2 G6). 빠뜨리면 칩 순서가 조용히
            // 코드 순서로 바뀌므로 필수로 둔다.
            JsonNode sortOrder = Content.requireNode(node, "sort_order", where + " / " + name);
            if (!sortOrder.canConvertToInt()) {
                throw new IllegalStateException(where + " / " + name + ": sort_order는 정수다: " + sortOrder);
            }
            loaded.add(new DeviceType(
                    code,
                    name,
                    Content.requireText(node, "display_name", where),
                    sortOrder.asInt()));
        }
        JsonNode version = Content.requireNode(root, "version", where);
        if (!version.canConvertToInt() || version.asInt() < 0) {
            throw new IllegalStateException(where + ": version은 0 이상의 정수다: " + version);
        }
        return new DeviceTypes(version.asInt(), List.copyOf(loaded));
    }

    /** 사전 버전. 내용이 바뀔 때마다 사람이 올린다. 표시용 사전의 {@code version}이 된다. */
    public int version() {
        return version;
    }

    public List<DeviceType> all() {
        return deviceTypes;
    }

    /** 파서 정의가 가리키는 장비 종류 이름이 사전에 있는지 확인한다. */
    public boolean hasName(String name) {
        return deviceTypes.stream().anyMatch(d -> d.name().equals(name));
    }

    public Optional<DeviceType> byName(String name) {
        return deviceTypes.stream().filter(d -> d.name().equals(name)).findFirst();
    }

    /**
     * 원천 log-schema.json의 {@code device} 표기를 장비 유형 코드들로 바꾼다.
     *
     * <p>원천은 한 칸에 제품을 쉼표로 여럿 적는다({@code XTG, NGFW C}). 조각마다 공백을 {@code _}로
     * 바꾸고 대문자로 올려 {@code name}과 맞춘다. {@code source_device_label}과 통째로 비교하지 않는
     * 이유: 같은 제품이 다른 조합으로 적힌 모듈이 있다({@code AIPS} 하나만 적힌 모듈과
     * {@code AIPS, IPS}).
     *
     * @return 코드 오름차순, 중복 없음
     * @throws IllegalStateException 사전에 없는 제품이 있을 때. 범위 트리에서 모듈이 조용히 빠지지 않게 한다
     */
    public List<Integer> codesForSourceDevice(String sourceDevice, String where) {
        Set<Integer> codes = new java.util.TreeSet<>();
        for (String piece : sourceDevice.split(",", -1)) {
            String token = piece.trim().replace(' ', '_').toUpperCase(Locale.ROOT);
            if (token.isEmpty()) {
                throw new IllegalStateException(where + ": 원천 device 표기에 빈 조각이 있다: '" + sourceDevice + "'");
            }
            DeviceType type = byName(token).orElseThrow(() -> new IllegalStateException(where
                    + ": 원천 device 표기의 '" + piece.trim() + "'이 dictionaries/device-type.json에 없다"));
            codes.add(type.code());
        }
        return List.copyOf(codes);
    }

    /**
     * @param sortOrder 화면 정렬 순서(작을수록 앞). 코드와 달리 바꿔도 저장된 값에 영향이 없다
     */
    public record DeviceType(int code, String name, String displayName, int sortOrder) {
    }
}
