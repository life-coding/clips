package dev.clipsplatform.data.journal;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * {@code WriterFailureTest.recoversAfterForcedKill}이 띄우는 자식 프로세스. writer를 돌리며 commit할 때마다
 * "committed N"을 출력한다. 부모가 강제 종료(SIGKILL)할 때까지 멈추지 않는다.
 *
 * <p>프로세스 안에서 close를 생략하는 식으로는 강제 종료를 흉내 낼 수 없다. 커널 페이지 캐시에 있던 쓰기가
 * 어떻게 남는지가 핵심이기 때문이다 (Go {@code TestRecoverAfterKill9}와 같은 방식).
 */
public final class WriterKillChild {

    private WriterKillChild() {}

    /**
     * @param args {@code args[0]}: 저널 기준 디렉터리
     */
    public static void main(String[] args) throws Exception {
        WriterConfig cfg = WriterFailureTest.killConfig(Path.of(args[0]));
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        // 자식은 강제 종료로 끝난다. close를 부르지 않는 것이 이 프로그램의 목적이다.
        JournalWriter w = JournalWriter.open(cfg);
        JournalRecordBuilder b = new JournalRecordBuilder();
        for (int i = 0; ; i++) {
            w.append(WriterTestSupport.fixtureRecord(b, i));
            if (i % 200 == 199) {
                w.commit();
                out.println("committed " + w.metrics().headNextOffset());
            }
        }
    }
}
