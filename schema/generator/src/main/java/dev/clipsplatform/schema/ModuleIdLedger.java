package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.SourceSchema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 로그 종류(모듈) 코드 사전 겸 할당 대장 (미결정 J4).
 * {@code schema/dictionaries/module-id.json}을 읽고, 빠진 모듈에 코드를 붙여 다시 쓴다.
 *
 * <p>규칙:
 * <ul>
 *   <li>원천 logId가 숫자면 **그 숫자를 그대로** module_id로 쓴다. 장비·사람·기존 시스템이 쓰는 번호다.</li>
 *   <li>원천 logId가 숫자가 아니거나 비어 있으면({@code event}, {@code AGENT_STATUS} 등 29개)
 *       {@value #ASSIGNED_BLOCK_FROM} 이상의 블록에서 코드를 **부여**한다.</li>
 *   <li>한 번 부여한 코드는 재사용·변경하지 않는다. 추가만 한다. 그래서 대장을 파일로 커밋한다.</li>
 *   <li>원천에서 사라진 모듈은 지우지 않고 {@code retired: true}로 남긴다(A8: 지원하지 않는 장비의 모듈을
 *       지웠다). 그 코드는 계속 묶여 있어서, 같은 숫자 logId를 가진 새 모듈이 오면 겹침으로 실패한다.
 *       field_id 대장의 retired와 같은 규칙이다.</li>
 *   <li>0은 '미지정'이라 쓰지 않는다 (spec/journal/record.proto).</li>
 * </ul>
 *
 * <p>부여 순서는 모듈 키의 사전순이다. 대장이 비어 있는 상태에서 두 번 돌려도 같은 값이 나온다.
 */
public final class ModuleIdLedger {

    /** 장비 원본 logId와 겹치지 않게 띄워 둔 블록의 시작. 원천의 숫자 logId 최대값은 9010이다. */
    static final int ASSIGNED_BLOCK_FROM = 1_000_000;

    /**
     * 대장 파일의 {@code version}. 표시용 사전 {@code module_id}의 버전이기도 하다 (작업 A3).
     * 모듈이 늘어도 자동으로 오르지 않는다 — 화면 캐시는 schema_version과 함께 본다(A3 결과 절).
     */
    static final int VERSION = 1;

    private final Map<String, Integer> moduleIds;
    private final Map<String, RetiredModule> retired;
    private final boolean changed;

    private ModuleIdLedger(Map<String, Integer> moduleIds, Map<String, RetiredModule> retired, boolean changed) {
        // 순서를 지키는 불변 Map이다. Map.copyOf는 반복 순서를 보장하지 않고
        // JVM 실행마다 섞어서 생성물 순서가 흔들린다(결정성이 깨진다).
        this.moduleIds = Collections.unmodifiableMap(new LinkedHashMap<>(moduleIds));
        this.retired = Collections.unmodifiableMap(new LinkedHashMap<>(retired));
        this.changed = changed;
    }

    /**
     * 원천에서 사라졌지만 코드를 묶어 둔 모듈. 대장에 적혀 있던 값을 그대로 지닌다(원천에는 더 없다).
     */
    public record RetiredModule(int moduleId, String sourceLogId, String device, String logName) {
    }

    /**
     * 대장을 읽고 원천의 모든 모듈에 코드가 있게 채운다. 파일에 쓰지는 않는다.
     *
     * @throws IllegalStateException 이미 부여한 코드가 원천과 어긋나거나 코드가 겹칠 때
     */
    public static ModuleIdLedger loadAndFill(Path ledgerFile, SourceSchema source) {
        Map<String, Integer> existing = new LinkedHashMap<>();
        Map<String, RetiredModule> recordedEntries = new LinkedHashMap<>();
        Set<String> recordedRetired = new HashSet<>();
        if (Files.exists(ledgerFile)) {
            String where = ledgerFile.toString();
            JsonNode root = Content.read(ledgerFile);
            for (JsonNode entry : Content.requireNode(root, "modules", where)) {
                String moduleKey = Content.requireText(entry, "module", where);
                int code = Content.requireNode(entry, "module_id", where).asInt();
                existing.put(moduleKey, code);
                recordedEntries.put(moduleKey, new RetiredModule(code, entry.path("source_log_id").asText(""),
                        entry.path("device").asText(""), entry.path("log_name").asText("")));
                if (entry.path("retired").asBoolean(false)) {
                    recordedRetired.add(moduleKey);
                }
            }
        }

        Map<String, Integer> result = new LinkedHashMap<>();
        Map<Integer, String> usedCodes = new LinkedHashMap<>();
        boolean changed = false;

        // 원천에서 사라진 모듈의 코드를 먼저 묶는다. 그래야 같은 번호의 새 모듈이 겹침으로 실패한다.
        Map<String, RetiredModule> retired = new TreeMap<>();
        for (Map.Entry<String, RetiredModule> recorded : recordedEntries.entrySet()) {
            if (source.modules().containsKey(recorded.getKey())) {
                continue;
            }
            String owner = usedCodes.put(recorded.getValue().moduleId(), recorded.getKey());
            if (owner != null) {
                throw new IllegalStateException("module-id 대장에서 코드가 겹친다: " + recorded.getValue().moduleId()
                        + " (모듈 '" + owner + "'와 '" + recorded.getKey() + "')");
            }
            retired.put(recorded.getKey(), recorded.getValue());
            changed |= !recordedRetired.contains(recorded.getKey());
        }
        // 폐기됐던 모듈이 원천에 다시 나타나면 같은 코드로 되살린다(아래에서 기존 코드를 그대로 쓴다).
        for (String moduleKey : recordedRetired) {
            changed |= source.modules().containsKey(moduleKey);
        }

        // 숫자 logId는 그대로 쓴다. 대장에 다른 값이 적혀 있으면 원천과 어긋난 것이므로 실패시킨다.
        for (SourceSchema.SourceModule module : new TreeMap<>(source.modules()).values()) {
            Integer numeric = numericLogId(module);
            if (numeric == null) {
                continue;
            }
            Integer recorded = existing.get(module.key());
            if (recorded != null && !recorded.equals(numeric)) {
                throw new IllegalStateException("module-id 대장이 원천과 어긋난다: 모듈 '" + module.key()
                        + "'의 logId는 " + numeric + "인데 대장에는 " + recorded + "로 적혀 있다");
            }
            changed |= recorded == null;
            put(result, usedCodes, module.key(), numeric);
        }

        // 숫자가 아닌 logId는 부여한 코드를 쓴다. 이미 있던 코드를 먼저 되살린 뒤 빈 자리를 채운다.
        List<String> needAssignment = new ArrayList<>();
        for (SourceSchema.SourceModule module : new TreeMap<>(source.modules()).values()) {
            if (numericLogId(module) != null) {
                continue;
            }
            Integer recorded = existing.get(module.key());
            if (recorded == null) {
                needAssignment.add(module.key());
            } else {
                if (recorded < ASSIGNED_BLOCK_FROM) {
                    throw new IllegalStateException("부여 블록 밖의 코드가 대장에 있다: 모듈 '" + module.key()
                            + "' → " + recorded + " (블록은 " + ASSIGNED_BLOCK_FROM + " 이상)");
                }
                put(result, usedCodes, module.key(), recorded);
            }
        }

        // 폐기 코드도 usedCodes에 있으므로 부여 블록의 다음 번호는 폐기 코드보다 뒤다(재사용 금지).
        int next = usedCodes.keySet().stream()
                .filter(code -> code >= ASSIGNED_BLOCK_FROM)
                .mapToInt(Integer::intValue)
                .max()
                .orElse(ASSIGNED_BLOCK_FROM - 1) + 1;
        for (String moduleKey : needAssignment) {
            put(result, usedCodes, moduleKey, next++);
            changed = true;
        }

        // 결정적인 출력을 위해 코드 순으로 정렬해 둔다.
        Map<String, Integer> sorted = new LinkedHashMap<>();
        result.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return new ModuleIdLedger(Content.ordered(sorted), retired,
                changed || sorted.size() + retired.size() != existing.size());
    }

    private static void put(Map<String, Integer> result, Map<Integer, String> usedCodes, String moduleKey, int code) {
        String owner = usedCodes.put(code, moduleKey);
        if (owner != null) {
            throw new IllegalStateException("module_id가 겹친다: " + code + " (모듈 '" + owner + "'와 '" + moduleKey + "')");
        }
        result.put(moduleKey, code);
    }

    private static Integer numericLogId(SourceSchema.SourceModule module) {
        String logId = module.logId();
        if (logId.isEmpty()) {
            return null;
        }
        for (int i = 0; i < logId.length(); i++) {
            if (logId.charAt(i) < '0' || logId.charAt(i) > '9') {
                return null;
            }
        }
        try {
            int value = Integer.parseInt(logId);
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            // 32비트를 넘는 숫자 문자열은 module_id(uint32)로 쓸 수 없으므로 코드를 부여한다.
            return null;
        }
    }

    /** 원천에서 사라져 코드만 묶어 둔 모듈. 모듈 키 사전순. */
    public Map<String, RetiredModule> retired() {
        return retired;
    }

    /** 모듈 키 → module_id (원천에 있는 모듈만). 코드 오름차순이다. */
    public Map<String, Integer> moduleIds() {
        return moduleIds;
    }

    public int moduleId(String moduleKey) {
        Integer code = moduleIds.get(moduleKey);
        if (code == null) {
            throw new IllegalStateException("module-id 대장에 모듈 '" + moduleKey + "'가 없다");
        }
        return code;
    }

    /** 읽은 대장에 없던 모듈이 있었는가. 최신성 검사가 이 값을 쓴다. */
    public boolean changed() {
        return changed;
    }

    /** 커밋하는 대장 파일의 내용. */
    public ObjectNode toJson(SourceSchema source) {
        ObjectNode root = Content.newObject();
        root.put("$comment", "로그 종류(모듈) 코드 사전 겸 할당 대장 (미결정 J4). 생성물이다 — 손으로 고치지 않고 "
                + "'./gradlew :schema:generator:generate'로 다시 만든다. 원천 logId가 숫자면 그 숫자를 쓰고, "
                + "숫자가 아니면 " + ASSIGNED_BLOCK_FROM + " 이상의 블록에서 코드를 부여한다. 한 번 부여한 코드는 "
                + "재사용·변경하지 않는다. 원천에서 사라진 모듈은 retired로 남겨 코드를 묶어 둔다. "
                + "0은 '미지정'이라 쓰지 않는다 (spec/journal/record.proto).");
        root.put("version", VERSION);
        root.put("assigned_block_from", ASSIGNED_BLOCK_FROM);
        // 활성·폐기 모듈을 함께 코드 순으로 적는다. 폐기 모듈은 대장에 적혀 있던 값을 그대로 둔다.
        Map<Integer, ObjectNode> rows = new TreeMap<>();
        moduleIds.forEach((moduleKey, code) -> {
            SourceSchema.SourceModule module = source.module(moduleKey);
            rows.put(code, entry(code, moduleKey, module.logId(), module.device(), module.logName(), false));
        });
        retired.forEach((moduleKey, module) -> rows.put(module.moduleId(), entry(module.moduleId(), moduleKey,
                module.sourceLogId(), module.device(), module.logName(), true)));
        ArrayNode modules = root.putArray("modules");
        rows.values().forEach(modules::add);
        return root;
    }

    private static ObjectNode entry(int code, String moduleKey, String sourceLogId, String device, String logName,
                                    boolean retired) {
        ObjectNode entry = Content.newObject();
        entry.put("module_id", code);
        entry.put("module", moduleKey);
        entry.put("source_log_id", sourceLogId);
        entry.put("assigned", code >= ASSIGNED_BLOCK_FROM);
        entry.put("device", device);
        entry.put("log_name", logName);
        if (retired) {
            entry.put("retired", true);
        }
        return entry;
    }
}
