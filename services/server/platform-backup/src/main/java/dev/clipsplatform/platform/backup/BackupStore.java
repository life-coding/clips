package dev.clipsplatform.platform.backup;

// 장비 안 백업 보관 디렉터리(operations.md §4.2 /var/lib/clips/backup, §4.6 "최근 N개"). 파일 두 개가 한 백업이다:
//   <id>.cbk   백업 파일(암호로 잠겼다)
//   <id>.json  목록 칸(비밀이 아니다 — 판·시각·건수). 목록을 볼 때 백업을 열지 않으려고 둔다
// 파일 이름은 서버가 만든 ID뿐이다 — 외부 입력으로 경로를 만들지 않는다(coding-rules §3.1 경로 조작). ID 무늬 밖은 없는 것으로 본다.

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** 스레드 안전하다: 파일마다 임시 이름 → rename으로 쓰고, 목록은 그때그때 디렉터리를 읽는다. */
final class BackupStore {

    /** system.yaml {@code BackupId}. */
    static final Pattern ID = Pattern.compile("^bk-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}$");

    static final String FILE_SUFFIX = ".cbk";
    static final String INFO_SUFFIX = ".json";

    private static final DateTimeFormatter ID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private static final System.Logger LOG = System.getLogger(BackupStore.class.getName());

    private final Path dir;
    private final SecureRandom random = new SecureRandom();

    /**
     * @throws BackupException {@code STORAGE} 디렉터리를 만들 수 없다
     */
    BackupStore(Path dir) {
        this.dir = dir;
        try {
            if (!Files.isDirectory(dir)) {
                Files.createDirectories(dir);
                restrict(dir, "rwx------");
            }
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "백업 디렉터리를 만들 수 없다: " + dir, e);
        }
    }

    Path dir() {
        return dir;
    }

    String newId(Instant at) {
        byte[] suffix = new byte[4];
        random.nextBytes(suffix);
        return "bk-" + ID_TIME.format(at) + "-" + HexFormat.of().formatHex(suffix);
    }

    /** ID가 무늬 안이고 파일이 있으면 그 경로. */
    Optional<Path> file(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return Optional.empty();
        }
        Path file = dir.resolve(id + FILE_SUFFIX);
        return Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
    }

    Optional<BackupInfo> info(String id) {
        if (file(id).isEmpty()) {
            return Optional.empty();
        }
        return readInfo(dir.resolve(id + INFO_SUFFIX));
    }

    /**
     * 파일 전체(상한 안). 백업 파일은 GCM으로 통째로 풀어야 하므로 메모리에 올린다 — 상한 64 MiB가 그 비용의 끝이다.
     */
    byte[] read(String id) {
        Path file = file(id).orElseThrow(() -> new BackupException(BackupException.Kind.NOT_FOUND, "그런 백업이 없다"));
        try {
            if (Files.size(file) > BackupFormat.MAX_FILE_BYTES) {
                throw new BackupException(BackupException.Kind.INVALID_FILE, "백업 파일이 상한을 넘는다");
            }
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "백업 파일을 읽을 수 없다: " + id, e);
        }
    }

    /** 백업 파일과 목록 칸을 쓴다(각각 임시 → rename). 목록 칸을 나중에 쓴다 — 목록에 보이면 파일은 이미 있다. */
    void write(BackupInfo info, byte[] content) {
        try {
            atomicWrite(dir.resolve(info.id() + FILE_SUFFIX), content);
            writeInfo(info);
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "백업 파일을 쓸 수 없다: " + info.id(), e);
        }
    }

    void writeInfo(BackupInfo info) {
        try {
            atomicWrite(dir.resolve(info.id() + INFO_SUFFIX), infoJson(info).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "백업 목록 칸을 쓸 수 없다: " + info.id(), e);
        }
    }

    /**
     * 올린 바이트를 상한까지만 읽는다.
     *
     * @throws BackupException {@code TOO_LARGE} 상한을 넘는다
     */
    static byte[] readUpload(InputStream in) {
        try {
            byte[] bytes = in.readNBytes(BackupFormat.MAX_FILE_BYTES + 1);
            if (bytes.length > BackupFormat.MAX_FILE_BYTES) {
                throw new BackupException(BackupException.Kind.TOO_LARGE,
                        "올린 파일이 상한 " + BackupFormat.MAX_FILE_BYTES + "바이트를 넘는다");
            }
            return bytes;
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "올린 파일을 받는 중 끊겼다", e);
        }
    }

    /** 최근 것부터(놓인 시각). 목록 칸이 깨진 백업은 건너뛰고 경고한다. */
    List<BackupInfo> list() {
        List<BackupInfo> items = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir, "bk-*" + INFO_SUFFIX)) {
            for (Path entry : entries) {
                String name = String.valueOf(entry.getFileName());
                String id = name.substring(0, name.length() - INFO_SUFFIX.length());
                if (!ID.matcher(id).matches() || file(id).isEmpty()) {
                    continue;
                }
                readInfo(entry).ifPresent(items::add);
            }
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "백업 디렉터리를 읽을 수 없다", e);
        }
        items.sort(Comparator.comparing(BackupInfo::storedAt).thenComparing(BackupInfo::id).reversed());
        return items;
    }

    boolean delete(String id) {
        Optional<Path> file = file(id);
        if (file.isEmpty()) {
            return false;
        }
        try {
            // 목록 칸을 먼저 지운다 — 중간에 끊겨도 목록에 "파일 없는 백업"이 남지 않게.
            Files.deleteIfExists(dir.resolve(id + INFO_SUFFIX));
            Files.deleteIfExists(file.get());
            return true;
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "백업을 지울 수 없다: " + id, e);
        }
    }

    /** 보관 개수를 넘는 오래된 백업을 지운다. 지운 ID 목록. */
    List<String> rotate(int keep) {
        List<BackupInfo> items = list();
        List<String> removed = new ArrayList<>();
        for (int i = keep; i < items.size(); i++) {
            if (delete(items.get(i).id())) {
                removed.add(items.get(i).id());
            }
        }
        return removed;
    }

    private void atomicWrite(Path target, byte[] content) throws IOException {
        Path temp = Files.createTempFile(dir, ".tmp-", ".part");
        try {
            restrict(temp, "rw-------");
            Files.write(temp, content);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** 백업에는 비밀 값이 들어 있다 — 서비스 계정만 읽게(0600·0700). POSIX가 아닌 파일 시스템(개발 PC)은 건너뛴다. */
    private static void restrict(Path path, String permissions) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        }
    }

    static String infoJson(BackupInfo info) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", info.id());
        json.put("origin", info.origin().wire());
        json.put("created_at", info.createdAt().toString());
        json.put("stored_at", info.storedAt().toString());
        json.put("created_by", info.createdBy().<Object>map(value -> value).orElse(Json.NULL));
        json.put("product_version", info.productVersion());
        json.put("format_version", (long) info.formatVersion());
        json.put("device_name", info.deviceName());
        json.put("size_bytes", info.sizeBytes());
        json.put("verified", info.verified());
        List<Object> sections = new ArrayList<>();
        for (BackupInfo.SectionCount section : info.sections()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", section.name());
            item.put("schema_version", section.schemaVersion());
            List<Object> tables = new ArrayList<>();
            for (BackupInfo.TableCount table : section.tables()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("table", table.table());
                entry.put("rows", table.rows());
                tables.add(entry);
            }
            item.put("tables", tables);
            sections.add(item);
        }
        json.put("sections", sections);
        return Json.write(json);
    }

    private static Optional<BackupInfo> readInfo(Path path) {
        try {
            if (!Files.isRegularFile(path) || Files.size(path) > 1024 * 1024) {
                return Optional.empty();
            }
            Map<String, Object> json = Json.parseObject(Files.readString(path, StandardCharsets.UTF_8));
            List<BackupInfo.SectionCount> sections = new ArrayList<>();
            for (Map<String, Object> item : Json.objects(json, "sections").orElse(List.of())) {
                List<BackupInfo.TableCount> tables = new ArrayList<>();
                for (Map<String, Object> table : Json.objects(item, "tables").orElse(List.of())) {
                    tables.add(new BackupInfo.TableCount(Json.string(table, "table").orElseThrow(),
                            Json.integer(table, "rows").orElseThrow()));
                }
                sections.add(new BackupInfo.SectionCount(Json.string(item, "name").orElseThrow(),
                        Json.integer(item, "schema_version").orElseThrow(), tables));
            }
            return Optional.of(new BackupInfo(Json.string(json, "id").orElseThrow(),
                    Json.string(json, "origin").flatMap(BackupInfo.Origin::of).orElseThrow(),
                    Instant.parse(Json.string(json, "created_at").orElseThrow()),
                    Instant.parse(Json.string(json, "stored_at").orElseThrow()), Json.string(json, "created_by"),
                    Json.string(json, "product_version").orElseThrow(),
                    Math.toIntExact(Json.integer(json, "format_version").orElseThrow()),
                    Json.string(json, "device_name").orElseThrow(), Json.integer(json, "size_bytes").orElseThrow(),
                    json.get("verified") instanceof Boolean flag && flag, sections));
        } catch (IOException | DateTimeParseException | java.util.NoSuchElementException | IllegalArgumentException
                | ArithmeticException e) {
            // 목록 칸 하나가 깨져도 목록 전체를 막지 않는다. 파일 이름만 남긴다(내용은 남기지 않는다).
            LOG.log(System.Logger.Level.WARNING, "백업 목록 칸을 읽지 못해 건너뛴다: {0}", path.getFileName());
            return Optional.empty();
        }
    }
}
