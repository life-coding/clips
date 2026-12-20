package dev.clipsplatform.data.ingest.parse;

import static org.junit.jupiter.api.Assertions.fail;

import dev.clipsplatform.data.journal.FieldView;
import dev.clipsplatform.data.journal.JournalFormatException;
import dev.clipsplatform.data.journal.JournalRecordDecoder;
import dev.clipsplatform.data.journal.JournalRecordView;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** 파서 테스트 공용: 저장소 루트, 골든 줄, 레코드 디코딩. Go 구현의 golden_test.go·parser_test.go 도우미와 같은 일. */
public final class ParseTestSupport {

    /** 테스트마다 다시 만들지 않는다. 불변이다. */
    public static final Catalog CATALOG = Catalog.build();

    private ParseTestSupport() {
    }

    /** 저장소 루트(빌드가 clips.repoRoot로 넘긴다). */
    public static Path repoRoot() {
        String root = System.getProperty("clips.repoRoot");
        if (root == null) {
            fail("clips.repoRoot 시스템 속성이 없다. Gradle로 돌린다");
        }
        return Path.of(root);
    }

    /** schema/golden/&lt;module&gt;/input.txt의 줄(끝 줄바꿈 제외). */
    public static byte[] goldenLine(String module) {
        try {
            byte[] b = Files.readAllBytes(repoRoot().resolve("schema/golden").resolve(module).resolve("input.txt"));
            int n = b.length;
            while (n > 0 && (b[n - 1] == '\n' || b[n - 1] == '\r')) {
                n--;
            }
            return Arrays.copyOf(b, n);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Catalog.ModuleDef module(String key) {
        for (Catalog.ModuleDef m : CATALOG.modules()) {
            if (m.key().equals(key)) {
                return m;
            }
        }
        throw new AssertionError("모듈 %s가 catalog에 없다".formatted(key));
    }

    /** 골든과 같은 맥락: 파서 정의의 첫 장비 종류, 테넌트·사이트·장비 0. */
    public static Source sourceFor(Catalog.ModuleDef m) {
        return new Source(m.parser(), 0, 0, 0, m.parser().firstDeviceTypeCode(), 0);
    }

    /** 레코드 하나를 쓴 결과. */
    public record Parsed(byte[] bytes, Outcome outcome, LineParser parser) {
        public JournalRecordView record() {
            return decode(bytes);
        }
    }

    public static Parsed parse(LineParser p, byte[] line, Source src, long recvTimeUs) {
        ByteSink dst = new ByteSink(1024);
        Outcome out = new Outcome();
        p.appendRecord(dst, line, 0, line.length, src, recvTimeUs, out);
        return new Parsed(Arrays.copyOf(dst.array(), dst.length()), out, p);
    }

    public static Parsed parse(byte[] line, Catalog.ModuleDef m) {
        return parse(new LineParser(CATALOG, 1 << 20), line, sourceFor(m), 1);
    }

    /** 생성 코드 대신 Journal Java 디코더로 다시 읽는다. 문자열은 올바른 UTF-8인지도 본다(Go가 거절하므로). */
    public static JournalRecordView decode(byte[] b) {
        JournalRecordView v = new JournalRecordView();
        try {
            new JournalRecordDecoder().decode(b, 0, b.length, v);
        } catch (JournalFormatException e) {
            throw new AssertionError("레코드를 읽지 못한다: " + e.getMessage(), e);
        }
        for (int i = 0; i < v.fieldCount(); i++) {
            FieldView f = v.field(i);
            if (f.kind() == FieldView.Kind.STR) {
                requireUtf8(f.bytesArray(), f.bytesOffset(), f.bytesLength());
            } else if (f.kind() == FieldView.Kind.STR_LIST) {
                for (int k = 0; k < f.stringListSize(); k++) {
                    requireUtf8(f.bytesArray(), f.stringListOffset(k), f.stringListLength(k));
                }
            }
        }
        return v;
    }

    private static void requireUtf8(byte[] b, int off, int len) {
        int end = off + len;
        for (int i = off; i < end; ) {
            int r = Utf8.runeLength(b, i, end);
            if (r == 0) {
                throw new AssertionError("올바른 UTF-8이 아닌 문자열 필드");
            }
            i += r;
        }
    }

    /** field_id의 필드. 없으면 null. */
    public static FieldView field(JournalRecordView v, int id) {
        return v.findField(id);
    }

    public static String str(JournalRecordView v, int id) {
        FieldView f = v.findField(id);
        return f == null ? null : f.stringValue();
    }
}
