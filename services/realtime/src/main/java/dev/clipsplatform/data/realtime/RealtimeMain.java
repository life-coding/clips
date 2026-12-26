package dev.clipsplatform.data.realtime;

// realtime 프로세스 입구. 설정은 Java 속성 파일 하나(인자 1) 또는 시스템 속성(-Ddata.journal.root=…)에서 읽는다.
// 설치물은 공유 Journal 설정 파일(--journal-config /etc/clips/journal.json)을 먼저 읽게 띄운다(operations.md §4.4).
// 비밀 값은 내부 API 공유 토큰 하나이고 환경 변수(PLATFORM_INTERNAL_TOKEN)로만 받는다(FX10, common.yaml internalToken).

import java.io.IOException;
import dev.clipsplatform.platform.internalauth.InternalToken;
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
        RealtimeSettings settings = RealtimeSettings.from(settingsValues(args, system), System.getenv());
        if (settings.internalToken().development()) {
            // 설치물은 systemd 단위가 토큰을 필수로 둬 여기까지 오지 않는다(위에서 거절한다). 개발 실행만 이 길이다.
            LOG.log(System.Logger.Level.WARNING, "내부 API 토큰(" + InternalToken.ENV_TOKEN
                    + ")이 없어 개발 기본값을 쓴다 — 개발 실행 전용이다");
        }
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
