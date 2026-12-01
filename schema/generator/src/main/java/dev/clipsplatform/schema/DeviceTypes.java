package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 장비 종류 코드 사전 (미결정 J4). {@code schema/dictionaries/device-type.json}을 읽는다.
 * JournalRecord.device_type에 들어가는 값이며 0은 쓰지 않는다 (spec/journal/record.proto).
 */
public final class DeviceTypes {

    private final List<DeviceType> deviceTypes;

    private DeviceTypes(List<DeviceType> deviceTypes) {
        this.deviceTypes = List.copyOf(deviceTypes);
    }

    public static DeviceTypes load(Path deviceTypeJson) {
        List<DeviceType> loaded = new ArrayList<>();
        for (JsonNode node : Content.requireNode(Content.read(deviceTypeJson), "device_types", deviceTypeJson.toString())) {
            int code = Content.requireNode(node, "code", deviceTypeJson.toString()).asInt();
            if (code <= 0) {
                throw new IllegalStateException("device_type 코드 0은 '미지정'이라 쓸 수 없다: " + node);
            }
            loaded.add(new DeviceType(
                    code,
                    Content.requireText(node, "name", deviceTypeJson.toString()),
                    Content.requireText(node, "display_name", deviceTypeJson.toString())));
        }
        return new DeviceTypes(List.copyOf(loaded));
    }

    public List<DeviceType> all() {
        return deviceTypes;
    }

    /** 파서 정의가 가리키는 장비 종류 이름이 사전에 있는지 확인한다. */
    public boolean hasName(String name) {
        return deviceTypes.stream().anyMatch(d -> d.name().equals(name));
    }

    public record DeviceType(int code, String name, String displayName) {
    }
}
