package dev.clipsplatform.data.alerting;

// 알림 채널(메일)로 메일 한 통 보내기 — 보고서 모듈이 보는 좁은 공개 면(report.md §4.6, RP-D11).
//
// 왜 이 모듈이 내놓나: 메일 서버 설정·비밀번호 암호화(AL-N9)·시험 발송이 이미 알림 채널에 있다. 메일 서버를 두 곳에서 관리하지 않게
// 보고서는 채널 하나를 골라 그 SMTP 설정을 같이 쓴다. 받는 사람은 호출자가 준다(채널의 받는 사람 목록은 쓰지 않는다).
// 나중에 platform-notify로 옮길 자리다 — 그래서 알람의 뜻(룰·알람)을 이 면에 싣지 않는다.

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** 채널 메일 발송. 구현은 스레드 안전하다. */
public interface ChannelMail {

    /** 알림 채널 재시도 간격(AL-R14 "1·5·30초"). 보고서 발송도 같은 규칙을 쓴다(RP-R9). */
    List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(30));

    /** 받는 사람 상한(reports.yaml {@code Recipients}). */
    int MAX_RECIPIENTS = SmtpSender.MAX_RECIPIENTS;

    /**
     * 메일 주소 모양인가 — 알림 채널과 같은 규칙(Channels.EMAIL_ADDRESS, 제어 문자 없음). 주소는 SMTP 명령 줄에 들어간다.
     *
     * @param address 검사할 주소(외부 입력)
     */
    static boolean isAddress(String address) {
        return address != null && address.length() <= 254 && !Channels.hasControl(address)
                && Channels.EMAIL_ADDRESS.matcher(address).matches();
    }

    /**
     * 붙일 파일 하나. 바이트는 만들 때·꺼낼 때 복사한다(첨부 상한 10 MiB라 복사 비용이 작다 — 보내는 중 바뀌지 않게).
     *
     * @param fileName 받는 사람이 볼 이름(UTF-8). 경로 구분자·제어 문자·따옴표는 헤더에 넣기 전에 지운다
     * @param contentType MIME 유형(예 {@code application/pdf}). 호출자가 정한 고정 값이다 — 외부 입력을 넣지 않는다
     */
    record Attachment(String fileName, String contentType, byte[] bytes) {

        /** 헤더에 넣을 이름 상한. 넘으면 자른다. */
        private static final int MAX_NAME_CHARS = 120;

        public Attachment {
            if (fileName == null || contentType == null || bytes == null) {
                throw new IllegalArgumentException("첨부의 이름·유형·바이트는 null일 수 없다");
            }
            if (!contentType.matches("^[a-z]+/[a-z0-9.+-]{1,100}$")) {
                throw new IllegalArgumentException("첨부 MIME 유형 모양이 틀렸다");
            }
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }

        /** 정리한 UTF-8 이름(경로 구분자·제어 문자·따옴표·백슬래시 없음). */
        String cleanName() {
            StringBuilder clean = new StringBuilder();
            fileName.codePoints().forEach(cp -> {
                boolean bad = cp < 0x20 || cp == 0x7f || cp == '/' || cp == '\\' || cp == '"' || cp == ';'
                        || (cp >= 0x80 && cp < 0xa0) || cp == 0x2028 || cp == 0x2029;
                if (!bad && clean.length() < MAX_NAME_CHARS) {
                    clean.appendCodePoint(cp);
                }
            });
            return clean.isEmpty() ? "attachment" : clean.toString();
        }

        /** ASCII만 남긴 이름(RFC 2231을 모르는 프로그램용). 확장자는 남긴다. */
        String asciiName() {
            String clean = cleanName();
            int dot = clean.lastIndexOf('.');
            String extension = dot < 0 ? "" : clean.substring(dot).replaceAll("[^A-Za-z0-9.]", "");
            String base = (dot < 0 ? clean : clean.substring(0, dot)).replaceAll("[^A-Za-z0-9._-]", "");
            return (base.isEmpty() ? "report" : base) + extension;
        }

        /** RFC 2231·5987 퍼센트 부호화한 UTF-8 이름. */
        String encodedName() {
            StringBuilder out = new StringBuilder();
            for (byte b : cleanName().getBytes(StandardCharsets.UTF_8)) {
                int c = b & 0xff;
                if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-'
                        || c == '_') {
                    out.append((char) c);
                } else {
                    out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                            .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
                }
            }
            return out.toString();
        }
    }

    /**
     * 한 번 보낸 결과. 받는 사람 모두가 같은 결과다 — 한 통에 모두를 싣는다(report.md §4.6 "한 통에 모두").
     *
     * @param accepted 릴레이가 넘겨받았다(DATA 끝의 250, AL-D25)
     * @param category 실패 분류(alerting.yaml {@code ChannelTestResult.category}와 같은 열린 값). 성공이면 빈 값
     * @param message 사람이 읽는 한 줄(비밀·응답 본문 없음)
     */
    record Result(boolean accepted, Optional<String> category, Optional<String> message) {

        static Result of(Delivery delivery) {
            return new Result(delivery.delivered(), delivery.category(), delivery.message());
        }
    }

    /**
     * 채널을 쓸 수 있는지 본다(예약 저장 때 — RP-R5 "채널이 없으면 먼저 등록하세요").
     *
     * @return 쓸 수 없으면 사람이 읽는 이유. 쓸 수 있으면 빈 값
     * @throws AlertingStorageException 채널 표를 읽을 수 없다
     */
    Optional<String> unusable(long tenantId, String channelId);

    /**
     * 한 번 보낸다. 재시도는 호출자가 {@link #RETRY_DELAYS}로 한다.
     *
     * @param recipients 1~{@value #MAX_RECIPIENTS}개, 모양을 검사한 주소
     * @param messageId 메시지 ID의 앞부분(영문·숫자). 같은 메일을 다시 보낼 때 같은 값을 주면 받는 쪽이 겹침을 알 수 있다
     * @return 결과. 채널이 없거나 메일이 아니면 실패 결과(예외 아님)
     * @throws AlertingStorageException 채널 표를 읽을 수 없다
     */
    Result send(long tenantId, String channelId, List<String> recipients, String subject, String text,
            String messageId, List<Attachment> attachments);
}
