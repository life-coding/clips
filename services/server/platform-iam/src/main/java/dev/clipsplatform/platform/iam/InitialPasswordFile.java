package dev.clipsplatform.platform.iam;

// 최상위 관리자 1회용 비밀번호 파일 (docs/spec/access.md §4.3.5, AC-D10). 설치 안내가 이 파일을 읽으라고 알린다.

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * 파일 하나. 스레드 안전하지 않다 — 기동·복구 명령·비밀번호 변경이 드물게 부른다.
 *
 * <p>권한은 {@code 0600}(소유자만 읽기·쓰기)이다. <b>만들 때 권한을 붙여</b> 연다 — 만든 뒤 바꾸면 그 사이에 다른 사용자가
 * 읽을 수 있다. POSIX가 아닌 파일 시스템(개발 PC의 Windows)에서는 권한을 붙일 수 없어 경고만 남긴다. 소유자({@code root})는
 * 파일을 만든 프로세스의 사용자다 — 설치 스크립트(D-a)가 정한다.
 */
final class InitialPasswordFile {

    private static final System.Logger LOG = System.getLogger(InitialPasswordFile.class.getName());

    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    private final Path path;

    InitialPasswordFile(Path path) {
        this.path = path.toAbsolutePath().normalize();
    }

    Path path() {
        return path;
    }

    /**
     * 비밀번호를 쓴다. 있던 파일은 지우고 새로 만든다(복구 명령이 다시 쓸 때).
     *
     * @throws IOException 쓸 수 없다. 메시지에 비밀번호를 담지 않는다
     */
    void write(String password) throws IOException {
        Path parent = path.getParent();
        if (parent == null) {
            throw new IOException("1회용 비밀번호 파일 경로에 디렉터리가 없다: " + path);
        }
        Files.createDirectories(parent);
        Files.deleteIfExists(path);
        boolean posix = Files.getFileStore(parent).supportsFileAttributeView("posix");
        FileAttribute<?>[] attributes = posix
                ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(OWNER_ONLY)}
                : new FileAttribute<?>[0];
        try {
            Files.createFile(path, attributes);
        } catch (FileAlreadyExistsException e) {
            // 지운 뒤 다른 프로세스가 먼저 만들었다. 그 파일을 덮어쓰지 않는다 — 권한을 믿을 수 없다.
            throw new IOException("1회용 비밀번호 파일이 동시에 만들어졌다: " + path, e);
        }
        if (!posix) {
            LOG.log(System.Logger.Level.WARNING, "이 파일 시스템은 POSIX 권한을 지원하지 않아 0600을 붙이지 못했다: {0}",
                    path);
        }
        try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            writer.write(password);
            writer.write('\n');
        }
    }

    /** 지운다. 없으면 아무것도 하지 않는다. 실패는 경고만 남긴다 — 비밀번호는 이미 바뀌어 파일의 값은 쓸모가 없다. */
    void delete() {
        try {
            if (Files.deleteIfExists(path)) {
                LOG.log(System.Logger.Level.INFO, "1회용 비밀번호 파일을 지웠다: {0}", path);
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "1회용 비밀번호 파일을 지우지 못했다: {0} ({1})", path,
                    e.getClass().getName());
        }
    }
}
