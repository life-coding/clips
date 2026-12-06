package dev.clipsplatform.device.registry;

// IP·CIDR 정규화: RFC 5952 표기, IPv4-mapped → IPv4, 호스트 비트 지우기, 이름(DNS)·존 ID·8진 표기 거절.

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class IpAddressesTest {

    @ParameterizedTest
    @CsvSource({
        "192.0.2.10, 192.0.2.10",
        "2001:DB8:0:0:0:0:0:1, 2001:db8::1",
        "2001:db8:0:0:1:0:0:1, 2001:db8::1:0:0:1",
        "0:0:0:0:0:0:0:1, ::1",
        "::, ::",
        "fe80::, fe80::",
        "::ffff:192.0.2.1, 192.0.2.1",
        "::FFFF:c000:0201, 192.0.2.1",
        "64:ff9b::192.0.2.1, 64:ff9b::c000:201"
    })
    void normalizesAddresses(String input, String expected) {
        assertEquals(Optional.of(expected), IpAddresses.normalizeAddress(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dead", "beef.cafe", "010.0.0.1", "1.2.3", "1.2.3.4.5", "256.0.0.1", "1::2::3",
        "fe80::1%eth0", "12345::", "1:2:3:4:5:6:7:8:9", "1.2.3.4:80", ""})
    void rejectsNonAddresses(String input) {
        assertEquals(Optional.empty(), IpAddresses.normalizeAddress(input));
    }

    @ParameterizedTest
    @CsvSource({
        "10.0.0.77/24, 10.0.0.0/24",
        "10.0.0.1/32, 10.0.0.1",
        "2001:db8::ff/32, 2001:db8::/32",
        "0.0.0.0/0, 0.0.0.0/0"
    })
    void normalizesCidr(String input, String expected) {
        assertEquals(Optional.of(expected), IpAddresses.normalizeAddressOrCidr(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.0/33", "10.0.0.0/", "10.0.0.0/-1", "::/129", "10.0.0.0/2a"})
    void rejectsBadCidr(String input) {
        assertEquals(Optional.empty(), IpAddresses.normalizeAddressOrCidr(input));
    }
}
