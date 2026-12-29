package dev.clipsplatform.data.ingestconfig;

// 콘텐츠 팩(빌드에 들어간 schema/)에서 수신 설정이 쓰는 것: 내장 장비 유형, 내장 로그 유형, schema_version.
//
// schema_version은 설정 리비전의 바닥이다(IC-D12: 리비전은 바닥 + 1에서 시작하고, 팩이 올라 바닥이 리비전 이상이 되면 건너뛴다).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * 콘텐츠 팩의 수신 설정 부분. 불변이고 스레드 안전하다.
 *
 * @param schemaVersion 콘텐츠 {@code schema_version}(리비전의 바닥)
 * @param deviceTypes 내장 장비 유형(폐기된 코드 포함), 코드 오름차순
 * @param logTypeIds 내장 로그 유형 ID(파서 정의 {@code id})
 * @param bundles 장비 유형 이름 → 기본 제공 묶음(v3, ingest-config.md §4.11). 보통 하나다
 */
public record ContentPack(int schemaVersion, Map<Long, DeviceType> deviceTypes, Set<String> logTypeIds,
        Map<String, List<BuiltinBundle>> bundles) {

    /** 내장 장비 유형 코드 상한(spec DeviceTypeDefinition: 내장 1~999). */
    public static final long MAX_BUILTIN_CODE = 999;

    public ContentPack {
        deviceTypes = Map.copyOf(deviceTypes);
        logTypeIds = Set.copyOf(logTypeIds);
        Map<String, List<BuiltinBundle>> copy = new LinkedHashMap<>();
        bundles.forEach((name, list) -> copy.put(name, List.copyOf(list)));
        bundles = Map.copyOf(copy);
    }

    /** 빌드에 들어간 콘텐츠의 기본 제공 묶음으로(시험이 바닥·장비 유형만 바꿔 만든다). */
    public ContentPack(int schemaVersion, Map<Long, DeviceType> deviceTypes, Set<String> logTypeIds) {
        this(schemaVersion, deviceTypes, logTypeIds, builtinBundles(Parsers.PARSERS, Parsers.SHAPES, Modules.MODULES));
    }

    /**
     * 기본 제공 묶음 하나(ingest-config.md v3 §4.11, IC-D31): 그 장비 유형을 {@code select.device_types}에 가진 콘텐츠 정의들. 형식
     * 묶음(S16)으로 이어진 정의들은 묶음 하나다.
     *
     * @param id 목록에 넣는 ID — 대표 파서 id(묶음이면 {@code when} 없는 기본 정의, 없으면 {@code order}가 가장 작은 정의). ingest
     *     {@code confsync}의 장비 유형 기본과 같은 값이다(IC-Q36)
     * @param members 멤버 파서 id. 묶음이면 {@code order} 순(줄마다 보는 순서, §4.12 R1)
     * @param kinds 멤버들이 다루는 로그 종류(모듈) 수 — "기본 제공 n종"
     */
    public record BuiltinBundle(String id, List<String> members, int kinds) {

        public BuiltinBundle {
            members = List.copyOf(members);
        }
    }

    /** 그 장비 유형(내장)의 기본 제공 묶음. 사용자 정의·모르는 코드면 빈 목록. */
    public List<BuiltinBundle> bundlesOf(long deviceTypeCode) {
        DeviceType type = deviceTypes.get(deviceTypeCode);
        return type == null || type.retired() ? List.of() : bundles.getOrDefault(type.name(), List.of());
    }

    /** 파서 id(멤버)가 든 기본 제공 묶음. */
    public Optional<BuiltinBundle> bundleOf(String parserId) {
        for (List<BuiltinBundle> list : bundles.values()) {
            for (BuiltinBundle bundle : list) {
                if (bundle.members().contains(parserId)) {
                    return Optional.of(bundle);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 장비 유형 이름 → 기본 제공 묶음. 정의 순서대로 단위(형식 묶음 하나, 또는 묶음 밖 정의 하나)를 모은다. 한 장비 유형에 단위가
     * 둘 이상이면 모두 담는다 — 콘텐츠 생성기가 막는 경우(§4.11 "같은 형식 묶음이어야 한다")라 추측해서 고르지 않는다.
     */
    static Map<String, List<BuiltinBundle>> builtinBundles(List<Parsers.Parser> parsers, Map<String, Parsers.Shape> shapes,
            List<Modules.Module> modules) {
        Map<String, Map<String, BuiltinBundle>> byType = new LinkedHashMap<>();
        for (Parsers.Parser parser : parsers) {
            Parsers.Shape shape = shapes.get(parser.id());
            String unit = shape == null ? "parser:" + parser.id() : "group:" + shape.group();
            for (String typeName : parser.deviceTypes()) {
                byType.computeIfAbsent(typeName, k -> new LinkedHashMap<>())
                        .computeIfAbsent(unit, k -> bundle(parser, shape, parsers, shapes, modules));
            }
        }
        Map<String, List<BuiltinBundle>> out = new LinkedHashMap<>();
        byType.forEach((name, units) -> out.put(name, List.copyOf(units.values())));
        return out;
    }

    private static BuiltinBundle bundle(Parsers.Parser parser, Parsers.Shape shape, List<Parsers.Parser> parsers,
            Map<String, Parsers.Shape> shapes, List<Modules.Module> modules) {
        List<String> members = new ArrayList<>();
        if (shape == null) {
            members.add(parser.id());
        } else {
            parsers.stream().filter(p -> shapes.containsKey(p.id()) && shapes.get(p.id()).group().equals(shape.group()))
                    .sorted(java.util.Comparator.comparingInt((Parsers.Parser p) -> shapes.get(p.id()).order())
                            .thenComparing(Parsers.Parser::id))
                    .forEach(p -> members.add(p.id()));
        }
        String representative = members.stream().filter(id -> shapes.containsKey(id) && shapes.get(id).when().isEmpty())
                .findFirst().orElse(members.get(0));
        int kinds = (int) modules.stream().filter(m -> members.contains(m.parserId())).count();
        return new BuiltinBundle(representative, members, kinds);
    }

    /**
     * 빌드에 들어간 콘텐츠를 읽는다.
     *
     * @throws IllegalStateException 사전이 없거나 모양이 다르다(빌드 결함)
     */
    public static ContentPack load() {
        String text;
        try (InputStream in = SchemaResources.open(SchemaResources.DEVICE_TYPE)) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("콘텐츠의 장비 유형 사전을 읽지 못했다", e);
        }
        List<String> logTypes = new ArrayList<>();
        for (Parsers.Parser parser : Parsers.PARSERS) {
            logTypes.add(parser.id());
        }
        return of(text, FieldIds.SCHEMA_VERSION, logTypes, builtinDefaults(Parsers.PARSERS, Parsers.SHAPES));
    }

    /**
     * 장비 유형 이름 → 기본 로그 유형(IC-R6 2단계). ingest {@code confsync.NewBase}와 **같은 규칙**이다 — 둘이 다르면 화면이 보이는
     * 로그 유형과 ingest가 읽는 것이 어긋난다(S33 §5.2 #5: ATP 본문을 못 읽었다).
     *
     * <p>형식 묶음(S16)의 정의들은 한 단위로 센다(장비가 묶음의 어느 정의를 가리켜도 줄마다 묶음이 고른다). 장비 유형을 다루는 단위가
     * 하나면 그 단위의 대표 정의가 기본이다: 묶음이면 기본 정의({@code when} 없음), 없으면 {@code order}가 가장 작은 정의. 단위가 둘
     * 이상이면 기본이 없다(추측하지 않는다).
     */
    static Map<String, String> builtinDefaults(List<Parsers.Parser> parsers, Map<String, Parsers.Shape> shapes) {
        Map<String, Map<String, String>> units = new LinkedHashMap<>();
        for (Parsers.Parser parser : parsers) {
            Parsers.Shape shape = shapes.get(parser.id());
            String unit = shape == null ? "parser:" + parser.id() : "group:" + shape.group();
            String representative = shape == null ? parser.id() : groupRepresentative(parsers, shapes, shape.group());
            for (String typeName : parser.deviceTypes()) {
                units.computeIfAbsent(typeName, k -> new LinkedHashMap<>()).put(unit, representative);
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        units.forEach((typeName, byUnit) -> {
            if (byUnit.size() == 1) {
                out.put(typeName, byUnit.values().iterator().next());
            }
        });
        return out;
    }

    private static String groupRepresentative(List<Parsers.Parser> parsers, Map<String, Parsers.Shape> shapes,
            String group) {
        String best = null;
        int bestOrder = Integer.MAX_VALUE;
        for (Parsers.Parser parser : parsers) {
            Parsers.Shape shape = shapes.get(parser.id());
            if (shape == null || !shape.group().equals(group)) {
                continue;
            }
            if (shape.when().isEmpty()) {
                return parser.id();
            }
            if (shape.order() < bestOrder || shape.order() == bestOrder && parser.id().compareTo(best) < 0) {
                best = parser.id();
                bestOrder = shape.order();
            }
        }
        return best;
    }

    /**
     * 사전 글자와 파서 목록으로 만든다(테스트가 작은 팩을 만든다).
     *
     * @param deviceTypeDictionary {@code schema/dictionaries/device-type.json} 내용
     */
    static ContentPack of(String deviceTypeDictionary, int schemaVersion, List<String> logTypeIds,
            Map<String, String> defaultLogTypeByTypeName) {
        JsonObject dictionary;
        try {
            dictionary = (JsonObject) Json.parse(deviceTypeDictionary);
        } catch (JsonParseException | ClassCastException e) {
            throw new IllegalStateException("장비 유형 사전이 JSON 객체가 아니다", e);
        }
        Map<Long, DeviceType> types = new LinkedHashMap<>();
        for (Json item : array(dictionary, "device_types").items()) {
            JsonObject entry = (JsonObject) item;
            long code = number(entry, "code");
            String name = text(entry, "name").orElseThrow();
            types.put(code, new DeviceType(code, name, text(entry, "display_name").orElse(name), true,
                    Optional.empty(), false, Optional.ofNullable(defaultLogTypeByTypeName.get(name)),
                    OptionalLong.empty()));
        }
        for (Json item : array(dictionary, "retired_codes").items()) {
            JsonObject entry = (JsonObject) item;
            long code = number(entry, "code");
            String name = text(entry, "name").orElseThrow();
            // 폐기 코드의 화면 이름은 사전에 없다. ID를 그대로 보인다(spec: "폐기된 유형이면 그 ID 그대로").
            types.putIfAbsent(code, new DeviceType(code, name, name, true, Optional.empty(), true, Optional.empty(),
                    OptionalLong.empty()));
        }
        return new ContentPack(schemaVersion, types, new LinkedHashSet<>(logTypeIds));
    }

    private static JsonArray array(JsonObject object, String name) {
        return object.find(name).filter(JsonArray.class::isInstance).map(JsonArray.class::cast)
                .orElseThrow(() -> new IllegalStateException("장비 유형 사전에 " + name + " 배열이 없다"));
    }

    private static long number(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(v -> ((JsonNumber) v).longValue())
                .orElseThrow(() -> new IllegalStateException("장비 유형 사전 항목에 " + name + " 숫자가 없다"));
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value());
    }
}
