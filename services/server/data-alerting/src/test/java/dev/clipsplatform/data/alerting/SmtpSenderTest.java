package dev.clipsplatform.data.alerting;

// 메일 발송: 가짜 SMTP 릴레이(루프백, 평문)와 대화한다. DATA 끝의 250 = 넘김(AL-D25), 거절 분류, STARTTLS 없는 인증 거절.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class SmtpSenderTest {

    /** 한 연결만 받는 가짜 릴레이. {@code rejectRecipient}면 RCPT에 550. */
    static final class FakeRelay implements AutoCloseable {
        final ServerSocket server;
        final List<String> lines = new CopyOnWriteArrayList<>();
        final Thread thread;

        FakeRelay(boolean rejectRecipient) throws IOException {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            thread = Thread.ofVirtual().start(() -> serve(rejectRecipient));
        }

        private void serve(boolean rejectRecipient) {
            try (Socket socket = server.accept();
                    BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                            StandardCharsets.UTF_8));
                    OutputStream out = socket.getOutputStream()) {
                write(out, "220 relay ready");
                boolean data = false;
                String line;
                while ((line = in.readLine()) != null) {
                    lines.add(line);
                    if (data) {
                        if (".".equals(line)) {
                            data = false;
                            write(out, "250 2.0.0 queued");
                        }
                        continue;
                    }
                    String upper = line.toUpperCase(java.util.Locale.ROOT);
                    if (upper.startsWith("EHLO")) {
                        write(out, "250-relay\r\n250 8BITMIME");
                    } else if (upper.startsWith("RCPT") && rejectRecipient) {
                        write(out, "550 no such user");
                    } else if (upper.startsWith("DATA")) {
                        data = true;
                        write(out, "354 go ahead");
                    } else if (upper.startsWith("QUIT")) {
                        write(out, "221 bye");
                        return;
                    } else {
                        write(out, "250 ok");
                    }
                }
            } catch (IOException e) {
                // 시험 릴레이다. 연결이 끊기면 끝낸다.
                return;
            }
        }

        private static void write(OutputStream out, String reply) throws IOException {
            out.write((reply + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    static Channels.Channel channel(int port, Optional<String> username) {
        JsonObject.Builder config = JsonObject.builder().put("smtp_host", "127.0.0.1").put("smtp_port", port)
                .put("starttls", false).put("from_address", "alerts@example.test")
                .put("recipients", Fields.textArray(List.of("soc@example.test", "oncall@example.test")));
        username.ifPresent(name -> config.put("username", name));
        return new Channels.Channel("ch-mail", 0, "mail", Channels.EMAIL, true, config.build(),
                Optional.of("dev-not-a-real-password"), Optional.empty(), Map.of(), Optional.empty(), Instant.EPOCH,
                Instant.EPOCH);
    }

    @Test
    void deliversAndEncodesSubjectAndBody() throws Exception {
        try (FakeRelay relay = new FakeRelay(false)) {
            Delivery result = new SmtpSender().send(channel(relay.port(), Optional.empty()),
                    new SmtpSender.Mail("[알람] high 제목\r\nBcc: evil@example.test", "본문 한 줄\n.\n둘째 줄", "m-1"));
            assertTrue(result.delivered(), () -> result.toString());
            assertEquals(250, result.statusCode().getAsInt());
            relay.thread.join(2000);
            List<String> lines = new ArrayList<>(relay.lines);
            assertTrue(lines.contains("MAIL FROM:<alerts@example.test>"));
            assertTrue(lines.contains("RCPT TO:<oncall@example.test>"));
            // 제목의 줄바꿈이 헤더를 끊지 못한다(인코딩된 단어).
            assertTrue(lines.stream().noneMatch(line -> line.startsWith("Bcc:")));
            String subject = lines.stream().filter(line -> line.startsWith("Subject: ")).findFirst().orElseThrow();
            String encoded = subject.substring("Subject: =?UTF-8?B?".length(), subject.length() - 2);
            assertTrue(new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8).startsWith("[알람] high"));
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("보고서 메일(H38): 받는 사람을 따로 주고 첨부를 multipart로, 파일 이름은 RFC 2231 UTF-8")
    void deliversAttachmentsToGivenRecipients() throws Exception {
        byte[] pdf = new byte[5000];
        for (int i = 0; i < pdf.length; i++) {
            pdf[i] = (byte) i;
        }
        ChannelMail.Attachment attachment = new ChannelMail.Attachment("보안 요약/2026\r\n\".pdf", "application/pdf", pdf);
        try (FakeRelay relay = new FakeRelay(false)) {
            Delivery result = new SmtpSender().send(channel(relay.port(), Optional.empty()),
                    new SmtpSender.Mail("[보안 요약] 2026-12-21 ~ 2026-12-27", "핵심 숫자", "run1initial", List.of(attachment)),
                    List.of("lead@example.test"));
            assertTrue(result.delivered(), () -> result.toString());
            relay.thread.join(2000);
            List<String> lines = new ArrayList<>(relay.lines);
            // 채널의 받는 사람(soc·oncall)이 아니라 준 받는 사람에게만(RP-D11).
            assertTrue(lines.contains("RCPT TO:<lead@example.test>"));
            assertTrue(lines.stream().noneMatch(line -> line.contains("soc@example.test")));
            String header = lines.stream().filter(line -> line.startsWith("Content-Type: multipart/mixed")).findFirst()
                    .orElseThrow();
            String boundary = header.substring(header.indexOf("boundary=\"") + 10, header.length() - 1);
            assertTrue(lines.contains("--" + boundary + "--"), "닫는 경계");
            String disposition = lines.stream().filter(line -> line.startsWith("Content-Disposition: attachment"))
                    .findFirst().orElseThrow();
            assertTrue(disposition.contains("filename*=UTF-8''%EB%B3%B4%EC%95%88"), disposition);
            assertFalse(disposition.contains("/") || disposition.contains("\r"), "경로 구분자·줄바꿈을 지운다: " + disposition);
            // 첨부 본문을 다시 풀면 원래 바이트다.
            int start = lines.indexOf(disposition) + 2;
            StringBuilder base64 = new StringBuilder();
            for (int i = start; !lines.get(i).startsWith("--"); i++) {
                base64.append(lines.get(i));
            }
            assertTrue(java.util.Arrays.equals(pdf, Base64.getDecoder().decode(base64.toString())));
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("DATA 시간 상한은 크기에 비례하고 60초에서 멈춘다(report.md §4.6)")
    void dataTimeoutGrowsWithSize() {
        assertEquals(SmtpSender.TIMEOUT, SmtpSender.dataTimeout(1000));
        assertEquals(java.time.Duration.ofSeconds(3 + 13), SmtpSender.dataTimeout(14_000_000));
        assertEquals(SmtpSender.DATA_TIMEOUT_MAX, SmtpSender.dataTimeout(Long.MAX_VALUE / 2));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("받는 사람 주소가 틀리면 SMTP 명령을 보내기 전에 거절한다(명령 주입 방지)")
    void rejectsBadRecipient() {
        Delivery result = new SmtpSender().send(channel(1, Optional.empty()), new SmtpSender.Mail("s", "b", "m"),
                List.of("a@example.test>\r\nRCPT TO:<evil@example.test"));
        assertFalse(result.delivered());
        assertFalse(ChannelMail.isAddress("x@y\r\n"));
        assertTrue(ChannelMail.isAddress("lead@example.test"));
    }

    @Test
    void rejectedRecipientIsSmtpRejected() throws Exception {
        try (FakeRelay relay = new FakeRelay(true)) {
            Delivery result = new SmtpSender().send(channel(relay.port(), Optional.empty()),
                    new SmtpSender.Mail("s", "b", "m-2"));
            assertFalse(result.delivered());
            assertEquals("smtp_rejected", result.category().orElseThrow());
            assertEquals(550, result.statusCode().getAsInt());
        }
    }

    @Test
    void refusesPasswordWithoutStarttls() {
        Delivery result = new SmtpSender().send(channel(1, Optional.of("relay-user")), new SmtpSender.Mail("s", "b", "m"));
        assertEquals("auth_failed", result.category().orElseThrow());
    }

    @Test
    void connectionRefused() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort();
        }
        Delivery result = new SmtpSender().send(channel(port, Optional.empty()), new SmtpSender.Mail("s", "b", "m"));
        assertEquals("connect_refused", result.category().orElseThrow());
    }
    @Test
    void tricklingRelayIsCutAtConversationDeadline() throws Exception {
        // 3초 안에 한 바이트씩 흘리는 릴레이: 응답 하나의 시간 상한은 매번 지키지만 대화 전체 마감에서 끊어야 한다.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread peer = Thread.ofVirtual().start(() -> {
                try (Socket socket = server.accept(); OutputStream out = socket.getOutputStream()) {
                    for (int i = 0; i < 2000; i++) {
                        out.write(i < 3 ? '2' : 'x');
                        out.flush();
                        Thread.sleep(200);
                    }
                } catch (Exception e) {
                    return;
                }
            });
            long started = System.nanoTime();
            Delivery result = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(15),
                    () -> new SmtpSender(java.time.Duration.ofSeconds(2), AddressPolicy.relay())
                            .send(channel(server.getLocalPort(), Optional.empty()), new SmtpSender.Mail("s", "b", "m-3")));
            assertEquals("timeout", result.category().orElseThrow());
            assertTrue(java.time.Duration.ofNanos(System.nanoTime() - started).toSeconds() < 8);
            peer.interrupt();
        }
    }

    @Test
    void linkLocalRelayIsBlockedBeforeConnecting() {
        JsonObject config = JsonObject.builder().put("smtp_host", "169.254.169.254").put("smtp_port", 25)
                .put("starttls", false).put("from_address", "alerts@example.test")
                .put("recipients", Fields.textArray(List.of("soc@example.test"))).build();
        Channels.Channel metadata = new Channels.Channel("ch-mail", 0, "mail", Channels.EMAIL, true, config,
                Optional.empty(), Optional.empty(), Map.of(), Optional.empty(), Instant.EPOCH, Instant.EPOCH);
        Delivery result = new SmtpSender().send(metadata, new SmtpSender.Mail("s", "b", "m-4"));
        assertEquals("address_blocked", result.category().orElseThrow());
    }
}
