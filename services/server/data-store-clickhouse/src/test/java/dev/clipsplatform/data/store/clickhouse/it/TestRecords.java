package dev.clipsplatform.data.store.clickhouse.it;

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.query.memory.MemoryValue;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.FieldIds.FieldMeta;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.store.FieldCursor;
import dev.clipsplatform.data.store.FieldType;
import dev.clipsplatform.data.store.RecordBatch;
import dev.clipsplatform.data.store.StoredRecord;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 같은 데이터를 두 모양으로 만든다: Journal 레코드(writer에 넣을 것)와 {@link MemoryRecord}(기준 구현에 넣을 것).
 * 엔진 대조 테스트가 두 엔진에 같은 사실을 주기 위한 것이다.
 *
 * <p>값은 spec/ir/examples의 조건이 실제로 걸리도록 고른다(action deny, dst_port 445, 203.0.113.45, url의 login,
 * policy wan-to-dmz, session_id …). 주소는 문서용(RFC 5737·3849)만 쓴다.
 */
public final class TestRecords {

    /**
     * 날짜 이동(일). spec/ir/examples와 테스트 질의는 2026-11-01 ~ 12-01을 쓴다. 고정 날짜로 데이터를 넣으면 시간이
     * 지나 보관 기간(TTL: 원본 90~180일, 1분 롤업 30일)을 넘은 파트가 지워져 결과가 줄어든다. 그래서 데이터와 질의를
     * 모두 "오늘(UTC) 자정 = 2026-12-01"이 되게 같은 일 수만큼 옮긴다. 일 단위라 롤업 버킷 정렬은 그대로다.
     */
    static final long SHIFT_DAYS = ChronoUnit.DAYS.between(LocalDate.of(2026, 12, 1), LocalDate.now(ZoneOffset.UTC));
    static final Instant START = at("2026-11-01T00:00:00Z");
    static final Instant END = at("2026-12-01T00:00:00Z");
    private static final Pattern DATE = Pattern.compile("\\b(20\\d{2}-\\d{2}-\\d{2})(?=[T \"'])");

    /** 예제 기준 시각을 실행 시점 기준으로 옮긴다. */
    static Instant at(String iso) {
        return Instant.parse(iso).plus(SHIFT_DAYS, ChronoUnit.DAYS);
    }

    /** 질의 JSON·SQL 안의 날짜(YYYY-MM-DD)를 모두 같은 일 수만큼 옮긴다. */
    static String shift(String text) {
        Matcher m = DATE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, LocalDate.parse(m.group(1)).plusDays(SHIFT_DAYS).toString());
        }
        return m.appendTail(out).toString();
    }
    static final String SESSION = "0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44";
    /** 다른 테넌트. 대조 질의는 테넌트 0으로만 돌므로 이 행이 보이면 격리가 깨진 것이다. */
    static final int OTHER_TENANT = 7;

    /** Journal 레코드 하나(필드는 field_id 오름차순). */
    record Rec(long offset, long eventMicros, long recvMicros, int tenant, int site, long device, int deviceType,
            int module, TreeMap<Integer, Object> values, byte[] raw) implements StoredRecord {

        @Override
        public long eventTimeMicros() {
            return eventMicros;
        }

        @Override
        public long recvTimeMicros() {
            return recvMicros;
        }

        @Override
        public int tenantId() {
            return tenant;
        }

        @Override
        public int siteId() {
            return site;
        }

        @Override
        public long deviceId() {
            return device;
        }

        @Override
        public int moduleId() {
            return module;
        }

        @Override
        public int schemaVersion() {
            return FieldIds.SCHEMA_VERSION;
        }

        @Override
        public int flags() {
            return 0;
        }

        @Override
        public byte[] raw() {
            return raw.clone();
        }

        @Override
        public FieldCursor fields() {
            return new Cursor(new ArrayList<>(values.entrySet()));
        }
    }

    /** 값 타입은 저장 형태로 고른다: String, Long, Double, Boolean, byte[](IP), Instant(시각). */
    private static final class Cursor implements FieldCursor {
        private final List<Map.Entry<Integer, Object>> entries;
        private int index = -1;

        Cursor(List<Map.Entry<Integer, Object>> entries) {
            this.entries = entries;
        }

        private Object v() {
            return entries.get(index).getValue();
        }

        @Override
        public boolean next() {
            return ++index < entries.size();
        }

        @Override
        public int fieldId() {
            return entries.get(index).getKey();
        }

        @Override
        public FieldType type() {
            return switch (v()) {
                case String ignored -> FieldType.STRING;
                case Long ignored -> FieldType.INT64;
                case Double ignored -> FieldType.DOUBLE;
                case Boolean ignored -> FieldType.BOOL;
                case byte[] ignored -> FieldType.IP;
                case Instant ignored -> FieldType.TIMESTAMP;
                case List<?> ignored -> FieldType.STRING_LIST;
                case long[] ignored -> FieldType.INT64_LIST;
                default -> throw new IllegalStateException("모르는 값: " + v());
            };
        }

        @Override
        public CharSequence stringValue() {
            return (String) v();
        }

        @Override
        public long longValue() {
            return (Long) v();
        }

        @Override
        public double doubleValue() {
            return (Double) v();
        }

        @Override
        public boolean boolValue() {
            return (Boolean) v();
        }

        @Override
        public byte[] ipValue() {
            return (byte[]) v();
        }

        @Override
        public long timestampMicrosValue() {
            Instant t = (Instant) v();
            return t.getEpochSecond() * 1_000_000L + t.getNano() / 1_000L;
        }

        @Override
        public int stringListSize() {
            return ((List<?>) v()).size();
        }

        @Override
        public CharSequence stringListValue(int index) {
            return (String) ((List<?>) v()).get(index);
        }

        @Override
        public int int64ListSize() {
            return ((long[]) v()).length;
        }

        @Override
        public long int64ListValue(int index) {
            return ((long[]) v())[index];
        }
    }

    /** 배치. */
    record Batch(String stream, long firstOffset, long nextOffset, List<StoredRecord> records) implements RecordBatch {
        @Override
        public int schemaVersionHint() {
            return FieldIds.SCHEMA_VERSION;
        }
    }

    static Batch batch(List<Rec> records) {
        return new Batch("received", records.get(0).offset(), records.get(records.size() - 1).offset() + 1,
                List.copyOf(records));
    }

    /** 결정적인 데이터 한 벌. */
    static List<Rec> generate(int count, long seed) {
        Random random = new Random(seed);
        List<Rec> out = new ArrayList<>();
        long span = (END.toEpochMilli() - START.toEpochMilli()) * 1000L;
        Set<Long> used = new TreeSet<>();
        // 이벤트 모듈만 고른다. 카운터 모듈(metrics, A11)은 필드 모양이 달라(공통 이벤트 칸 없음) 이 생성기가 만들지 않는다 —
        // 카운터 저장은 CounterRollupTest(F11)가 따로 본다.
        List<Modules.Module> modules = Modules.MODULES.stream().filter(m -> !m.category().equals("metrics")).toList();
        for (int i = 0; i < count; i++) {
            Modules.Module module = modules.get(random.nextInt(modules.size()));
            // 절반은 마지막 하루에 몰아 1일 범위의 예제가 충분히 걸리게 한다. 시각은 겹치지 않게(정렬 동률 없음).
            long micros;
            do {
                long base = random.nextBoolean() ? span - 86_400_000_000L : 0;
                long width = base == 0 ? span : 86_400_000_000L;
                micros = START.toEpochMilli() * 1000L + base + (long) (random.nextDouble() * width);
            } while (!used.add(micros));
            int tenant = random.nextInt(10) == 0 ? OTHER_TENANT : 0;
            TreeMap<Integer, Object> fields = new TreeMap<>();
            fields.put(FieldIds.CATEGORY, module.category());
            put(fields, "action", pick(random, "allow", "deny", "detect", "Deny"));
            put(fields, "severity", (long) random.nextInt(7));
            put(fields, "src_ip", ip(pick(random, "203.0.113.45", "198.51.100.7", "192.0.2.10", "10.0.0.5",
                    "2001:db8::1")));
            if (random.nextInt(4) > 0) {
                put(fields, "dst_ip", ip(pick(random, "203.0.113.45", "198.51.100.20", "2001:db8::2")));
            }
            put(fields, "src_port", (long) (1024 + random.nextInt(5)));
            put(fields, "dst_port", (long) (int) pick(random, 445, 80, 443, 22));
            put(fields, "src_country", pick(random, "CN", "US", "KR"));
            put(fields, "proto", (long) (int) pick(random, 6, 17));
            if (random.nextBoolean()) {
                put(fields, "user", pick(random, "user1", "admin", "User2"));
            }
            put(fields, "bytes", (long) random.nextInt(100_000));
            put(fields, "pkts", (long) random.nextInt(100));
            if (random.nextInt(3) == 0) {
                put(fields, "session_id", pick(random, SESSION, "11111111-2222-3333-4444-555555555555"));
            }
            switch (module.category()) {
                case "traffic" -> {
                    put(fields, "traffic.policy", pick(random, "wan-to-dmz", "lan"));
                    put(fields, "traffic.app", pick(random, "http", "ssh"));
                }
                case "threat" -> {
                    put(fields, "threat.signature", pick(random, "SQL Injection", "XSS Attempt", "Port Scan",
                            "Login Brute Force"));
                    put(fields, "threat.url", pick(random, "/Login.php", "/index", "/user/login?x=1", "/LOGIN"));
                    put(fields, "threat.threat_category", pick(random, "web", "scan"));
                    // 원천 attacks의 연결된 탐지 레코드(S9, H15). 난수를 쓰지 않는다 — 뒤 레코드의 난수열이 바뀌지 않게.
                    // a-9는 ddos 레코드가 없는 공격 ID라 행을 만들지 않아야 한다.
                    if (i % 4 == 0) {
                        put(fields, "threat.threat_attack_id", i % 8 == 0 ? "a-1" : "a-9");
                        put(fields, "threat.threat_rate", (long) i * 7L);
                    }
                }
                case "ddos" -> {
                    String attackId = pick(random, "a-1", "a-2");
                    put(fields, "ddos.attack_id", attackId);
                    // 원천 attacks(H15)의 단계·존. 난수 없이: 끝 단계가 없는 공격(진행 중)과 있는 공격이 섞이고, a-1의 존은
                    // 철자만 다른 두 값(ci 묶음, 행 값은 코드 포인트 최대)이다.
                    put(fields, "ddos.attack_phase",
                            i % 5 == 0 ? "end" : i % 7 == 3 ? "unknown" : i % 2 == 0 ? "start" : "continue");
                    put(fields, "ddos.zone", attackId.equals("a-1") ? (i % 3 == 1 ? "Zone-A" : "zone-a") : "zone-b");
                    // S7 min·max·avg 대조용(H14). 난수를 쓰지 않는다 — 뒤 레코드의 난수열이 바뀌지 않게. 일부는 비워
                    // "값이 없는 레코드는 빼고 계산한다"(spec/ir 3.21)가 걸리게 한다.
                    if (i % 3 != 0) {
                        put(fields, "ddos.rate", (long) (i % 7) * 1000L);
                    }
                }
                default -> {
                    // 그 밖의 카테고리(A23의 auth_vpn·system·file_malware 등): 카테고리 칸 없이 공통·장비 칸만. 스키마에
                    // 카테고리가 더해질 때마다 이 생성기가 통합 시험 전체를 초기화에서 멈추게 하지 않는다(H20에서 두 번 그랬다).
                    // 난수를 쓰지 않아 다른 카테고리의 난수열이 바뀌지 않는다.
                }
            }
            addDeviceFields(fields, module, random);
            long device = 11 + random.nextInt(4);
            int deviceType = random.nextInt(9) + 1;
            byte[] raw = ("raw-" + i).getBytes(StandardCharsets.UTF_8);
            out.add(new Rec(i, micros, micros + 1000, tenant, random.nextInt(2), device, deviceType, module.id(),
                    fields, raw));
        }
        return out;
    }

    private static void addDeviceFields(TreeMap<Integer, Object> fields, Modules.Module module, Random random) {
        Set<String> modelNames = new TreeSet<>();
        for (FieldMeta meta : FieldIds.MODEL_FIELDS) {
            modelNames.add(meta.name());
        }
        int added = 0;
        for (Parsers.Column column : Parsers.columnsOf(module.id())) {
            // dev.<이름> 칸(A5)과 목록 필드는 언제나 넣는다. 나머지는 모듈마다 몇 개만.
            boolean list = column.type() == FieldIds.FieldType.STRING_LIST
                    || column.type() == FieldIds.FieldType.INT64_LIST;
            if (column.mapped() || modelNames.contains(column.queryName())
                    || added >= 4 && !column.name().equals("reason") && !column.queryName().startsWith("dev.") && !list) {
                continue;
            }
            Object value = switch (column.type()) {
                case STRING -> "dv" + random.nextInt(3);
                case COUNTRY -> pick(random, "JP", "DE");
                case INT32, INT64 -> (long) random.nextInt(5);
                case DOUBLE -> random.nextInt(5) * 0.5;
                case BOOL -> random.nextBoolean();
                case IP -> ip("192.0.2." + random.nextInt(3));
                case TIMESTAMP -> Instant.ofEpochSecond(1_790_000_000L + random.nextInt(1000));
                case STRING_LIST -> List.of("T1059:" + random.nextInt(3), "T1190:1");
                case INT64_LIST -> new long[] {79, 80 + random.nextInt(3)};
            };
            if (value != null) {
                fields.put(column.fieldId(), value);
                added++;
            }
        }
    }

    private static void put(TreeMap<Integer, Object> fields, String key, Object value) {
        String name = key.contains(".") ? key.substring(key.indexOf('.') + 1) : key;
        String category = key.contains(".") ? key.substring(0, key.indexOf('.')) : "";
        FieldMeta meta = FieldIds.MODEL_FIELDS.stream()
                .filter(m -> m.name().equals(name) && m.category().equals(category)).findFirst().orElseThrow();
        fields.put(meta.id(), value);
    }

    @SafeVarargs
    private static <T> T pick(Random random, T... values) {
        return values[random.nextInt(values.length)];
    }

    static byte[] ip(String text) {
        return IpAddress.parse(text).bytes();
    }

    /** 같은 레코드의 기준 구현 모양. 엔진이 결과 행으로 내는 이름·타입과 같게 만든다. */
    static MemoryRecord memory(Rec rec) {
        Map<String, MemoryValue> fields = new LinkedHashMap<>();
        fields.put("event_time", MemoryValue.ofTimestamp(instant(rec.eventMicros())));
        fields.put("recv_time", MemoryValue.ofTimestamp(instant(rec.recvMicros())));
        fields.put("site_id", MemoryValue.ofInt32(rec.site()));
        fields.put("device_id", MemoryValue.ofInt64(rec.device()));
        fields.put("device_type", MemoryValue.ofInt32(rec.deviceType()));
        fields.put("module_id", MemoryValue.ofInt32(rec.module()));
        for (Map.Entry<Integer, Object> field : rec.values().entrySet()) {
            Optional<FieldMeta> meta = FieldIds.metaById(field.getKey());
            if (meta.isPresent()) {
                fields.put(meta.get().name(), value(meta.get().type(), field.getValue()));
            } else {
                Parsers.Column column = Parsers.columnsOf(rec.module()).stream()
                        .filter(c -> c.fieldId() == field.getKey()).findFirst().orElseThrow();
                // 장비 값은 질의 이름(A5, 겹치는 칸은 dev.<이름>)으로 담는다 — 기준 구현의 규칙과 같다.
                fields.put(column.queryName(), value(column.type(), field.getValue()));
            }
        }
        return new MemoryRecord(rec.tenant(), rec.site(), fields, Optional.of(rec.raw()));
    }

    private static MemoryValue value(FieldIds.FieldType type, Object v) {
        return switch (type) {
            case STRING -> MemoryValue.ofString((String) v);
            case COUNTRY -> MemoryValue.ofCountry((String) v);
            case INT32 -> MemoryValue.ofInt32((int) (long) (Long) v);
            case INT64 -> MemoryValue.ofInt64((Long) v);
            case DOUBLE -> MemoryValue.ofDouble((Double) v);
            case BOOL -> MemoryValue.ofBool((Boolean) v);
            case IP -> new MemoryValue(FieldValueType.IP, IpAddress.parse(ipText((byte[]) v)));
            case TIMESTAMP -> MemoryValue.ofTimestamp((Instant) v);
            case STRING_LIST -> {
                List<String> values = new ArrayList<>();
                for (Object o : (List<?>) v) {
                    values.add((String) o);
                }
                yield MemoryValue.ofStringList(values);
            }
            case INT64_LIST -> {
                List<Long> values = new ArrayList<>();
                for (long l : (long[]) v) {
                    values.add(l);
                }
                yield MemoryValue.ofInt64List(values);
            }
        };
    }

    /** ClickHouse가 내는 표기와 같은 RFC 5952 꼴(IPv6의 가장 긴 0 묶음을 ::로). 집계 차원 값 대조에 쓴다. */
    static String ipText(byte[] bytes) {
        if (bytes.length == 4) {
            return (bytes[0] & 0xFF) + "." + (bytes[1] & 0xFF) + "." + (bytes[2] & 0xFF) + "." + (bytes[3] & 0xFF);
        }
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = ((bytes[2 * i] & 0xFF) << 8) | (bytes[2 * i + 1] & 0xFF);
        }
        int bestStart = -1;
        int bestLen = 0;
        for (int i = 0; i < 8; ) {
            if (groups[i] != 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < 8 && groups[j] == 0) {
                j++;
            }
            if (j - i > bestLen && j - i > 1) {
                bestStart = i;
                bestLen = j - i;
            }
            i = j;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                out.append("::");
                i += bestLen - 1;
                continue;
            }
            if (out.length() > 0 && out.charAt(out.length() - 1) != ':') {
                out.append(':');
            }
            out.append(Integer.toHexString(groups[i]));
        }
        return out.toString();
    }

    static Instant instant(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1000L);
    }

    private TestRecords() {
    }
}
