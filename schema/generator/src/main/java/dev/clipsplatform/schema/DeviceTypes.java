package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 장비 종류 코드 사전 (미결정 J4, A8). {@code schema/dictionaries/device-type.json}을 읽는다.
 * JournalRecord.device_type에 들어가는 값이며 0은 쓰지 않는다 (spec/journal/record.proto).
 *
 * <p>코드는 재사용하지 않는다. 지운 장비의 코드는 {@code retired_codes}에 이유와 함께 남긴다.
 * 이 클래스가 "1부터 가장 큰 코드까지 모든 코드가 {@code device_types}와 {@code retired_codes}를
 * 합친 곳에 정확히 한 번 있다"를 검사한다. 그래서 폐기 기록을 지우면(빈 자리가 생긴다) 또는 폐기
 * 코드를 다시 쓰면(두 번 나온다) 생성이 실패한다. 새 코드는 끝에만 붙일 수 있다.
 */
public final class DeviceTypes {

    /**
     * 장비 유형 이름(ID)의 모양. spec/openapi/data-query.yaml {@code DeviceTypeDefinition}과 같다
     * (사용자 결정 2026-12-06, A9): 대문자·숫자·{@code _}·{@code -}, 글자로 시작하고 글자·숫자로 끝나며
     * 구분자가 이어지지 않는다. 길이는 {@link #MIN_NAME_LENGTH}~{@link #MAX_NAME_LENGTH}로 따로 본다.
     * 파서 선택 키·프리셋 키·리스너 설정에 그대로 쓰이므로 공백·점·슬래시 같은 글자는 받지 않는다.
     */
    static final Pattern NAME_PATTERN = Pattern.compile("^[A-Z][A-Z0-9]*(?:[-_][A-Z0-9]+)*$");

    /** 이름 길이 하한. 한 글자 이름은 뜻을 알 수 없다. */
    static final int MIN_NAME_LENGTH = 2;

    /** 이름 길이 상한. 화면 칩·설정 키에 그대로 들어간다. */
    static final int MAX_NAME_LENGTH = 32;

    /** 미분류 로그 묶음의 이름(spec DeviceTypePresence). 사전 항목 이름으로 쓸 수 없다. */
    static final String RESERVED_OTHER = "OTHER";

    /** 화면 이름 상한(글자 수, spec DeviceTypeDefinition). */
    static final int MAX_DISPLAY_NAME = 32;

    /** 내장 코드의 상한. 1000부터는 사용자 정의 장비 유형 몫이다(spec DeviceTypeDefinition). */
    static final int MAX_BUILTIN_CODE = 999;

    private final int version;
    private final List<DeviceType> deviceTypes;
    private final List<RetiredCode> retiredCodes;

    private DeviceTypes(int version, List<DeviceType> deviceTypes, List<RetiredCode> retiredCodes) {
        this.version = version;
        this.deviceTypes = List.copyOf(deviceTypes);
        this.retiredCodes = List.copyOf(retiredCodes);
    }

    /**
     * 사전을 읽고 검사한다.
     *
     * @throws IllegalStateException 코드·이름 규칙을 어기거나 폐기 코드 규칙(위 클래스 설명)을 어길 때
     */
    public static DeviceTypes load(Path deviceTypeJson) {
        String where = deviceTypeJson.toString();
        JsonNode root = Content.read(deviceTypeJson);
        List<DeviceType> loaded = new ArrayList<>();
        // 유일성 키(uniquenessKey) → 이름. MAIL-GW와 MAIL_GW는 같은 이름으로 본다.
        Map<String, String> names = new HashMap<>();
        // 코드 → 어디서 나왔는지. 활성·폐기를 합쳐 한 번씩만 나와야 한다.
        TreeMap<Integer, String> owners = new TreeMap<>();
        for (JsonNode node : Content.requireNode(root, "device_types", where)) {
            int code = requireCode(node, where);
            String name = Content.requireText(node, "name", where);
            checkName(name, where);
            String clash = names.putIfAbsent(uniquenessKey(name), name);
            if (clash != null) {
                throw new IllegalStateException(where + ": device_type 이름 '" + name + "'이 '" + clash
                        + "'와 겹친다(대소문자와 - _ 차이는 같은 이름으로 본다): " + node);
            }
            claim(owners, code, "device_types '" + name + "'", where);
            String displayName = Content.requireText(node, "display_name", where);
            if (displayName.isBlank() || displayName.codePointCount(0, displayName.length()) > MAX_DISPLAY_NAME) {
                throw new IllegalStateException(where + " / " + name + ": display_name은 1~" + MAX_DISPLAY_NAME
                        + "자다: '" + displayName + "'");
            }
            // sort_order는 화면 정렬 순서다(docs/ui/search.md §4.2 G6). 빠뜨리면 칩 순서가 조용히
            // 코드 순서로 바뀌므로 필수로 둔다.
            JsonNode sortOrder = Content.requireNode(node, "sort_order", where + " / " + name);
            if (!sortOrder.canConvertToInt()) {
                throw new IllegalStateException(where + " / " + name + ": sort_order는 정수다: " + sortOrder);
            }
            loaded.add(new DeviceType(code, name, displayName, sortOrder.asInt()));
        }

        List<RetiredCode> retired = new ArrayList<>();
        for (JsonNode node : root.path("retired_codes")) {
            int code = requireCode(node, where);
            String formerName = Content.requireText(node, "name", where);
            String reason = Content.requireText(node, "reason", where);
            if (reason.isBlank()) {
                throw new IllegalStateException(where + ": 폐기 코드 " + code + "에 reason이 비었다");
            }
            claim(owners, code, "retired_codes '" + formerName + "'", where);
            retired.add(new RetiredCode(code, formerName, reason));
        }

        // 빈 자리가 없어야 한다: 폐기 기록을 지우면 그 코드가 다시 '안 쓴 코드'처럼 보여 재사용될 수 있다.
        int maxCode = owners.isEmpty() ? 0 : owners.lastKey();
        for (int code = 1; code <= maxCode; code++) {
            if (!owners.containsKey(code)) {
                throw new IllegalStateException(where + ": device_type 코드 " + code + "가 device_types에도 "
                        + "retired_codes에도 없다. 지운 코드는 retired_codes에 이유와 함께 남긴다(재사용 금지)");
            }
        }

        JsonNode version = Content.requireNode(root, "version", where);
        if (!version.canConvertToInt() || version.asInt() < 0) {
            throw new IllegalStateException(where + ": version은 0 이상의 정수다: " + version);
        }
        return new DeviceTypes(version.asInt(), loaded, retired);
    }

    private static int requireCode(JsonNode node, String where) {
        JsonNode codeNode = Content.requireNode(node, "code", where);
        if (!codeNode.canConvertToInt()) {
            throw new IllegalStateException(where + ": device_type 코드는 정수다: " + node);
        }
        int code = codeNode.asInt();
        if (code <= 0) {
            throw new IllegalStateException("device_type 코드 0은 '미지정'이라 쓸 수 없다: " + node);
        }
        if (code > MAX_BUILTIN_CODE) {
            throw new IllegalStateException(where + ": 내장 device_type 코드는 1~" + MAX_BUILTIN_CODE
                    + "다(1000부터는 사용자 정의 몫): " + node);
        }
        return code;
    }

    /**
     * 사용자가 적은 이름을 저장 모양(대문자)으로 바꾼다. 앞뒤 공백을 떼고 영문 소문자만 대문자로 올린다
     * — 로케일에 따라 다른 글자로 바뀌지 않게 {@link Locale#ROOT}를 쓴다(터키어 i 문제).
     * 결과가 규칙에 맞는지는 {@link #isValidName}으로 따로 본다.
     */
    public static String normalizeName(String input) {
        return input.strip().toUpperCase(Locale.ROOT);
    }

    /** 저장 모양의 이름이 규칙(모양·길이)에 맞는가. {@code OTHER} 예약 여부는 보지 않는다. */
    public static boolean isValidName(String name) {
        return name.length() >= MIN_NAME_LENGTH && name.length() <= MAX_NAME_LENGTH
                && NAME_PATTERN.matcher(name).matches();
    }

    /**
     * 유일성 비교 키. 대소문자를 무시하고 {@code -}와 {@code _}를 같은 글자로 본다 — 화면에서 MAIL-GW와
     * MAIL_GW를 따로 두면 사람이 구별하지 못한다.
     */
    public static String uniquenessKey(String name) {
        return normalizeName(name).replace('-', '_');
    }

    private static void checkName(String name, String where) {
        if (!isValidName(name)) {
            throw new IllegalStateException(where + ": device_type 이름 '" + name + "'이 규칙 "
                    + NAME_PATTERN.pattern() + " (" + MIN_NAME_LENGTH + "~" + MAX_NAME_LENGTH
                    + "자, 대문자로 저장)에 맞지 않는다");
        }
        if (RESERVED_OTHER.equals(uniquenessKey(name))) {
            throw new IllegalStateException(where + ": device_type 이름 OTHER는 미분류 묶음 예약어다");
        }
    }

    private static void claim(Map<Integer, String> owners, int code, String owner, String where) {
        String previous = owners.putIfAbsent(code, owner);
        if (previous != null) {
            throw new IllegalStateException(where + ": device_type 코드 " + code + "가 두 번 나온다 ("
                    + previous + ", " + owner + "). 폐기 코드는 다시 쓰지 않는다");
        }
    }

    /** 사전 버전. 내용이 바뀔 때마다 사람이 올린다. 표시용 사전의 {@code version}이 된다. */
    public int version() {
        return version;
    }

    public List<DeviceType> all() {
        return deviceTypes;
    }

    /** 폐기한 코드. 코드 오름차순이 아니라 사전에 적힌 순서다. */
    public List<RetiredCode> retired() {
        return retiredCodes;
    }

    /** 파서 정의가 가리키는 장비 종류 이름이 사전에 있는지 확인한다. */
    public boolean hasName(String name) {
        return deviceTypes.stream().anyMatch(d -> d.name().equals(name));
    }

    public Optional<DeviceType> byName(String name) {
        return deviceTypes.stream().filter(d -> d.name().equals(name)).findFirst();
    }

    /**
     * 원천 log-schema.json의 {@code device} 표기를 장비 유형 코드들로 바꾼다.
     *
     * <p>원천은 한 칸에 장비 유형을 쉼표로 여럿 적을 수 있다. 조각마다 공백을 {@code _}로 바꾸고
     * 대문자로 올려 {@code name}과 맞춘다. A8부터 원천의 {@code device}는 이 사전의 {@code name}이다
     * (제품 표기 'XTG, NGFW C'는 NGFW로 바꿨다).
     *
     * @return 코드 오름차순, 중복 없음
     * @throws IllegalStateException 사전에 없는 이름이 있을 때. 범위 트리에서 모듈이 조용히 빠지지 않게 한다
     */
    public List<Integer> codesForSourceDevice(String sourceDevice, String where) {
        Set<Integer> codes = new java.util.TreeSet<>();
        for (String piece : sourceDevice.split(",", -1)) {
            String deviceName = normalizeName(piece).replace(' ', '_');
            if (deviceName.isEmpty()) {
                throw new IllegalStateException(where + ": 원천 device 표기에 빈 조각이 있다: '" + sourceDevice + "'");
            }
            DeviceType type = byName(deviceName).orElseThrow(() -> new IllegalStateException(where
                    + ": 원천 device 표기의 '" + piece.trim() + "'이 dictionaries/device-type.json에 없다"));
            codes.add(type.code());
        }
        return List.copyOf(codes);
    }

    /**
     * @param sortOrder 화면 정렬 순서(작을수록 앞). 코드와 달리 바꿔도 저장된 값에 영향이 없다
     */
    public record DeviceType(int code, String name, String displayName, int sortOrder) {
    }

    /**
     * 폐기한 코드. 다시 쓰지 않는다.
     *
     * @param formerName 폐기 전 이름. 다른 코드가 같은 이름을 이어받았을 수 있다(6 IPS → 5 IPS)
     */
    public record RetiredCode(int code, String formerName, String reason) {
    }
}
