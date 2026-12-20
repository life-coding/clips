package dev.clipsplatform.data.ingestconfig.mapping;

// 원본 샘플 (log-onboarding.yaml LogSample). 제안·미리보기 요청과 초안 저장에 같은 모양으로 온다. 원본은 적대적 입력이다 —
// 길이를 보고, 화면에 글자로만 되돌린다. server는 초안에 저장하는 것(20건·64 KiB) 말고는 남기지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 샘플 읽기. 상태가 없다. */
public final class LogSamples {

    /** spec: 초안에 저장하는 샘플 20건, 원본 합계 64 KiB. */
    public static final int MAX_DRAFT_SAMPLES = 20;
    public static final int MAX_DRAFT_RAW_BYTES = 64 * 1024;
    /** spec: 제안 50건, 미리보기 200건. */
    public static final int MAX_SUGGEST_SAMPLES = 50;
    public static final int MAX_PREVIEW_SAMPLES = 200;
    /** spec LogSample.raw.maxLength. */
    public static final int MAX_RAW_CHARS = 8192;

    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Set<String> PROTOCOLS = Set.of("udp", "tcp", "tls", "http");

    private LogSamples() {
    }

    /**
     * 샘플 하나.
     *
     * @param json 명세 칸만 남긴 원래 모양(초안에 저장·응답한다)
     */
    public record Sample(JsonObject json, String id, String senderIp, String protocol, long port, String raw) {

        /** 식별 조건 {@code listener} 값 모양({@code udp:514}). */
        public String listenerKey() {
            return protocol + ":" + port;
        }
    }

    /** 샘플 모양이 다르다. */
    public static final class InvalidSamples extends Exception {
        private static final long serialVersionUID = 1L;
        private final String pointer;

        InvalidSamples(String pointer, String reason) {
            super(reason, null, false, false);
            this.pointer = pointer;
        }

        public String pointer() {
            return pointer;
        }
    }

    /**
     * 읽는다.
     *
     * @param value 요청의 {@code samples}
     * @param pointer 요청 본문 안의 위치
     * @param min 최소 건수
     * @param max 최대 건수
     * @throws InvalidSamples 모양·건수가 다르다(400)
     */
    public static List<Sample> read(Optional<Json> value, String pointer, int min, int max) throws InvalidSamples {
        if (value.isEmpty() || !(value.get() instanceof JsonArray array) || array.size() < min || array.size() > max) {
            throw new InvalidSamples(pointer, "samples는 " + min + "~" + max + "건의 배열이다");
        }
        List<Sample> out = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            out.add(sample(array.get(i), pointer + "/" + i));
        }
        return out;
    }

    /** 초안 상한(20건, 원본 합계 64 KiB)을 넘는가. 넘으면 413이다(spec). */
    public static boolean overDraftLimit(List<Sample> samples) {
        long bytes = 0;
        for (Sample sample : samples) {
            bytes += sample.raw().getBytes(StandardCharsets.UTF_8).length;
        }
        return samples.size() > MAX_DRAFT_SAMPLES || bytes > MAX_DRAFT_RAW_BYTES;
    }

    /** 저장·응답에 쓸 배열. */
    public static JsonArray toJson(List<Sample> samples) {
        List<Json> items = new ArrayList<>();
        samples.forEach(s -> items.add(s.json()));
        return new JsonArray(items);
    }

    private static Sample sample(Json value, String at) throws InvalidSamples {
        if (!(value instanceof JsonObject o)) {
            throw new InvalidSamples(at, "객체여야 한다");
        }
        for (String name : o.names()) {
            if (!Set.of("id", "candidate_id", "received_at", "sender_ip", "listener", "raw", "raw_truncated",
                    "size_bytes").contains(name)) {
                throw new InvalidSamples(at + "/" + MappingDocument.escape(name), "명세에 없는 칸이다");
            }
        }
        String id = text(o, "id").filter(v -> ID.matcher(v).matches())
                .orElseThrow(() -> new InvalidSamples(at + "/id", "1~64자 [A-Za-z0-9_-]"));
        Optional<Json> candidate = o.find("candidate_id").filter(v -> !(v instanceof JsonNull));
        if (candidate.isPresent() && !(candidate.get() instanceof JsonString s && ID.matcher(s.value()).matches())) {
            throw new InvalidSamples(at + "/candidate_id", "후보 ID 형식이 아니다");
        }
        String receivedAt = text(o, "received_at").filter(v -> v.length() <= 64)
                .orElseThrow(() -> new InvalidSamples(at + "/received_at", "RFC 3339 시각이어야 한다"));
        String sender = text(o, "sender_ip").filter(v -> v.length() <= 45)
                .orElseThrow(() -> new InvalidSamples(at + "/sender_ip", "45자 이하 문자열이어야 한다"));
        JsonObject listener = o.find("listener").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .orElseThrow(() -> new InvalidSamples(at + "/listener", "객체여야 한다"));
        String protocol = text(listener, "protocol").filter(PROTOCOLS::contains)
                .orElseThrow(() -> new InvalidSamples(at + "/listener/protocol", "udp·tcp·tls·http"));
        long port = listener.find("port").filter(v -> v instanceof JsonNumber n && n.integral()
                && n.longValue() >= 1 && n.longValue() <= 65_535).map(v -> ((JsonNumber) v).longValue())
                .orElseThrow(() -> new InvalidSamples(at + "/listener/port", "1~65535"));
        String raw = text(o, "raw").filter(v -> v.length() <= MAX_RAW_CHARS)
                .orElseThrow(() -> new InvalidSamples(at + "/raw", MAX_RAW_CHARS + "자 이하 문자열이어야 한다"));
        Json truncated = o.find("raw_truncated").filter(JsonBool.class::isInstance)
                .orElseThrow(() -> new InvalidSamples(at + "/raw_truncated", "true 또는 false"));
        long size = o.find("size_bytes").filter(v -> v instanceof JsonNumber n && n.integral() && n.longValue() >= 0)
                .map(v -> ((JsonNumber) v).longValue())
                .orElseThrow(() -> new InvalidSamples(at + "/size_bytes", "0 이상의 정수"));
        JsonObject json = JsonObject.builder().put("id", id).put("candidate_id", candidate.orElse(Json.ofNull()))
                .put("received_at", receivedAt).put("sender_ip", sender)
                .put("listener", JsonObject.builder().put("protocol", protocol).put("port", port).build())
                .put("raw", raw).put("raw_truncated", truncated).put("size_bytes", size).build();
        return new Sample(json, id, sender, protocol, port, raw);
    }

    private static Optional<String> text(JsonObject o, String name) {
        return o.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value());
    }
}
