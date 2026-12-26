package dev.clipsplatform.data.alerting;

// 통지 발송기 (alerting.md §4.6, alerting.yaml "통지": 화면은 늘, 그 위에 룰의 메일·Webhook 채널).
//
// 발동 처리가 커밋한 뒤 넘긴 통지(Notice)를 비동기로 보낸다 — 발동 응답이 메일 서버를 기다리지 않게. 실패하면 1·5·30초 뒤
// 다시 보내고(3회), 끝내 실패하면 통지 실패 장애 알람(sys.notify_failure, 화면으로만)을 낸다(AL-R14). 모든 시도를
// notification_log에 남긴다(AL-N5 측정 근거, 30일 보관 — §4.8 추정).
//
// 재통지는 심각도가 오를 때만이다(AL-D23) — 그 판단은 발동 처리(FiringIntake)가 하고 여기서는 받은 것만 보낸다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.sql.DataSource;

/** 통지 발송기. 스레드 안전하다. {@link #close()}로 멈춘다. */
final class Notifier implements AutoCloseable {

    static final String EVENT_OPENED = "alert.opened";
    static final String EVENT_SEVERITY_RAISED = "alert.severity_raised";
    static final String EVENT_TEST = "channel.test";

    /** 재시도 간격(§4.6 "3회 재시도(1·5·30초)"). 첫 시도 + 3회 = 최대 4번. */
    static final List<Duration> RETRY_DELAYS = ChannelMail.RETRY_DELAYS;

    /** 통지 기록 보관(§4.8 "보관 30일(추정)"). */
    static final Duration LOG_RETENTION = Duration.ofDays(30);

    /** 정리 주기: 멱등 기록(10분 창)보다 짧으면 충분하다. */
    static final Duration HOUSEKEEPING_INTERVAL = Duration.ofMinutes(1);

    private static final System.Logger LOG = System.getLogger(Notifier.class.getName());

    /** 끝내 실패한 통지. 조립하는 쪽이 통지 실패 장애 알람으로 바꾼다. */
    record Failure(long tenantId, String channelId, String alertId) {
    }

    private final DataSource dataSource;
    private final Channels channels;
    private final WebhookSender webhook;
    private final SmtpSender smtp;
    private final ConsoleChannel console;
    private final AlertingMetrics metrics;
    private final Clock clock;
    private final Optional<String> publicUrl;
    private final Consumer<Failure> failures;
    private final Runnable housekeeping;
    private final List<Duration> retryDelays;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("alerting-notify-timer").factory());
    private final SecureRandom random = new SecureRandom();
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * @param publicUrl 콘솔 주소(console_url을 만든다). 없으면 console_url이 null이다
     * @param failures 끝내 실패한 통지를 받는 곳. 발송 스레드에서 부른다
     * @param housekeeping 주기 정리(멱등 기록). 1분마다 부른다
     * @param retryDelays 재시도 간격. 운영은 {@link #RETRY_DELAYS}, 끝내 실패하는 길을 짧게 보려는 테스트만 바꾼다
     */
    Notifier(DataSource dataSource, Channels channels, WebhookSender webhook, SmtpSender smtp, ConsoleChannel console,
            AlertingMetrics metrics, Clock clock, Optional<String> publicUrl, Consumer<Failure> failures,
            Runnable housekeeping, List<Duration> retryDelays) {
        this.dataSource = dataSource;
        this.channels = channels;
        this.webhook = webhook;
        this.smtp = smtp;
        this.console = console;
        this.metrics = metrics;
        this.clock = clock;
        this.publicUrl = publicUrl;
        this.failures = failures;
        this.housekeeping = housekeeping;
        this.retryDelays = List.copyOf(retryDelays);
    }

    /** 주기 정리를 시작한다. */
    void start() {
        timer.scheduleWithFixedDelay(this::cleanUp, HOUSEKEEPING_INTERVAL.toSeconds(),
                HOUSEKEEPING_INTERVAL.toSeconds(), TimeUnit.SECONDS);
    }

    /** 커밋된 통지들을 보낸다. 바로 돌아온다. */
    void dispatch(List<FiringIntake.Notice> notices) {
        for (FiringIntake.Notice notice : notices) {
            submit(() -> deliver(notice));
        }
    }

    /**
     * 시험 발송: 재시도 없이 한 번(alerting.yaml testNotificationChannel). 3초 상한이라 호출 스레드에서 기다린다.
     */
    Delivery test(Channels.Channel channel) {
        String deliveryId = newDeliveryId();
        JsonObject body = JsonObject.builder().put("schema_version", 1).put("event", EVENT_TEST)
                .put("delivery_id", deliveryId).put("sent_at", now().toString()).put("alert", Json.ofNull()).build();
        if (Channels.EMAIL.equals(channel.type())) {
            return smtp.send(channel, new SmtpSender.Mail("[알람] 시험 발송",
                    "알람 통지 채널 '" + channel.name() + "'의 시험 메일입니다.\n", deliveryId));
        }
        return webhook.send(channel, body.toJson(), deliveryId);
    }

    // ---------------------------------------------------------------- 발송

    private void deliver(FiringIntake.Notice notice) {
        Optional<JsonObject> alert = notice(notice);
        if (alert.isEmpty()) {
            return;
        }
        if (EVENT_OPENED.equals(notice.event())) {
            metrics.alertOpened();
        }
        AtomicBoolean first = new AtomicBoolean(true);
        // 화면 알림은 늘 간다(받는 사람이 없어도 — AL-R15). 블록하지 않으므로 먼저 넘긴다.
        String consoleId = newDeliveryId();
        String consoleBody = body(notice, alert.get(), consoleId).toJson();
        Delivery shown;
        try {
            console.publish(notice.tenantId(), consoleBody);
            shown = Delivery.ok(java.util.OptionalInt.empty(), 0);
        } catch (RuntimeException e) {
            // 화면 허브의 실패가 메일·Webhook 발송을 막지 않게 한다. 기록만 남긴다.
            shown = Delivery.failed("console", java.util.OptionalInt.empty(), 0, "화면 알림을 넘기지 못했다");
        }
        record(notice, Channels.CONSOLE, Channels.CONSOLE, consoleId, 1, shown, first);
        for (String channelId : notice.channels()) {
            Optional<Channels.Channel> channel = channels.find(notice.tenantId(), channelId);
            String deliveryId = newDeliveryId();
            if (channel.isEmpty() || !channel.get().enabled()) {
                record(notice, channelId, channel.map(Channels.Channel::type).orElse("unknown"), deliveryId, 1,
                        new Delivery(false, Optional.of("disabled"), java.util.OptionalInt.empty(), 0,
                                Optional.empty()), first, "skipped");
                continue;
            }
            attempt(notice, alert.get(), channel.get(), deliveryId, 1, first);
        }
    }

    private void attempt(FiringIntake.Notice notice, JsonObject alert, Channels.Channel channel, String deliveryId,
            int attempt, AtomicBoolean first) {
        Delivery result = Channels.EMAIL.equals(channel.type())
                ? smtp.send(channel, mail(notice, alert, deliveryId))
                : webhook.send(channel, body(notice, alert, deliveryId).toJson(), deliveryId);
        record(notice, channel.id(), channel.type(), deliveryId, attempt, result, first);
        if (result.delivered()) {
            return;
        }
        if (attempt <= retryDelays.size() && !closed.get()) {
            Duration delay = retryDelays.get(attempt - 1);
            try {
                timer.schedule(() -> submit(() -> attempt(notice, alert, channel, deliveryId, attempt + 1, first)),
                        delay.toMillis(), TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                // server가 닫히는 중이다. 재시도는 버린다 — 알람은 저장돼 있고 화면이 목록으로 보인다.
                LOG.log(System.Logger.Level.INFO, "닫는 중이라 재시도를 버린다: alert_id={0}", notice.alertId());
            }
            return;
        }
        LOG.log(System.Logger.Level.WARNING, "통지 끝내 실패: alert_id={0}, channel_id={1}, 분류={2}",
                notice.alertId(), channel.id(), result.category().orElse("-"));
        failures.accept(new Failure(notice.tenantId(), channel.id(), notice.alertId()));
    }

    private void record(FiringIntake.Notice notice, String channelId, String channelType, String deliveryId,
            int attempt, Delivery result, AtomicBoolean first) {
        record(notice, channelId, channelType, deliveryId, attempt, result, first,
                result.delivered() ? "delivered" : "failed");
    }

    private void record(FiringIntake.Notice notice, String channelId, String channelType, String deliveryId,
            int attempt, Delivery result, AtomicBoolean first, String outcome) {
        Duration sinceReceived = Duration.ofNanos(System.nanoTime() - notice.receivedNanos());
        if (result.delivered() && first.compareAndSet(true, false)) {
            metrics.firstHandover(sinceReceived);
        }
        if (!"skipped".equals(outcome)) {
            metrics.delivery(result.delivered());
        }
        try {
            Tx.plain(dataSource, "통지 기록", tx -> {
                try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.notification_log (alert_id, "
                        + "channel_id, channel_type, event, delivery_id, at, attempt, result, latency_ms, error_code, "
                        + "status_code) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                    statement.setString(1, notice.alertId());
                    statement.setString(2, channelId);
                    statement.setString(3, channelType);
                    statement.setString(4, notice.event());
                    statement.setString(5, deliveryId);
                    statement.setTimestamp(6, Timestamp.from(now()));
                    statement.setInt(7, attempt);
                    statement.setString(8, outcome);
                    statement.setLong(9, Math.max(0, sinceReceived.toMillis()));
                    FiringIntake.setText(statement, 10, result.category());
                    if (result.statusCode().isPresent()) {
                        statement.setInt(11, result.statusCode().getAsInt());
                    } else {
                        statement.setNull(11, java.sql.Types.INTEGER);
                    }
                    return statement.executeUpdate();
                }
            });
        } catch (AlertingStorageException e) {
            // 기록을 못 남겨도 발송 결과는 바뀌지 않는다. 원인 종류만 남긴다(접속 정보가 섞일 수 있다).
            LOG.log(System.Logger.Level.WARNING, "통지 기록 실패: alert_id={0}, 원인={1}", notice.alertId(),
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
        }
    }

    /** 통지 본문의 알람(AlertNotice). 알람이 그 사이 지워졌으면 빈 값. */
    private Optional<JsonObject> notice(FiringIntake.Notice notice) {
        try {
            return Tx.plain(dataSource, "통지할 알람 읽기", tx -> {
                try (PreparedStatement statement = tx.prepareStatement("SELECT " + AlertRows.COLUMNS
                        + " FROM data.alert WHERE id = ?")) {
                    statement.setString(1, notice.alertId());
                    try (ResultSet rows = statement.executeQuery()) {
                        if (!rows.next()) {
                            return Optional.<JsonObject>empty();
                        }
                        long site = rows.getLong("site_id");
                        boolean siteNull = rows.wasNull();
                        String title = rows.getString("rule_title");
                        String id = rows.getString("id");
                        return Optional.of(JsonObject.builder()
                                .put("id", id)
                                .put("tenant_id", rows.getLong("tenant_id"))
                                .put("site_id", siteNull ? Json.ofNull() : Json.of(site))
                                .put("rule_id", rows.getString("rule_id"))
                                .put("rule_version", rows.getInt("rule_version"))
                                .put("title", title.length() > 64 ? title.substring(0, 64) : title)
                                .put("kind", rows.getString("kind"))
                                .put("severity", rows.getString("severity"))
                                .put("previous_severity", Fields.nullableText(notice.previousSeverity()))
                                .put("scope_type", rows.getString("scope_type"))
                                .put("scope_id", rows.getString("scope_id"))
                                .put("scope_name", Json.ofNull())
                                .put("group_values", AlertRows.jsonArray(rows.getString("group_values")))
                                .put("count", rows.getLong("count"))
                                .put("first_at", AlertRows.time(rows.getTimestamp("first_at")))
                                .put("last_at", AlertRows.time(rows.getTimestamp("last_at")))
                                .put("late_evaluated", rows.getBoolean("late_evaluated"))
                                .put("console_url", Fields.nullableText(consoleUrl(publicUrl, id)))
                                .build());
                    }
                }
            });
        } catch (AlertingStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "통지할 알람을 읽지 못해 보내지 않는다: alert_id={0}", notice.alertId());
            return Optional.empty();
        }
    }

    /**
     * 콘솔의 알람 상세 주소(alerting.yaml "콘솔 링크"). 콘솔은 해시 라우팅이라 경로가 아니라 {@code #/monitor/alerts?alert=}로
     * 가리켜야 알람 화면이 그 알람의 패널을 연다 — {@code /alerts/<id>} 같은 경로는 기본 화면으로 떨어지고 id를 버린다.
     *
     * @param publicUrl 끝 {@code /}를 뗀 콘솔 주소(ServerConfig가 정리한다). 없으면 빈 값
     * @param alertId 알람 id. 질의 값으로 인코딩한다(지금 id는 안전한 글자뿐이지만 모양에 기대지 않는다)
     */
    static Optional<String> consoleUrl(Optional<String> publicUrl, String alertId) {
        return publicUrl.map(url -> url + "/#/monitor/alerts?alert="
                + URLEncoder.encode(alertId, StandardCharsets.UTF_8));
    }

    /** AlertNotification(Webhook·화면 본문). 원본 로그를 담지 않는다(§4.6). */
    private JsonObject body(FiringIntake.Notice notice, JsonObject alert, String deliveryId) {
        return JsonObject.builder().put("schema_version", 1).put("event", notice.event())
                .put("delivery_id", deliveryId).put("sent_at", now().toString()).put("alert", alert).build();
    }

    /** 메일 본문: 사람이 읽는 몇 줄. 묶음 키 값은 로그에서 온 값이라 그대로 글자로만 넣는다(평문 메일). */
    private static SmtpSender.Mail mail(FiringIntake.Notice notice, JsonObject alert, String deliveryId) {
        String severity = Fields.text(alert, "severity").orElse("");
        String title = Fields.text(alert, "title").orElse("");
        StringBuilder text = new StringBuilder();
        text.append(EVENT_SEVERITY_RAISED.equals(notice.event()) ? "알람 심각도가 올랐습니다.\n\n" :"새 알람이 났습니다.\n\n");
        text.append("룰: ").append(title).append(" (").append(Fields.text(alert, "rule_id").orElse("")).append(")\n");
        text.append("심각도: ").append(severity);
        notice.previousSeverity().ifPresent(previous -> text.append(" (이전 ").append(previous).append(')'));
        text.append('\n');
        text.append("대상: ").append(Fields.text(alert, "scope_type").orElse("")).append(' ')
                .append(Fields.text(alert, "scope_id").orElse("")).append('\n');
        JsonArray groups = Fields.array(alert, "group_values").orElse(JsonArray.of(List.of()));
        for (Json value : groups.items()) {
            if (value instanceof JsonObject group) {
                text.append("묶음 키: ").append(Fields.text(group, "field").orElse("")).append(" = ")
                        .append(Fields.text(group, "value").orElse("")).append('\n');
            }
        }
        text.append("건수: ").append(Fields.integer(alert, "count").orElse(0L)).append('\n');
        text.append("처음: ").append(Fields.text(alert, "first_at").orElse("")).append('\n');
        text.append("마지막: ").append(Fields.text(alert, "last_at").orElse("")).append('\n');
        Fields.text(alert, "console_url").ifPresent(url -> text.append("\n콘솔: ").append(url).append('\n'));
        return new SmtpSender.Mail("[알람] " + severity + " " + title, text.toString(), deliveryId);
    }

    private void submit(Runnable task) {
        try {
            workers.execute(task);
        } catch (RejectedExecutionException e) {
            // 닫는 중이다. 저장된 알람은 화면 목록으로 보인다.
            LOG.log(System.Logger.Level.INFO, "닫는 중이라 통지를 보내지 않는다");
        }
    }

    private void cleanUp() {
        try {
            housekeeping.run();
            Tx.plain(dataSource, "통지 기록 정리", tx -> {
                try (PreparedStatement statement = tx.prepareStatement("DELETE FROM data.notification_log WHERE at < ?")) {
                    statement.setTimestamp(1, Timestamp.from(now().minus(LOG_RETENTION)));
                    return statement.executeUpdate();
                }
            });
        } catch (RuntimeException e) {
            // 정리는 다음 주기에 다시 한다. 예약 작업이 예외로 끝나면 다음 실행이 취소되므로 여기서 받는다.
            LOG.log(System.Logger.Level.WARNING, "알람 정리 실패, 다음 주기에 다시 한다: {0}", e.getClass().getName());
        }
    }

    private String newDeliveryId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** 새 발송을 받지 않는다. 진행 중인 발송은 시간 상한(3초) 안에 끝나기를 잠깐 기다린다. 여러 번 불러도 된다. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        timer.shutdownNow();
        workers.shutdown();
        try {
            if (!workers.awaitTermination(WebhookSender.TIMEOUT.toMillis() + 1_000, TimeUnit.MILLISECONDS)) {
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workers.shutdownNow();
        }
    }
}
