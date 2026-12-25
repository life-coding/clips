package dev.clipsplatform.platform.backup;

// 백업 본문(암호를 풀면 나오는 zip)의 모양과 상한 (docs/spec/operations.md §4.6.2, spec/openapi/system.yaml §5).
//
//   manifest.json                 형식 판·제품 판·만든 시각·장비 이름, 범위마다 스키마 판·표마다 행 수와 SHA-256·시퀀스 값, 참고 사본 목록
//   tables/<스키마>.<표>.jsonl     한 줄에 한 행: {"칸": "PostgreSQL 글 표현" | null}
//   files/<이름>                   설정 파일 참고 사본(복원하지 않는다, OP-Q7)
//
// 복원 입력은 적대적이다(암호를 아는 사람이 만든 파일이라도): 항목 수·풀어서 크기를 **실제로 읽은 바이트로** 세고(zip 머리의 크기는
// 믿지 않는다), 항목 이름은 위 세 꼴만 받는다(`..`·절대 경로·같은 이름 두 번 거절).

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** 읽은 본문 하나. 불변이다. */
final class BackupArchive {

    static final String MANIFEST = "manifest.json";
    static final String TABLES_PREFIX = "tables/";
    static final String TABLES_SUFFIX = ".jsonl";
    static final String FILES_PREFIX = "files/";

    /** 풀어서 크기 상한(§4.6.2 "본문 풀어서 256 MiB"). */
    static final long MAX_PLAIN_BYTES = 256L * 1024 * 1024;

    /** zip 항목 수 상한(system.yaml §5). 표 수십 개 + 참고 사본 몇 개면 충분하다. */
    static final int MAX_ENTRIES = 256;

    /** 표 하나의 행 수 상한(system.yaml §5). 장비 상한 1만(IC-N3)의 100배 — 정상 설정은 닿지 않는다. */
    static final long MAX_ROWS_PER_TABLE = 1_000_000;

    /** 참고 사본 이름. 디렉터리 없이 파일 이름만. */
    static final Pattern FILE_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    private static final Pattern ENTRY = Pattern.compile("^(manifest\\.json|tables/[a-z0-9_]+\\.[a-z0-9_]+\\.jsonl"
            + "|files/[A-Za-z0-9][A-Za-z0-9._-]{0,127})$");

    private final Manifest manifest;
    private final Map<String, byte[]> tables;
    private final Map<String, byte[]> files;

    private BackupArchive(Manifest manifest, Map<String, byte[]> tables, Map<String, byte[]> files) {
        this.manifest = manifest;
        this.tables = tables;
        this.files = files;
    }

    Manifest manifest() {
        return manifest;
    }

    /** 표의 jsonl 바이트. 없는 표면 빈 배열. */
    byte[] table(String name) {
        byte[] bytes = tables.get(name);
        return bytes == null ? new byte[0] : bytes.clone();
    }

    boolean hasTable(String name) {
        return tables.containsKey(name);
    }

    List<String> fileNames() {
        return List.copyOf(files.keySet());
    }

    // ---------------------------------------------------------------- manifest

    /** 시퀀스 값 하나. */
    record SequenceValue(String name, long lastValue, boolean isCalled) {
    }

    /** 표 하나의 행 수와 jsonl SHA-256(16진수). */
    record TableEntry(String table, long rows, String sha256) {
    }

    /** 범위 하나. */
    record SectionEntry(String name, long schemaVersion, List<TableEntry> tables, List<SequenceValue> sequences) {
        SectionEntry {
            tables = List.copyOf(tables);
            sequences = List.copyOf(sequences);
        }
    }

    /** 본문 목록. 머리와 같은 값(판·시각·장비)을 다시 적는다 — 머리는 AAD로 묶였으니 둘이 다르면 만든 쪽 결함이다. */
    record Manifest(int format, String productVersion, Instant createdAt, String deviceName, List<SectionEntry> sections,
            List<String> files, long secretsMissing) {
        Manifest {
            sections = List.copyOf(sections);
            files = List.copyOf(files);
        }
    }

    static String manifestJson(Manifest manifest) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("format", (long) manifest.format());
        root.put("product_version", manifest.productVersion());
        root.put("created_at", manifest.createdAt().toString());
        root.put("device_name", manifest.deviceName());
        List<Object> sections = new ArrayList<>();
        for (SectionEntry section : manifest.sections()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", section.name());
            item.put("schema_version", section.schemaVersion());
            List<Object> tables = new ArrayList<>();
            for (TableEntry table : section.tables()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("table", table.table());
                entry.put("rows", table.rows());
                entry.put("sha256", table.sha256());
                tables.add(entry);
            }
            item.put("tables", tables);
            List<Object> sequences = new ArrayList<>();
            for (SequenceValue sequence : section.sequences()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", sequence.name());
                entry.put("last_value", sequence.lastValue());
                entry.put("is_called", sequence.isCalled());
                sequences.add(entry);
            }
            item.put("sequences", sequences);
            sections.add(item);
        }
        root.put("sections", sections);
        root.put("files", new ArrayList<Object>(manifest.files()));
        root.put("secrets_missing", manifest.secretsMissing());
        return Json.write(root);
    }

    static Manifest parseManifest(String text) {
        Map<String, Object> root;
        try {
            root = Json.parseObject(text);
        } catch (IllegalArgumentException e) {
            throw invalid("manifest.json을 읽을 수 없다");
        }
        long format = Json.integer(root, "format").orElseThrow(() -> invalid("manifest에 format이 없다"));
        if (format < 1 || format > BackupFormat.FORMAT_VERSION) {
            throw invalid("manifest 형식 판을 모른다: " + format);
        }
        Instant created;
        try {
            created = Instant.parse(Json.string(root, "created_at").orElseThrow(() -> invalid("manifest에 created_at이 없다")));
        } catch (DateTimeParseException e) {
            throw invalid("manifest의 created_at이 RFC 3339가 아니다");
        }
        List<SectionEntry> sections = new ArrayList<>();
        for (Map<String, Object> item : Json.objects(root, "sections").orElseThrow(() -> invalid("manifest에 sections가 없다"))) {
            String name = Json.string(item, "name").filter(v -> BackupSection.NAME.matcher(v).matches())
                    .orElseThrow(() -> invalid("manifest 범위 이름이 올바르지 않다"));
            long version = Json.integer(item, "schema_version").filter(v -> v >= 0)
                    .orElseThrow(() -> invalid("manifest 범위 " + name + "의 schema_version이 없다"));
            List<TableEntry> tables = new ArrayList<>();
            for (Map<String, Object> table : Json.objects(item, "tables").orElseThrow(() -> invalid("manifest 범위 " + name
                    + "에 tables가 없다"))) {
                String tableName = Json.string(table, "table").filter(v -> BackupSection.QUALIFIED.matcher(v).matches())
                        .orElseThrow(() -> invalid("manifest 표 이름이 올바르지 않다"));
                long rows = Json.integer(table, "rows").filter(v -> v >= 0 && v <= MAX_ROWS_PER_TABLE)
                        .orElseThrow(() -> invalid("manifest 표 " + tableName + "의 행 수가 올바르지 않다"));
                String sha = Json.string(table, "sha256").filter(v -> v.matches("^[0-9a-f]{64}$"))
                        .orElseThrow(() -> invalid("manifest 표 " + tableName + "의 sha256이 올바르지 않다"));
                tables.add(new TableEntry(tableName, rows, sha));
            }
            List<SequenceValue> sequences = new ArrayList<>();
            for (Map<String, Object> sequence : Json.objects(item, "sequences").orElse(List.of())) {
                String sequenceName = Json.string(sequence, "name").filter(v -> BackupSection.QUALIFIED.matcher(v).matches())
                        .orElseThrow(() -> invalid("manifest 시퀀스 이름이 올바르지 않다"));
                long last = Json.integer(sequence, "last_value").orElseThrow(() -> invalid("manifest 시퀀스 값이 없다"));
                boolean called = sequence.get("is_called") instanceof Boolean flag && flag;
                sequences.add(new SequenceValue(sequenceName, last, called));
            }
            sections.add(new SectionEntry(name, version, tables, sequences));
        }
        List<String> files = new ArrayList<>();
        if (root.get("files") instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof String name) || !FILE_NAME.matcher(name).matches()) {
                    throw invalid("manifest 참고 사본 이름이 올바르지 않다");
                }
                files.add(name);
            }
        }
        return new Manifest((int) format,
                Json.string(root, "product_version").filter(v -> !v.isEmpty() && v.length() <= 64)
                        .orElseThrow(() -> invalid("manifest의 product_version이 올바르지 않다")),
                created, Json.string(root, "device_name").filter(v -> v.length() <= 255)
                        .orElseThrow(() -> invalid("manifest의 device_name이 올바르지 않다")),
                sections, files, Json.integer(root, "secrets_missing").filter(v -> v >= 0).orElse(0L));
    }

    // ---------------------------------------------------------------- 쓰기

    /**
     * zip 바이트를 만든다.
     *
     * @param tables 표 이름 → jsonl 바이트
     * @param files 참고 사본 이름 → 내용
     */
    static byte[] write(Manifest manifest, Map<String, byte[]> tables, Map<String, byte[]> files) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            put(zip, MANIFEST, manifestJson(manifest).getBytes(StandardCharsets.UTF_8));
            for (Map.Entry<String, byte[]> table : tables.entrySet()) {
                put(zip, TABLES_PREFIX + table.getKey() + TABLES_SUFFIX, table.getValue());
            }
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                put(zip, FILES_PREFIX + file.getKey(), file.getValue());
            }
        } catch (IOException e) {
            // 메모리 스트림이라 일어나지 않는다.
            throw new IllegalStateException("백업 zip 만들기 실패", e);
        }
        return bytes.toByteArray();
    }

    private static void put(ZipOutputStream zip, String name, byte[] content) throws IOException {
        if (!ENTRY.matcher(name).matches()) {
            throw new IllegalArgumentException("백업 항목 이름이 형식 밖이다: " + name);
        }
        ZipEntry entry = new ZipEntry(name);
        // 만든 시각을 0으로 고정한다 — 같은 내용이면 같은 zip이 되게(시각은 manifest에 있다).
        entry.setTime(0);
        zip.putNextEntry(entry);
        zip.write(content);
        zip.closeEntry();
    }

    // ---------------------------------------------------------------- 읽기

    /**
     * 풀린 본문(zip)을 읽고 상한·모양·표 체크섬을 검사한다.
     *
     * @throws BackupException {@code INVALID_FILE}
     */
    static BackupArchive read(byte[] zipBytes) {
        return read(zipBytes, MAX_PLAIN_BYTES);
    }

    /**
     * 상한을 정해 읽는다. 시험이 작은 상한으로 zip 폭탄 방어를 본다(256 MiB를 실제로 만들지 않으려고).
     *
     * <p>메모리: 풀린 항목을 모두 메모리에 둔다 — 정상 설정 백업은 수 MiB다. 상한 근처의 파일은 암호를 아는 최상위 관리자만 올리고
     * 열 수 있다(system.yaml §6). 상한은 그 경우에도 server 힙(-Xmx768m, 프로파일 S) 안에 들게 고른 값이다.
     */
    static BackupArchive read(byte[] zipBytes, long maxPlainBytes) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory() || !ENTRY.matcher(name).matches()) {
                    throw invalid("백업 안에 형식 밖의 항목이 있다");
                }
                if (entries.containsKey(name)) {
                    throw invalid("백업 안에 같은 항목이 두 번 있다");
                }
                if (entries.size() >= MAX_ENTRIES) {
                    throw invalid("백업 항목 수가 상한 " + MAX_ENTRIES + "을 넘는다");
                }
                byte[] content = readLimited(zip, maxPlainBytes - total, maxPlainBytes);
                total += content.length;
                entries.put(name, content);
            }
        } catch (IOException | IllegalArgumentException e) {
            // 깨진 zip. 원인 메시지에 입력이 섞일 수 있어 종류만 남긴다.
            throw invalid("백업 본문(zip)을 읽을 수 없다: " + e.getClass().getSimpleName());
        }
        byte[] manifestBytes = entries.remove(MANIFEST);
        if (manifestBytes == null) {
            throw invalid("백업 안에 manifest.json이 없다");
        }
        Manifest manifest = parseManifest(new String(manifestBytes, StandardCharsets.UTF_8));
        Map<String, byte[]> tables = new LinkedHashMap<>();
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
            String name = entry.getKey();
            if (name.startsWith(TABLES_PREFIX)) {
                tables.put(name.substring(TABLES_PREFIX.length(), name.length() - TABLES_SUFFIX.length()), entry.getValue());
            } else {
                files.put(name.substring(FILES_PREFIX.length()), entry.getValue());
            }
        }
        for (SectionEntry section : manifest.sections()) {
            for (TableEntry table : section.tables()) {
                byte[] content = tables.get(table.table());
                if (content == null) {
                    throw invalid("manifest의 표 " + table.table() + "가 본문에 없다");
                }
                if (!Digests.sha256Hex(content).equals(table.sha256())) {
                    throw invalid("표 " + table.table() + "의 체크섬이 manifest와 다르다");
                }
            }
        }
        return new BackupArchive(manifest, tables, files);
    }

    private static byte[] readLimited(InputStream in, long remaining, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        int read;
        long seen = 0;
        while ((read = in.read(buffer)) > 0) {
            seen += read;
            if (seen > remaining) {
                throw invalid("백업 본문을 풀면 상한 " + limit + "바이트를 넘는다");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static BackupException invalid(String message) {
        return new BackupException(BackupException.Kind.INVALID_FILE, message);
    }
}
