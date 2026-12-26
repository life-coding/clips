package dev.clipsplatform.data.alerting;

// 통지의 콘솔 링크(alerting.yaml "콘솔 링크"): 콘솔의 해시 라우팅 주소여야 알람 화면이 그 알람을 연다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class ConsoleUrlTest {

    @Test
    void pointsAtAlertPanelInHashRoute() {
        assertEquals(Optional.of("https://console.example.test/#/monitor/alerts?alert=al-1"),
                Notifier.consoleUrl(Optional.of("https://console.example.test"), "al-1"));
    }

    @Test
    void encodesIdAsQueryValue() {
        assertEquals(Optional.of("http://10.0.0.5:8080/#/monitor/alerts?alert=a%26b%3Dc"),
                Notifier.consoleUrl(Optional.of("http://10.0.0.5:8080"), "a&b=c"));
    }

    @Test
    void absentWithoutPublicUrl() {
        assertEquals(Optional.empty(), Notifier.consoleUrl(Optional.empty(), "al-1"));
    }
}
