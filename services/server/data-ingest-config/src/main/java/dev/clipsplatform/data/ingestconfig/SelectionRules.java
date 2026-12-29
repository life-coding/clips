package dev.clipsplatform.data.ingestconfig;

// 유효 목록 하나의 겹침 검사 (docs/spec/ingest-config.md v3 §4.12 R5 (a)~(f), IC-R31·IC-N17, IC-D30).
//
// 왜 server가 저장할 때 보나: 어느 유형이 이기는지 사람이 예측할 수 있어야 하고, 화면이 막힌 이유를 그 자리에서 보여야 한다(IC-D30).
// ingest(D9)는 스냅샷 검증에서 같은 규칙을 다시 본다(IC-N9) — 두 곳의 규칙이 같아야 server가 받은 저장이 ingest에서 거절되지 않는다.
// 시험 표(SelectionRulesTest)는 D9의 TestSelectorRejects(services/ingest/go/internal/mapcompile/selector_test.go)와 같은 사례로
// 맞춘다. 규칙 이름도 같다: R5 a~f, 그리고 종류 칸 없는 주인에 종류를 더하는 R4.
//
// 형식 칸(§4.12 표): 기본 제공 정의 각각(형식 묶음이면 멤버 각각)과 format_of가 없는 사용자 유형이 칸을 하나씩 가진다. format_of가 있는
// 사용자 유형은 주인의 칸에 종류 값(또는 받는 쪽)으로 들어간다.

import dev.clipsplatform.data.ingestconfig.mapping.MappingDocument;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.device.registry.SelectionIssue;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 규칙 모음. 상태가 없고 스레드 안전하다. */
final class SelectionRules {

    /** IC-N17: 장비 하나의 유효 목록 32개 유형. */
    static final int MAX_EFFECTIVE = 32;
    /** IC-N17: 형식 칸 8개 — 지금 형식 묶음 상한과 같아 줄당 최악 비용이 늘지 않는다(§4.13). */
    static final int MAX_FORMAT_ENTRIES = 8;
    /** IC-N17: 장비 유형에 붙인 사용자 유형 32개. */
    static final int MAX_DEVICE_TYPE_ATTACHED = 32;

    /** 이유 글자에 넣는 값의 길이 상한. 종류 칸 값은 spec상 64자이고 ID도 64자다. */
    private static final int MAX_VALUE_CHARS = 64;

    private SelectionRules() {
    }

    /**
     * 목록 하나를 본다.
     *
     * @param ids 유효 목록(순서 그대로). 기본 제공 묶음 ID 또는 사용자 유형 ID
     * @param content 콘텐츠 팩(기본 제공 묶음의 멤버·줄 모양·종류 칸)
     * @param users 사용자 유형 → 그 판의 고르기 키(비면 "자기 형식 + 받는 쪽"). 목록에 든 사용자 유형은 모두 있어야 한다
     * @return 문제(규칙 순). 없으면 빈 목록
     */
    static List<SelectionIssue> check(List<String> ids, ContentPack content,
            Map<String, Optional<MappingDocument.Selection>> users) {
        List<SelectionIssue> issues = new ArrayList<>();
        if (ids.size() > MAX_EFFECTIVE) {
            issues.add(new SelectionIssue(SelectionIssue.Kind.LIMIT, 'f',
                    "유효 목록이 " + ids.size() + "개다 — 상한 " + MAX_EFFECTIVE + "개(IC-N17)"));
        }
        List<Entry> entries = new ArrayList<>();
        Map<String, Entry> byOwner = new HashMap<>();
        List<String> joiners = new ArrayList<>();
        for (String id : ids) {
            Optional<ContentPack.BuiltinBundle> bundle = content.bundleOf(id).filter(b -> b.id().equals(id));
            if (bundle.isPresent()) {
                for (String member : bundle.get().members()) {
                    Entry entry = builtinEntry(member, bundle.get().id());
                    entries.add(entry);
                    byOwner.put(member, entry);
                }
                continue;
            }
            Optional<MappingDocument.Selection> key = users.getOrDefault(id, Optional.empty());
            if (key.flatMap(MappingDocument.Selection::formatOf).isPresent()) {
                joiners.add(id);
                continue;
            }
            Entry entry = userEntry(id, key);
            entries.add(entry);
            byOwner.put(id, entry);
        }
        for (String id : joiners) {
            join(id, users.get(id).orElseThrow(), byOwner, users, content, issues);
        }
        if (entries.size() > MAX_FORMAT_ENTRIES) {
            issues.add(new SelectionIssue(SelectionIssue.Kind.LIMIT, 'f',
                    "형식 칸이 " + entries.size() + "개다 — 상한 " + MAX_FORMAT_ENTRIES + "개(IC-N17)"));
        }
        List<Entry> unconditioned = entries.stream().filter(e -> e.when.isEmpty()).toList();
        if (unconditioned.size() > 1) {
            issues.add(overlap('a', "줄 모양 조건이 없는 형식 칸이 둘 이상이다: "
                    + String.join(", ", unconditioned.stream().map(e -> e.ownerList).distinct().map(SelectionRules::clean)
                            .toList()) + " — 하나에 줄 모양 조건(starts_with·contains)을 정한다"));
        }
        Map<List<MappingDocument.ShapeCondition>, Entry> byWhen = new HashMap<>();
        for (Entry entry : entries) {
            if (entry.when.isEmpty()) {
                continue;
            }
            List<MappingDocument.ShapeCondition> key = entry.when.stream()
                    .sorted(java.util.Comparator.comparing(MappingDocument.ShapeCondition::bytes)
                            .thenComparingInt(MappingDocument.ShapeCondition::within))
                    .distinct().toList();
            Entry first = byWhen.putIfAbsent(key, entry);
            if (first != null) {
                issues.add(overlap('b', "형식 칸 " + clean(first.ownerList) + "와 " + clean(entry.ownerList)
                        + "의 줄 모양 조건이 똑같다"));
            }
        }
        return issues;
    }

    /** 형식 칸 하나. 목록을 볼 때만 산다. */
    private static final class Entry {
        /** 형식 주인 정의(기본 제공 멤버 파서 id 또는 사용자 유형 ID). */
        final String owner;
        /** 그 주인이 든 목록 항목(기본 제공 묶음 ID 또는 사용자 유형 ID) — 이유 글자에 쓴다. */
        final String ownerList;
        final List<MappingDocument.ShapeCondition> when;
        /** 종류 칸이 있나. 없으면(const) 그 칸의 줄은 모두 한 종류라 종류를 더 나눌 수 없다(R4). */
        final boolean kindField;
        /** 종류 칸 값 → 그 값을 가진 목록 항목. */
        final Map<String, String> kinds = new LinkedHashMap<>();
        /** 받는 쪽(종류 칸 값이 없는 유형). const 주인은 스스로 받는 쪽이다. */
        Optional<String> receiver = Optional.empty();

        Entry(String owner, String ownerList, List<MappingDocument.ShapeCondition> when, boolean kindField) {
            this.owner = owner;
            this.ownerList = ownerList;
            this.when = List.copyOf(when);
            this.kindField = kindField;
        }
    }

    private static Entry builtinEntry(String parserId, String bundleId) {
        Parsers.Parser parser = Parsers.PARSERS.stream().filter(p -> p.id().equals(parserId)).findFirst()
                .orElseThrow(() -> new IllegalStateException("콘텐츠 팩에 없는 파서 정의: " + parserId));
        Parsers.Shape shape = Parsers.SHAPES.get(parserId);
        List<MappingDocument.ShapeCondition> when = shape == null ? List.of()
                : shape.when().stream().map(c -> new MappingDocument.ShapeCondition(c.bytes(), c.within())).toList();
        boolean constKind = parser.moduleSource() == Parsers.ModuleSource.CONST;
        Entry entry = new Entry(parserId, bundleId, when, !constKind);
        if (constKind) {
            entry.receiver = Optional.of(bundleId);
        }
        for (Modules.Module module : Modules.MODULES) {
            if (module.parserId().equals(parserId) && !module.sourceLogId().isEmpty()) {
                entry.kinds.putIfAbsent(module.sourceLogId(), bundleId);
            }
        }
        return entry;
    }

    /** {@code format_of}가 없는 사용자 유형: 자기 형식 칸의 주인. 종류 칸 값이 없으면 받는 쪽이다(지금 server가 만드는 모양). */
    private static Entry userEntry(String id, Optional<MappingDocument.Selection> key) {
        List<MappingDocument.ShapeCondition> when = key.map(MappingDocument.Selection::when).orElse(List.of());
        boolean kindField = key.flatMap(MappingDocument.Selection::kindField).isPresent();
        Entry entry = new Entry(id, id, when, kindField);
        Optional<String> value = key.flatMap(MappingDocument.Selection::kindValue);
        if (value.isPresent() && kindField) {
            entry.kinds.put(value.get(), id);
        } else {
            entry.receiver = Optional.of(id);
        }
        return entry;
    }

    /** {@code format_of}가 있는 사용자 유형을 주인의 칸에 넣는다(R3·R4). */
    private static void join(String id, MappingDocument.Selection key, Map<String, Entry> byOwner,
            Map<String, Optional<MappingDocument.Selection>> users, ContentPack content, List<SelectionIssue> issues) {
        String target = key.formatOf().orElseThrow();
        Entry entry = byOwner.get(target);
        if (entry == null) {
            boolean chained = users.getOrDefault(target, Optional.empty())
                    .flatMap(MappingDocument.Selection::formatOf).isPresent();
            String why = chained ? "형식 주인이 아니다(그 유형도 format_of로 다른 형식을 쓴다) — 주인을 가리킨다"
                    : content.bundleOf(target).isPresent() ? "이 목록에 그 기본 제공 묶음이 없다"
                    : "이 목록에 없다";
            issues.add(overlap('e', "유형 " + clean(id) + "의 format_of " + clean(target) + "가 " + why));
            return;
        }
        Optional<String> value = key.kindValue();
        if (value.isEmpty()) {
            if (entry.receiver.isPresent()) {
                issues.add(overlap('d', "형식 칸 " + clean(entry.ownerList) + "에 받는 쪽이 둘이다: "
                        + clean(entry.receiver.get()) + ", " + clean(id)));
            } else {
                entry.receiver = Optional.of(id);
            }
            return;
        }
        if (!entry.kindField) {
            // ingest(D9 catalog.RuleNoKindColumn)와 같은 이름 R4로 알린다 — 겹침이 아니라 "나눌 칸이 없다"다(§4.12 R4).
            issues.add(new SelectionIssue(SelectionIssue.Kind.OVERLAP, '4', "R4 형식 칸 " + clean(entry.ownerList)
                    + "에는 종류 칸이 없어(줄이 모두 한 종류) 유형 "
                    + clean(id) + "의 종류 칸 값 " + clean(value.get()) + "로 나눌 수 없다 — 주인의 새 판에서 종류 칸을 정한다"));
            return;
        }
        String holder = entry.kinds.putIfAbsent(value.get(), id);
        if (holder != null) {
            issues.add(overlap('c', "형식 칸 " + clean(entry.ownerList) + "에서 종류 칸 값 " + clean(value.get()) + "를 "
                    + clean(holder) + "와 " + clean(id) + "가 함께 가진다"));
        }
    }

    private static SelectionIssue overlap(char rule, String reason) {
        return new SelectionIssue(SelectionIssue.Kind.OVERLAP, rule, "R5-" + rule + " " + reason);
    }

    /**
     * 이유 글자에 넣는 값. 종류 칸 값은 장비가 보낸 줄에서 왔을 수 있다(후보의 module_value) — 제어 문자를 지우고 길이를 자른다
     * (docs/coding-rules.md §3.2 로그 위조 방지).
     */
    static String clean(String value) {
        StringBuilder out = new StringBuilder(Math.min(value.length(), MAX_VALUE_CHARS) + 2).append('\'');
        for (int i = 0; i < value.length() && i < MAX_VALUE_CHARS; i++) {
            char c = value.charAt(i);
            out.append(Character.isISOControl(c) ? '?' : c);
        }
        return out.append('\'').toString();
    }
}
