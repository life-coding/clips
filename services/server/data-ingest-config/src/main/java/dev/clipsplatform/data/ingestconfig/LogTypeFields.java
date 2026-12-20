package dev.clipsplatform.data.ingestconfig;

// 적용된 사용자 로그 유형의 장비 고유 칸(H13). 검색 필드 목록·ClickHouse 칸 위치표가 이것으로 사용자 칸을 안다.
// 칸 이름·질의 이름 규칙은 ingest 컴파일러(D3 mapcompile)와 같아야 한다 — 저장한 Map 키를 검색이 같은 이름으로 찾는다.

import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldTier;
import dev.clipsplatform.data.query.fields.FieldType;
import dev.clipsplatform.data.query.fields.RuntimeDeviceField;
import dev.clipsplatform.data.query.fields.RuntimeFieldSource;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * 활성 묶음에서 장비 고유 칸을 뽑는 {@link RuntimeFieldSource}. 스레드 안전하다.
 *
 * <p>버전은 설정 리비전(메모리 값)이다. 리비전이 바뀔 때만 활성 묶음을 다시 읽는다 — 로그 유형 적용·되돌림은 언제나 리비전을
 * 올린다.
 */
public final class LogTypeFields implements RuntimeFieldSource {

    /** Journal 최상위 필드 중 공통 필드 이름과 다른 것(ingest mapcompile headerOnlyNames). */
    private static final Set<String> HEADER_ONLY_NAMES =
            Set.of("event_time_us", "recv_time_us", "schema_version", "flags", "raw", "fields");

    private final LongSupplier revision;
    private final Supplier<List<Json>> bundles;
    private final Predicate<String> reserved;
    private final AtomicReference<Cached> cache = new AtomicReference<>();

    LogTypeFields(LongSupplier revision, Supplier<List<Json>> bundles, Predicate<String> reserved) {
        this.revision = revision;
        this.bundles = bundles;
        this.reserved = reserved;
    }

    /** 설정 저장소의 활성 묶음으로 만든다. */
    static LogTypeFields of(DataSource dataSource, LongSupplier revision, FieldRegistry model) {
        return new LogTypeFields(revision, () -> Tx.read(dataSource, "활성 로그 유형 칸", tx -> {
            List<Json> out = new ArrayList<>();
            LogTypeStore.activeBundles(tx).forEach(bundle -> out.add(bundle.bundle()));
            return out;
        }), reservedBy(model));
    }

    /**
     * 질의 이름을 {@code dev.<이름>}으로 바꿔야 하는 이름: 공통·카테고리 필드와 Journal 헤더 이름(ingest 컴파일러의
     * {@code reserved}와 같은 집합). {@code tenant_id}는 목록에서 숨기지만 공통 필드라 들어간다.
     */
    public static Predicate<String> reservedBy(FieldRegistry model) {
        return name -> HEADER_ONLY_NAMES.contains(name) || "tenant_id".equals(name)
                || model.find(name).filter(f -> f.name().equals(name) && f.tier() != FieldTier.DEVICE).isPresent();
    }

    @Override
    public long version() {
        return revision.getAsLong();
    }

    @Override
    public List<RuntimeDeviceField> deviceFields() {
        long version = version();
        Cached known = cache.get();
        if (known != null && known.version == version) {
            return known.fields;
        }
        List<RuntimeDeviceField> fields = new ArrayList<>();
        for (Json bundle : bundles.get()) {
            fields.addAll(deviceFields(bundle, reserved));
        }
        Cached built = new Cached(version, List.copyOf(fields));
        cache.set(built);
        return built.fields;
    }

    /**
     * 묶음 하나(H11 {@code BundleConverter} 모양)의 장비 고유 칸. 매핑이 읽는 칸(common·category_fields의 {@code from})은
     * 공통·카테고리 필드로 옮겨지므로 빼고, 남은 칸만 낸다(ingest의 {@code Mapped}). 모양이 다르면 빈 목록이다.
     */
    public static List<RuntimeDeviceField> deviceFields(Json bundle, Predicate<String> reserved) {
        Optional<JsonObject> root = object(Optional.of(bundle));
        Optional<JsonObject> mapping = root.flatMap(r -> first(r.find("mappings")));
        Optional<JsonObject> module = root.flatMap(r -> object(r.find("module_ids")))
                .flatMap(m -> first(m.find("modules")));
        Optional<String> category = mapping.flatMap(m -> text(m.find("category")));
        Optional<String> moduleKey = module.flatMap(m -> text(m.find("module")));
        Optional<Long> moduleId = module.flatMap(m -> m.find("module_id"))
                .filter(JsonNumber.class::isInstance).map(n -> ((JsonNumber) n).longValue());
        Optional<JsonObject> schema = moduleKey.flatMap(key -> root.flatMap(r -> object(r.find("log_schema")))
                .flatMap(s -> object(s.find(key))));
        if (category.isEmpty() || moduleKey.isEmpty() || moduleId.isEmpty() || schema.isEmpty()) {
            return List.of();
        }
        Set<String> consumed = new HashSet<>();
        for (String list : List.of("common", "category_fields")) {
            for (Json entry : items(mapping.get().find(list))) {
                object(Optional.of(entry)).ifPresent(e -> items(e.find("from"))
                        .forEach(from -> text(Optional.of(from)).ifPresent(consumed::add)));
            }
        }
        List<RuntimeDeviceField> out = new ArrayList<>();
        for (Json field : items(schema.get().find("fields"))) {
            Optional<String> name = object(Optional.of(field)).flatMap(f -> text(f.find("fieldName")));
            if (name.isEmpty() || consumed.contains(name.get())) {
                continue;
            }
            String queryName = reserved.test(name.get()) ? "dev." + name.get() : name.get();
            // 변환기는 칸을 모두 글자로 낸다(BundleConverter.logSchema).
            out.add(new RuntimeDeviceField(queryName, FieldType.STRING, category.get(), moduleId.get(),
                    moduleKey.get()));
        }
        return out;
    }

    private static Optional<JsonObject> object(Optional<Json> value) {
        return value.filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
    }

    private static Optional<JsonObject> first(Optional<Json> array) {
        List<Json> list = items(array);
        return list.isEmpty() ? Optional.empty() : object(Optional.of(list.get(0)));
    }

    private static List<Json> items(Optional<Json> array) {
        return array.filter(JsonArray.class::isInstance).map(a -> ((JsonArray) a).items()).orElse(List.of());
    }

    private static Optional<String> text(Optional<Json> value) {
        return value.filter(JsonString.class::isInstance).map(s -> ((JsonString) s).value());
    }

    private record Cached(long version, List<RuntimeDeviceField> fields) {
    }
}
