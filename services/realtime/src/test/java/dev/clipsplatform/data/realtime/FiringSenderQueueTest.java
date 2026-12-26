package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** 큐 넘침 정책(realtime-alerting.md §3 "server 장애")과 위치 확정 순번. 보내는 스레드는 띄우지 않는다. */
class FiringSenderQueueTest {

    private static Firing firing(long sequence, Firing.Kind kind) {
        return new Firing(sequence, "rt-" + sequence, kind, "fw.a", 1, 0, OptionalLong.empty(), "0", List.of(), 1, 0, 0,
                0, false, Optional.empty(), 0);
    }

    @Test
    void dropsOldestUpdateFirstAndTracksCompletion() throws Exception {
        RealtimeMetrics metrics = new RealtimeMetrics();
        FiringSender sender = new FiringSender(HttpClient.newHttpClient(), URI.create("http://127.0.0.1:9"),
                Optional.empty(), Clock.systemUTC(), metrics, 3, () -> 1,
                dev.clipsplatform.platform.internalauth.InternalToken.fromEnvironment(java.util.Map.of()));
        sender.emit(firing(1, Firing.Kind.FIRE));
        sender.emit(firing(2, Firing.Kind.UPDATE));
        sender.emit(firing(3, Firing.Kind.CLEAR));
        sender.emit(firing(4, Firing.Kind.FIRE));
        assertEquals(3, sender.depth());
        assertEquals(1, metrics.snapshot().updatesDropped(), "가장 오래된 update를 버린다");
        assertEquals(0, sender.completedThrough(), "아무것도 받지 않았다");
        sender.emit(firing(5, Firing.Kind.UPDATE));
        assertEquals(2, metrics.snapshot().updatesDropped(), "버릴 update가 없으면 새 update를 버린다(fire·clear는 버리지 않는다)");
        sender.close();
    }
}
