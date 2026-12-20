package dev.clipsplatform.app.visibility.ops;

// 받은 상태·헤더·본문을 기록하는 출력. flush마다 그때까지 쓴 조각을 큐에 넣는다(SSE 테스트가 이벤트 단위로 본다).

import dev.clipsplatform.data.query.json.JsonObject;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

class RecordingSink implements StreamSink {

    final StringBuilder body = new StringBuilder();
    final BlockingQueue<String> flushed = new LinkedBlockingQueue<>();
    volatile int status;
    volatile String contentType;
    volatile Map<String, String> headers = Map.of();
    private int flushedUpTo;

    @Override
    public Appendable start(int status, String contentType, Map<String, String> headers) {
        this.status = status;
        this.contentType = contentType;
        this.headers = Map.copyOf(headers);
        return body;
    }

    @Override
    public void flush() throws java.io.IOException {
        flushed.add(body.substring(flushedUpTo));
        flushedUpTo = body.length();
    }

    JsonObject json() {
        return OpsFixture.parse(body.toString());
    }
}
