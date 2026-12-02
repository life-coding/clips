package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Go writer와 Java writer가 같은 스트림의 writer 잠금으로 서로를 막는지 본다 (작업 C5 산출물 1).
 *
 * <p>Go 쪽은 {@code journal/go/internal/writerlockprobe}를 빌드해 <b>다른 프로세스</b>로 띄운다. 잠금은
 * OS 파일 잠금이라 같은 프로세스 안에서는 언어 간 교차를 볼 수 없다.
 *
 * <p><b>Go 툴체인이 없으면 건너뛴다.</b> CI의 java 잡에는 Go가 없다(.github/workflows/ci.yml) — 다른 언어
 * 호환 테스트가 픽스처를 쓰는 것과 같은 사정이다. 잠금은 픽스처로 대신할 수 없으므로 두 툴체인이 다 있는
 * 개발 PC(Linux·Windows)에서 돈다. 결과는 C5 결과 절에 적는다.
 */
class CrossLanguageWriterLockTest {

    private static final long TIMEOUT_SECONDS = 60;

    @TempDir
    static Path probeDir;

    private static Path probe;

    @TempDir
    Path base;

    @BeforeAll
    static void buildProbe() throws Exception {
        Path repoRoot = Path.of(System.getProperty("clips.repoRoot", "../.."));
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        probe = probeDir.resolve(windows ? "writerlockprobe.exe" : "writerlockprobe");
        ProcessBuilder pb = new ProcessBuilder("go", "build", "-o", probe.toString(),
                "./journal/go/internal/writerlockprobe")
                .directory(repoRoot.toFile())
                .redirectErrorStream(true);
        // go.work가 요구하는 버전과 다른 go가 있으면 내려받으러 가지 않고 실패하게 한다(단위 테스트는
        // 네트워크에 의존하지 않는다, AGENTS.md §6).
        pb.environment().put("GOTOOLCHAIN", "local");
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            Assumptions.abort("Go 툴체인이 없어 Go↔Java 잠금 교차 테스트를 건너뛴다: " + e.getMessage());
            return;
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(5, TimeUnit.MINUTES), "go build가 끝나지 않는다");
        if (p.exitValue() != 0) {
            // 버전이 맞지 않는 go는 "없는 것"과 같다. 그 밖의 빌드 실패는 진짜 문제다.
            Assumptions.assumeFalse(out.contains("GOTOOLCHAIN") || out.contains("requires go"),
                    "Go 버전이 go.work와 맞지 않아 건너뛴다: " + out);
            throw new AssertionError("writerlockprobe 빌드 실패:\n" + out);
        }
    }

    @Test
    void goHoldsThenJavaIsLockedOut() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        Process go = start("hold");
        try (BufferedReader out = reader(go)) {
            assertEquals("HELD", out.readLine(), "Go가 잠금을 잡지 못했다");
            JournalWriteException e = assertThrows(JournalWriteException.class, () -> JournalWriter.open(cfg));
            assertEquals(JournalWriteException.Reason.LOCKED, e.reason(), e.getMessage());
        } finally {
            go.getOutputStream().close(); // Go에게 끝내라고 알린다(stdin EOF)
            assertTrue(go.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Go가 끝나지 않는다");
        }
        assertEquals(0, go.exitValue(), "Go Close 실패");

        // Go가 놓으면 Java가 열고, Go가 만든 세그먼트에 이어 쓴다.
        try (JournalWriter w = JournalWriter.open(cfg)) {
            w.append(WriterTestSupport.fixtureRecord(new JournalRecordBuilder(), 0));
            w.commit();
        }
    }

    @Test
    void javaHoldsThenGoIsLockedOut() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals("LOCKED", runTry(), "Java가 잡고 있는데 Go가 열었다");
            w.append(WriterTestSupport.fixtureRecord(new JournalRecordBuilder(), 0));
            w.commit();
        }
        // Java가 놓으면 Go가 열고 Java가 만든 세그먼트를 복구한다.
        assertEquals("OPENED", runTry(), "Java가 놓았는데 Go가 열지 못했다");
    }

    private Process start(String mode) throws IOException {
        Path root = base.resolve("primary");
        Files.createDirectories(root);
        return new ProcessBuilder(List.of(probe.toString(), root.toString(), mode))
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    private String runTry() throws Exception {
        Process go = start("try");
        go.getOutputStream().close();
        String line;
        try (BufferedReader out = reader(go)) {
            line = out.readLine();
        }
        assertTrue(go.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Go가 끝나지 않는다");
        assertEquals(0, go.exitValue(), "Go 실패: " + line);
        return line;
    }

    private static BufferedReader reader(Process p) {
        return new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
    }
}
