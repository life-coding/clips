package dev.clipsplatform.data.ingest.parse;

/**
 * JournalRecord.flags 비트 (spec/journal/record.proto의 {@code Flag} 열거). 번호는 계약이라 바뀌지 않는다.
 */
public final class RecordFlags {

    /** 일부 칸의 변환·매핑이 실패했다. 실패한 값은 raw.&lt;칸&gt;에 있다. */
    public static final int PARSE_PARTIAL = 0x0100;
    /** 줄 전체를 파싱하지 못했다. 레코드는 raw만 담는다. */
    public static final int PARSE_FAILED = 0x0200;
    /** raw가 상한을 넘어 잘렸다. */
    public static final int RAW_TRUNCATED = 0x0400;
    /** 등록되지 않은 송신 주소다(격리). */
    public static final int DEVICE_UNKNOWN = 0x0800;

    private RecordFlags() {
    }
}
