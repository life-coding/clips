package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.clipsplatform.data.journal.MinimalProtoParser.ProtoField;
import dev.clipsplatform.data.journal.MinimalProtoParser.ProtoFile;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JournalRecordDecoder}의 필드 번호 상수를 {@code spec/journal/record.proto}와 직접 대조한다 (C2).
 *
 * <p><b>왜 필요한가:</b> Java reader는 생성 코드 대신 손으로 쓴 디코더를 쓴다(C1). 언어 호환
 * 테스트({@link GoWrittenSegmentCompatibilityTest})는 커밋된 픽스처를 읽으므로, proto의 번호가
 * 바뀌면 Go writer는 따라가도 픽스처와 이 디코더는 그대로여서 <b>테스트가 통과한 채로 Go와 Java가
 * 어긋난다.</b> 이 테스트는 픽스처를 거치지 않고 proto 원본을 읽어 그 틈을 막는다.
 *
 * <p>보는 것:
 * <ul>
 *   <li><b>양방향 번호:</b> proto에 있는데 디코더에 상수가 없는 필드, 디코더에 있는데 proto에 없는
 *       이름이나 다른 번호. 둘 다 실패다.
 *   <li><b>와이어 타입:</b> proto 선언에서 유도한 와이어 타입으로 값을 실제로 인코딩해 디코더에
 *       넣고, 값이 뷰에 들어오는지 본다. 디코더는 와이어 타입이 다르면 조용히 건너뛰므로
 *       (추가 호환, {@code JournalRecordDecoder#readVarintField}) 번호만 같고 타입이 바뀌면
 *       값이 사라진다. 그것을 여기서 잡는다.
 * </ul>
 *
 * <p>디코더 상수의 이름 규칙: {@code RECORD_} = {@code JournalRecord}, {@code FIELD_} = {@code Field},
 * {@code LIST_} = {@code StringList}와 {@code Int64List}(둘이 같은 번호를 쓴다), 뒤는 proto 필드
 * 이름의 대문자다.
 */
class RecordProtoFieldNumberTest {

    /**
     * 디코더가 <b>일부러</b> 읽지 않는 proto 필드와 그 이유. {@code "메시지.필드" → 이유}.
     *
     * <p>여기에 넣으려면 이유를 적는다. 이유 없이 넣으면 이 테스트가 막으려는 "조용한 누락"을
     * 손으로 허용하는 것이다.
     */
    private static final Map<String, String> INTENTIONALLY_UNREAD = Map.of(
            // S7 spec PR은 계약만 더한다. 디코더·뷰 반영은 C 흐름 몫이고, 그때 이 두 줄을 지운다.
            // 읽지 않아도 안전하다: 펼친 레코드의 원문 연결 정보일 뿐 기존 칸의 뜻은 그대로다(expand.md §4.4 X3).
            "JournalRecord.expand_index", "S7 펼치기 묶음 필드(spec/journal/expand.md). 디코더 반영 전 — C 흐름",
            "JournalRecord.expand_count", "S7 펼치기 묶음 필드(spec/journal/expand.md). 디코더 반영 전 — C 흐름");

    /** 디코더 상수 접두어 → 그 상수가 가리키는 proto 메시지들. */
    private static final Map<String, List<String>> PREFIX_TO_MESSAGES = Map.of(
            "RECORD_", List.of("JournalRecord"),
            "FIELD_", List.of("Field"),
            "LIST_", List.of("StringList", "Int64List"));

    /**
     * proto 필드마다 "디코더가 그 값을 뷰에 넣었는가"를 보는 검사.
     *
     * <p>넣는 값은 {@link #payload}가 정한다: 값 1(varint, sint면 zigzag), fixed64 = 1.0,
     * 길이 구분 = 메시지면 빈 메시지, 아니면 {@code 01 01 01 01}. 키 집합도 proto와 양방향으로
     * 대조한다.
     */
    private static final Map<String, Predicate<JournalRecordView>> PROBES = Map.ofEntries(
            Map.entry("JournalRecord.event_time_us", v -> v.eventTimeUs() == 1),
            Map.entry("JournalRecord.recv_time_us", v -> v.recvTimeUs() == 1),
            Map.entry("JournalRecord.tenant_id", v -> v.tenantId() == 1),
            Map.entry("JournalRecord.site_id", v -> v.siteId() == 1),
            Map.entry("JournalRecord.device_id", v -> v.deviceId() == 1),
            Map.entry("JournalRecord.device_type", v -> v.deviceType() == 1),
            Map.entry("JournalRecord.module_id", v -> v.moduleId() == 1),
            Map.entry("JournalRecord.schema_version", v -> v.schemaVersion() == 1),
            Map.entry("JournalRecord.flags", v -> v.flags() == 1),
            Map.entry("JournalRecord.raw", v -> v.rawLength() == 4),
            Map.entry("JournalRecord.fields", v -> v.fieldCount() == 1),
            Map.entry("Field.field_id", v -> v.field(0).fieldId() == 1),
            Map.entry("Field.str", v -> kind(v) == FieldView.Kind.STR),
            Map.entry("Field.i64",
                    v -> kind(v) == FieldView.Kind.I64 && v.field(0).longValue() == 1),
            Map.entry("Field.f64",
                    v -> kind(v) == FieldView.Kind.F64 && v.field(0).doubleValue() == 1.0),
            Map.entry("Field.b", v -> kind(v) == FieldView.Kind.BOOL),
            Map.entry("Field.ip", v -> kind(v) == FieldView.Kind.IP),
            Map.entry("Field.ts_us",
                    v -> kind(v) == FieldView.Kind.TS_US && v.field(0).longValue() == 1),
            Map.entry("Field.str_list", v -> kind(v) == FieldView.Kind.STR_LIST),
            Map.entry("Field.i64_list", v -> kind(v) == FieldView.Kind.I64_LIST),
            Map.entry("StringList.values", v -> v.field(0).stringListSize() == 1),
            // packed: 01 01 01 01은 varint 1 네 개다.
            Map.entry("Int64List.values", v -> v.field(0).int64ListSize() == 4));

    private static ProtoFile proto;

    @BeforeAll
    static void readProto() throws IOException {
        String specDir = System.getProperty("clips.specDir");
        if (specDir == null || specDir.isEmpty()) {
            throw new IllegalStateException(
                    "시스템 속성 'clips.specDir'이 없다. journal/java/build.gradle.kts의 test 설정을 본다");
        }
        Path file = Path.of(specDir, "journal", "record.proto");
        proto = MinimalProtoParser.parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("디코더 상수와 record.proto의 필드 이름·번호가 양방향으로 같다")
    void decoderConstantsMatchProto() throws IllegalAccessException {
        Map<String, Integer> decoder = decoderConstants();
        Map<String, Integer> fromProto = new TreeMap<>();
        proto.messages().forEach((message, fields) ->
                fields.values().forEach(f -> fromProto.put(message + "." + f.name(), f.number())));

        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, Integer> e : fromProto.entrySet()) {
            String name = e.getKey();
            Integer number = decoder.get(name);
            if (INTENTIONALLY_UNREAD.containsKey(name)) {
                if (number != null) {
                    problems.add(name + ": 읽지 않는 목록에 있는데 디코더에 상수가 있다");
                }
                continue;
            }
            if (number == null) {
                problems.add(name + " = " + e.getValue() + ": proto에 있는데 디코더에 상수가 없다");
            } else if (!number.equals(e.getValue())) {
                problems.add(name + ": proto는 " + e.getValue() + ", 디코더는 " + number);
            }
        }
        for (Map.Entry<String, Integer> e : decoder.entrySet()) {
            if (!fromProto.containsKey(e.getKey())) {
                problems.add(e.getKey() + " = " + e.getValue() + ": 디코더에 있는데 proto에 없다");
            }
        }
        for (String name : INTENTIONALLY_UNREAD.keySet()) {
            if (!fromProto.containsKey(name)) {
                problems.add(name + ": 읽지 않는 목록에 있는데 proto에 없다");
            }
        }
        if (!problems.isEmpty()) {
            fail("record.proto와 JournalRecordDecoder가 어긋난다:\n  " + String.join("\n  ", problems));
        }
    }

    @Test
    @DisplayName("proto 선언의 와이어 타입으로 인코딩한 값을 디코더가 실제로 읽는다")
    void decoderReadsEveryFieldWithProtoWireType() throws JournalFormatException {
        Map<String, ProtoField> fields = new TreeMap<>();
        proto.messages().forEach((message, fs) ->
                fs.values().forEach(f -> fields.put(message + "." + f.name(), f)));

        TreeSet<String> want = new TreeSet<>(fields.keySet());
        want.removeAll(INTENTIONALLY_UNREAD.keySet());
        assertEquals(want, new TreeSet<>(PROBES.keySet()),
                "PROBES는 디코더가 읽는 proto 필드 전부를 하나씩 가져야 한다");

        JournalRecordDecoder decoder = new JournalRecordDecoder();
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, ProtoField> e : fields.entrySet()) {
            String name = e.getKey();
            if (INTENTIONALLY_UNREAD.containsKey(name)) {
                continue;
            }
            ProtoField field = e.getValue();
            int wireType = proto.wireType(field);
            byte[] record = wrap(name.substring(0, name.indexOf('.')),
                    tagged(field.number(), wireType, payload(field, wireType)));
            JournalRecordView view = new JournalRecordView();
            decoder.decode(record, 0, record.length, view);
            if (!PROBES.get(name).test(view)) {
                problems.add(name + " (" + field.type() + ", 와이어 타입 " + wireType
                        + "): 디코더가 값을 읽지 않았다");
            }
        }
        if (!problems.isEmpty()) {
            fail("proto 선언대로 인코딩한 값을 디코더가 읽지 못했다(번호 또는 와이어 타입이 다르다):\n  "
                    + String.join("\n  ", problems));
        }
    }

    @Test
    @DisplayName("최소 파서는 모르는 구문을 조용히 넘기지 않는다")
    void parserRejectsUnsupportedSyntax() {
        String[] unsupported = {
            "syntax = \"proto3\"; import \"x.proto\";",
            "syntax = \"proto3\"; message M { map<string, int64> m = 1; }",
            "syntax = \"proto3\"; message M { reserved 2; }",
            "syntax = \"proto3\"; message M { repeated int64 v = 1 [packed = false]; }",
            "syntax = \"proto3\"; message M { message N {} }",
            "syntax = \"proto3\"; message M { optional int64 v = 1; }",
            "syntax = \"proto3\"; message M { Unknown v = 1; }",
            "syntax = \"proto3\"; message M { int64 a = 1; int64 b = 1; }",
            "syntax = \"proto2\";",
        };
        for (String source : unsupported) {
            assertThrows(IllegalArgumentException.class, () -> {
                ProtoFile parsed = MinimalProtoParser.parse(source);
                // 타입 이름은 와이어 타입을 물을 때 푼다. 모르는 타입도 거기서 실패해야 한다.
                parsed.messages().values().forEach(fs -> fs.values().forEach(parsed::wireType));
            }, () -> "거절해야 한다: " + source);
        }
    }

    @Test
    @DisplayName("최소 파서가 record.proto의 메시지를 빠짐없이 읽었다")
    void parserSeesAllMessages() {
        // 접두어 표가 다루지 않는 메시지가 생기면 디코더도 그 메시지를 모른다는 뜻이다.
        TreeSet<String> mapped = new TreeSet<>();
        PREFIX_TO_MESSAGES.values().forEach(mapped::addAll);
        assertEquals(mapped, new TreeSet<>(proto.messages().keySet()));
        assertTrue(proto.enums().contains("Flag"), "열거 Flag도 읽어야 한다");
    }

    // --- 도우미 --------------------------------------------------------------

    /** 디코더의 필드 번호 상수를 {@code "메시지.필드" → 번호}로 모은다. */
    private static Map<String, Integer> decoderConstants() throws IllegalAccessException {
        Map<String, Integer> out = new TreeMap<>();
        for (Field f : JournalRecordDecoder.class.getDeclaredFields()) {
            int mod = f.getModifiers();
            if (!Modifier.isStatic(mod) || !Modifier.isFinal(mod) || f.getType() != int.class) {
                continue;
            }
            String prefix = PREFIX_TO_MESSAGES.keySet().stream()
                    .filter(p -> f.getName().startsWith(p))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(
                            "이름 규칙(RECORD_/FIELD_/LIST_)을 따르지 않는 int 상수: " + f.getName()));
            String fieldName = f.getName().substring(prefix.length()).toLowerCase(Locale.ROOT);
            for (String message : PREFIX_TO_MESSAGES.get(prefix)) {
                out.put(message + "." + fieldName, f.getInt(null));
            }
        }
        return out;
    }

    private static FieldView.Kind kind(JournalRecordView v) {
        return v.field(0).kind();
    }

    private static byte[] payload(ProtoField field, int wireType) {
        return switch (wireType) {
            // sint는 zigzag라 값 1이 바이트 2다. 디코더는 zigzag를 풀지 않으므로 int64가 sint64로
            // 바뀌면(와이어 타입은 같아도) 프로브가 1이 아닌 2를 보고 실패한다.
            case MinimalProtoParser.VARINT ->
                    field.type().startsWith("sint") ? new byte[] {2} : new byte[] {1};
            case MinimalProtoParser.FIXED64 -> le(Double.doubleToLongBits(1.0), 8);
            case MinimalProtoParser.FIXED32 -> le(Float.floatToIntBits(1.0f), 4);
            case MinimalProtoParser.LENGTH_DELIMITED ->
                    proto.isMessage(field) ? new byte[0] : new byte[] {1, 1, 1, 1};
            default -> throw new AssertionError("와이어 타입 " + wireType);
        };
    }

    /**
     * {@code message} 안의 필드 바이트를 {@code JournalRecord} 한 건이 되도록 감싼다.
     * 감싸는 필드 번호도 proto에서 찾는다(디코더 상수를 쓰면 대조가 되지 않는다).
     */
    private static byte[] wrap(String message, byte[] inner) {
        return switch (message) {
            case "JournalRecord" -> inner;
            case "Field" -> tagged(fieldOfType("JournalRecord", "Field"),
                    MinimalProtoParser.LENGTH_DELIMITED, inner);
            case "StringList", "Int64List" -> wrap("Field", tagged(
                    fieldOfType("Field", message), MinimalProtoParser.LENGTH_DELIMITED, inner));
            default -> throw new AssertionError("감쌀 줄 모르는 메시지: " + message);
        };
    }

    /** {@code message}에서 타입이 {@code type}인 필드의 번호. 정확히 하나여야 한다. */
    private static int fieldOfType(String message, String type) {
        List<ProtoField> found = proto.messages().get(message).values().stream()
                .filter(f -> f.type().equals(type))
                .toList();
        assertEquals(1, found.size(), () -> message + "에서 타입 " + type + "인 필드가 하나가 아니다");
        return found.get(0).number();
    }

    private static byte[] tagged(int number, int wireType, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        varint(out, ((long) number << 3) | wireType);
        if (wireType == MinimalProtoParser.LENGTH_DELIMITED) {
            varint(out, payload.length);
        }
        out.writeBytes(payload);
        return out.toByteArray();
    }

    private static void varint(ByteArrayOutputStream out, long v) {
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static byte[] le(long v, int size) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) {
            b[i] = (byte) (v >>> (8 * i));
        }
        return b;
    }
}
