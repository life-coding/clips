package dev.clipsplatform.bootstrap;

// 실행 진입점(clips-server). 사용법: clips-server [--config <파일>]
// 설정 키와 환경 변수는 services/server/bootstrap/README.md §2.

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;

/** server 프로세스를 띄운다. 종료 신호(SIGTERM·Ctrl+C)를 받으면 정상 종료한다. */
public final class ServerMain {

    private static final System.Logger LOG = System.getLogger(ServerMain.class.getName());

    private ServerMain() {
    }

    /**
     * @param args {@code --config <파일>} (선택)
     * @throws Exception 설정이 틀렸거나 기동하지 못했다. 프로세스는 0이 아닌 코드로 끝난다
     */
    public static void main(String[] args) throws Exception {
        long startedNanos = System.nanoTime();
        ServerConfig config = ServerConfig.load(configPath(args), System.getenv());
        ServerApplication application = ServerApplication.start(config, List.of(), startedNanos);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("server-shutdown").unstarted(() -> {
            LOG.log(System.Logger.Level.INFO, "종료 신호를 받았다. 진행 중인 요청을 기다린 뒤 닫는다");
            application.close();
            stopped.countDown();
        }));
        // HttpServer의 스레드는 데몬이 아니지만, 종료 훅이 끝날 때까지 main이 살아 있게 명시적으로 기다린다.
        stopped.await();
    }

    private static Optional<Path> configPath(String[] args) {
        if (args.length == 0) {
            return Optional.empty();
        }
        if (args.length == 2 && "--config".equals(args[0])) {
            return Optional.of(Path.of(args[1]));
        }
        throw new IllegalArgumentException("사용법: clips-server [--config <파일>]");
    }
}
