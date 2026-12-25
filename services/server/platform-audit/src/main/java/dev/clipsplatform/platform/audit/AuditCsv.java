package dev.clipsplatform.platform.audit;

// 감사 CSV 한 줄씩 (audit.yaml POST /api/v1/audit-events/exports, 작업 P4). RFC 4180: 줄 끝 CRLF, BOM 없음.

import java.io.IOException;
import java.io.Writer;
import java.time.Instant;
import java.util.Optional;

/**
 * CSV 칸 만들기. 상태가 없고 스레드 안전하다.
 *
 * <h2>스프레드시트 수식 주입을 막는다</h2>
 *
 * 감사 칸에는 적대적 입력에서 온 글자가 있다(장비 이름, 사유). {@code =}·{@code +}·{@code -}·{@code @}·탭·CR로 시작하는 칸은
 * 스프레드시트가 수식으로 읽어 실행할 수 있다 — 앞에 {@code '}를 붙여 글자로 읽게 한다(audit.yaml, OWASP CSV Injection).
 */
public final class AuditCsv {

    /** 칸 이름. 웹 목(mock-server audit.ts)과 같은 순서다 — 화면 안내가 이 순서를 말한다. */
    public static final String HEADER = "occurred_at,seq,actor_type,actor_id,source_ip,action,outcome,reason,"
            + "target_type,target_id,target_name,before,after,masked_fields,request_id";

    private static final String CRLF = "\r\n";

    private AuditCsv() {
    }

    /** 머리 줄을 쓴다. */
    public static void writeHeader(Writer out) throws IOException {
        out.write(HEADER);
        out.write(CRLF);
    }

    /**
     * 기록 한 줄을 쓴다.
     *
     * @param row 기록
     * @throws IOException 쓰기 실패
     */
    public static void writeRow(Writer out, AuditDeliverer.Chained row) throws IOException {
        AuditEvent event = row.event();
        Optional<AuditEvent.AuditChange> change = event.change();
        String[] cells = {
            instant(event.occurredAt()),
            Long.toString(row.seq()),
            event.actor().type().wire(),
            event.actor().id(),
            event.actor().sourceIp().orElse(""),
            event.action(),
            event.outcome().wire(),
            event.reason().orElse(""),
            event.resourceType().orElse(""),
            event.resourceId().orElse(""),
            event.resourceName().orElse(""),
            change.flatMap(AuditEvent.AuditChange::beforeJson).orElse(""),
            change.flatMap(AuditEvent.AuditChange::afterJson).orElse(""),
            String.join(" ", change.map(AuditEvent.AuditChange::maskedFields).orElse(java.util.List.of())),
            event.requestId().orElse(""),
        };
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                out.write(',');
            }
            out.write(cell(cells[i]));
        }
        out.write(CRLF);
    }

    /** 칸 하나. 수식으로 읽힐 첫 글자는 {@code '}로 막고, 쉼표·따옴표·줄바꿈이 있으면 따옴표로 감싼다. */
    public static String cell(String value) {
        String text = value;
        if (!text.isEmpty()) {
            char first = text.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                text = "'" + text;
            }
        }
        boolean quote = text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0
                || text.indexOf('\r') >= 0;
        return quote ? '"' + text.replace("\"", "\"\"") + '"' : text;
    }

    private static String instant(Instant value) {
        return java.time.format.DateTimeFormatter.ISO_INSTANT.format(value.truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
    }
}
