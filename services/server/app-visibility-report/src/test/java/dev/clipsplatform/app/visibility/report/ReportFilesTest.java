package dev.clipsplatform.app.visibility.report;

// 결과 파일 영역(RP-N5·RP-D7): 경로는 server가 만든 값만, 임시 이름 → 이름 바꾸기, 정리(보관 기간·영역 상한·고아).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportFilesTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2027-12-28T00:00:00Z"), ZoneOffset.UTC);
    private static final String A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String C = "cccccccccccccccccccccccccccccccc";

    @Test
    @DisplayName("경로는 ID 무늬·고정 형식만 — 경로 조작을 거절한다")
    void rejectsTraversal(@TempDir Path dir) {
        ReportFiles files = new ReportFiles(dir);
        assertThrows(IllegalArgumentException.class, () -> files.path(0, "../../etc/passwd", "pdf"));
        assertThrows(IllegalArgumentException.class, () -> files.path(0, A, "exe"));
        assertThrows(IllegalArgumentException.class, () -> files.path(-1, A, "pdf"));
        assertEquals(dir.toAbsolutePath().normalize().resolve("0").resolve(A + ".pdf"), files.path(0, A, "pdf"));
    }

    @Test
    @DisplayName("쓰기 실패면 임시 파일도 남기지 않는다, 성공이면 sha256·크기")
    void writeIsAtomic(@TempDir Path dir) throws IOException {
        ReportFiles files = new ReportFiles(dir);
        assertThrows(IOException.class, () -> files.write(0, A, "pdf", out -> {
            out.write(1);
            throw new IOException("그리기 실패");
        }));
        try (var listing = Files.list(dir.resolve("0"))) {
            assertEquals(0, listing.count(), "반쯤 쓴 파일이 없다");
        }
        ReportFiles.Written written = files.write(0, A, "pdf", out -> out.write(new byte[] {1, 2, 3}));
        assertEquals(3, written.size());
        assertEquals("039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81", written.sha256());
    }

    @Test
    @DisplayName("정리: 보관 기간이 지난 것, 영역 상한을 넘으면 오래된 것부터, 기록 없는 고아 파일")
    void purge(@TempDir Path dir) throws IOException {
        ReportFiles files = new ReportFiles(dir);
        for (String id : List.of(A, B, C)) {
            files.write(0, id, "pdf", out -> out.write(new byte[100]));
        }
        files.write(0, "dddddddddddddddddddddddddddddddd", "pdf", out -> out.write(new byte[10]));
        Files.writeString(dir.resolve("0").resolve("notes.txt"), "모르는 이름은 건드리지 않는다");
        List<ReportStore.Run> runs = List.of(run(A, CLOCK.instant().minus(Duration.ofDays(400))),
                run(B, CLOCK.instant().minus(Duration.ofDays(10))), run(C, CLOCK.instant().minus(Duration.ofDays(1))));
        List<String> deleted = new ArrayList<>();
        int removed = files.purge(runs, id -> !id.startsWith("d"), CLOCK.instant().minus(Duration.ofDays(365)), 150,
                (run, at) -> deleted.add(run.id()), CLOCK);
        // A: 보관 기간 지남. 남은 B+C = 200 > 상한 150 → 오래된 B를 지운다. C는 남는다. d…는 고아.
        assertEquals(List.of(A, B), deleted);
        assertEquals(3, removed);
        assertFalse(Files.exists(files.path(0, A, "pdf")));
        assertFalse(Files.exists(files.path(0, B, "pdf")));
        assertTrue(Files.exists(files.path(0, C, "pdf")));
        assertTrue(Files.exists(dir.resolve("0").resolve("notes.txt")));
    }

    private static ReportStore.Run run(String id, Instant created) {
        ReportStore.Run base = ReportMailerTest.run();
        return new ReportStore.Run(id, 0, base.templateId(), base.templateTitle(), base.templateVersion(), base.from(),
                base.to(), base.compareFrom(), base.compareTo(), base.timeZone(), List.of(), List.of("pdf"),
                ReportStore.MANUAL, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), List.of(),
                Optional.empty(), ReportStore.SUCCEEDED, Optional.empty(), List.of(), 1, Optional.empty(), created,
                Optional.empty(), Optional.empty(), Optional.empty(),
                List.of(new ReportStore.FileRef("pdf", 100, "x", Optional.empty())), List.of(), Optional.empty());
    }
}
