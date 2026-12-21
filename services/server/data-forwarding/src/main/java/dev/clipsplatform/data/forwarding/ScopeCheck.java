package dev.clipsplatform.data.forwarding;

// 전송 범위(scope) 검사 (forwarding.md §4.6, FW-D8, forwarding.yaml info "상한").
//
// 범위는 검색과 같은 IR 필터 노드 하나다. 모양·리터럴은 data-query IrReader가 보고(400 data.query.*), 여기서는 forwarder의 Go
// 평가기가 지원하는 연산만 남긴다(422 data.forwarding.unsupported-filter): and·or·not, eq·ne·in·lt·lte·gt·gte·range·exists,
// IP·CIDR 리터럴(CIDR는 아래 withoutCidr). 정규식·와일드카드·contains 등 문자열 무늬는 없다 — 2만 eps에서 레코드마다 무늬
// 평가는 비싸고, 지원 밖 조건을 받으면 forwarder가 그 규칙을 적용하지 못한다(저장할 때 거절하는 쪽이 사용자에게 낫다).

import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrError;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.IpAddresses;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** 범위 검사. 상태가 없다. */
final class ScopeCheck {

    /** forwarding.md §4.6 "상한": 조건 노드 64. */
    static final int MAX_NODES = 64;

    /** 같은 곳: {@code in} 값 1,000(추정값). */
    static final int MAX_IN_VALUES = 1000;

    /** 테넌트는 실행 계층이 정한다 — 조건에 쓰면 다른 테넌트 로그를 고르는 통로가 된다(docs/coding-rules.md §3.3). */
    private static final Set<String> FORBIDDEN_FIELDS = Set.of("tenant_id", "site_id");

    private ScopeCheck() {
    }

    /**
     * 범위 하나를 검사한다.
     *
     * @param scope 요청의 {@code scope}(null은 부른 쪽이 거른다)
     * @param pointer 이 값의 JSON Pointer(예 {@code /scope})
     * @param knownField 필드 이름(별칭 포함)이 검색 필드 목록에 있나
     * @throws ForwardRejection 400(IR 모양·모르는 필드) 또는 422(지원 밖 연산·상한)
     */
    static void check(Json scope, String pointer, Predicate<String> knownField) throws ForwardRejection {
        Json shape = withoutCidr(scope, pointer);
        FilterNode node;
        try {
            node = IrReader.readFilter(shape, pointer);
        } catch (IrException e) {
            List<ForwardRejection.Item> items = e.errors().stream()
                    .map((IrError error) -> new ForwardRejection.Item(error.pointer(), error.reason())).toList();
            String type = e.problemType().startsWith("urn:problem:")
                    ? e.problemType().substring("urn:problem:".length()) : "common.bad-request";
            throw new ForwardRejection(400, type, "요청 모양이 명세와 다르다", "범위 IR이 스키마에 맞지 않다", items);
        }
        int nodes = walk(node, pointer, knownField, 0);
        if (nodes > MAX_NODES) {
            throw ForwardRejection.unsupportedFilter(pointer, "범위 조건 노드는 " + MAX_NODES + "개까지다");
        }
    }

    /** spec/ir/README.md §3.50: cidr 리터럴을 쓸 수 있는 연산. */
    private static final Set<String> CIDR_OPS = Set.of("eq", "ne", "in");

    /**
     * CIDR 리터럴(spec/ir/README.md §3.8, FW-D8)을 검사하고, IR 모양 검사용으로 주소 리터럴로 바꾼 사본을 돌려준다. server IR 읽기
     * (data-query IrReader)는 cidr를 아직 검색에서 지원하지 않아 모르는 리터럴로 거절한다 — 전송 범위는 forwarder(K2)가 평가하므로
     * 저장 값은 원래 범위(cidr 그대로)이고, 여기서는 §3.50(eq·ne·in만)·§3.52(대역 모양)·§3.53(in은 모두 cidr)만 본다.
     * "ip 필드에만"(4.20)은 필드 타입을 아는 forwarder가 적용 때 본다(apply_error).
     * TODO(H32-후속): IrReader가 cidr를 읽게 되면 이 변환을 빼고 IR 검사에 맡긴다.
     */
    private static Json withoutCidr(Json value, String pointer) throws ForwardRejection {
        if (value instanceof JsonArray array) {
            List<Json> items = new ArrayList<>(array.size());
            for (int i = 0; i < array.size(); i++) {
                items.add(withoutCidr(array.get(i), pointer + "/" + i));
            }
            return JsonArray.of(items);
        }
        if (!(value instanceof JsonObject node)) {
            return value;
        }
        String op = node.find("op").filter(JsonString.class::isInstance).map(text -> ((JsonString) text).value())
                .orElse("");
        JsonObject.Builder out = JsonObject.builder();
        for (var member : node.members().entrySet()) {
            String at = pointer + "/" + member.getKey();
            Json child = member.getValue();
            if (cidr(child)) {
                if (!CIDR_OPS.contains(op) || !"value".equals(member.getKey())) {
                    throw ForwardRejection.unsupportedFilter(at, "cidr에는 eq·ne·in만 쓴다(순서 비교·범위 없음)");
                }
                out.put(member.getKey(), address(child, at));
            } else if ("in".equals(op) && "values".equals(member.getKey()) && child instanceof JsonArray values
                    && values.items().stream().anyMatch(ScopeCheck::cidr)) {
                out.put(member.getKey(), cidrValues(values, at));
            } else {
                out.put(member.getKey(), withoutCidr(child, at));
            }
        }
        return out.build();
    }

    private static JsonArray cidrValues(JsonArray values, String pointer) throws ForwardRejection {
        List<Json> items = new ArrayList<>(values.size());
        for (int i = 0; i < values.size(); i++) {
            if (!cidr(values.get(i))) {
                throw new ForwardRejection(400, "data.query.literal-type-mismatch", "요청 모양이 명세와 다르다",
                        "in의 값은 모두 cidr이거나 모두 cidr가 아니다",
                        List.of(new ForwardRejection.Item(pointer + "/" + i, "주소는 /32·/128 대역으로 쓴다")));
            }
            items.add(address(values.get(i), pointer + "/" + i));
        }
        return JsonArray.of(items);
    }

    private static boolean cidr(Json value) {
        return value instanceof JsonObject literal && literal.find("type")
                .filter(type -> type instanceof JsonString text && "cidr".equals(text.value())).isPresent();
    }

    /** 대역 모양(§3.52: 접두어 필수, 호스트 비트는 0으로 맞춰 읽는다)을 보고 주소 리터럴로 바꾼다. */
    private static Json address(Json literal, String pointer) throws ForwardRejection {
        Optional<String> text = ((JsonObject) literal).find("value").filter(JsonString.class::isInstance)
                .map(value -> ((JsonString) value).value());
        if (text.isEmpty() || text.get().indexOf('/') < 0
                || IpAddresses.normalizeAddressOrCidr(text.get()).isEmpty()) {
            throw ForwardRejection.badRequest(pointer + "/value", "cidr는 주소/접두어 길이 꼴이다(예 10.0.0.0/8)");
        }
        return JsonObject.builder().put("type", "ip")
                .put("value", text.get().substring(0, text.get().indexOf('/'))).build();
    }

    /** @return 지금까지 센 노드 수 */
    private static int walk(FilterNode node, String pointer, Predicate<String> knownField, int counted)
            throws ForwardRejection {
        int count = counted + 1;
        if (count > MAX_NODES) {
            throw ForwardRejection.unsupportedFilter(pointer, "범위 조건 노드는 " + MAX_NODES + "개까지다");
        }
        switch (node) {
            case FilterNode.And and -> {
                for (int i = 0; i < and.nodes().size(); i++) {
                    count = walk(and.nodes().get(i), pointer + "/nodes/" + i, knownField, count);
                }
            }
            case FilterNode.Or or -> {
                for (int i = 0; i < or.nodes().size(); i++) {
                    count = walk(or.nodes().get(i), pointer + "/nodes/" + i, knownField, count);
                }
            }
            case FilterNode.Not not -> count = walk(not.node(), pointer + "/node", knownField, count);
            case FilterNode.Compare compare -> field(compare.field(), pointer, knownField);
            case FilterNode.In in -> {
                field(in.field(), pointer, knownField);
                if (in.values().size() > MAX_IN_VALUES) {
                    throw ForwardRejection.unsupportedFilter(pointer + "/values",
                            "in 값은 " + MAX_IN_VALUES + "개까지다");
                }
            }
            case FilterNode.Range range -> field(range.field(), pointer, knownField);
            case FilterNode.Exists exists -> field(exists.field(), pointer, knownField);
            case FilterNode.Match match -> throw ForwardRejection.unsupportedFilter(pointer + "/op",
                    "전송 범위는 contains·starts_with·ends_with를 쓰지 않는다(FW-D8)");
            case FilterNode.Pattern pattern -> throw ForwardRejection.unsupportedFilter(pointer + "/op",
                    "전송 범위는 정규식·와일드카드를 쓰지 않는다(FW-D8)");
        }
        return count;
    }

    private static void field(String name, String pointer, Predicate<String> knownField) throws ForwardRejection {
        if (FORBIDDEN_FIELDS.contains(name) || !knownField.test(name)) {
            throw new ForwardRejection(400, "data.query.unknown-field", "요청 모양이 명세와 다르다", "모르는 필드다",
                    List.of(new ForwardRejection.Item(pointer + "/field", "모르는 필드다")));
        }
    }
}
