package dev.clipsplatform.data.alerting;

// 메일 발송: SMTP 릴레이로 한 통 (alerting.md §4.6, MG-D4). "넘김"은 DATA 끝의 250이다(AL-D25).
//
// 왜 직접 쓰나: 필요한 것은 릴레이 하나에 평문 메일 한 통(EHLO → STARTTLS → AUTH PLAIN → MAIL/RCPT/DATA)뿐이다. 메일
// 라이브러리(Jakarta Mail 등)는 이 하나를 위해 의존성을 늘린다(AGENTS.md §8).
// 안전: 상대 서버의 응답도 믿지 않는다 — 줄 길이·줄 수 상한. TLS는 인증서·호스트 이름을 검증한다(검증을 끄는 길이 없다,
// docs/coding-rules.md §3.6). STARTTLS 없이 비밀번호를 보내지 않는다. 주소는 저장 때 제어 문자를 막았다(Channels).

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** SMTP 발송기. 상태가 없고 스레드 안전하다(발송마다 연결 하나). */
final class SmtpSender {

    /** 연결·응답 하나의 시간 상한(§4.6 "시간 상한 3초"와 같다). */
    static final Duration TIMEOUT = Duration.ofSeconds(3);

    /** 응답 한 줄 상한(RFC 5321 §4.5.3.1.5 응답 줄 512옥텟에 여유를 둔다). */
    private static final int MAX_REPLY_LINE = 2048;
    /** 여러 줄 응답의 줄 수 상한(EHLO 확장 목록). 적대적 서버가 끝없이 보내지 못하게. */
    private static final int MAX_REPLY_LINES = 100;
    private static final int MAX_SUBJECT_CHARS = 120;

    /** 보낼 메일 한 통. */
    record Mail(String subject, String text, String messageId) {
    }

    /**
     * 한 번 보낸다(재시도는 호출자가 한다).
     *
     * @param channel 메일 채널(비밀번호를 푼 것)
     */
    Delivery send(Channels.Channel channel, Mail mail) {
        long started = System.nanoTime();
        String host = Fields.text(channel.config(), "smtp_host").orElseThrow();
        int port = Fields.integer(channel.config(), "smtp_port").orElseThrow().intValue();
        boolean starttls = Fields.bool(channel.config(), "starttls").orElse(false);
        if (Fields.text(channel.config(), "username").isPresent()) {
            if (!starttls) {
                return Delivery.failed("auth_failed", OptionalInt.empty(), elapsed(started),
                        "STARTTLS 없이 비밀번호를 보내지 않는다");
            }
            if (channel.password().isEmpty()) {
                return Delivery.failed("auth_failed", OptionalInt.empty(), elapsed(started),
                        "비밀번호를 읽을 수 없다(암호화 키가 바뀌었으면 비밀번호를 다시 넣는다)");
            }
        }
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(host, port), (int) TIMEOUT.toMillis());
            plain.setSoTimeout((int) TIMEOUT.toMillis());
            return dialog(plain, host, port, starttls, channel, mail, started);
        } catch (SocketTimeoutException e) {
            return Delivery.failed("timeout", OptionalInt.empty(), elapsed(started), "3초 안에 답이 없다");
        } catch (UnknownHostException e) {
            return Delivery.failed("dns", OptionalInt.empty(), elapsed(started), "이름을 풀 수 없다");
        } catch (ConnectException e) {
            return Delivery.failed("connect_refused", OptionalInt.empty(), elapsed(started), "연결할 수 없다");
        } catch (SSLException e) {
            return Delivery.failed("tls", OptionalInt.empty(), elapsed(started), "TLS 인증서를 확인할 수 없다");
        } catch (IOException e) {
            return Delivery.failed("network", OptionalInt.empty(), elapsed(started), "전송 중 연결이 끊겼거나 응답이 틀렸다");
        }
    }

    /** 응답 하나: 코드와 줄들. */
    private record Reply(int code, List<String> lines) {
    }

    /** 실패 응답을 그 자리에서 결과로 바꾸려는 내부 신호. */
    private static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        private final String category;
        private final int code;

        Refused(String category, int code) {
            super(category, null, false, false);
            this.category = category;
            this.code = code;
        }
    }

    private Delivery dialog(Socket plain, String host, int port, boolean starttls, Channels.Channel channel, Mail mail,
            long started) throws IOException {
        Session session = new Session(plain.getInputStream(), plain.getOutputStream());
        try {
            session.expect(220, "smtp_rejected");
            Reply ehlo = session.command("EHLO localhost", 250, "smtp_rejected");
            if (starttls) {
                if (ehlo.lines().stream().noneMatch(line -> line.toUpperCase(Locale.ROOT).startsWith("STARTTLS"))) {
                    return Delivery.failed("tls", OptionalInt.empty(), elapsed(started), "릴레이가 STARTTLS를 받지 않는다");
                }
                session.command("STARTTLS", 220, "tls");
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(plain, host, port, true);
                SSLParameters parameters = tls.getSSLParameters();
                // 인증서의 이름이 릴레이 호스트와 맞는지 본다. 없으면 아무 인증서나 받는다.
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                session = new Session(tls.getInputStream(), tls.getOutputStream());
                session.command("EHLO localhost", 250, "smtp_rejected");
            }
            var username = Fields.text(channel.config(), "username");
            if (username.isPresent()) {
                String token = Base64.getEncoder().encodeToString(("\0" + username.get() + "\0"
                        + channel.password().orElseThrow()).getBytes(StandardCharsets.UTF_8));
                session.command("AUTH PLAIN " + token, 235, "auth_failed");
            }
            String from = Fields.text(channel.config(), "from_address").orElseThrow();
            List<String> recipients = Fields.texts(channel.config(), "recipients").orElseThrow();
            session.command("MAIL FROM:<" + from + ">", 250, "smtp_rejected");
            for (String recipient : recipients) {
                Reply reply = session.send("RCPT TO:<" + recipient + ">");
                if (reply.code() != 250 && reply.code() != 251) {
                    throw new Refused("smtp_rejected", reply.code());
                }
            }
            session.command("DATA", 354, "smtp_rejected");
            Reply accepted = session.command(message(from, recipients, mail) + "\r\n.", 250, "smtp_rejected");
            quietQuit(session);
            return Delivery.ok(OptionalInt.of(accepted.code()), elapsed(started));
        } catch (Refused e) {
            return Delivery.failed(e.category, e.code > 0 ? OptionalInt.of(e.code) : OptionalInt.empty(),
                    elapsed(started), "릴레이가 거절했다");
        }
    }

    /** 응답 오류는 이미 결과가 정해졌다. QUIT 실패는 결과를 바꾸지 않는다. */
    private static void quietQuit(Session session) {
        try {
            session.send("QUIT");
        } catch (IOException | Refused e) {
            // 메일은 이미 250으로 넘겼다. 연결 정리 실패라 결과에 영향이 없다.
            return;
        }
    }

    /** RFC 5322 메시지. 본문은 base64(UTF-8) — 줄 머리 '.'(dot-stuffing)과 8비트 문제가 생기지 않는다. */
    static String message(String from, List<String> recipients, Mail mail) {
        String subject = mail.subject().length() > MAX_SUBJECT_CHARS ? mail.subject().substring(0, MAX_SUBJECT_CHARS)
                : mail.subject();
        StringBuilder message = new StringBuilder();
        message.append("From: <").append(from).append(">\r\n");
        message.append("To: ");
        for (int i = 0; i < recipients.size(); i++) {
            message.append(i == 0 ? "<" : ", <").append(recipients.get(i)).append('>');
        }
        message.append("\r\n");
        // 제목에 룰 제목(사용자 입력)이 들어간다. 인코딩된 단어로 써서 줄바꿈이 헤더를 끊지 못하게 한다.
        message.append("Subject: =?UTF-8?B?")
                .append(Base64.getEncoder().encodeToString(subject.getBytes(StandardCharsets.UTF_8))).append("?=\r\n");
        message.append("Date: ").append(DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)))
                .append("\r\n");
        message.append("Message-ID: <").append(mail.messageId()).append("@alerting>\r\n");
        message.append("MIME-Version: 1.0\r\n");
        message.append("Content-Type: text/plain; charset=UTF-8\r\n");
        message.append("Content-Transfer-Encoding: base64\r\n\r\n");
        message.append(Base64.getMimeEncoder().encodeToString(mail.text().getBytes(StandardCharsets.UTF_8)));
        return message.toString();
    }

    /** 연결 하나의 읽기·쓰기. */
    private static final class Session {
        private final InputStream in;
        private final OutputStream out;

        Session(InputStream in, OutputStream out) {
            this.in = in;
            this.out = out;
        }

        void expect(int code, String category) throws IOException, Refused {
            Reply reply = read();
            if (reply.code() != code) {
                throw new Refused(category, reply.code());
            }
        }

        Reply command(String line, int code, String category) throws IOException, Refused {
            Reply reply = send(line);
            if (reply.code() != code) {
                throw new Refused(category, reply.code());
            }
            return reply;
        }

        Reply send(String line) throws IOException, Refused {
            out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return read();
        }

        private Reply read() throws IOException, Refused {
            List<String> lines = new ArrayList<>();
            while (lines.size() < MAX_REPLY_LINES) {
                String line = readLine();
                if (line.length() < 3) {
                    throw new Refused("smtp_rejected", 0);
                }
                int code;
                try {
                    code = Integer.parseInt(line.substring(0, 3));
                } catch (NumberFormatException e) {
                    throw new Refused("smtp_rejected", 0);
                }
                lines.add(line.length() > 4 ? line.substring(4) : "");
                if (line.length() == 3 || line.charAt(3) != '-') {
                    return new Reply(code, lines);
                }
            }
            throw new Refused("smtp_rejected", 0);
        }

        private String readLine() throws IOException, Refused {
            StringBuilder line = new StringBuilder();
            while (line.length() <= MAX_REPLY_LINE) {
                int b = in.read();
                if (b < 0) {
                    throw new IOException("SMTP 연결이 닫혔다");
                }
                if (b == '\n') {
                    int end = line.length();
                    return end > 0 && line.charAt(end - 1) == '\r' ? line.substring(0, end - 1) : line.toString();
                }
                line.append((char) b);
            }
            throw new Refused("smtp_rejected", 0);
        }
    }

    private static long elapsed(long started) {
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }
}
