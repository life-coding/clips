package dev.clipsplatform.data.schema.suggest;

import dev.clipsplatform.data.schema.suggest.content.OcsfSchema;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 매핑 제안 엔진 (작업 A7, ADR-0011 §5·§9). 칸 정보(이름·타입·description·example 또는 샘플)와 공통 모델·OCSF
 * 스냅샷으로 칸마다 후보·확신도·근거를 낸다. 일괄 도구({@link MappingDraftMain})와 로그 등록 화면이 같은 엔진을 쓴다.
 *
 * <p>규칙 기반이고 결정적이다: 같은 입력이면 같은 결과다. 난수·시각·해시 순서·네트워크에 기대지 않는다.
 * 뜻이 불분명한 칸은 추측해서 승격하지 않고 {@code unmapped} + 낮음으로 둔다(ADR-0011 §5).
 *
 * <p>스레드 안전: 상태가 없다. 한 인스턴스를 여러 스레드가 함께 써도 된다.
 */
public final class MappingSuggester {

    private static final String TIME_TRANSFORM = "time";

    private final SuggestionKnowledge knowledge;
    private final SuggestRules rules;
    private final NameTokens tokens;

    public MappingSuggester(SuggestionKnowledge knowledge) {
        this.knowledge = knowledge;
        this.rules = knowledge.rules();
        this.tokens = knowledge.tokens();
    }

    /** 대상 후보 하나. {@code ruleCategory}는 이름 규칙이 특정 카테고리에만 쓰일 때 그 이름. */
    private record Candidate(String target, Confidence confidence, List<String> evidence, String ruleCategory,
                             Optional<String> typeMismatch, String transform) {
    }

    /** 칸 하나를 미리 본 결과. 정규화 이름, example 모양, 이름이 맞은 후보 목록. */
    private record Observed(FieldInput field, String canonName, String canonIndex, ValueShape shape,
                            Optional<StandardType> type, List<Candidate> candidates) {
    }

    /**
     * 모듈 하나의 제안을 만든다.
     *
     * @param module 상한 검사를 통과한 입력({@link ModuleInput} 생성자가 검사한다)
     * @return 칸 순서대로의 제안. 칸마다 정확히 하나
     */
    public ModuleSuggestion suggest(ModuleInput module) {
        List<Observed> observed = new ArrayList<>();
        for (FieldInput field : module.fields()) {
            observed.add(observe(field));
        }
        ModuleText moduleText = new ModuleText(module);

        Map<String, Integer> scores = new LinkedHashMap<>();
        List<String> classEvidence = new ArrayList<>();
        Optional<String> category = chooseCategory(moduleText, observed, scores, classEvidence);
        Confidence categoryConfidence = categoryConfidence(scores, category);
        Optional<Integer> classUid = category.map(c -> chooseClass(c, moduleText, classEvidence));
        Optional<Integer> activityId = classUid.flatMap(uid -> chooseActivity(uid, moduleText, classEvidence));

        Map<Integer, FieldSuggestion> byColumn = new HashMap<>();
        Set<Integer> handled = new HashSet<>();
        suggestEventTime(observed, byColumn, handled);
        assignTargets(observed, category, byColumn, handled);
        for (Observed o : observed) {
            if (!handled.contains(o.field().column())) {
                byColumn.put(o.field().column(), notPromoted(o, category, classUid));
            }
        }
        List<FieldSuggestion> fields = new ArrayList<>();
        for (FieldInput field : module.fields()) {
            fields.add(byColumn.get(field.column()));
        }
        return new ModuleSuggestion(module.key(), category, categoryConfidence, scores, classUid, activityId,
                classEvidence, fields);
    }

    /**
     * 카테고리·클래스·활동 키워드를 비교할 모듈 글(모듈 키 + 로그 이름). 영숫자만인 키워드는 토큰 단위로(ips가 aips에 맞지 않게),
     * 그 밖의 키워드(한글·'_'·공백 포함)는 소문자 부분 문자열로 비교한다.
     */
    private static final class ModuleText {
        private final String text;
        private final Set<String> words;

        ModuleText(ModuleInput module) {
            // 장비 표기(IPS, DDOS …)는 넣지 않는다. 같은 장비가 탐지·상태·통계 로그를 모두 내므로 장비 이름은
            // 카테고리 근거가 못 되고, 넣으면 IPS 장비의 상태 로그가 'ips' 키워드로 threat에 기운다.
            String joined = module.key() + " " + module.logName();
            this.text = NameTokens.lower(joined);
            this.words = new HashSet<>(NameTokens.split(joined));
        }

        Optional<String> firstMatch(List<String> keywords) {
            return keywords.stream().filter(this::matches).findFirst();
        }

        private boolean matches(String keyword) {
            boolean alnum = !keyword.isEmpty() && keyword.chars().allMatch(c -> c >= 'a' && c <= 'z' || c >= '0' && c <= '9');
            return alnum ? words.contains(keyword) : text.contains(keyword);
        }
    }

    // ---- 칸 관찰과 후보 ----

    private Observed observe(FieldInput field) {
        String canonName = tokens.canonical(field.name());
        String canonIndex = tokens.canonical(field.searchIndex());
        ValueShape shape = field.example().map(ValueShape::of).orElse(ValueShape.EMPTY);
        Optional<StandardType> type = field.sourceType().or(() -> inferType(shape));
        return new Observed(field, canonName, canonIndex, shape, type, candidates(field, canonName, canonIndex, shape, type));
    }

    /** 타입을 모를 때(화면의 샘플 값) example 모양으로 추정한다. 모양이 애매하면 모르는 채로 둔다. */
    private static Optional<StandardType> inferType(ValueShape shape) {
        return switch (shape) {
            case IPV4, IPV6 -> Optional.of(StandardType.IP);
            case INTEGER -> Optional.of(StandardType.INT64);
            case DECIMAL -> Optional.of(StandardType.DOUBLE);
            case COUNTRY -> Optional.of(StandardType.COUNTRY);
            default -> Optional.empty();
        };
    }

    /**
     * 이름·별칭·규칙·키워드로 대상 후보를 모은다. 앞에 있을수록 강한 근거다: 이름 그대로 → 손으로 쓴 별칭 →
     * 이름 규칙 → 정규화 이름 → description 키워드 + example 모양. 같은 대상은 처음 것만 남긴다.
     */
    private List<Candidate> candidates(FieldInput field, String canonName, String canonIndex, ValueShape shape,
                                       Optional<StandardType> type) {
        Map<String, Candidate> found = new LinkedHashMap<>();
        String rawName = NameTokens.lower(field.name());
        String rawIndex = NameTokens.lower(field.searchIndex());

        for (String raw : List.of(rawName, rawIndex)) {
            if (!raw.isEmpty() && knowledge.target(raw).isPresent()) {
                add(found, raw, Confidence.HIGH, (raw.equals(rawName) ? "이름" : "searchIndex") + "이 필드 이름과 같다",
                        "", shape, type);
            }
        }
        for (String raw : List.of(rawName, rawIndex)) {
            String aliasTarget = raw.isEmpty() ? null : knowledge.aliases().get(raw);
            if (aliasTarget != null) {
                add(found, aliasTarget, Confidence.HIGH, "별칭 일치: " + raw + " → " + aliasTarget, "", shape, type);
            }
        }
        for (SuggestRules.NameRule rule : rules.nameRules) {
            String hit = rule.names().contains(canonName) ? canonName
                    : !canonIndex.isEmpty() && rule.names().contains(canonIndex) ? canonIndex : null;
            if (hit != null) {
                add(found, rule.target(), rule.confidence(), "이름 규칙: " + hit + " → " + rule.target(),
                        rule.category(), shape, type);
            }
        }
        for (SuggestionKnowledge.Target target : knowledge.targets()) {
            String canonTarget = tokens.canonical(target.name());
            if (canonTarget.equals(canonName) || !canonIndex.isEmpty() && canonTarget.equals(canonIndex)) {
                add(found, target.name(), Confidence.MEDIUM, "정규화한 이름이 같다: " + canonTarget, "", shape, type);
            }
        }
        knowledge.aliases().forEach((alias, target) -> {
            String canonAlias = tokens.canonical(alias);
            if (!canonAlias.isEmpty() && (canonAlias.equals(canonName) || canonAlias.equals(canonIndex))) {
                add(found, target, Confidence.MEDIUM, "정규화한 이름이 별칭 '" + alias + "'과 같다", "", shape, type);
            }
        });
        String text = NameTokens.lower(field.description() + " " + field.displayName());
        for (SuggestRules.KeywordRule rule : rules.keywordRules) {
            Optional<String> keyword = rule.any().stream().filter(text::contains).findFirst();
            if (keyword.isPresent() && shapeMatches(rule.shape(), shape)) {
                add(found, rule.target(), Confidence.MEDIUM,
                        "description 키워드 '" + keyword.get() + "' + example 모양 " + shape.label(), "", shape, type);
            }
        }
        return List.copyOf(found.values());
    }

    private void add(Map<String, Candidate> found, String targetName, Confidence confidence, String evidence,
                     String ruleCategory, ValueShape shape, Optional<StandardType> type) {
        if (found.containsKey(targetName) || rules.nonSourceTargets.contains(targetName)) {
            return;
        }
        Optional<SuggestionKnowledge.Target> target = knowledge.target(targetName);
        if (target.isEmpty()) {
            // 규칙·별칭이 모델에 없는 필드를 가리킨다. 규칙 파일이 낡은 것이므로 제안에 넣지 않는다.
            return;
        }
        String transform = transformFor(target.get(), shape);
        Optional<String> mismatch = "copy".equals(transform)
                ? typeMismatch(type, shape, target.get().type())
                : Optional.empty();
        List<String> evidenceList = new ArrayList<>();
        evidenceList.add(evidence);
        if (shape != ValueShape.EMPTY) {
            evidenceList.add("example 모양: " + shape.label());
        }
        mismatch.ifPresent(m -> evidenceList.add("타입 어긋남: " + m + " → 확신도 한 단계 낮춤"));
        found.put(targetName, new Candidate(targetName, mismatch.isPresent() ? confidence.lower() : confidence,
                evidenceList, ruleCategory, mismatch, transform));
    }

    private String transformFor(SuggestionKnowledge.Target target, ValueShape shape) {
        if (rules.dictTargets.contains(target.name())) {
            return "dict";
        }
        boolean numericTarget = target.type() == StandardType.INT32 || target.type() == StandardType.INT64;
        // 사전이 달린 정수 필드(proto 등)라도 원천이 이미 번호면 그대로 담는다. 이름(TCP)이면 사전을 거친다.
        if (target.dictionary() && !(numericTarget && (shape.isInteger() || shape == ValueShape.EMPTY))) {
            return "dict";
        }
        return "copy";
    }

    private static boolean shapeMatches(String wanted, ValueShape shape) {
        return switch (wanted) {
            case "ip" -> shape.isIp();
            case "integer" -> shape.isInteger();
            case "country" -> shape == ValueShape.COUNTRY;
            case "mac" -> shape == ValueShape.MAC;
            default -> throw new IllegalStateException("규칙의 shape는 ip|integer|country|mac이다: " + wanted);
        };
    }

    /**
     * copy로 담을 때 칸 타입이 대상 타입으로 바뀌는가. 바뀌지 않을 것 같으면 그 이유.
     * 원천 타입이 string이어도 example이 대상 모양이면(IP 문자열 등) 맞는 것으로 본다 — 수신 시 copy가 바꾼다.
     */
    static Optional<String> typeMismatch(Optional<StandardType> source, ValueShape shape, StandardType target) {
        if (source.isEmpty() || source.get() == target || target == StandardType.STRING) {
            return Optional.empty();
        }
        StandardType from = source.get();
        boolean ok = switch (target) {
            case INT32, INT64 -> from == StandardType.INT32 || from == StandardType.INT64
                    || from == StandardType.STRING && (shape.isInteger() || shape == ValueShape.EMPTY);
            case DOUBLE -> from == StandardType.INT32 || from == StandardType.INT64
                    || from == StandardType.STRING && (shape.isNumber() || shape == ValueShape.EMPTY);
            case IP -> from == StandardType.STRING && (shape.isIp() || shape == ValueShape.EMPTY);
            case COUNTRY -> from == StandardType.STRING && (shape == ValueShape.COUNTRY || shape == ValueShape.EMPTY);
            default -> false;
        };
        return ok ? Optional.empty()
                : Optional.of("칸 " + from.wireName() + (shape == ValueShape.EMPTY ? "" : "(" + shape.label() + ")")
                        + " → 대상 " + target.wireName());
    }

    // ---- 카테고리·클래스·활동 ----

    private Optional<String> chooseCategory(ModuleText moduleText, List<Observed> observed, Map<String, Integer> scores,
                                            List<String> evidence) {
        Map<String, List<String>> reasons = new LinkedHashMap<>();
        for (String category : knowledge.categoryClasses().keySet()) {
            scores.put(category, 0);
            reasons.put(category, new ArrayList<>());
        }
        for (SuggestRules.CategoryRule rule : rules.categoryRules) {
            if (!scores.containsKey(rule.category())) {
                continue;
            }
            moduleText.firstMatch(rule.any()).ifPresent(keyword -> {
                scores.merge(rule.category(), rule.weight(), Integer::sum);
                reasons.get(rule.category()).add("키워드 '" + keyword + "' +" + rule.weight());
            });
        }
        for (String category : scores.keySet()) {
            int votes = 0;
            for (Observed o : observed) {
                boolean votesFor = o.candidates().stream().anyMatch(c -> c.confidence() != Confidence.LOW
                        && knowledge.target(c.target()).map(t -> category.equals(t.category())).orElse(false));
                if (votesFor) {
                    votes++;
                }
            }
            if (votes > 0) {
                scores.merge(category, votes * rules.fieldVoteWeight, Integer::sum);
                reasons.get(category).add("카테고리 필드에 맞는 칸 " + votes + "개 +" + votes * rules.fieldVoteWeight);
            }
        }
        // 점수 높은 순, 같으면 categories.json 순서(LinkedHashMap 순서 + 안정 정렬). 결정적이다.
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(scores.entrySet());
        ranked.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
        Map<String, Integer> sorted = new LinkedHashMap<>();
        ranked.forEach(e -> sorted.put(e.getKey(), e.getValue()));
        scores.clear();
        scores.putAll(sorted);

        Map.Entry<String, Integer> top = ranked.get(0);
        if (top.getValue() <= 0) {
            evidence.add("카테고리: 키워드·칸 근거가 없어 고르지 않았다 — 공통 필드만 제안한다");
            return Optional.empty();
        }
        evidence.add("카테고리 " + top.getKey() + " (" + top.getValue() + "점: " + String.join(", ", reasons.get(top.getKey()))
                + ")" + (ranked.size() > 1 && ranked.get(1).getValue() > 0
                ? "; 다음 " + ranked.get(1).getKey() + " " + ranked.get(1).getValue() + "점" : ""));
        return Optional.of(top.getKey());
    }

    private static Confidence categoryConfidence(Map<String, Integer> sortedScores, Optional<String> category) {
        if (category.isEmpty()) {
            return Confidence.LOW;
        }
        List<Integer> values = new ArrayList<>(sortedScores.values());
        int top = values.get(0);
        int second = values.size() > 1 ? values.get(1) : 0;
        if (top >= 5 && top - second >= 3) {
            return Confidence.HIGH;
        }
        return top - second >= 1 ? Confidence.MEDIUM : Confidence.LOW;
    }

    private int chooseClass(String category, ModuleText moduleText, List<String> evidence) {
        List<Integer> classes = knowledge.categoryClasses().get(category);
        if (classes.size() > 1) {
            for (SuggestRules.ClassRule rule : rules.classRules) {
                if (rule.category().equals(category) && classes.contains(rule.classUid())) {
                    Optional<String> keyword = moduleText.firstMatch(rule.any());
                    if (keyword.isPresent()) {
                        evidence.add("class_uid " + rule.classUid() + ": 키워드 '" + keyword.get() + "'");
                        return rule.classUid();
                    }
                }
            }
        }
        evidence.add("class_uid " + classes.get(0) + ": 카테고리 " + category + "의 "
                + (classes.size() > 1 ? "첫 번째 클래스(" + classes + " 중)" : "유일한 클래스"));
        return classes.get(0);
    }

    private Optional<Integer> chooseActivity(int classUid, ModuleText moduleText, List<String> evidence) {
        Integer activity = null;
        for (SuggestRules.ActivityRule rule : rules.activityRules) {
            if (rule.classUid() == classUid) {
                Optional<String> keyword = moduleText.firstMatch(rule.any());
                if (keyword.isPresent()) {
                    activity = rule.activityId();
                    evidence.add("activity_id " + activity + ": 키워드 '" + keyword.get() + "'");
                    break;
                }
            }
        }
        if (activity == null) {
            activity = rules.activityDefaults.get(classUid);
            if (activity == null) {
                evidence.add("activity_id: 클래스 " + classUid + "의 기본값 규칙이 없다 — 사람이 정한다");
                return Optional.empty();
            }
            evidence.add("activity_id " + activity + ": 클래스 " + classUid + "의 기본값");
        }
        long activityCode = activity;
        OcsfSchema.OcsfClass ocsfClass = knowledge.ocsf().classes().get(classUid);
        if (ocsfClass == null || !ocsfClass.enumOf("activity_id").map(e -> e.containsKey(activityCode)).orElse(false)) {
            evidence.add("activity_id " + activity + "이 클래스 " + classUid + "의 enum에 없어 버렸다 — 규칙 파일을 고친다");
            return Optional.empty();
        }
        return Optional.of(activity);
    }

    // ---- 이벤트 시각 ----

    /**
     * 이벤트 시각 칸을 고른다. timestamp 같은 한 칸 → date+time(+밀리초) → searchIndex가 deviceTime인 칸 순서.
     * 형식은 example 모양으로 고르고, 모르면 비워 사람이 정하게 한다.
     */
    private void suggestEventTime(List<Observed> observed, Map<Integer, FieldSuggestion> out, Set<Integer> handled) {
        Optional<SuggestionKnowledge.Target> target = knowledge.target("event_time");
        if (target.isEmpty()) {
            return;
        }
        if (pickSingleTime(observed, rules.eventTimeSingle, Confidence.HIGH, target.get(), out, handled)) {
            return;
        }
        Optional<Observed> date = observed.stream().filter(o -> rules.eventTimeDate.contains(o.canonName())).findFirst();
        Optional<Observed> clock = observed.stream().filter(o -> rules.eventTimeClock.contains(o.canonName())).findFirst();
        if (date.isPresent() && clock.isPresent()) {
            String note = "날짜·시각 두 칸을 합친다(" + date.get().field().name() + " + " + clock.get().field().name() + ")";
            putTime(date.get(), "yyyymmdd_hhmmss", Confidence.HIGH, note, target.get(), out, handled);
            putTime(clock.get(), "yyyymmdd_hhmmss", Confidence.HIGH, note, target.get(), out, handled);
            observed.stream().filter(o -> rules.eventTimeMillis.contains(o.canonName())).findFirst().ifPresent(ms ->
                    putTime(ms, "yyyymmdd_hhmmss", Confidence.MEDIUM, note + " — 세 번째 칸은 밀리초", target.get(), out,
                            handled));
            return;
        }
        if (pickSingleTime(observed, rules.eventTimeFallback, Confidence.MEDIUM, target.get(), out, handled)) {
            return;
        }
        observed.stream().filter(o -> rules.eventTimeSearchIndex.contains(o.canonIndex())).findFirst().ifPresent(o -> {
            String format = formatOf(o.shape());
            putTime(o, format, Confidence.MEDIUM, "searchIndex '" + o.field().searchIndex() + "'", target.get(), out,
                    handled);
        });
    }

    /** 이름 목록 순서대로 한 칸을 찾아 이벤트 시각으로 둔다. 형식을 모르면 확신도를 중간으로 낮춘다. */
    private boolean pickSingleTime(List<Observed> observed, Set<String> names, Confidence confidence,
                                   SuggestionKnowledge.Target target, Map<Integer, FieldSuggestion> out,
                                   Set<Integer> handled) {
        for (String name : names) {
            Optional<Observed> single = observed.stream().filter(o -> o.canonName().equals(name)).findFirst();
            if (single.isPresent()) {
                String format = formatOf(single.get().shape());
                putTime(single.get(), format, format.isEmpty() ? Confidence.MEDIUM : confidence,
                        "이벤트 시각 이름 '" + name + "'", target, out, handled);
                return true;
            }
        }
        return false;
    }

    private static String formatOf(ValueShape shape) {
        return switch (shape) {
            case EPOCH_S -> "epoch_s";
            case EPOCH_MS -> "epoch_ms";
            case BASIC_ISO_MS -> "basic_iso_ms";
            default -> "";
        };
    }

    private static void putTime(Observed o, String format, Confidence confidence, String reason,
                                SuggestionKnowledge.Target target, Map<Integer, FieldSuggestion> out, Set<Integer> handled) {
        List<String> evidence = new ArrayList<>();
        evidence.add(reason);
        if (o.shape() != ValueShape.EMPTY) {
            evidence.add("example 모양: " + o.shape().label());
        }
        if (format.isEmpty()) {
            evidence.add("시각 형식이 transforms.json의 형식에 맞지 않는다 — 형식을 사람이 정한다(새 형식이 필요할 수 있다)");
        }
        out.put(o.field().column(), new FieldSuggestion(o.field().column(), o.field().name(), o.type(),
                Disposition.PROMOTE, Optional.of(target.name()), Optional.of(target.type()), target.layer(),
                target.ocsfPath(), TIME_TRANSFORM, format, confidence, evidence, Optional.empty(), false));
        handled.add(o.field().column());
    }

    // ---- 승격 대상 배정 ----

    /**
     * 칸마다 대상 하나, 대상마다 칸 하나로 배정한다. (확신도, 칸 안의 후보 순위, 칸 번호) 순으로 욕심껏 고른다 —
     * 정렬 기준이 모두 입력에서 나오므로 결정적이다. 진 칸은 다음 후보로 가고, 후보가 없으면 승격하지 않는다.
     */
    private void assignTargets(List<Observed> observed, Optional<String> category, Map<Integer, FieldSuggestion> out,
                               Set<Integer> handled) {
        record Pick(Observed observed, int rank, Candidate candidate) {
        }
        List<Pick> picks = new ArrayList<>();
        for (Observed o : observed) {
            if (handled.contains(o.field().column()) || isHeader(o)) {
                continue;
            }
            int rank = 0;
            for (Candidate c : o.candidates()) {
                if (allowed(c, category)) {
                    picks.add(new Pick(o, rank++, c));
                }
            }
        }
        picks.sort(Comparator.<Pick>comparingInt(p -> p.candidate().confidence().ordinal())
                .thenComparingInt(Pick::rank)
                .thenComparingInt(p -> p.observed().field().column()));
        Map<String, String> takenBy = new HashMap<>();
        for (Pick pick : picks) {
            int column = pick.observed().field().column();
            if (handled.contains(column) || takenBy.containsKey(pick.candidate().target())) {
                continue;
            }
            takenBy.put(pick.candidate().target(), pick.observed().field().name());
            SuggestionKnowledge.Target target = knowledge.target(pick.candidate().target()).orElseThrow();
            List<String> evidence = new ArrayList<>(pick.candidate().evidence());
            if (pick.rank() > 0) {
                evidence.add("앞 후보는 다른 칸이 먼저 가져 " + (pick.rank() + 1) + "번째 후보를 골랐다");
            }
            out.put(column, new FieldSuggestion(column, pick.observed().field().name(), pick.observed().type(),
                    Disposition.PROMOTE, Optional.of(target.name()), Optional.of(target.type()), target.layer(),
                    target.ocsfPath(), pick.candidate().transform(), "", pick.candidate().confidence(), evidence,
                    pick.candidate().typeMismatch(), false));
            handled.add(column);
        }
    }

    /** 공통 필드는 늘 되고, 카테고리 필드는 모듈 카테고리의 것만, 카테고리 한정 규칙은 그 카테고리에서만 된다. */
    private boolean allowed(Candidate candidate, Optional<String> category) {
        if (!candidate.ruleCategory().isEmpty() && !category.map(candidate.ruleCategory()::equals).orElse(false)) {
            return false;
        }
        SuggestionKnowledge.Target target = knowledge.target(candidate.target()).orElseThrow();
        return "common".equals(target.layer()) || category.map(target.category()::equals).orElse(false);
    }

    private boolean isHeader(Observed o) {
        return rules.headerSearchIndex.contains(o.canonIndex()) || rules.headerNames.contains(o.canonName())
                || "header".equals(o.field().section()) && rules.headerSectionNames.contains(NameTokens.snake(
                        o.field().name().substring(o.field().name().indexOf('.') + 1)));
    }

    // ---- 승격하지 않는 칸 ----

    private FieldSuggestion notPromoted(Observed o, Optional<String> category, Optional<Integer> classUid) {
        FieldInput field = o.field();
        List<String> evidence = new ArrayList<>();
        for (Candidate c : o.candidates()) {
            evidence.add("후보 '" + c.target() + "'는 쓰지 않았다: " + rejectReason(c, category));
        }
        if (isHeader(o)) {
            evidence.add(0, "헤더 칸: 파서가 모듈 선택·장비 식별에 쓴다(공통 필드는 헤더가 채운다)");
            return unmapped(o, Confidence.MEDIUM, evidence, true);
        }
        for (SuggestRules.PathRule rule : rules.pathRules) {
            String hit = rule.names().contains(o.canonName()) ? o.canonName()
                    : !o.canonIndex().isEmpty() && rule.names().contains(o.canonIndex()) ? o.canonIndex() : null;
            if (hit == null) {
                continue;
            }
            Optional<String> failure = checkPath(rule.ocsfPath(), classUid);
            if (failure.isPresent()) {
                evidence.add("경로 규칙 " + hit + " → " + rule.ocsfPath() + "은 쓰지 않았다: " + failure.get());
                continue;
            }
            evidence.add(0, "경로 규칙: " + hit + " → " + rule.ocsfPath()
                    + (classUid.isPresent() ? " (클래스 " + classUid.get() + "에 있음)" : " (클래스를 몰라 전체 클래스로 검사)"));
            return new FieldSuggestion(field.column(), field.name(), o.type(), Disposition.PATH_ONLY, Optional.empty(),
                    Optional.empty(), "", rule.ocsfPath(), "", "", classUid.isPresent() ? Confidence.MEDIUM : Confidence.LOW,
                    evidence, Optional.empty(), false);
        }
        evidence.add(0, "규칙에 맞는 공통·카테고리 필드나 OCSF 경로가 없다 — 뜻을 원천 문서로 확인한다");
        return unmapped(o, Confidence.LOW, evidence, false);
    }

    private String rejectReason(Candidate candidate, Optional<String> category) {
        if (!candidate.ruleCategory().isEmpty() && !category.map(candidate.ruleCategory()::equals).orElse(false)) {
            return "규칙이 " + candidate.ruleCategory() + " 카테고리 전용이다";
        }
        SuggestionKnowledge.Target target = knowledge.target(candidate.target()).orElseThrow();
        if ("category".equals(target.layer()) && !category.map(target.category()::equals).orElse(false)) {
            return target.category() + " 카테고리 필드다";
        }
        return "다른 칸이 먼저 가졌다";
    }

    private FieldSuggestion unmapped(Observed o, Confidence confidence, List<String> evidence, boolean parserHeader) {
        String snake = NameTokens.snake(o.field().name());
        String leaf = snake.isEmpty() ? "field_" + o.field().column() : snake;
        return new FieldSuggestion(o.field().column(), o.field().name(), o.type(), Disposition.UNMAPPED,
                Optional.empty(), Optional.empty(), "", OcsfSchema.UNMAPPED_PREFIX + leaf, "", "", confidence, evidence,
                Optional.empty(), parserHeader);
    }

    /** 경로가 그 클래스(모르면 쓸 수 있는 전체 클래스)에 있는가. 없으면 이유. */
    private Optional<String> checkPath(String path, Optional<Integer> classUid) {
        OcsfSchema ocsf = knowledge.ocsf();
        List<OcsfSchema.OcsfClass> scope = classUid.map(uid -> ocsf.classes().get(uid))
                .map(List::of)
                .orElseGet(ocsf::allUsableClasses);
        try {
            ocsf.checkPath(path, scope, "제안 규칙");
            return Optional.empty();
        } catch (IllegalStateException e) {
            // checkPath는 경로가 없을 때 예외로 알린다. 여기서는 오류가 아니라 "이 클래스에는 그 속성이 없다"는
            // 판단 결과라서 예외를 이유 문장으로 바꿔 근거에 남긴다(삼키지 않는다).
            return Optional.of("OCSF에 없음 — " + e.getMessage());
        }
    }
}
