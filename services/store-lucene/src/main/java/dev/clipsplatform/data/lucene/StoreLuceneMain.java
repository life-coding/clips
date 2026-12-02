package dev.clipsplatform.data.lucene;

// store-lucene 실행 진입점. 사용법은 services/store-lucene/README.md.

import java.io.IOException;
import java.util.concurrent.CountDownLatch;

/** {@code --키=값} 인자로 설정을 받아 프로세스를 띄우고, 종료 신호까지 기다린다. */
public final class StoreLuceneMain {

    private static final System.Logger LOG = System.getLogger(StoreLuceneMain.class.getName());

    private StoreLuceneMain() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        StoreLuceneConfig config = StoreLuceneConfig.parse(args);
        if (!config.bind().isLoopbackAddress()) {
            // remote-query.yaml "보안": 이 API는 테넌트를 요청 본문으로 받아 믿는다. 루프백이 아니면 server 말고
            // 다른 누가 닿아 아무 테넌트의 로그를 읽을 수 있다. 막지는 않되(설정은 운영자의 결정) 반드시 남긴다.
            LOG.log(System.Logger.Level.WARNING, "조회 API를 루프백이 아닌 주소에 바인딩한다: {0}. "
                    + "테넌트 위조를 막는 것은 전송 계층뿐이다(단계 2: mTLS)", config.bind().getHostAddress());
        }
        StoreLuceneProcess process = StoreLuceneProcess.start(config);
        LOG.log(System.Logger.Level.INFO, "store-lucene 시작: 조회 포트 {0}", process.port());
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                process.close();
            } catch (IOException e) {
                LOG.log(System.Logger.Level.ERROR, "종료 중 색인 닫기 실패", e);
            } finally {
                stopped.countDown();
            }
        }, "store-lucene-shutdown"));
        stopped.await();
    }
}
