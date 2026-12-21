package dev.clipsplatform.data.realtime;

// realtime 프로세스 입구. 설정은 Java 속성 파일 하나(인자 1) 또는 시스템 속성(-Ddata.journal.root=…)에서 읽는다.
// 비밀 값을 받지 않는다(내부 경로는 루프백이라 인증이 없다 — ADR-0008).

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

/** 입구. */
public final class RealtimeMain {

    private static final System.Logger LOG = System.getLogger(RealtimeMain.class.getName());

    private RealtimeMain() {
    }

    /**
     * @param args 없으면 시스템 속성, 하나면 그 속성 파일
     * @throws IOException 설정 파일을 읽을 수 없거나 내부 포트를 묶을 수 없다
     * @throws InterruptedException 기다리는 동안 멈췄다
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        Map<String, String> values = new HashMap<>();
        System.getProperties().forEach((key, value) -> values.put(String.valueOf(key), String.valueOf(value)));
        if (args.length == 1) {
            Properties file = new Properties();
            try (Reader reader = Files.newBufferedReader(Path.of(args[0]), StandardCharsets.UTF_8)) {
                file.load(reader);
            }
            file.forEach((key, value) -> values.put(String.valueOf(key), String.valueOf(value)));
        }
        RealtimeSettings settings = RealtimeSettings.from(values);
        RealtimeService service = RealtimeService.start(settings, RealtimeService.readerConfig(settings),
                Clock.systemUTC());
        LOG.log(System.Logger.Level.INFO, "realtime 시작: 내부 포트 {0}", service.internalPort());
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            service.close();
            stopped.countDown();
        }, "realtime-shutdown"));
        stopped.await();
    }
}
