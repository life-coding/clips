package dev.clipsplatform.data.realtime;

// realtime 프로세스 입구. 설정은 Java 속성 파일 하나(인자 1) 또는 시스템 속성(-Ddata.journal.root=…)에서 읽는다.
// 설치물은 공유 Journal 설정 파일(--journal-config /etc/clips/journal.json)을 먼저 읽게 띄운다(operations.md §4.4).
// 비밀 값을 받지 않는다(내부 경로는 루프백이라 인증이 없다 — ADR-0008).

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

/** 입구. */
public final class RealtimeMain {

    private static final System.Logger LOG = System.getLogger(RealtimeMain.class.getName());

    private RealtimeMain() {
    }

    /** 공유 Journal 설정 파일 인자. */
    static final String JOURNAL_CONFIG_FLAG = "--journal-config";

    private static final String USAGE = "사용법: realtime [" + JOURNAL_CONFIG_FLAG + " <journal.json>] [<속성 파일>]";

    /**
     * @param args {@code [--journal-config <journal.json>] [<속성 파일>]}. 속성 파일이 없으면 시스템 속성만 쓴다
     * @throws IOException 설정 파일을 읽을 수 없거나 내부 포트를 묶을 수 없다
     * @throws InterruptedException 기다리는 동안 멈췄다
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        Map<String, String> system = new HashMap<>();
        System.getProperties().forEach((key, value) -> system.put(String.valueOf(key), String.valueOf(value)));
        RealtimeSettings settings = RealtimeSettings.from(settingsValues(args, system));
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

    /**
     * 인자에서 설정 값을 모은다: 공유 Journal 파일(있으면) → 시스템 속성 + 속성 파일(파일이 이긴다). 공유 파일과 같은
     * {@code data.journal.*} 키가 자기 설정에 있으면 거절한다.
     *
     * @throws IllegalArgumentException 인자가 틀렸거나 키가 겹친다
     * @throws IOException 파일을 읽을 수 없다
     */
    static Map<String, String> settingsValues(String[] args, Map<String, String> systemProperties) throws IOException {
        Optional<Path> shared = Optional.empty();
        Optional<Path> own = Optional.empty();
        for (int i = 0; i < args.length; i++) {
            if (JOURNAL_CONFIG_FLAG.equals(args[i]) && i + 1 < args.length && shared.isEmpty()) {
                shared = Optional.of(Path.of(args[++i]));
            } else if (!args[i].startsWith("--") && own.isEmpty()) {
                own = Optional.of(Path.of(args[i]));
            } else {
                throw new IllegalArgumentException(USAGE);
            }
        }
        Map<String, String> values = new HashMap<>(systemProperties);
        if (own.isPresent()) {
            Properties file = new Properties();
            try (Reader reader = Files.newBufferedReader(own.get(), StandardCharsets.UTF_8)) {
                file.load(reader);
            }
            file.forEach((key, value) -> values.put(String.valueOf(key), String.valueOf(value)));
        }
        if (shared.isEmpty()) {
            return values;
        }
        return SharedJournalSettings.merge(SharedJournalSettings.load(shared.get()), values);
    }
}
