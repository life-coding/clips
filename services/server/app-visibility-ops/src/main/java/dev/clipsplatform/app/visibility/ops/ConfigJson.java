package dev.clipsplatform.app.visibility.ops;

// 수신 설정 값 → 응답 JSON (spec/openapi/device-registry.yaml Device·DeviceToken·IssuedDeviceToken·DeviceType,
// ops-metrics.yaml ListenerSpec 칸). 토큰 원문은 issued() 하나에만 있다(IC-N6).

import dev.clipsplatform.data.ingestconfig.ConfigSnapshots;
import dev.clipsplatform.data.ingestconfig.DeviceType;
import dev.clipsplatform.data.ingestconfig.StoredListener;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.DeviceToken;
import dev.clipsplatform.device.registry.IssuedDeviceToken;
import dev.clipsplatform.device.registry.LogKinds;
import dev.clipsplatform.device.registry.LogTypeEntry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 응답 모양 만들기. 상태가 없다. */
final class ConfigJson {

    private ConfigJson() {
    }

    static JsonObject device(Device device) {
        List<Json> tokens = new ArrayList<>();
        for (DeviceToken token : device.tokens()) {
            tokens.add(token(token));
        }
        return JsonObject.builder()
                .put("id", device.id())
                .put("tenant_id", device.tenantId())
                .put("site_id", device.siteId())
                .put("name", device.name())
                .put("device_type_code", device.deviceTypeCode())
                .put("device_type_name", text(device.deviceTypeName()))
                .put("ident_mode", device.identMode().wire())
                .put("match", ConfigSnapshots.match(device.match()))
                .put("log_type_id", text(device.logTypeId()))
                .put("effective_log_type_id", text(device.effectiveLogTypeId()))
                .put("log_type_ids", strings(device.logTypeIds()))
                .put("use_device_type_log_types", device.useDeviceTypeLogTypes())
                .put("effective_log_types", entries(device.effectiveLogTypes()))
                .put("log_kinds", kinds(device.logKinds()))
                .put("timezone", text(device.timezone()))
                .put("enabled", device.enabled())
                .put("tokens", new JsonArray(tokens))
                .put("deleted_at", time(device.deletedAt()))
                .put("created_at", device.createdAt().toString())
                .put("updated_at", device.updatedAt().toString())
                .put("revision", device.revision())
                .build();
    }

    static JsonObject token(DeviceToken token) {
        return JsonObject.builder()
                .put("id", token.id())
                .put("label", text(token.label()))
                .put("created_at", token.createdAt().toString())
                .put("last_used_at", time(token.lastUsedAt()))
                .build();
    }

    /** 발급 응답. <b>원문이 들어 있다</b> — 이 값을 로그·감사에 넘기지 않는다. */
    static JsonObject issued(IssuedDeviceToken issued) {
        return JsonObject.builder()
                .put("id", issued.id())
                .put("device_id", issued.deviceId())
                .put("token", issued.token())
                .put("label", text(issued.label()))
                .put("created_at", issued.createdAt().toString())
                .put("revision", issued.revision())
                .build();
    }

    static JsonObject deviceType(DeviceType type) {
        return JsonObject.builder()
                .put("code", type.code())
                .put("name", type.name())
                .put("display_name", type.displayName())
                .put("origin", type.origin())
                .put("ocsf_device_type_id", type.ocsfDeviceTypeId().map(Json::of).orElse(Json.ofNull()))
                .put("retired", type.retired())
                .put("default_log_type_id", text(type.defaultLogTypeId()))
                .put("log_types", entries(type.logTypes()))
                .put("log_kinds", kinds(type.logKinds()))
                .put("revision", type.revision().isPresent() ? Json.of(type.revision().getAsLong()) : Json.ofNull())
                .build();
    }

    /** 저장된 리스너의 설정 칸(ListenerSpec + id·revision). 상태 칸은 ListenerEndpoints가 더한다. */
    static JsonObject.Builder listenerSpec(StoredListener listener) {
        return JsonObject.builder()
                .put("id", listener.id())
                .put("name", listener.name())
                .put("protocol", listener.protocol())
                .put("bind", listener.bind())
                .put("port", listener.port())
                .put("tls_profile", text(listener.tlsProfile()))
                .put("recv_buffer_bytes", listener.recvBufferBytes().map(v -> Json.of((long) v)).orElse(Json.ofNull()))
                .put("enabled", listener.enabled())
                .put("target_instance", text(listener.targetInstance()))
                .put("revision", listener.revision());
    }

    /** spec LogTypeListEntry 배열(순서 그대로 — ingest가 줄마다 보는 순서다). */
    static JsonArray entries(List<LogTypeEntry> entries) {
        List<Json> out = new ArrayList<>(entries.size());
        for (LogTypeEntry entry : entries) {
            out.add(JsonObject.builder()
                    .put("log_type_id", entry.logTypeId())
                    .put("display_name", text(entry.displayName()))
                    .put("origin", entry.origin().wire())
                    .put("via", entry.via().wire())
                    .put("kinds", entry.kinds())
                    .build());
        }
        return new JsonArray(out);
    }

    /** spec LogKindSummary. */
    static JsonObject kinds(LogKinds kinds) {
        return JsonObject.builder().put("total", kinds.total()).put("builtin", kinds.builtin())
                .put("custom", kinds.custom()).build();
    }

    static JsonArray strings(List<String> values) {
        List<Json> out = new ArrayList<>(values.size());
        values.forEach(value -> out.add(Json.of(value)));
        return new JsonArray(out);
    }

    static Json text(Optional<String> value) {
        return value.map(Json::of).orElse(Json.ofNull());
    }

    static Json time(Optional<Instant> value) {
        return value.map(instant -> Json.of(instant.toString())).orElse(Json.ofNull());
    }
}
