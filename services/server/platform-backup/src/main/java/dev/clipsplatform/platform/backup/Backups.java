package dev.clipsplatform.platform.backup;

// 설정 백업·복원의 입구 (docs/spec/operations.md §2 S3·§4.6, spec/openapi/system.yaml). HTTP·JSON 바인딩은 bootstrap이 한다.
//
// 만들기: 한 읽기 트랜잭션(REPEATABLE READ — 스냅샷)으로 범위마다 표를 꺼낸다 → zip → 백업 암호 키(PBKDF2)로 AES-256-GCM → 보관.
// 복원:   파일 → 암호로 열기(틀리면 422, 깨진 것과 가르지 않는다) → zip 상한·체크섬 → 판 호환 검사 → (미리 보기면 여기서 끝)
//         → 한 트랜잭션: 표 잠금 → 기계 상태 비우기 → 거꾸로 지우기 → 앞에서부터 넣기(비밀 칸은 새 장비 키로) → 시퀀스 → 범위별 뒤처리
//         → 감사 → 커밋. 어디서 실패해도 아무것도 바뀌지 않는다(OP-R15).

import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditOutcome;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;

/**
 * 스레드 안전하다. 복원(미리 보기 포함)은 프로세스 안에서 한 번에 하나다 — 둘째는 {@code BUSY}. 만들기는 여럿이 함께 돌아도 된다
 * (각자 스냅샷을 읽고 다른 ID로 쓴다).
 */
public final class Backups {

    /** 백업 암호 길이(system.yaml {@code BackupPassword}). 상한은 키 유도 비용 폭탄 방지다. */
    public static final int MIN_PASSWORD_CHARS = 12;
    public static final int MAX_PASSWORD_CHARS = 128;

    /** 참고 사본 파일 하나의 상한. 설정 파일은 몇 KiB다 — 잘못 가리킨 큰 파일을 백업에 넣지 않는다. */
    static final long MAX_REFERENCE_FILE_BYTES = 1024 * 1024;

    /** 감사 테넌트. 설정 백업은 장비 전체다 — 온프레미스 기본 테넌트(ADR-0002). */
    private static final long AUDIT_TENANT = 0;

    private static final System.Logger LOG = System.getLogger(Backups.class.getName());

    private final DataSource dataSource;
    private final List<BackupSection> sections;
    private final SecretCodec codec;
    private final Settings settings;
    private final AuditLog audit;
    private final Clock clock;
    private final BackupStore store;
    private final ReentrantLock restoring = new ReentrantLock();

    /**
     * @param dir 보관 디렉터리(설정 {@code platform.backup.dir})
     * @param keep 보관 개수(설정 {@code platform.backup.keep}, 기본 10)
     * @param referenceFiles 참고 사본으로 넣을 설정 파일(설정 {@code platform.backup.reference_files}). 비밀 파일을 넣지 않는다
     * @param productVersion 제품 판(머리·manifest에 적는다)
     * @param deviceName 장비 이름(호스트 이름)
     */
    public record Settings(Path dir, int keep, List<Path> referenceFiles, String productVersion, String deviceName) {
        public Settings {
            if (keep < 1) {
                throw new IllegalArgumentException("백업 보관 개수는 1 이상이다");
            }
            referenceFiles = List.copyOf(referenceFiles);
            if (productVersion.isEmpty() || productVersion.length() > 64) {
                throw new IllegalArgumentException("제품 판은 1~64자다");
            }
            deviceName = deviceName.length() > 255 ? deviceName.substring(0, 255) : deviceName;
        }
    }

    /**
     * 누가 하나. 비밀이 아니다.
     *
     * @param userId 사용자 ID. 명령(clips-backup·clips-upgrade)이면 시스템 이름
     * @param system 사람이 아니라 시스템이 했다
     */
    public record Actor(String userId, boolean system, Optional<String> sourceIp, Optional<String> requestId) {
        public static Actor system(String name) {
            return new Actor(name, true, Optional.empty(), Optional.empty());
        }

        AuditActor audit() {
            AuditActor base = system ? AuditActor.system(userId) : AuditActor.user(userId);
            return new AuditActor(base.type(), base.id(), Optional.empty(), sourceIp, Optional.empty());
        }
    }

    private Backups(DataSource dataSource, List<BackupSection> sections, SecretCodec codec, Settings settings,
            AuditLog audit, Clock clock) {
        this.dataSource = dataSource;
        this.sections = List.copyOf(sections);
        this.codec = codec;
        this.settings = settings;
        this.audit = audit;
        this.clock = clock;
        this.store = new BackupStore(settings.dir());
    }

    /**
     * @param sections 범위. 등록 순서 = 아래 계층 먼저(BackupSection 계약). 이름이 겹치면 거절한다
     * @throws IllegalArgumentException 범위 이름이 겹친다·무늬 밖이다
     * @throws BackupException {@code STORAGE} 보관 디렉터리를 만들 수 없다
     */
    public static Backups open(DataSource dataSource, List<BackupSection> sections, SecretCodec codec, Settings settings,
            AuditLog audit, Clock clock) {
        Set<String> names = new java.util.HashSet<>();
        for (BackupSection section : sections) {
            if (!BackupSection.NAME.matcher(section.name()).matches() || !names.add(section.name())) {
                throw new IllegalArgumentException("백업 범위 이름이 무늬 밖이거나 겹친다: " + section.name());
            }
            if (section.tables().isEmpty()) {
                throw new IllegalArgumentException("백업 범위에 표가 없다: " + section.name());
            }
        }
        return new Backups(Objects.requireNonNull(dataSource), sections, Objects.requireNonNull(codec), settings,
                Objects.requireNonNull(audit), clock);
    }

    public int keep() {
        return settings.keep();
    }

    // ---------------------------------------------------------------- 목록

    /** 장비에 있는 백업(최근 것부터). */
    public List<BackupInfo> list() {
        return store.list();
    }

    public Optional<BackupInfo> find(String id) {
        return store.info(id);
    }

    /** 가장 최근에 **만든** 백업(올린 것 제외) — 시스템 정보의 "최근 백업 시각"(OP-R17). */
    public Optional<BackupInfo> lastCreated() {
        return store.list().stream().filter(info -> info.origin() == BackupInfo.Origin.CREATED).findFirst();
    }

    // ---------------------------------------------------------------- 만들기

    /**
     * 사용자 백업을 만들어 보관한다. 감사에 남긴다(암호는 남기지 않는다).
     *
     * @throws BackupException {@code PASSWORD_POLICY}·{@code STORAGE}·{@code INVALID_FILE}(상한)
     */
    public BackupInfo create(String password, Actor actor) {
        checkPassword(password);
        Instant now = now();
        String id = store.newId(now);
        BackupFormat.Header header = BackupFormat.newHeader(settings.productVersion(), now, settings.deviceName(),
                BackupFormat.Kdf.PASSWORD);
        Built built = build(header);
        byte[] file = seal(header, password, built.zip());
        BackupInfo info = new BackupInfo(id, BackupInfo.Origin.CREATED, now, now,
                actor.system() ? Optional.empty() : Optional.of(actor.userId()), settings.productVersion(),
                BackupFormat.FORMAT_VERSION, settings.deviceName(), file.length, true, built.counts());
        store.write(info, file);
        rotate();
        recordAudit("platform:backup:create", actor, id, Map.of("operation", "create", "size_bytes", (long) file.length));
        LOG.log(System.Logger.Level.INFO, "설정 백업을 만들었다: {0} ({1}바이트, 비밀 값 {2}개 중 풀지 못한 것 {3}개)", id,
                String.valueOf(file.length), String.valueOf(built.secrets()), String.valueOf(built.secretsMissing()));
        return info;
    }

    /**
     * 사용자 백업을 정한 파일로 쓴다(명령 {@code clips-backup create --out}). 보관 디렉터리에도 넣는다.
     *
     * @return 보관한 백업
     */
    public BackupInfo createTo(Path out, String password, Actor actor) {
        BackupInfo info = create(password, actor);
        copyOut(store.file(info.id()).orElseThrow(), out);
        return info;
    }

    /**
     * 업그레이드 전 내부 백업(§4.6.3): 장비 키에서 유도한 키로 잠가 정한 파일에 쓴다. 보관 디렉터리·화면 목록에는 넣지 않는다.
     *
     * @param deviceKey 장비 키(32 B, {@code DATA_ALERTING_SECRET_KEY}를 풀어 넣는다)
     */
    public void createInternal(Path out, byte[] deviceKey, Actor actor) {
        Instant now = now();
        BackupFormat.Header header = BackupFormat.newHeader(settings.productVersion(), now, settings.deviceName(),
                BackupFormat.Kdf.DEVICE_KEY);
        Built built = build(header);
        byte[] file = BackupFormat.seal(header, BackupFormat.deviceKey(deviceKey, header), built.zip());
        try {
            Path parent = out.toAbsolutePath().getParent();
            Path temp = Files.createTempFile(parent == null ? Path.of(".") : parent, ".backup-", ".part");
            try {
                Files.write(temp, file);
                Files.move(temp, out, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "내부 백업을 쓸 수 없다: " + out, e);
        }
        recordAudit("platform:backup:create", actor, "internal", Map.of("operation", "internal", "size_bytes",
                (long) file.length));
    }

    private record Built(byte[] zip, List<BackupInfo.SectionCount> counts, long secrets, long secretsMissing) {
    }

    private Built build(BackupFormat.Header header) {
        Map<String, byte[]> tables = new LinkedHashMap<>();
        List<BackupArchive.SectionEntry> entries = new ArrayList<>();
        List<BackupInfo.SectionCount> counts = new ArrayList<>();
        long secrets = 0;
        long missing = 0;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            // 범위 사이의 참조(장비 ↔ 로그 유형 ↔ 룰)가 어긋나지 않게 한 스냅샷으로 읽는다.
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setReadOnly(true);
            try {
                for (BackupSection section : sections) {
                    long version = TableCopier.schemaVersion(connection, section.historyTable());
                    List<BackupArchive.TableEntry> tableEntries = new ArrayList<>();
                    List<BackupInfo.TableCount> tableCounts = new ArrayList<>();
                    for (BackupTable table : section.tables()) {
                        TableCopier.Exported exported = TableCopier.export(connection, table, codec);
                        tables.put(table.name(), exported.jsonl());
                        tableEntries.add(new BackupArchive.TableEntry(table.name(), exported.rows(),
                                Digests.sha256Hex(exported.jsonl())));
                        tableCounts.add(new BackupInfo.TableCount(table.name(), exported.rows()));
                        secrets += exported.secrets();
                        missing += exported.secretsMissing();
                    }
                    List<BackupArchive.SequenceValue> sequences = new ArrayList<>();
                    for (String sequence : section.sequences()) {
                        sequences.add(TableCopier.readSequence(connection, sequence));
                    }
                    entries.add(new BackupArchive.SectionEntry(section.name(), version, tableEntries, sequences));
                    counts.add(new BackupInfo.SectionCount(section.name(), version, tableCounts));
                }
            } finally {
                connection.rollback();
            }
        } catch (SQLException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "설정 표를 읽을 수 없다: " + e.getSQLState(), e);
        }
        Map<String, byte[]> files = referenceFiles();
        BackupArchive.Manifest manifest = new BackupArchive.Manifest(BackupFormat.FORMAT_VERSION, header.productVersion(),
                header.createdAt(), header.deviceName(), entries, List.copyOf(files.keySet()), missing);
        byte[] zip = BackupArchive.write(manifest, tables, files);
        if (zip.length > BackupArchive.MAX_PLAIN_BYTES) {
            throw new BackupException(BackupException.Kind.INVALID_FILE, "설정 백업이 상한을 넘는다");
        }
        return new Built(zip, counts, secrets, missing);
    }

    /** 참고 사본(OP-Q7). 없거나 크거나 이름이 무늬 밖이면 건너뛴다 — 참고용이라 백업을 막지 않는다. */
    private Map<String, byte[]> referenceFiles() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (Path path : settings.referenceFiles()) {
            Path fileName = path.getFileName();
            String name = fileName == null ? "" : fileName.toString();
            try {
                if (!BackupArchive.FILE_NAME.matcher(name).matches() || files.containsKey(name)
                        || !Files.isRegularFile(path) || Files.size(path) > MAX_REFERENCE_FILE_BYTES) {
                    LOG.log(System.Logger.Level.WARNING, "참고 사본을 건너뛴다(없음·크기·이름): {0}", path);
                    continue;
                }
                files.put(name, Files.readAllBytes(path));
            } catch (IOException e) {
                LOG.log(System.Logger.Level.WARNING, "참고 사본을 읽지 못해 건너뛴다: {0}", path);
            }
        }
        return files;
    }

    private static byte[] seal(BackupFormat.Header header, String password, byte[] zip) {
        char[] chars = password.toCharArray();
        try {
            return BackupFormat.seal(header, BackupFormat.passwordKey(chars, header), zip);
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
    }

    // ---------------------------------------------------------------- 받기·올리기·지우기

    /**
     * 받을 파일. 감사에 남긴다.
     *
     * @throws BackupException {@code NOT_FOUND}
     */
    public Path download(String id, Actor actor) {
        Path file = store.file(id).orElseThrow(() -> new BackupException(BackupException.Kind.NOT_FOUND, "그런 백업이 없다"));
        recordAudit("platform:backup:export", actor, id, Map.of("operation", "download"));
        return file;
    }

    /**
     * 다른 장비의 백업 파일을 올린다. 머리만 확인한다(암호 없이) — 목록 칸은 확인되지 않은 값이다.
     *
     * @throws BackupException {@code TOO_LARGE}·{@code INVALID_FILE}
     */
    public BackupInfo upload(InputStream in, Actor actor) {
        byte[] file = BackupStore.readUpload(in);
        BackupFormat.Header header = BackupFormat.readHeader(file);
        if (header.kdf() != BackupFormat.Kdf.PASSWORD) {
            // 장비 키 백업은 그 장비의 clips-upgrade만 쓴다. 다른 장비에서는 열 수 없다.
            throw new BackupException(BackupException.Kind.INVALID_FILE, "업그레이드용 내부 백업은 올릴 수 없다");
        }
        Instant now = now();
        String id = store.newId(now);
        BackupInfo info = new BackupInfo(id, BackupInfo.Origin.UPLOADED, header.createdAt(), now,
                actor.system() ? Optional.empty() : Optional.of(actor.userId()), header.productVersion(),
                header.format(), header.deviceName(), file.length, false, List.of());
        store.write(info, file);
        rotate();
        recordAudit("platform:backup:write", actor, id, Map.of("operation", "upload", "size_bytes", (long) file.length));
        return info;
    }

    /** @return 지웠으면 {@code true}, 없었으면 {@code false} */
    public boolean delete(String id, Actor actor) {
        boolean deleted = store.delete(id);
        if (deleted) {
            recordAudit("platform:backup:write", actor, id, Map.of("operation", "delete"));
        }
        return deleted;
    }

    private void rotate() {
        for (String removed : store.rotate(settings.keep())) {
            LOG.log(System.Logger.Level.INFO, "보관 개수({0})를 넘어 오래된 백업을 지웠다: {1}",
                    String.valueOf(settings.keep()), removed);
        }
    }

    // ---------------------------------------------------------------- 복원

    /**
     * 미리 보기 또는 실행.
     *
     * @param apply {@code false}면 미리 보기(아무것도 바꾸지 않는다, 판이 맞지 않아도 보고서를 준다)
     * @throws BackupException {@code BUSY}·{@code NOT_FOUND}·{@code PASSWORD_POLICY}·{@code INVALID_FILE}·
     *         {@code WRONG_PASSWORD_OR_CORRUPT}·{@code INCOMPATIBLE}(실행만)·{@code STORAGE}
     */
    public RestoreReport restore(String id, String password, boolean apply, Actor actor) {
        checkPassword(password);
        if (!restoring.tryLock()) {
            throw new BackupException(BackupException.Kind.BUSY, "다른 복원이 돌고 있다");
        }
        try {
            byte[] file = store.read(id);
            BackupFormat.Header header = BackupFormat.readHeader(file);
            if (header.kdf() != BackupFormat.Kdf.PASSWORD) {
                throw new BackupException(BackupException.Kind.INVALID_FILE, "업그레이드용 내부 백업은 이 경로로 복원하지 않는다");
            }
            BackupArchive archive = open(file, header, password);
            return restore(id, archive, apply, actor);
        } finally {
            restoring.unlock();
        }
    }

    private static BackupArchive open(byte[] file, BackupFormat.Header header, String password) {
        char[] chars = password.toCharArray();
        byte[] plain;
        try {
            plain = BackupFormat.open(file, header, BackupFormat.passwordKey(chars, header));
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
        BackupArchive archive = BackupArchive.read(plain);
        BackupArchive.Manifest manifest = archive.manifest();
        if (!manifest.productVersion().equals(header.productVersion()) || !manifest.createdAt().equals(header.createdAt())
                || !manifest.deviceName().equals(header.deviceName())) {
            // 머리는 AAD로 묶였다 — 둘이 다르면 만든 쪽이 깨졌다.
            throw new BackupException(BackupException.Kind.INVALID_FILE, "머리와 manifest가 다르다");
        }
        return archive;
    }

    /** PostgreSQL 교착 희생자(트랜잭션 전체가 되돌려졌다). */
    static final String DEADLOCK_DETECTED = "40P01";

    /** 교착으로 되돌려진 복원을 다시 해 볼 횟수(처음 포함). */
    static final int RESTORE_ATTEMPTS = 3;

    /**
     * 복원 한 번. 교착 희생자가 되면 다시 한다 — 복원은 표를 하나씩 배타 잠금하는데, 그 사이 백그라운드 작업(보고서 예약·알람 평가 등)이
     * 다른 순서로 표를 읽으면 PostgreSQL이 한쪽을 되돌린다(40P01, CI에서 J42 후속 때 봤다). 되돌려진 트랜잭션은 아무것도 남기지 않으므로
     * 처음부터 다시 해도 같다. 다른 실패는 다시 하지 않는다.
     */
    private RestoreReport restore(String id, BackupArchive archive, boolean apply, Actor actor) {
        for (int attempt = 1;; attempt++) {
            try {
                return restoreOnce(id, archive, apply, actor);
            } catch (BackupException e) {
                if (!retryable(e) || attempt >= RESTORE_ATTEMPTS) {
                    throw e;
                }
                LOG.log(System.Logger.Level.WARNING, "복원이 교착으로 되돌려졌다 — 다시 한다({0}/{1})", attempt + 1, RESTORE_ATTEMPTS);
                try {
                    Thread.sleep(100L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** 다시 해도 되는 실패인가: DB 교착 희생자만. */
    static boolean retryable(BackupException failure) {
        return failure.kind() == BackupException.Kind.STORAGE && failure.getCause() instanceof SQLException sql
                && DEADLOCK_DETECTED.equals(sql.getSQLState());
    }

    private RestoreReport restoreOnce(String id, BackupArchive archive, boolean apply, Actor actor) {
        BackupArchive.Manifest manifest = archive.manifest();
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                Plan plan = plan(tx, archive);
                if (!apply) {
                    tx.rollback();
                    markVerified(id, manifest);
                    return report(id, manifest, plan, false, 0, false);
                }
                if (!plan.problems().isEmpty()) {
                    throw new BackupException(BackupException.Kind.INCOMPATIBLE, String.join("; ", plan.problems()));
                }
                long sealed = applyPlan(tx, archive, plan);
                recordRestoreAudit(tx, actor, id, manifest);
                tx.commit();
                afterCommit(manifest);
                markVerified(id, manifest);
                LOG.log(System.Logger.Level.INFO, "설정을 복원했다: {0} (원본 판 {1}, 만든 시각 {2}). 모든 세션이 끊겼다", id,
                        manifest.productVersion(), manifest.createdAt());
                return report(id, manifest, plan, true, sealed, true);
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "복원 중 DB 실패(아무것도 바뀌지 않았다): " + e.getSQLState(), e);
        }
    }

    /** 복원한 범위들에 커밋을 알린다(메모리 설정 다시 읽기). 실패는 복원을 되돌리지 않는다 — 이미 커밋했다. */
    private void afterCommit(BackupArchive.Manifest manifest) {
        for (BackupSection section : sections) {
            if (manifest.sections().stream().noneMatch(entry -> entry.name().equals(section.name()))) {
                continue;
            }
            try {
                section.afterCommit();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "복원 뒤 {0} 범위를 다시 읽지 못했다: {1}", section.name(),
                        e.getClass().getName());
            }
        }
    }

    /** 판 호환 검사 결과와 표마다의 지금 칸. */
    private record Plan(List<String> problems, List<RestoreReport.Section> sections,
            Map<String, List<TableCopier.Column>> currentColumns, Map<String, BackupSection> registered) {
    }

    private Plan plan(Connection tx, BackupArchive archive) throws SQLException {
        Map<String, BackupSection> registered = new LinkedHashMap<>();
        for (BackupSection section : sections) {
            registered.put(section.name(), section);
        }
        List<String> problems = new ArrayList<>();
        List<RestoreReport.Section> report = new ArrayList<>();
        Map<String, List<TableCopier.Column>> columns = new LinkedHashMap<>();
        for (BackupArchive.SectionEntry entry : archive.manifest().sections()) {
            BackupSection section = registered.get(entry.name());
            long current = section == null ? -1 : TableCopier.schemaVersion(tx, section.historyTable());
            if (section == null) {
                problems.add("이 장비가 모르는 범위다: " + entry.name());
            } else if (entry.schemaVersion() > current) {
                problems.add("범위 " + entry.name() + "의 백업 판(" + entry.schemaVersion() + ")이 이 장비(" + current
                        + ")보다 새롭다 — 새 판 장비에서 복원한다");
            }
            List<RestoreReport.Table> tables = new ArrayList<>();
            for (BackupArchive.TableEntry table : entry.tables()) {
                boolean known = section != null && section.tables().stream().anyMatch(t -> t.name().equals(table.table()));
                List<TableCopier.Column> currentColumns = known ? TableCopier.columns(tx, table.table()) : List.of();
                long currentRows = currentColumns.isEmpty() ? -1 : TableCopier.count(tx, table.table());
                if (!known || currentColumns.isEmpty()) {
                    problems.add("이 장비가 모르는 표다: " + table.table());
                } else {
                    Set<String> have = TableCopier.names(currentColumns);
                    for (String column : TableCopier.backupColumns(archive.table(table.table()))) {
                        if (!have.contains(column)) {
                            problems.add("표 " + table.table() + "에 이 장비가 모르는 칸이 있다: " + column);
                        }
                    }
                    columns.put(table.table(), currentColumns);
                }
                tables.add(new RestoreReport.Table(table.table(), table.rows(), currentRows));
            }
            report.add(new RestoreReport.Section(entry.name(), entry.schemaVersion(), current, tables));
        }
        return new Plan(problems, report, columns, registered);
    }

    /** 실제로 바꾼다(호출자의 트랜잭션). @return 다시 잠근 비밀 값 수 */
    private long applyPlan(Connection tx, BackupArchive archive, Plan plan) throws SQLException {
        List<BackupArchive.SectionEntry> entries = archive.manifest().sections();
        // 백업에 든 범위만 바꾼다. 순서는 등록 순서(아래 계층 먼저) — 백업의 순서를 믿지 않는다.
        List<BackupSection> involved = new ArrayList<>();
        for (BackupSection section : sections) {
            if (entries.stream().anyMatch(entry -> entry.name().equals(section.name()))) {
                involved.add(section);
            }
        }
        for (BackupSection section : involved) {
            for (String table : section.clearBeforeRestore()) {
                TableCopier.lock(tx, table);
            }
            for (BackupTable table : section.tables()) {
                TableCopier.lock(tx, table.name());
            }
        }
        for (BackupSection section : involved) {
            for (String table : section.clearBeforeRestore()) {
                TableCopier.deleteAll(tx, table);
            }
        }
        for (int i = involved.size() - 1; i >= 0; i--) {
            List<BackupTable> tables = involved.get(i).tables();
            for (int j = tables.size() - 1; j >= 0; j--) {
                TableCopier.deleteAll(tx, tables.get(j).name());
            }
        }
        long sealed = 0;
        for (BackupSection section : involved) {
            BackupArchive.SectionEntry entry = entries.stream().filter(e -> e.name().equals(section.name())).findFirst()
                    .orElseThrow();
            for (BackupTable table : section.tables()) {
                OptionalLong rows = entry.tables().stream().filter(t -> t.table().equals(table.name()))
                        .mapToLong(BackupArchive.TableEntry::rows).findFirst();
                if (rows.isEmpty()) {
                    // 옛 판 백업에 없던 표(이 판이 더한 표) — 비운 채 둔다. 범위를 통째로 바꾸는 규칙이다.
                    continue;
                }
                List<TableCopier.Column> columns = plan.currentColumns().get(table.name());
                TableCopier.Imported imported = TableCopier.insert(tx, table, columns, archive.table(table.name()),
                        rows.getAsLong(), codec);
                sealed += imported.secretsSealed();
                TableCopier.advanceOwnedSequences(tx, table.name(), columns);
            }
            for (BackupArchive.SequenceValue sequence : entry.sequences()) {
                if (section.sequences().contains(sequence.name())) {
                    TableCopier.writeSequence(tx, sequence);
                }
            }
        }
        for (BackupSection section : involved) {
            section.afterRestore(tx);
        }
        return sealed;
    }

    private void markVerified(String id, BackupArchive.Manifest manifest) {
        store.info(id).filter(info -> !info.verified()).ifPresent(info -> {
            List<BackupInfo.SectionCount> counts = new ArrayList<>();
            for (BackupArchive.SectionEntry entry : manifest.sections()) {
                List<BackupInfo.TableCount> tables = new ArrayList<>();
                for (BackupArchive.TableEntry table : entry.tables()) {
                    tables.add(new BackupInfo.TableCount(table.table(), table.rows()));
                }
                counts.add(new BackupInfo.SectionCount(entry.name(), entry.schemaVersion(), tables));
            }
            store.writeInfo(info.verifiedWith(counts));
        });
    }

    private static RestoreReport report(String id, BackupArchive.Manifest manifest, Plan plan, boolean apply, long sealed,
            boolean applied) {
        return new RestoreReport(apply, id, manifest.productVersion(), manifest.createdAt(), manifest.deviceName(),
                plan.problems().isEmpty(), plan.problems(), plan.sections(), manifest.files(), sealed,
                manifest.secretsMissing(), applied);
    }

    // ---------------------------------------------------------------- 감사·공통

    private void recordAudit(String action, Actor actor, String id, Map<String, Object> detail) {
        audit.record(event(action, actor, id, detail));
    }

    private void recordRestoreAudit(Connection tx, Actor actor, String id, BackupArchive.Manifest manifest) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("operation", "restore");
        detail.put("product_version", manifest.productVersion());
        detail.put("created_at", manifest.createdAt().toString());
        detail.put("device_name", manifest.deviceName());
        List<Object> counts = new ArrayList<>();
        for (BackupArchive.SectionEntry entry : manifest.sections()) {
            long rows = 0;
            for (BackupArchive.TableEntry table : entry.tables()) {
                rows += table.rows();
            }
            counts.add(Map.of("name", entry.name(), "rows", rows));
        }
        detail.put("sections", counts);
        audit.recordInTransaction(tx, event("platform:backup:restore", actor, id, detail));
    }

    private AuditEvent event(String action, Actor actor, String id, Map<String, Object> detail) {
        return new AuditEvent(audit.newEventId(), now(), actor.audit(), action, Optional.of("backup"), Optional.of(id),
                Optional.empty(), AUDIT_TENANT, OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(),
                Optional.of(new AuditEvent.AuditChange(Optional.empty(), Optional.of(Json.write(detail)), List.of())),
                actor.requestId(), Optional.empty());
    }

    private static void checkPassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_CHARS || password.length() > MAX_PASSWORD_CHARS) {
            throw new BackupException(BackupException.Kind.PASSWORD_POLICY,
                    "백업 암호는 " + MIN_PASSWORD_CHARS + "~" + MAX_PASSWORD_CHARS + "자다");
        }
    }

    private static void copyOut(Path from, Path out) {
        try {
            Files.copy(from, out, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "백업 파일을 " + out + "에 쓸 수 없다", e);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }
}
