package dev.clipsplatform.data.query.export;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 내보내기 한 건의 결과 (jobs.yaml {@code ExportJobResult}).
 *
 * @param bytes 만들어진 파일 크기
 * @param rows 내보낸 건수. 참고용이고 <b>상한은 크기로만 건다</b>(SS-D16)
 * @param truncated 상한에 닿아 끊겼나
 * @param resumeFromMicros 끊긴 자리. 이 시각부터 다시 요청하면 이어받는다. 끊기지 않았으면 빈 값
 * @param downloadExpiresAt 결과 파일이 지워지는 시각 (SS-D18)
 * @param rangeClamped 요청 기간이 보관 기간 밖이라 범위를 잘랐나 (SS-D15)
 */
public record ExportResult(
        long bytes,
        long rows,
        boolean truncated,
        OptionalLong resumeFromMicros,
        Instant downloadExpiresAt,
        boolean rangeClamped) {

    public ExportResult {
        if (bytes < 0 || rows < 0) {
            throw new IllegalArgumentException("크기와 건수는 음수일 수 없다");
        }
        if (resumeFromMicros == null || downloadExpiresAt == null) {
            throw new IllegalArgumentException("resumeFromMicros·downloadExpiresAt은 null일 수 없다");
        }
        if (truncated && resumeFromMicros.isEmpty()) {
            // 끊겼는데 어디까지 갔는지 모르면 사용자가 이어받을 수 없다. 그러면 1 GiB짜리 반쪽 파일만 남는다.
            throw new IllegalArgumentException("끊긴 내보내기에는 이어받을 자리가 있어야 한다");
        }
    }

    /** 사람이 읽는 한 줄 요약. 화면이 그대로 쓸 수 있다. */
    public String summary() {
        String size = bytes >= 1024L * 1024 ? (bytes / (1024L * 1024)) + " MB" : bytes + " B";
        if (truncated) {
            return rows + "건 " + size + " — 상한에 닿아 끊김";
        }
        return rows + "건 " + size;
    }

    /** 결과를 jobs.yaml 모양의 JSON으로. 손으로 쓰는 이유는 이 계층에 JSON 라이브러리를 들이지 않기 위해서다. */
    public String toJson() {
        StringBuilder json = new StringBuilder(160);
        json.append("{\"bytes\":").append(bytes)
                .append(",\"rows\":").append(rows)
                .append(",\"truncated\":").append(truncated)
                .append(",\"download_expires_at\":\"").append(downloadExpiresAt).append('"')
                .append(",\"range_clamped\":").append(rangeClamped);
        if (resumeFromMicros.isPresent()) {
            json.append(",\"resume_from\":\"")
                    .append(Instant.EPOCH.plusNanos(resumeFromMicros.getAsLong() * 1000L))
                    .append('"');
        }
        return json.append('}').toString();
    }

    /** 끊기지 않고 끝난 결과. */
    public static ExportResult complete(long bytes, long rows, Instant expiresAt, boolean clamped) {
        return new ExportResult(bytes, rows, false, OptionalLong.empty(), expiresAt, clamped);
    }

    /** 상한에 닿아 끊긴 결과. */
    public static ExportResult truncatedAt(long bytes, long rows, long resumeFromMicros, Instant expiresAt,
            boolean clamped) {
        return new ExportResult(bytes, rows, true, OptionalLong.of(resumeFromMicros), expiresAt, clamped);
    }

    /** 없는 값 자리. */
    public static Optional<ExportResult> none() {
        return Optional.empty();
    }
}
