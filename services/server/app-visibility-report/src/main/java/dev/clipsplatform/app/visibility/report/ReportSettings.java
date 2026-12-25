package dev.clipsplatform.app.visibility.report;

// 보고서 설정 (report.md §4.6·§4.7, RP-N1·N2·N6·N9, RP-D3·D5·D7). 조립(bootstrap)이 server 설정에서 만들어 넘긴다.

import dev.clipsplatform.platform.report.RenderLimits;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Optional;

/**
 * 보고서 설정. 불변이다.
 *
 * @param dir 결과 파일 영역({@code data.report.dir}). 내보내기 영역과 따로다(정리 규칙이 다르다 — §4.7)
 * @param zone 시스템 시간대(RP-N9 — 설치 때 정함, 기본 Asia/Seoul)
 * @param publicUrl 콘솔 주소(메일 링크). 없으면 링크 대신 "콘솔 Report › 이력"이라고 글로 적는다
 * @param keepFiles 파일 보관 기간(RP-D7 1년)
 * @param maxStoreBytes 결과 영역 전체 상한(RP-D7 5 GiB). 넘으면 오래된 파일부터 지운다
 * @param maxAttachmentBytes 메일 첨부 합계 상한(RP-D5 10 MiB, 원본 크기). 넘으면 링크만
 * @param queryTimeout 질의 하나의 시간 상한("보고서" 등급 — 실행 계층 기본값보다 낮다, RP-N2)
 * @param maxParallelQueries 보고서 하나 안에서 동시 질의 수(RP-N2 4 이하)
 * @param jobTimeout 생성 작업 하나의 강제 상한(RP-N1 5분)
 * @param retryDelay 예약 실행이 실패했을 때 다시 하기까지(RP-R9 5분)
 * @param missedRunLimit 놓친 실행을 보낼 수 있는 늦음 상한(RP-R4 24시간)
 */
public record ReportSettings(Path dir, ZoneId zone, Optional<String> publicUrl, Duration keepFiles, long maxStoreBytes,
        long maxAttachmentBytes, Duration queryTimeout, int maxParallelQueries, Duration jobTimeout,
        Duration retryDelay, Duration missedRunLimit, RenderLimits renderLimits) {

    /** RP-N9 기본 시간대. */
    public static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Seoul");
    /** RP-D7. */
    public static final Duration DEFAULT_KEEP = Duration.ofDays(365);
    public static final long DEFAULT_MAX_STORE_BYTES = 5L << 30;
    /** RP-D5. */
    public static final long DEFAULT_MAX_ATTACHMENT_BYTES = 10L << 20;
    /** RP-N1 예산: 질의 ≤ 40초(전체) — 질의 하나는 30초로 끊는다(추정, 측정 T8에서 다시 본다). */
    public static final Duration DEFAULT_QUERY_TIMEOUT = Duration.ofSeconds(30);
    /** RP-N2. */
    public static final int MAX_PARALLEL_QUERIES = 4;

    public ReportSettings {
        if (maxParallelQueries < 1 || maxParallelQueries > MAX_PARALLEL_QUERIES) {
            throw new IllegalArgumentException("보고서 동시 질의는 1~4다(RP-N2)");
        }
        if (maxStoreBytes < 1 || maxAttachmentBytes < 0 || keepFiles.isNegative() || keepFiles.isZero()) {
            throw new IllegalArgumentException("보고서 영역·첨부·보관 설정이 범위 밖이다");
        }
        publicUrl = publicUrl.map(url -> url.endsWith("/") ? url.substring(0, url.length() - 1) : url);
    }

    /** 명세 기본값으로 연다. */
    public static ReportSettings defaults(Path dir, ZoneId zone, Optional<String> publicUrl) {
        return new ReportSettings(dir, zone, publicUrl, DEFAULT_KEEP, DEFAULT_MAX_STORE_BYTES,
                DEFAULT_MAX_ATTACHMENT_BYTES, DEFAULT_QUERY_TIMEOUT, MAX_PARALLEL_QUERIES, Duration.ofMinutes(5),
                Duration.ofMinutes(5), Duration.ofHours(24), RenderLimits.defaults());
    }
}
