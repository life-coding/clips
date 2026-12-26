package dev.clipsplatform.data.alerting;

// 메일 발송: SMTP 릴레이로 한 통 (alerting.md §4.6, MG-D4). "넘김"은 DATA 끝의 250이다(AL-D25).
// 보고서 메일(H38, report.md §4.6)은 받는 사람을 따로 주고 파일을 붙인다 — 첨부가 있으면 multipart/mixed, DATA만 크기에 비례한 시간 상한.
//
// 왜 직접 쓰나: 필요한 것은 릴레이 하나에 평문 메일 한 통(EHLO → STARTTLS → AUTH PLAIN → MAIL/RCPT/DATA)뿐이다. 메일
// 라이브러리(Jakarta Mail 등)는 이 하나를 위해 의존성을 늘린다(AGENTS.md §8).
// 안전: 상대 서버의 응답도 믿지 않는다 — 줄 길이·줄 수 상한. TLS는 인증서·호스트 이름을 검증한다(검증을 끄는 길이 없다,
// docs/coding-rules.md §3.6). STARTTLS 없이 비밀번호를 보내지 않는다. 주소는 저장 때 제어 문자를 막았다(Channels).
// 시간: 응답 하나마다 3초에 더해 명령 대화 전체에 마감 시각(30초)을 둔다 — 3초 안에 한 바이트씩 흘리는 릴레이가 줄·줄 수 상한
// (2 KiB × 100줄)만큼 통지 스레드를 몇 시간 묶지 못하게. 본문 전송(DATA)만 크기에 비례한 마감을 새로 받는다.
// 주소: 이름을 한 번 풀어 링크 로컬·미지정이면 보내지 않고(address_blocked), 검사한 그 주소로 연결한다(AddressPolicy.relay).

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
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

    /**
     * DATA(본문 전송 + 마지막 250) 시간 상한의 바닥과 천장(report.md §4.6 "DATA 전송만 크기에 비례, 예: 60초 상한"). 첨부 없는 알람 메일은
     * 바닥 그대로다 — 지금처럼 3초.
     */
    static final Duration DATA_TIMEOUT_MAX = Duration.ofSeconds(60);
    /** 느린 사내 릴레이를 1 MiB/s로 보고 잡은 바이트당 시간(추정 — 10 MiB 첨부 = 약 13.7 MB base64 ≈ 14초). */
    private static final long DATA_BYTES_PER_SECOND = 1L << 20;

    /** 명령 대화 전체(연결부터 DATA 전까지, DATA 뒤 QUIT까지)의 마감. 정상 릴레이는 1초 안에 끝난다. */
    static final Duration CONVERSATION_DEADLINE = Duration.ofSeconds(30);

    private final Duration conversation;
    private final AddressPolicy relay;

    SmtpSender() {
        this(CONVERSATION_DEADLINE, AddressPolicy.relay());
    }

    /** @param conversation 명령 대화 전체 마감(시험이 줄인다) */
    SmtpSender(Duration conversation, AddressPolicy relay) {
        this.conversation = conversation;
        this.relay = relay;
    }

    /** 받는 사람 상한(reports.yaml {@code Recipients.maxItems}, 알림 채널과 같다). */
    static final int MAX_RECIPIENTS = 50;

    /** base64 한 줄 길이(RFC 2045 §6.8 — 76자 이하). */
    private static final int BASE64_LINE = 76;

    /**
     * 보낼 메일 한 통.
     *
     * @param attachments 붙일 파일. 비면 지금처럼 text/plain 한 부분이다
     */
    record Mail(String subject, String text, String messageId, List<ChannelMail.Attachment> attachments) {

        Mail {
            attachments = List.copyOf(attachments);
        }

        Mail(String subject, String text, String messageId) {
            this(subject, text, messageId, List.of());
        }
    }

    /**
     * 한 번 보낸다(재시도는 호출자가 한다).
     *
     * @param channel 메일 채널(비밀번호를 푼 것)
     */
    Delivery send(Channels.Channel channel, Mail mail) {
        return send(channel, mail, Fields.texts(channel.config(), "recipients").orElseThrow());
    }

    /**
     * 받는 사람을 따로 주고 한 번 보낸다(보고서 — 채널의 받는 사람 목록은 쓰지 않는다, RP-D11).
     *
     * @param recipients 1~{@value #MAX_RECIPIENTS}개. 모양·제어 문자는 호출자가 {@link Channels#EMAIL_ADDRESS}로 이미 걸렀다
     */
    Delivery send(Channels.Channel channel, Mail mail, List<String> recipients) {
        long started = System.nanoTime();
        if (recipients.isEmpty() || recipients.size() > MAX_RECIPIENTS) {
            return Delivery.failed("smtp_rejected", OptionalInt.empty(), elapsed(started), "받는 사람 수가 1~50이 아니다");
        }
        for (String recipient : recipients) {
            // 주소가 SMTP 명령 줄에 그대로 들어간다 — 걸러지지 않은 값이 오면 명령 주입이 된다. 호출자를 믿지 않고 한 번 더 본다.
            if (!Channels.EMAIL_ADDRESS.matcher(recipient).matches()) {
                return Delivery.failed("smtp_rejected", OptionalInt.empty(), elapsed(started), "받는 사람 주소 모양이 틀렸다");
            }
        }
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
        InetAddress target;
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            for (InetAddress address : resolved) {
                if (!relay.allowed(address)) {
                    return Delivery.failed("address_blocked", OptionalInt.empty(), elapsed(started),
                            "링크 로컬·미지정 주소로는 보내지 않는다");
                }
            }
            target = resolved[0];
        } catch (UnknownHostException e) {
            return Delivery.failed("dns", OptionalInt.empty(), elapsed(started), "이름을 풀 수 없다");
        }
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(target, port), (int) TIMEOUT.toMillis());
            plain.setSoTimeout((int) TIMEOUT.toMillis());
            return dialog(plain, host, port, starttls, channel, mail, recipients, started);
        } catch (SocketTimeoutException e) {
            return Delivery.failed("timeout", OptionalInt.empty(), elapsed(started), "정한 시간 안에 답이 없다");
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
            List<String> recipients, long started) throws IOException {
        Deadline deadline = new Deadline(started + conversation.toNanos());
        Session session = new Session(plain.getInputStream(), plain.getOutputStream(), deadline);
        Socket active = plain;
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
                active = tls;
                session = new Session(tls.getInputStream(), tls.getOutputStream(), deadline);
                session.command("EHLO localhost", 250, "smtp_rejected");
            }
            var username = Fields.text(channel.config(), "username");
            if (username.isPresent()) {
                String token = Base64.getEncoder().encodeToString(("\0" + username.get() + "\0"
                        + channel.password().orElseThrow()).getBytes(StandardCharsets.UTF_8));
                session.command("AUTH PLAIN " + token, 235, "auth_failed");
            }
            String from = Fields.text(channel.config(), "from_address").orElseThrow();
            session.command("MAIL FROM:<" + from + ">", 250, "smtp_rejected");
            for (String recipient : recipients) {
                Reply reply = session.send("RCPT TO:<" + recipient + ">");
                if (reply.code() != 250 && reply.code() != 251) {
                    throw new Refused("smtp_rejected", reply.code());
                }
            }
            session.command("DATA", 354, "smtp_rejected");
            String message = message(from, recipients, mail);
            // 응답 하나하나는 3초지만 본문 전송과 마지막 250은 크기에 비례해 늘린다(첨부 10 MiB가 느린 릴레이에서 3초를 넘는다).
            Duration data = dataTimeout(message.length());
            active.setSoTimeout((int) data.toMillis());
            deadline.extendFromNow(data);
            Reply accepted = session.command(message + "\r\n.", 250, "smtp_rejected");
            active.setSoTimeout((int) TIMEOUT.toMillis());
            deadline.extendFromNow(TIMEOUT);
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

    /** DATA 시간 상한: 3초 + 크기 ÷ 1 MiB/s, 60초까지. */
    static Duration dataTimeout(long messageChars) {
        Duration proportional = TIMEOUT.plusSeconds(Math.max(0, messageChars) / DATA_BYTES_PER_SECOND);
        return proportional.compareTo(DATA_TIMEOUT_MAX) > 0 ? DATA_TIMEOUT_MAX : proportional;
    }

    /**
     * RFC 5322 메시지. 본문은 base64(UTF-8) — 줄 머리 '.'(dot-stuffing)과 8비트 문제가 생기지 않는다. 첨부가 있으면
     * multipart/mixed(RFC 2046) — 경계 문자열은 base64 알파벳에 없는 '='·'_'를 섞어 본문과 겹칠 수 없게 한다.
     */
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
        if (mail.attachments().isEmpty()) {
            message.append("Content-Type: text/plain; charset=UTF-8\r\n");
            message.append("Content-Transfer-Encoding: base64\r\n\r\n");
            message.append(Base64.getMimeEncoder().encodeToString(mail.text().getBytes(StandardCharsets.UTF_8)));
            return message.toString();
        }
        String boundary = "=_part_" + mail.messageId().replaceAll("[^A-Za-z0-9]", "") + "_=";
        message.append("Content-Type: multipart/mixed; boundary=\"").append(boundary).append("\"\r\n\r\n");
        message.append("--").append(boundary).append("\r\n");
        message.append("Content-Type: text/plain; charset=UTF-8\r\n");
        message.append("Content-Transfer-Encoding: base64\r\n\r\n");
        message.append(Base64.getMimeEncoder().encodeToString(mail.text().getBytes(StandardCharsets.UTF_8))).append("\r\n");
        for (ChannelMail.Attachment attachment : mail.attachments()) {
            message.append("--").append(boundary).append("\r\n");
            message.append("Content-Type: ").append(attachment.contentType()).append("\r\n");
            message.append("Content-Transfer-Encoding: base64\r\n");
            // 받는 프로그램이 RFC 2231을 몰라도 열리게 ASCII 이름을 먼저, UTF-8 이름(filename*)을 뒤에 준다.
            message.append("Content-Disposition: attachment; filename=\"").append(attachment.asciiName())
                    .append("\"; filename*=UTF-8''").append(attachment.encodedName()).append("\r\n\r\n");
            message.append(Base64.getMimeEncoder(BASE64_LINE, new byte[] {'\r', '\n'}).encodeToString(attachment.bytes()))
                    .append("\r\n");
        }
        message.append("--").append(boundary).append("--");
        return message.toString();
    }

    /** 대화의 마감 시각(System.nanoTime 기준). STARTTLS로 세션을 바꿔도 같은 것을 넘긴다. */
    private static final class Deadline {
        private long at;

        Deadline(long at) {
            this.at = at;
        }

        void extendFromNow(Duration more) {
            at = System.nanoTime() + more.toNanos();
        }

        void check() throws SocketTimeoutException {
            if (System.nanoTime() - at > 0) {
                throw new SocketTimeoutException("SMTP 대화 마감을 넘었다");
            }
        }
    }

    /** 연결 하나의 읽기·쓰기. */
    private static final class Session {
        private final InputStream in;
        private final OutputStream out;
        private final Deadline deadline;

        Session(InputStream in, OutputStream out, Deadline deadline) {
            this.in = in;
            this.out = out;
            this.deadline = deadline;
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
                // 바이트마다 본다: 읽기 하나는 소켓 시간 상한(3초)에 묶이므로 마감을 넘어도 그만큼만 더 기다린다.
                deadline.check();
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
