package dev.clipsplatform.data.ingest.app;

import dev.clipsplatform.data.ingest.config.IngestConfig;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * ingest-java: Go/Java 언어 스파이크(E1)의 Java 쪽 수신 프로세스.
 *
 * <pre>ingest-java -config ingest.json</pre>
 *
 * <p>SIGINT·SIGTERM(종료 훅)을 받으면 정상 종료한다: 리스너를 닫고, 받은 메시지를 Journal에 다 쓰고, Journal을 닫는다
 * (마지막 commit). 종료 오류가 있으면 0이 아닌 코드로 끝난다. 설정 파일 형식은 Go 구현과 같다({@link IngestConfig}).
 */
public final class IngestMain {

    private static final System.Logger LOG = System.getLogger(IngestMain.class.getName());

    private IngestMain() {
    }

    public static void main(String[] args) {
        Runtime.getRuntime().halt(run(args));
    }

    static int run(String[] args) {
        if (args.length != 2 || !args[0].equals("-config")) {
            System.err.println("사용법: ingest-java -config <설정 파일(JSON)>");
            return 2;
        }
        httpServerLimits();
        IngestConfig cfg;
        try {
            cfg = IngestConfig.load(Path.of(args[1]));
        } catch (IOException | IllegalArgumentException e) {
            LOG.log(Level.ERROR, "설정 오류: " + e.getMessage());
            return 2;
        }
        IngestApp app;
        try {
            app = IngestApp.start(cfg);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.ERROR, "기동 실패: " + e.getMessage());
            return 1;
        }
        CountDownLatch done = new CountDownLatch(1);
        int[] code = {0};
        Thread hook = new Thread(() -> {
            LOG.log(Level.INFO, "종료 신호를 받았다. 받은 메시지를 Journal에 쓰고 닫는다");
            try {
                app.stop();
                LOG.log(Level.INFO, "정상 종료");
            } catch (IOException | RuntimeException e) {
                LOG.log(Level.ERROR, "종료 중 오류: " + e.getMessage());
                code[0] = 1;
            }
            done.countDown();
        });
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return code[0];
    }

    /**
     * JDK HTTP 서버의 시간·크기 상한(slowloris 방지). 이 값들은 JVM 전역 시스템 속성이라 서버를 만들기 전에 정한다.
     * 운영자가 -D로 준 값이 있으면 그것을 쓴다. Go 구현의 ReadHeaderTimeout 10s·ReadTimeout 2m·MaxHeaderBytes 64KiB와
     * 맞춘다.
     */
    static void httpServerLimits() {
        setIfAbsent("sun.net.httpserver.maxReqTime", "120");
        setIfAbsent("sun.net.httpserver.maxReqHeaders", "200");
        setIfAbsent("sun.net.httpserver.maxReqHeaderSize", String.valueOf(64 << 10));
        setIfAbsent("sun.net.httpserver.idleInterval", "30");
    }

    private static void setIfAbsent(String key, String value) {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
        }
    }
}
