package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * field_id 할당 대장 ({@code schema/model/field-ids.json}).
 *
 * <p>규칙 (A1 산출물 §2, spec/journal/README.md §2):
 * <ul>
 *   <li>한 번 부여한 번호는 **재사용·변경하지 않는다.** 추가만 한다.</li>
 *   <li>0은 '미지정'이라 쓰지 않는다.</li>
 *   <li>계층마다 번호 블록을 나눠, 뒤에 필드를 추가해도 다른 계층의 번호가 밀리지 않게 한다.</li>
 *   <li>콘텐츠에서 사라진 키는 대장에 {@code retired}로 남긴다. 번호를 다시 쓰면 지난 Journal
 *       세그먼트의 뜻이 바뀐다.</li>
 * </ul>
 *
 * <p>할당은 결정적이다. 같은 콘텐츠로 다시 돌리면 같은 번호가 나온다 — 대장을 커밋하고,
 * 빈 자리는 선언 순서대로만 채운다.
 */
public final class FieldIdLedger {

    /** 장비 고유 필드 번호 블록의 시작. 공통·카테고리 블록(1~9999)과 넉넉히 띄운다. */
    static final int DEVICE_BLOCK_FROM = 100_000;

    /**
     * 모듈 하나가 쓰는 장비 고유 필드 번호 폭. 한 칸마다 번호 둘(원래 이름, {@code raw.} 보존 이름)을
     * 쓰고 원천의 최대 칸 수가 117이므로 1000이면 충분하다. 폭을 고정해 두면 모듈의 칸이 늘어도
     * 다른 모듈의 번호가 밀리지 않는다.
     */
    static final int DEVICE_BLOCK_SIZE = 1_000;

    private final Map<String, Integer> idsByKey = new LinkedHashMap<>();
    private final Map<Integer, String> keysById = new LinkedHashMap<>();
    private final Set<String> retired = new LinkedHashSet<>();
    private final Map<String, Integer> moduleDeviceBlocks = new LinkedHashMap<>();
    private final Map<String, String> typesByKey = new LinkedHashMap<>();
    private final Map<String, String> layersByKey = new LinkedHashMap<>();
    private final Set<String> seenInThisRun = new LinkedHashSet<>();
    private int nextDeviceBlock = DEVICE_BLOCK_FROM;

    private FieldIdLedger() {
    }

    /** 커밋된 대장을 읽는다. 파일이 없으면 빈 대장에서 시작한다(최초 실행). */
    public static FieldIdLedger load(Path ledgerFile) {
        FieldIdLedger ledger = new FieldIdLedger();
        if (!Files.exists(ledgerFile)) {
            return ledger;
        }
        JsonNode root = Content.read(ledgerFile);
        JsonNode blocks = root.path("module_device_blocks");
        blocks.fieldNames().forEachRemaining(moduleKey -> {
            if (Content.isComment(moduleKey)) {
                return;
            }
            int base = blocks.get(moduleKey).asInt();
            ledger.moduleDeviceBlocks.put(moduleKey, base);
            ledger.nextDeviceBlock = Math.max(ledger.nextDeviceBlock, base + DEVICE_BLOCK_SIZE);
        });
        for (JsonNode entry : Content.requireNode(root, "entries", ledgerFile.toString())) {
            String key = Content.requireText(entry, "key", ledgerFile.toString());
            int id = Content.requireNode(entry, "field_id", ledgerFile.toString()).asInt();
            ledger.record(key, id, entry.path("layer").asText(""), entry.path("type").asText(""));
            if (entry.path("retired").asBoolean(false)) {
                ledger.retired.add(key);
            }
        }
        return ledger;
    }

    private void record(String key, int id, String layer, String type) {
        if (id <= 0) {
            throw new IllegalStateException("field_id 0 이하는 쓸 수 없다: 키 '" + key + "' → " + id);
        }
        String owner = keysById.put(id, key);
        if (owner != null && !owner.equals(key)) {
            throw new IllegalStateException("field_id가 겹친다: " + id + " (키 '" + owner + "'와 '" + key + "')");
        }
        idsByKey.put(key, id);
        layersByKey.put(key, layer);
        typesByKey.put(key, type);
    }

    /**
     * 키에 번호를 붙인다. 이미 있으면 그 번호를 그대로 돌려주고, 없으면 블록 안의 다음 빈 번호를 준다.
     *
     * @param blockFrom 블록 시작(포함)
     * @param blockTo   블록 끝(포함)
     * @throws IllegalStateException 블록이 가득 찼거나, 기존 번호가 블록 밖일 때
     */
    public int allocate(String key, String layer, StandardType type, int blockFrom, int blockTo) {
        seenInThisRun.add(key);
        retired.remove(key);
        Integer existing = idsByKey.get(key);
        if (existing != null) {
            if (existing < blockFrom || existing > blockTo) {
                throw new IllegalStateException("대장의 field_id가 블록 밖이다: 키 '" + key + "' → " + existing
                        + ", 블록 [" + blockFrom + ", " + blockTo + "]. 블록 경계를 바꿨다면 번호를 바꾸지 말고 블록을 되돌린다");
            }
            // 타입이 바뀌면 지난 세그먼트의 값과 뜻이 달라진다. 번호를 새로 받아야 한다.
            String recordedType = typesByKey.get(key);
            if (recordedType != null && !recordedType.isEmpty() && !recordedType.equals(type.wireName())) {
                throw new IllegalStateException("field_id " + existing + " ('" + key + "')의 타입이 바뀌었다: "
                        + recordedType + " → " + type.wireName()
                        + ". 같은 번호로 타입을 바꾸지 않는다. 새 필드를 추가한다 (spec/journal/README.md §1.3)");
            }
            layersByKey.put(key, layer);
            typesByKey.put(key, type.wireName());
            return existing;
        }
        for (int candidate = blockFrom; candidate <= blockTo; candidate++) {
            if (!keysById.containsKey(candidate)) {
                record(key, candidate, layer, type.wireName());
                return candidate;
            }
        }
        throw new IllegalStateException("field_id 블록 [" + blockFrom + ", " + blockTo + "]이 가득 찼다: 키 '" + key + "'");
    }

    /** 모듈의 장비 고유 필드 블록 시작 번호. 처음 보는 모듈이면 새 블록을 준다. */
    public int deviceBlockFor(String moduleKey) {
        Integer base = moduleDeviceBlocks.get(moduleKey);
        if (base != null) {
            return base;
        }
        int assigned = nextDeviceBlock;
        nextDeviceBlock += DEVICE_BLOCK_SIZE;
        moduleDeviceBlocks.put(moduleKey, assigned);
        return assigned;
    }

    /** 커밋하는 대장 파일의 내용. 번호 오름차순이라 diff가 읽기 쉽다. */
    public ObjectNode toJson() {
        ObjectNode root = Content.newObject();
        root.put("$comment", "field_id 할당 대장. 생성물이다 — 손으로 고치지 않고 "
                + "'./gradlew :schema:generator:generate'로 다시 만든다. 한 번 부여한 번호는 재사용·변경하지 "
                + "않는다(추가만). 콘텐츠에서 사라진 키는 retired로 남겨 번호를 묶어 둔다. "
                + "0은 '미지정'이라 쓰지 않는다 (spec/journal/record.proto).");
        root.put("version", 1);
        ObjectNode blocks = root.putObject("blocks");
        blocks.put("$comment", "계층별 번호 블록. 블록 경계는 바꾸지 않는다.");
        blocks.put("device_from", DEVICE_BLOCK_FROM);
        blocks.put("device_block_size", DEVICE_BLOCK_SIZE);

        ObjectNode moduleBlocks = root.putObject("module_device_blocks");
        new TreeMap<>(moduleDeviceBlocks).forEach(moduleBlocks::put);

        ArrayNode entries = root.putArray("entries");
        new TreeMap<>(keysById).forEach((id, key) -> {
            ObjectNode entry = entries.addObject();
            entry.put("field_id", id);
            entry.put("key", key);
            entry.put("layer", layersByKey.getOrDefault(key, ""));
            entry.put("type", typesByKey.getOrDefault(key, ""));
            if (retired.contains(key) || !seenInThisRun.contains(key)) {
                entry.put("retired", true);
            }
        });
        return root;
    }

    /** 키 → field_id (이번 실행에서 쓴 것만). */
    public Map<String, Integer> assignedIds() {
        Map<String, Integer> result = new LinkedHashMap<>();
        seenInThisRun.forEach(key -> result.put(key, idsByKey.get(key)));
        return Content.ordered(result);
    }
}
