package dev.clipsplatform.app.visibility.report;

// 보고서 메일: 첨부 합계 상한을 넘으면 링크만(RP-D5), 실패는 1·5·30초 규칙대로 다시(AL-R14), 꺼진 채널은 다시 하지 않는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.alerting.ChannelMail;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportMailerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-28T00:00:05Z"), ZoneOffset.UTC);

    /** 보낸 것을 기록하는 가짜 채널 메일. {@code failures}번 실패한 뒤 넘긴다. */
    static final class FakeMail implements ChannelMail {
        record Sent(List<String> recipients, String subject, String text, List<Attachment> attachments) {
        }

        final List<Sent> sent = new ArrayList<>();
        int failures;
        Optional<String> unusable = Optional.empty();

        @Override
        public Optional<String> unusable(long tenantId, String channelId) {
            return unusable;
        }

        @Override
        public synchronized Result send(long tenantId, String channelId, List<String> recipients, String subject,
                String text, String messageId, List<Attachment> attachments) {
            if (unusable.isPresent()) {
                return new Result(false, Optional.of("channel_unusable"), unusable);
            }
            sent.add(new Sent(recipients, subject, text, attachments));
            if (failures > 0) {
                failures--;
                return new Result(false, Optional.of("timeout"), Optional.of("정한 시간 안에 답이 없다"));
            }
            return new Result(true, Optional.empty(), Optional.empty());
        }
    }

    static ReportStore.Run run() {
        return new ReportStore.Run("0123456789abcdef0123456789abcdef", 0, "report.summary", "보안 요약", "v0",
                Instant.parse("2026-12-20T15:00:00Z"), Instant.parse("2026-12-27T15:00:00Z"),
                Instant.parse("2026-12-13T15:00:00Z"), Instant.parse("2026-12-20T15:00:00Z"), "Asia/Seoul", List.of(),
                List.of("pdf", "xlsx"), ReportStore.SCHEDULE, Optional.of("sched1"), Optional.empty(), Optional.empty(),
                Optional.of("mail1"), List.of("lead@example.test"), Optional.empty(), ReportStore.SUCCEEDED,
                Optional.empty(), List.of(), 1, Optional.empty(), CLOCK.instant(), Optional.empty(), Optional.empty(),
                Optional.empty(), List.of(), List.of(), Optional.empty());
    }

    private static ReportSettings settings(Path dir, long attachMax) {
        ReportSettings d = ReportSettings.defaults(dir, ReportFixture.SEOUL, Optional.of("https://console.example.test/"));
        return new ReportSettings(d.dir(), d.zone(), d.publicUrl(), d.keepFiles(), d.maxStoreBytes(), attachMax,
                d.queryTimeout(), d.maxParallelQueries(), d.jobTimeout(), d.retryDelay(), d.missedRunLimit(),
                d.renderLimits());
    }

    @Test
    @DisplayName("상한 안이면 붙이고, 제목·본문에 기간·핵심 숫자·콘솔 링크")
    void attaches(@TempDir Path dir) throws Exception {
        Path pdf = Files.write(dir.resolve("a.pdf"), new byte[2048]);
        FakeMail mail = new FakeMail();
        List<Duration> slept = new ArrayList<>();
        ReportMailer mailer = new ReportMailer(mail, settings(dir, 10L << 20), slept::add, CLOCK, ChannelMail.RETRY_DELAYS);
        ReportMailer.Outcome outcome = mailer.sendReport(run(), "mail1", List.of("lead@example.test", "cto@example.test"),
                Map.of("pdf", pdf), List.of("차단: 1,200 (지난 기간 1,000 · +20.0%)"), "initial");
        assertTrue(outcome.accepted());
        assertEquals(2, outcome.records().size(), "받는 사람마다 한 줄");
        assertTrue(outcome.records().stream().allMatch(ReportStore.DeliveryRecord::attached));
        FakeMail.Sent sent = mail.sent.get(0);
        assertEquals("[보안 요약] 2026-12-21 ~ 2026-12-27", sent.subject());
        assertTrue(sent.text().contains("차단: 1,200"));
        assertTrue(sent.text().contains("https://console.example.test/#/report/history?run="));
        assertEquals(1, sent.attachments().size());
        assertEquals("application/pdf", sent.attachments().get(0).contentType());
        assertTrue(slept.isEmpty());
    }

    @Test
    @DisplayName("첨부 합계가 상한을 넘으면 첨부 없이 링크만, 이유를 적는다(RP-D5)")
    void linkOnlyOverCap(@TempDir Path dir) throws Exception {
        Path pdf = Files.write(dir.resolve("a.pdf"), new byte[4096]);
        FakeMail mail = new FakeMail();
        ReportMailer mailer = new ReportMailer(mail, settings(dir, 1024), ignored -> { }, CLOCK, ChannelMail.RETRY_DELAYS);
        ReportMailer.Outcome outcome = mailer.sendReport(run(), "mail1", List.of("lead@example.test"), Map.of("pdf", pdf),
                List.of(), "initial");
        assertTrue(outcome.accepted());
        assertFalse(outcome.records().get(0).attached());
        assertTrue(mail.sent.get(0).attachments().isEmpty());
        assertTrue(mail.sent.get(0).text().contains("파일이 커서 첨부하지 않았다"));
    }

    @Test
    @DisplayName("실패는 1·5·30초 뒤 다시, 끝내 실패하면 이유와 시도 수")
    void retries(@TempDir Path dir) throws Exception {
        FakeMail mail = new FakeMail();
        mail.failures = 10;
        List<Duration> slept = new ArrayList<>();
        ReportMailer mailer = new ReportMailer(mail, settings(dir, 10L << 20), slept::add, CLOCK, ChannelMail.RETRY_DELAYS);
        ReportMailer.Outcome outcome = mailer.sendReport(run(), "mail1", List.of("lead@example.test"), Map.of(), List.of(),
                "initial");
        assertFalse(outcome.accepted());
        assertEquals(ChannelMail.RETRY_DELAYS, slept);
        assertEquals(4, outcome.records().get(0).attempts());
        assertEquals("failed", outcome.records().get(0).result());
        assertEquals(Optional.of("timeout"), outcome.records().get(0).category());
    }

    @Test
    @DisplayName("쓸 수 없는 채널(꺼짐·없음)은 다시 하지 않는다")
    void unusableChannel(@TempDir Path dir) throws Exception {
        FakeMail mail = new FakeMail();
        mail.unusable = Optional.of("알림 채널이 꺼져 있다");
        List<Duration> slept = new ArrayList<>();
        ReportMailer mailer = new ReportMailer(mail, settings(dir, 10L << 20), slept::add, CLOCK, ChannelMail.RETRY_DELAYS);
        ReportMailer.Outcome outcome = mailer.sendFailure(run(), "mail1", "owner@example.test", "질의 시간 초과");
        assertFalse(outcome.accepted());
        assertTrue(slept.isEmpty());
        assertEquals(Optional.of("알림 채널이 꺼져 있다"), outcome.reason());
    }

    @Test
    @DisplayName("받기 파일 이름: ASCII 대체 + UTF-8, 경로·제어 문자 없음(RP-N5)")
    void contentDisposition() {
        String header = ReportApi.contentDisposition("보안/요약\r\n\"x\"_2026-12-21", "pdf");
        assertTrue(header.startsWith("attachment; filename=\"report.pdf\"; filename*=UTF-8''"), header);
        assertFalse(header.contains("/") && header.indexOf('/') > header.indexOf("''"), header);
        assertFalse(header.contains("\r") || header.contains("\n"));
        assertTrue(header.endsWith(".pdf"));
    }

    @Test
    @DisplayName("이력 커서는 왕복하고, 틀린 커서는 거절한다")
    void cursor() {
        ReportStore.Run run = run();
        ReportStore.Cursor cursor = ReportApi.decodeCursor(ReportApi.encodeCursor(run));
        assertEquals(run.createdAt(), cursor.createdAt());
        assertEquals(run.id(), cursor.id());
        assertEquals(null, ReportApi.decodeCursor("!!!"));
        assertEquals(null, ReportApi.decodeCursor(java.util.Base64.getUrlEncoder().encodeToString("1:../x".getBytes(
                java.nio.charset.StandardCharsets.US_ASCII))));
    }
}
