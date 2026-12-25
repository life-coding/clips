package dev.clipsplatform.app.visibility.report;

// 보고서 메일 (report.md §4.6, RP-R5·RP-R9, RP-D5·D11): 제목 "[템플릿 제목] 기간", 평문 본문(핵심 숫자 + 콘솔 링크),
// 첨부(고른 형식). 첨부 합계가 상한(기본 10 MiB, 원본 크기)을 넘으면 첨부 없이 링크만 보내고 이유를 적는다.
// 실패는 알림 채널 규칙(1·5·30초 뒤 다시 — AL-R14). HTML 메일은 보내지 않는다 — 장비 문자열이 HTML로 해석될 일을 없앤다(RP-N4).

import dev.clipsplatform.data.alerting.ChannelMail;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 메일 보내기. 스레드 안전하다(상태 없음). */
final class ReportMailer {

    /** 기다리기(테스트가 바꾼다 — 재시도 1·5·30초를 실제로 기다리지 않게). */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** MIME 유형(고정 값 — 외부 입력이 아니다). */
    private static final Map<String, String> CONTENT_TYPES = Map.of("pdf", "application/pdf", "xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    /**
     * 발송 결과.
     *
     * @param records 받는 사람별 기록(한 통에 모두라 결과는 같다)
     * @param reason 끝내 실패했으면 사람이 읽는 이유
     */
    record Outcome(boolean accepted, List<ReportStore.DeliveryRecord> records, Optional<String> reason) {
    }

    private final ChannelMail mail;
    private final ReportSettings settings;
    private final Sleeper sleeper;
    private final Clock clock;
    private final List<Duration> retryDelays;

    ReportMailer(ChannelMail mail, ReportSettings settings, Sleeper sleeper, Clock clock, List<Duration> retryDelays) {
        this.mail = mail;
        this.settings = settings;
        this.sleeper = sleeper;
        this.clock = clock;
        this.retryDelays = List.copyOf(retryDelays);
    }

    /**
     * 보고서를 보낸다.
     *
     * @param files 형식 → 만든 파일
     * @param keyNumbers 본문의 핵심 숫자 줄(템플릿의 숫자 타일 — RP-R5)
     * @param batch 발송 묶음 이름(실행의 처음 발송 {@code initial}, 다시 보내기는 그 작업 ID)
     * @throws InterruptedException 재시도를 기다리는 중 끊겼다
     */
    Outcome sendReport(ReportStore.Run run, String channelId, List<String> recipients, Map<String, Path> files,
            List<String> keyNumbers, String batch) throws InterruptedException {
        String period = ReportPeriods.describe(new WidgetQuery.Range(run.from(), run.to()),
                java.time.ZoneId.of(run.timeZone()));
        String subject = "[" + run.templateTitle() + "] " + period;
        long total = 0;
        for (Path file : files.values()) {
            total += size(file);
        }
        boolean attach = total <= settings.maxAttachmentBytes();
        List<ChannelMail.Attachment> attachments = new ArrayList<>();
        if (attach) {
            for (Map.Entry<String, Path> file : files.entrySet()) {
                try {
                    attachments.add(new ChannelMail.Attachment(run.templateTitle() + "_" + period.replace(" ~ ", "_")
                            + "." + file.getKey(), CONTENT_TYPES.get(file.getKey()), Files.readAllBytes(file.getValue())));
                } catch (IOException e) {
                    // 파일을 읽지 못하면 첨부 없이 링크로 보낸다 — 받는 사람은 콘솔에서 받을 수 있다.
                    attach = false;
                    attachments.clear();
                    break;
                }
            }
        }
        StringBuilder text = new StringBuilder();
        text.append(run.templateTitle()).append('\n');
        text.append("기간: ").append(period).append(" (").append(run.timeZone()).append(")\n");
        text.append("비교 기간: ").append(ReportPeriods.describe(new WidgetQuery.Range(run.compareFrom(), run.compareTo()),
                java.time.ZoneId.of(run.timeZone()))).append("\n\n");
        if (!keyNumbers.isEmpty()) {
            text.append("핵심 숫자 (지난 기간 대비)\n");
            for (String line : keyNumbers) {
                text.append("- ").append(line).append('\n');
            }
            text.append('\n');
        }
        if (!attach && !files.isEmpty()) {
            text.append("파일이 커서 첨부하지 않았다 — 콘솔 이력에서 받는다(첨부 상한 ")
                    .append(settings.maxAttachmentBytes() >> 20).append(" MiB).\n");
        }
        text.append(consoleLink(run)).append('\n');
        return send(run.tenantId(), channelId, recipients, subject, text.toString(), run.id() + batch, attachments,
                attach && !attachments.isEmpty(), batch);
    }

    /**
     * 생성 실패를 예약 소유자에게 알린다(RP-R9 ①). 받는 사람(상급자 등)에게는 보내지 않는다 — 소음이다(RP-D10).
     *
     * @throws InterruptedException 재시도를 기다리는 중 끊겼다
     */
    Outcome sendFailure(ReportStore.Run run, String channelId, String ownerEmail, String reason)
            throws InterruptedException {
        String subject = "[보고서 생성 실패] " + run.templateTitle();
        String text = run.templateTitle() + " 생성 실패 — 이유: " + reason + "\n"
                + "기간: " + ReportPeriods.describe(new WidgetQuery.Range(run.from(), run.to()), java.time.ZoneId.of(run.timeZone()))
                + "\n콘솔에서 다시 시도할 수 있다.\n" + consoleLink(run) + "\n";
        return send(run.tenantId(), channelId, List.of(ownerEmail), subject, text, run.id() + "failure", List.of(), false,
                "failure");
    }

    private Outcome send(long tenantId, String channelId, List<String> recipients, String subject, String text,
            String messageId, List<ChannelMail.Attachment> attachments, boolean attached, String batch)
            throws InterruptedException {
        ChannelMail.Result result = null;
        int attempts = 0;
        for (int i = 0; i <= retryDelays.size(); i++) {
            if (i > 0) {
                sleeper.sleep(retryDelays.get(i - 1));
            }
            attempts++;
            result = mail.send(tenantId, channelId, recipients, subject, text, messageId.replaceAll("[^A-Za-z0-9]", ""),
                    attachments);
            // 채널이 없거나 꺼졌으면 다시 해도 같다 — 기다리지 않는다.
            if (result.accepted() || result.category().filter("channel_unusable"::equals).isPresent()) {
                break;
            }
        }
        String outcome = result.accepted() ? "accepted" : result.category().filter(c -> c.equals("smtp_rejected")
                || c.equals("auth_failed")).isPresent() ? "rejected" : "failed";
        List<ReportStore.DeliveryRecord> records = new ArrayList<>();
        for (String recipient : recipients) {
            records.add(new ReportStore.DeliveryRecord(batch, recipient, outcome,
                    result.accepted() ? Optional.empty() : result.category(), attached, attempts, clock.instant()));
        }
        return new Outcome(result.accepted(), records, result.accepted() ? Optional.empty()
                : Optional.of(result.message().orElse("메일을 보내지 못했다")));
    }

    /** 콘솔 링크(로그인해야 열린다). 주소를 모르면 글로 적는다(§4.6 "링크"). */
    private String consoleLink(ReportStore.Run run) {
        return settings.publicUrl().map(url -> "콘솔에서 보기: " + url + "/#/report/history?run=" + run.id())
                .orElse("콘솔 Report › 이력에서 볼 수 있다.");
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            // 크기를 모르면 상한을 넘은 것으로 본다 — 첨부하지 않고 링크로 보낸다.
            return Long.MAX_VALUE / 4;
        }
    }
}
