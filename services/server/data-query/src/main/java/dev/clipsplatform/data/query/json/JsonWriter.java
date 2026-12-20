package dev.clipsplatform.data.query.json;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * JSON을 흘려 쓴다.
 *
 * <p>검색 결과를 힙에 모두 올리지 않기 위해(spec/interfaces/query-engine.md §4) 응답은 행이 준비되는
 * 대로 이 writer로 밀어 넣는다. 트리를 먼저 다 만들지 않아도 된다.
 */
public final class JsonWriter {

    private final Appendable out;
    private boolean needComma;
    private boolean afterName;

    public JsonWriter(Appendable out) {
        this.out = out;
    }

    public JsonWriter beginObject() {
        prepareValue();
        write('{');
        needComma = false;
        return this;
    }

    public JsonWriter endObject() {
        write('}');
        needComma = true;
        return this;
    }

    public JsonWriter beginArray() {
        prepareValue();
        write('[');
        needComma = false;
        return this;
    }

    public JsonWriter endArray() {
        write(']');
        needComma = true;
        return this;
    }

    public JsonWriter name(String name) {
        prepareValue();
        writeQuoted(name);
        write(':');
        afterName = true;
        return this;
    }

    public JsonWriter writeString(String value) {
        prepareValue();
        writeQuoted(value);
        needComma = true;
        return this;
    }

    public JsonWriter writeNumber(long value) {
        prepareValue();
        write(Long.toString(value));
        needComma = true;
        return this;
    }

    public JsonWriter writeNumber(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("JSON은 무한대·NaN을 담을 수 없다: " + value);
        }
        prepareValue();
        write(Double.toString(value));
        needComma = true;
        return this;
    }

    public JsonWriter writeBool(boolean value) {
        prepareValue();
        write(value ? "true" : "false");
        needComma = true;
        return this;
    }

    public JsonWriter writeNull() {
        prepareValue();
        write("null");
        needComma = true;
        return this;
    }

    /** 이미 JSON 표기인 조각을 그대로 넣는다. 엔진이 만든 값을 두 번 변환하지 않으려고 둔다. */
    public JsonWriter writeRaw(String json) {
        prepareValue();
        write(json);
        needComma = true;
        return this;
    }

    private void prepareValue() {
        if (afterName) {
            afterName = false;
            return;
        }
        if (needComma) {
            write(',');
        }
    }

    private void writeQuoted(String value) {
        write('"');
        int length = value.length();
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> write("\\\"");
                case '\\' -> write("\\\\");
                case '\n' -> write("\\n");
                case '\r' -> write("\\r");
                case '\t' -> write("\\t");
                case '\b' -> write("\\b");
                case '\f' -> write("\\f");
                default -> {
                    if (c < 0x20) {
                        write(String.format("\\u%04x", (int) c));
                    } else {
                        write(c);
                    }
                }
            }
        }
        write('"');
    }

    private void write(char c) {
        try {
            out.append(c);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void write(String s) {
        try {
            out.append(s);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
