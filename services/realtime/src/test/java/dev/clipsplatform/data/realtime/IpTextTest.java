package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** 묶음 키 값의 IP 축약(alerting.yaml GroupValue, RFC 5952). */
class IpTextTest {

    private static String format(String text) {
        byte[] bytes = TestRecords.ip(text);
        return IpText.format(bytes, 0, bytes.length);
    }

    @Test
    void formatsLikeRfc5952() {
        assertEquals("10.0.0.1", format("10.0.0.1"));
        assertEquals("::1", format("0:0:0:0:0:0:0:1"));
        assertEquals("2001:db8::1", format("2001:0db8:0:0:0:0:0:1"));
        assertEquals("2001:db8:0:1:1:1:1:1", format("2001:db8:0:1:1:1:1:1"), "0 묶음 하나는 줄이지 않는다");
        assertEquals("2001:0:0:1::1", format("2001:0:0:1:0:0:0:1"), "가장 긴 0 묶음");
        assertEquals("::", format("::"));
    }
}
