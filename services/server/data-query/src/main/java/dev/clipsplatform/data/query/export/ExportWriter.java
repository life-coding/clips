package dev.clipsplatform.data.query.export;

// 원본을 파일로 흘려보낸다. 상한에 닿으면 끊고 어디까지 갔는지 남긴다 (SS-D16·SS-N8).

import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.RowSink;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.OptionalLong;

/**
 * 결과 행을 받아 파일에 쓰는 {@link RowSink}.
 *
 * <h2>메모리에 모으지 않는다 (SS-N8)</h2>
 *
 * 행을 받는 즉시 쓴다. 1 GiB를 힙에 올리면 S 프로파일(4c/16G)에서 ClickHouse가 쓸 메모리를 빼앗는다.
 * 버퍼는 64 KiB 하나뿐이다.
 *
 * <h2>상한에 닿으면 실패가 아니라 끊김이다 (SS-D16)</h2>
 *
 * {@link #accept}가 {@code false}를 돌려주면 엔진이 읽기를 멈춘다. 그때 <b>마지막으로 쓴 행의 시각</b>을
 * 남겨서 사용자가 거기서부터 이어받을 수 있게 한다. 남기지 않으면 1 GiB짜리 반쪽 파일만 생기고
 * 나머지를 가져올 방법이 없다.
 *
 * <p>스레드 안전하지 않다 — 작업 하나가 혼자 쓴다.
 */
public final class ExportWriter implements RowSink, AutoCloseable {

    /** 쓰기 버퍼. 작게 유지한다(위 SS-N8). */
    private static final int BUFFER_BYTES = 64 * 1024;

    private static final byte[] NEWLINE = {'\n'};

    private final OutputStream out;
    private final ExportFormat format;
    private final long maxBytes;

    private long bytes;
    private long rows;
    private boolean truncated;
    private long lastTimeMicros = -1;

    /**
     * @param file 쓸 파일. 이미 있으면 덮어쓴다 — 재시작 복구로 핸들러가 다시 돌 수 있다(ADR-0007 §결정 4)
     * @param format 형식
     * @param maxBytes 크기 상한
     */
    public ExportWriter(Path file, ExportFormat format, long maxBytes) throws IOException {
        this.format = java.util.Objects.requireNonNull(format, "format");
        this.maxBytes = maxBytes;
        this.out = new BufferedOutputStream(Files.newOutputStream(file,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING),
                BUFFER_BYTES);
    }

    /**
     * 파일 머리에 질의 조건을 적는다 (SS-R17 순서·완전성).
     *
     * <p>왜 적나: 내보낸 파일만 보고도 무엇인지 알 수 있어야 한다. 며칠 뒤 파일을 열었을 때 어느 기간
     * 어느 조건이었는지 모르면 증거로 쓸 수 없다.
     *
     * <p>원본 형식(`raw`)에서는 `#`으로 시작하는 주석 줄이다. 로그 줄 자체는 `#`으로 시작하지 않으므로
     * 섞이지 않는다.
     */
    public void writeHeader(String description) throws IOException {
        if (format == ExportFormat.RAW) {
            write(("# " + description.replace('\n', ' ') + '\n').getBytes(StandardCharsets.UTF_8));
        } else {
            write(("{\"_meta\":\"" + description.replace('"', '\'').replace('\n', ' ') + "\"}\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    @Override
    public boolean accept(ResultRow row) {
        byte[] line = lineOf(row);
        if (line.length == 0) {
            // 원본이 없는 행(묶음의 머리가 아니거나 attacks 원천 — SS-R16). 건너뛰되 건수에는 세지 않는다.
            return true;
        }
        // 이 줄을 쓰면 상한을 넘는가. **쓰기 전에** 본다 — 넘긴 뒤 자르면 줄이 반쪽으로 깨진다.
        if (bytes + line.length + 1 > maxBytes) {
            truncated = true;
            return false;
        }
        try {
            write(line);
            write(NEWLINE);
        } catch (IOException e) {
            // RowSink는 검사 예외를 던질 수 없다. 멈추고 close에서 드러낸다.
            truncated = true;
            return false;
        }
        rows++;
        lastTimeMicros = row.timeMicros();
        return true;
    }

    private byte[] lineOf(ResultRow row) {
        byte[] raw = row.raw().orElse(null);
        if (raw == null || raw.length == 0) {
            return new byte[0];
        }
        if (format == ExportFormat.RAW) {
            return raw;
        }
        // raw_ndjson: 원본 + 메타. 원본에 따옴표·역슬래시·제어문자가 섞여 있으므로 반드시 빠져나가기한다.
        String text = new String(raw, StandardCharsets.UTF_8);
        return ("{\"time_micros\":" + row.timeMicros() + ",\"raw\":\"" + escape(text) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** JSON 문자열 빠져나가기. 장비에서 온 줄은 전부 적대적이라고 본다(AGENTS.md §5.7). */
    private static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private void write(byte[] data) throws IOException {
        out.write(data);
        bytes += data.length;
    }

    /** 지금까지 쓴 바이트. 진행률 보고에 쓴다 — 단위가 상한과 같아야 한다(SS-D16). */
    public long bytes() {
        return bytes;
    }

    public long rows() {
        return rows;
    }

    /** 상한에 닿아 끊겼나. */
    public boolean truncated() {
        return truncated;
    }

    /**
     * 끊겼을 때 이어받을 자리. 마지막으로 **쓴** 행의 시각이다.
     *
     * <p>마지막으로 **읽은** 행이 아니라 쓴 행인 이유: 상한에 걸려 못 쓴 행은 아직 안 나간 것이므로,
     * 사용자가 그 시각부터 다시 요청해야 빠지는 것이 없다.
     */
    public OptionalLong resumeFromMicros() {
        return truncated && lastTimeMicros >= 0 ? OptionalLong.of(lastTimeMicros) : OptionalLong.empty();
    }

    /**
     * 마지막으로 쓴 행의 시각. 쓴 행이 없으면 빈 값.
     *
     * <p>{@link #resumeFromMicros}와 달리 이쪽이 끊지 않았어도 돌려준다 — 엔진이 커서 없이 끊었을 때 핸들러가
     * 이어받을 자리로 쓴다.
     */
    public OptionalLong lastWrittenMicros() {
        return lastTimeMicros >= 0 ? OptionalLong.of(lastTimeMicros) : OptionalLong.empty();
    }

    @Override
    public void close() throws IOException {
        out.close();
    }
}
