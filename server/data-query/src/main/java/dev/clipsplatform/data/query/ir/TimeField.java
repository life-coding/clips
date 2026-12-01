package dev.clipsplatform.data.query.ir;

/** 시간 축. 기본은 장비가 기록한 {@code event_time}. */
public enum TimeField {

    EVENT_TIME("event_time"),
    RECV_TIME("recv_time");

    /** 기본값. spec/ir/common.schema.json의 {@code TimeRange.field.default}. */
    public static final TimeField DEFAULT = EVENT_TIME;

    private final String wireName;

    TimeField(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
