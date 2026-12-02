package dev.clipsplatform.data.ingest.metrics;

import dev.clipsplatform.data.ingest.config.Json;

/**
 * 지표 응답을 손으로 쓰는 작은 JSON 쓰개. 스냅샷 스레드가 1초에 한 번 쓴다(데이터 경로가 아니다).
 * 운영 API({@code /internal/listeners}) 응답에도 쓴다.
 * 값이 음수(또는 NaN)면 "모른다"로 보고 {@code null}을 쓴다 — ops-metrics.yaml은 모르는 값을 0이 아니라 null로 둔다.
 */
public final class JsonOut {

    private final StringBuilder sb = new StringBuilder(4096);
    private boolean first = true;

    public JsonOut open() {
        comma();
        sb.append('{');
        first = true;
        return this;
    }

    public JsonOut close() {
        sb.append('}');
        first = false;
        return this;
    }

    public JsonOut key(String k) {
        comma();
        Json.quote(sb, k);
        sb.append(':');
        first = true; // 값 앞에는 쉼표가 없다
        return this;
    }

    public JsonOut openArray(String k) {
        key(k);
        sb.append('[');
        first = true;
        return this;
    }

    public JsonOut closeArray() {
        sb.append(']');
        first = false;
        return this;
    }

    public JsonOut str(String k, String v) {
        key(k);
        if (v == null) {
            sb.append("null");
        } else {
            Json.quote(sb, v);
        }
        first = false;
        return this;
    }

    /** 음수면 null. */
    public JsonOut count(String k, long v) {
        key(k);
        sb.append(v < 0 ? "null" : Long.toString(v));
        first = false;
        return this;
    }

    /** 음수·NaN이면 null. */
    public JsonOut num(String k, double v) {
        key(k);
        sb.append(v < 0 || Double.isNaN(v) || Double.isInfinite(v) ? "null" : Double.toString(v));
        first = false;
        return this;
    }

    public JsonOut bool(String k, boolean v) {
        key(k);
        sb.append(v);
        first = false;
        return this;
    }

    public JsonOut nul(String k) {
        key(k);
        sb.append("null");
        first = false;
        return this;
    }

    private void comma() {
        if (!first) {
            sb.append(',');
        }
    }

    @Override
    public String toString() {
        return sb.toString();
    }
}
