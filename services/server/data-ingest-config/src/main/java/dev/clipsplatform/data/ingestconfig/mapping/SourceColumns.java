package dev.clipsplatform.data.ingestconfig.mapping;

// 등록 묶음의 원천 칸 목록(log-schema.json의 fields). 엔진은 이 목록에 있는 칸만 장비 고유 필드로 저장한다
// (D3 resolveColumns) — 그래서 목록은 "매핑 문서가 이름으로 부르는 원본 필드 전부"다.
//
// | 형식 | 칸 |
// | csv | col_1 … col_N. 칸 순서가 곧 위치라 빈자리 없이 N까지 채운다(N = 부른 것 중 가장 큰 번호) |
// | 그 밖 | 부른 이름을 처음 나온 순서로. kv·json 키, CEF·LEEF 헤더(cef.*·leef.*)와 확장 키 |
//
// CEF·LEEF는 헤더 칸을 언제나 앞에 둔다: 엔진 파서의 min_fields(헤더 칸 수)가 칸 수보다 많으면 컴파일이 거절한다
// (D3 parserFitsModule).
// 빼는 것: drop으로만 부른 이름(저장하지 않는다, spec FieldDisposition drop).

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 원천 칸 목록 계산. 상태가 없다. */
public final class SourceColumns {

    private static final String CSV_PREFIX = "col_";

    /** CEF 헤더 7칸(목 서버 parse.ts와 같은 이름). */
    public static final List<String> CEF_HEADER = List.of("cef.version", "cef.device_vendor", "cef.device_product",
            "cef.device_version", "cef.signature_id", "cef.name", "cef.severity");

    /** LEEF 헤더: 형식 버전·벤더·제품·버전·이벤트 ID + (2.0) 속성 구분자. */
    public static final List<String> LEEF_HEADER = List.of("leef.format_version", "leef.vendor", "leef.product",
            "leef.version", "leef.event_id", "leef.delimiter");

    private SourceColumns() {
    }

    /** 문서가 부르는 원천 칸(묶음의 log-schema 순서). */
    public static List<String> of(MappingDocument mapping) {
        Set<String> names = new LinkedHashSet<>();
        if ("cef".equals(mapping.format())) {
            names.addAll(CEF_HEADER);
        } else if ("leef".equals(mapping.format())) {
            names.addAll(LEEF_HEADER);
        }
        for (MappingDocument.FieldMapping field : mapping.fields()) {
            if (!"drop".equals(field.disposition())) {
                names.addAll(field.from());
            }
        }
        mapping.activity().from().filter(name -> "field".equals(mapping.activity().mode()))
                .filter(name -> !name.isEmpty()).ifPresent(names::add);
        if (!"csv".equals(mapping.format())) {
            return List.copyOf(names);
        }
        int max = 0;
        for (String name : names) {
            max = Math.max(max, csvIndex(name));
        }
        List<String> columns = new ArrayList<>(max);
        for (int i = 1; i <= max; i++) {
            columns.add(CSV_PREFIX + i);
        }
        return columns;
    }

    /** {@code col_7} → 7. CSV 칸 이름이 아니면 0. */
    static int csvIndex(String name) {
        if (!name.startsWith(CSV_PREFIX) || name.length() > CSV_PREFIX.length() + 4) {
            return 0;
        }
        try {
            int n = Integer.parseInt(name.substring(CSV_PREFIX.length()));
            return n >= 1 ? n : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
