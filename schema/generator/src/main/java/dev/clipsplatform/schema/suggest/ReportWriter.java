package dev.clipsplatform.schema.suggest;

import dev.clipsplatform.data.schema.suggest.Confidence;
import dev.clipsplatform.data.schema.suggest.Disposition;
import dev.clipsplatform.data.schema.suggest.FieldSuggestion;
import dev.clipsplatform.data.schema.suggest.ModuleInput;
import dev.clipsplatform.data.schema.suggest.ModuleSuggestion;
import dev.clipsplatform.data.schema.suggest.NameTokens;
import dev.clipsplatform.data.schema.suggest.content.StandardType;


import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * 사람이 검토할 보고서 ({@code schema/model/mappings-draft/REPORT.md}, 작업 A7 산출물 2·3).
 *
 * <p>표에서 바로 판단할 수 있게 한다: 모듈별 매핑률, 확신도별 개수, 정답 대조, 승격 후보(ADR-0011 §5 ②),
 * 타입이 어긋나는 후보, unmapped 목록. 시각·난수·환경 값을 넣지 않는다 — 같은 입력이면 같은 바이트다.
 */
final class ReportWriter {

    /** 보고서 한 줄에 모은 모듈 하나. */
    record Entry(ModuleInput module, ModuleSuggestion suggestion, Optional<ConfirmedMapping> confirmed) {
    }

    /** 승격 후보 표에서 모듈 이름을 몇 개까지 적을지. 나머지는 개수만 적는다(표가 읽히게). */
    private static final int MAX_MODULES_PER_CANDIDATE = 6;

    private final List<Entry> entries;
    private final NameTokens tokens;
    private final StringBuilder out = new StringBuilder();

    private ReportWriter(List<Entry> entries, NameTokens tokens) {
        this.entries = List.copyOf(entries);
        this.tokens = tokens;
    }

    static String report(List<Entry> entries, NameTokens tokens, int schemaVersion, String ocsfVersion,
                         List<String> pocTen) {
        return new ReportWriter(entries, tokens).write(schemaVersion, ocsfVersion, pocTen);
    }

    private String write(int schemaVersion, String ocsfVersion, List<String> pocTen) {
        int columns = entries.stream().mapToInt(e -> e.suggestion().fields().size()).sum();
        line("# 매핑 초안 검토 보고서 (작업 A7, 자동 생성)");
        line("");
        line("> 손으로 고치지 않는다. 다시 만들기: `./gradlew :schema:generator:mappingDraft` · 확인: `./gradlew :schema:generator:mappingDraftCheck`");
        line(">");
        line("> 기준: `schema_version` " + schemaVersion + " · OCSF " + ocsfVersion + " · 모듈 " + entries.size()
                + "개 · 칸 " + columns + "개 · 규칙 `schema/generator/src/main/resources/dev/clipsplatform/schema/suggest/suggest-rules.json`");
        line("");
        line("도구는 **초안만** 만든다. 확정은 사람이 하고, 확정 매핑은 `schema/model/mappings/`에 묶음별 PR로 옮긴다(ADR-0011 §5).");
        line("처리: **승격** = 기존 공통·카테고리 필드로 담는다 · **경로만 매핑** = 장비 고유 필드로 두고 OCSF 경로만 적는다 · "
                + "**unmapped** = OCSF에 같은 뜻이 없거나 뜻을 확인하지 못했다(`unmapped.<이름>`).");
        line("확신도: **높음** = 이름·별칭이 그대로 맞다 · **중간** = 규칙·정규화 이름·키워드+example 모양으로 추정했다 · "
                + "**낮음** = 뜻을 확인하지 못했다(검토 우선). 칸별 근거는 `<모듈>.json`의 `fields[].evidence`에 있다.");
        line("");
        summary(columns);
        accuracy(pocTen);
        perModule();
        promotionCandidates();
        typeMismatches();
        unmappedList();
        return out.toString();
    }

    // ---- 1. 요약 ----

    private void summary(int columns) {
        line("## 1. 요약");
        line("");
        line("| 처리 | 칸 | 비율 |");
        line("|---|---:|---:|");
        for (Disposition d : Disposition.values()) {
            int n = count(f -> f.disposition() == d);
            line("| " + d.label() + " | " + n + " | " + Accuracy.percent(n, columns) + " |");
        }
        line("");
        line("| 확신도 | 칸 | 비율 | 그중 승격 |");
        line("|---|---:|---:|---:|");
        for (Confidence c : Confidence.values()) {
            int n = count(f -> f.confidence() == c);
            int promoted = count(f -> f.confidence() == c && f.disposition() == Disposition.PROMOTE);
            line("| " + c.label() + " | " + n + " | " + Accuracy.percent(n, columns) + " | " + promoted + " |");
        }
        line("");
        Map<String, int[]> byCategory = new TreeMap<>();
        for (Entry e : entries) {
            int[] counts = byCategory.computeIfAbsent(e.suggestion().category().orElse("(없음)"), k -> new int[3]);
            counts[e.suggestion().categoryConfidence().ordinal()]++;
        }
        line("| 카테고리 후보 | 모듈 | 높음 | 중간 | 낮음 |");
        line("|---|---:|---:|---:|---:|");
        byCategory.forEach((category, c) -> line("| " + category + " | " + (c[0] + c[1] + c[2]) + " | " + c[0] + " | "
                + c[1] + " | " + c[2] + " |"));
        line("");
    }

    private int count(java.util.function.Predicate<FieldSuggestion> predicate) {
        return (int) entries.stream().flatMap(e -> e.suggestion().fields().stream()).filter(predicate).count();
    }

    // ---- 2. 정답 대조 ----

    private void accuracy(List<String> pocTen) {
        line("## 2. 정답 대조 — 확정 매핑과 비교 (작업 A7 산출물 3)");
        line("");
        line("확정 매핑(`schema/model/mappings/`)이 있는 모듈에 도구를 돌려 칸마다 비교했다. **일치** = 확정이 승격한 대상을 "
                + "도구도 골랐거나, 확정이 승격하지 않은 칸을 도구도 승격하지 않았다. **재현율** = 확정 승격 중 도구가 맞힌 비율. "
                + "**정밀도** = 도구 승격 중 맞은 비율. 펼치기(expand)만 쓰는 칸은 세지 않는다.");
        line("");
        line("주의: 규칙 파일은 이 확정 매핑들의 이름 관례를 보고 썼다. 그래서 이 수치는 **표본 안 일치율**이고, 아직 매핑하지 "
                + "않은 모듈에서는 더 낮을 것이다.");
        line("");
        Accuracy poc = Accuracy.ZERO;
        Accuracy all = Accuracy.ZERO;
        Map<String, Accuracy> perModule = new LinkedHashMap<>();
        for (Entry e : entries) {
            if (e.confirmed().isEmpty()) {
                continue;
            }
            Accuracy a = Accuracy.of(e.suggestion(), e.confirmed().get());
            perModule.put(e.module().key(), a);
            all = all.plus(a);
            if (pocTen.contains(e.module().key())) {
                poc = poc.plus(a);
            }
        }
        line("| 범위 | 모듈 | 칸 | 일치율 | 재현율 | 정밀도 | 카테고리 일치 | class_uid 일치 | activity_id 일치 |");
        line("|---|---:|---:|---:|---:|---:|---:|---:|---:|");
        accuracyRow("PoC 처음 10개 (registry `poc_modules` 앞 10개)", poc);
        accuracyRow("확정 매핑 전체", all);
        line("");
        line("| 모듈 | 칸 | 일치율 | 재현율 | 정밀도 | 카테고리 (도구 / 확정) | class_uid (도구 / 확정) |");
        line("|---|---:|---:|---:|---:|---|---|");
        for (Entry e : entries) {
            Accuracy a = perModule.get(e.module().key());
            if (a == null) {
                continue;
            }
            ConfirmedMapping c = e.confirmed().orElseThrow();
            line("| " + code(e.module().key()) + (pocTen.contains(e.module().key()) ? " (PoC 10)" : "") + " | "
                    + a.columns() + " | " + Accuracy.percent(a.agree(), a.columns()) + " | "
                    + Accuracy.percent(a.recalled(), a.confirmedPromoted()) + " | "
                    + Accuracy.percent(a.toolCorrect(), a.toolPromoted()) + " | "
                    + e.suggestion().category().orElse("-") + " / " + c.category() + " | "
                    + e.suggestion().classUid().map(String::valueOf).orElse("-") + " / " + c.classUid() + " |");
        }
        line("");
        line("### 어긋난 칸");
        line("");
        line("| 모듈 | 칸 | 확정 | 도구 제안 | 확신도 |");
        line("|---|---|---|---|---|");
        for (Entry e : entries) {
            if (e.confirmed().isEmpty()) {
                continue;
            }
            ConfirmedMapping c = e.confirmed().get();
            for (FieldSuggestion f : e.suggestion().fields()) {
                Set<String> truth = c.targetsByColumn().getOrDefault(f.name(), Set.of());
                if (truth.isEmpty() && c.expandColumns().contains(f.name())) {
                    continue;
                }
                Optional<String> chosen = f.disposition() == Disposition.PROMOTE ? f.target() : Optional.empty();
                boolean agree = chosen.map(truth::contains).orElse(truth.isEmpty());
                if (!agree) {
                    line("| " + code(e.module().key()) + " | " + code(f.name()) + " | "
                            + (truth.isEmpty() ? "장비 칸" : String.join(", ", truth)) + " | "
                            + chosen.orElse(f.disposition().label()) + " | " + f.confidence().label() + " |");
                }
            }
        }
        line("");
    }

    private void accuracyRow(String label, Accuracy a) {
        line("| " + label + " | " + a.modules() + " | " + a.columns() + " | " + Accuracy.percent(a.agree(), a.columns())
                + " | " + Accuracy.percent(a.recalled(), a.confirmedPromoted()) + " | "
                + Accuracy.percent(a.toolCorrect(), a.toolPromoted()) + " | " + a.categoryMatch() + "/" + a.modules()
                + " | " + a.classMatch() + "/" + a.modules() + " | " + a.activityMatch() + "/" + a.activityCompared() + " |");
    }

    // ---- 3. 모듈별 매핑률 ----

    private void perModule() {
        line("## 3. 모듈별 매핑률");
        line("");
        line("원천 순서. **확정** = `schema/model/mappings/`에 확정 매핑이 있다. 비율은 그 모듈의 칸 수 대비다.");
        line("");
        line("| 모듈 | 장비 | 로그 이름 | 확정 | 카테고리 후보 (확신도) | class_uid · activity_id | 칸 | 승격 | 경로만 | unmapped | 높음 · 중간 · 낮음 |");
        line("|---|---|---|:-:|---|---|---:|---:|---:|---:|---|");
        for (Entry e : entries) {
            ModuleSuggestion s = e.suggestion();
            int n = s.fields().size();
            int[] byDisposition = new int[Disposition.values().length];
            int[] byConfidence = new int[Confidence.values().length];
            for (FieldSuggestion f : s.fields()) {
                byDisposition[f.disposition().ordinal()]++;
                byConfidence[f.confidence().ordinal()]++;
            }
            line("| " + code(e.module().key()) + " | " + cell(e.module().device()) + " | " + cell(e.module().logName())
                    + " | " + (e.confirmed().isPresent() ? "✓" : "") + " | "
                    + s.category().orElse("-") + " (" + s.categoryConfidence().label() + ") | "
                    + s.classUid().map(String::valueOf).orElse("-") + " · " + s.activityId().map(String::valueOf).orElse("-")
                    + " | " + n
                    + " | " + byDisposition[0] + " (" + Accuracy.percent(byDisposition[0], n) + ")"
                    + " | " + byDisposition[1] + " (" + Accuracy.percent(byDisposition[1], n) + ")"
                    + " | " + byDisposition[2] + " (" + Accuracy.percent(byDisposition[2], n) + ")"
                    + " | " + byConfidence[0] + " · " + byConfidence[1] + " · " + byConfidence[2] + " |");
        }
        line("");
    }

    // ---- 4. 승격 후보 ----

    /**
     * 승격하지 않은 칸 중 같은 정규화 이름이 둘 이상의 모듈에 나오는 것. ADR-0011 §5 ②(둘 이상의 모듈에 나온다)를
     * 만족하므로 새 공통·카테고리 필드로 올릴지 사람이 판단할 후보다.
     */
    private void promotionCandidates() {
        record Seen(Set<String> modules, Set<String> names, Set<String> types, Set<String> paths) {
        }
        Map<String, Seen> byName = new TreeMap<>();
        for (Entry e : entries) {
            for (FieldSuggestion f : e.suggestion().fields()) {
                // 파서 헤더 칸(형식 버전, 장비 ID …)은 모든 모듈에 있지만 승격할 장비 값이 아니다.
                if (f.disposition() == Disposition.PROMOTE || f.parserHeader()) {
                    continue;
                }
                String canon = tokens.canonical(f.name().contains(".") ? f.name().substring(f.name().indexOf('.') + 1)
                        : f.name());
                if (canon.isEmpty()) {
                    continue;
                }
                Seen seen = byName.computeIfAbsent(canon, k -> new Seen(new LinkedHashSet<>(), new LinkedHashSet<>(),
                        new LinkedHashSet<>(), new LinkedHashSet<>()));
                seen.modules().add(e.module().key());
                seen.names().add(f.name());
                seen.types().add(f.sourceType().map(StandardType::wireName).orElse("?"));
                seen.paths().add(f.ocsfPath());
            }
        }
        List<Map.Entry<String, Seen>> ranked = new ArrayList<>(byName.entrySet());
        ranked.removeIf(e -> e.getValue().modules().size() < 2);
        // 모듈 수 많은 순, 같으면 이름 순(TreeMap 순서 + 안정 정렬). 결정적이다.
        ranked.sort((a, b) -> Integer.compare(b.getValue().modules().size(), a.getValue().modules().size()));
        line("## 4. 승격 후보 — 둘 이상의 모듈에 나오는 장비 칸 (ADR-0011 §5 ②)");
        line("");
        line("승격하지 않은 칸을 정규화 이름으로 묶었다(파서 헤더 칸은 뺐다). 같은 뜻·같은 타입의 OCSF 속성이 있고(①) 여러 모듈에 나오면(②) "
                + "새 공통·카테고리 필드로 올릴 후보다. 이름이 같아도 뜻이 다를 수 있다 — 원천 설명으로 확인한다. "
                + "타입이 둘 이상이면 같은 뜻인지 먼저 본다. 후보 " + ranked.size() + "개.");
        line("");
        line("| 정규화 이름 | 모듈 수 | 원래 이름 | 타입 | 제안 경로 | 모듈 |");
        line("|---|---:|---|---|---|---|");
        for (Map.Entry<String, Seen> e : ranked) {
            Seen seen = e.getValue();
            List<String> modules = new ArrayList<>(seen.modules());
            String shown = String.join(", ", modules.subList(0, Math.min(modules.size(), MAX_MODULES_PER_CANDIDATE))
                    .stream().map(ReportWriter::code).toList())
                    + (modules.size() > MAX_MODULES_PER_CANDIDATE ? " 외 " + (modules.size() - MAX_MODULES_PER_CANDIDATE) + "개" : "");
            line("| " + code(e.getKey()) + " | " + modules.size() + " | "
                    + String.join(", ", seen.names().stream().map(ReportWriter::code).toList()) + " | "
                    + String.join(", ", seen.types()) + " | "
                    + String.join(", ", seen.paths().stream().map(ReportWriter::code).toList()) + " | " + shown + " |");
        }
        line("");
    }

    // ---- 5. 타입 어긋남 ----

    private void typeMismatches() {
        line("## 5. 타입이 어긋나는 후보");
        line("");
        line("칸 타입이 대상 필드 타입으로 바뀌지 않을 것 같은 승격 후보. 확신도를 한 단계 낮춰 두었다. 원천 타입 표기가 "
                + "틀렸으면 `type-overrides.json`, 뜻이 다르면 다른 대상이나 장비 칸으로 둔다.");
        line("");
        line("| 모듈 | 칸 | 대상 | 어긋남 | 확신도 |");
        line("|---|---|---|---|---|");
        int n = 0;
        for (Entry e : entries) {
            for (FieldSuggestion f : e.suggestion().fields()) {
                if (f.typeMismatch().isPresent()) {
                    n++;
                    line("| " + code(e.module().key()) + " | " + code(f.name()) + " | " + f.target().orElse("-") + " | "
                            + cell(f.typeMismatch().get()) + " | " + f.confidence().label() + " |");
                }
            }
        }
        if (n == 0) {
            line("| (없음) | | | | |");
        }
        line("");
        line("### 원천 타입 표기와 대상 타입이 다르지만 example 모양으로 맞다고 본 후보");
        line("");
        line("원천 표기가 string(또는 표준화하지 못한 표기)인데 대상이 숫자·IP·국가인 승격 후보. example이 대상 모양이라 "
                + "수신 시 copy가 바꿀 것으로 보았다. 실제 로그가 늘 그 모양인지, `type-overrides.json`으로 칸 타입을 바로잡을지 본다.");
        line("");
        int unverified = 0;
        for (Entry e : entries) {
            List<String> items = new ArrayList<>();
            for (FieldSuggestion f : e.suggestion().fields()) {
                boolean looseSource = f.sourceType().map(t -> t == StandardType.STRING).orElse(true);
                boolean strictTarget = f.targetType().map(t -> t != StandardType.STRING).orElse(false);
                if (f.disposition() == Disposition.PROMOTE && "copy".equals(f.transform()) && looseSource && strictTarget) {
                    items.add(code(f.name()) + " → " + f.target().orElse("-") + "("
                            + f.targetType().map(StandardType::wireName).orElse("?") + ")");
                }
            }
            if (!items.isEmpty()) {
                unverified += items.size();
                line("- " + code(e.module().key()) + ": " + String.join(", ", items));
            }
        }
        if (unverified == 0) {
            line("- (없음)");
        }
        line("");
    }

    // ---- 6. unmapped 목록 ----

    private void unmappedList() {
        line("## 6. unmapped 목록");
        line("");
        line("모듈별 `unmapped` 칸. 뜻을 원천 문서로 확인해 승격·경로만 매핑으로 옮기거나 그대로 둔다. "
                + "(헤더)는 파서가 모듈 선택·장비 식별에 쓰는 칸이라 대개 그대로 둔다.");
        line("");
        for (Entry e : entries) {
            List<String> names = new ArrayList<>();
            for (FieldSuggestion f : e.suggestion().fields()) {
                if (f.disposition() == Disposition.UNMAPPED) {
                    names.add(code(f.name()) + (f.parserHeader() ? " (헤더)" : ""));
                }
            }
            if (!names.isEmpty()) {
                line("- " + code(e.module().key()) + " (" + names.size() + "개): " + String.join(", ", names));
            }
        }
    }

    // ---- 마크다운 ----

    private void line(String text) {
        out.append(text).append('\n');
    }

    /** 표 칸에 넣을 문자열. 원천 값이 표를 깨거나(파이프·줄바꿈) 서식을 바꾸지 않게 이스케이프한다. */
    static String cell(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '|' -> sb.append("\\|");
                case '\n', '\r', '\t' -> sb.append(' ');
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '`', '*', '_', '[', ']' -> sb.append('\\').append(c);
                default -> sb.append(c < 0x20 ? ' ' : c);
            }
        }
        return sb.toString();
    }

    /** 코드 서식. 역따옴표·파이프·줄바꿈이 든 값은 서식 없이 이스케이프만 한다. */
    static String code(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '`' || c == '|' || c < 0x20) {
                return cell(text);
            }
        }
        return "`" + text + "`";
    }
}
