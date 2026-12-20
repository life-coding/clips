package dev.clipsplatform.data.ingest.recv;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.ingest.config.Json;
import dev.clipsplatform.data.ingest.parse.ByteSink;
import dev.clipsplatform.data.ingest.parse.Source;
import dev.clipsplatform.data.ingest.pipeline.Batch;
import dev.clipsplatform.data.ingest.pipeline.Pipeline;
import dev.clipsplatform.data.journal.JournalWriteException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/**
 * HTTP 수집 API 수신기 ({@code POST /api/v1/ingest/raw}, spec/openapi/ingest.yaml 그대로). TLS·인증은 단계 2다.
 *
 * <p>HTTP 서버는 JDK의 {@code jdk.httpserver}다(새 외부 의존성 없음). 요청은 가상 스레드에서 처리한다 — 요청이
 * Journal Commit까지 블로킹으로 기다리므로(200 = 기록·동기화됨) 요청마다 플랫폼 스레드를 붙잡지 않으려는 것이다.
 *
 * <p>상한(적대적 입력, coding-rules §3.1): 본문(압축 전·후 모두, 압축 폭탄 방지), 줄 수, 줄 길이. 요청 머리·본문을
 * 받는 시간 상한은 JDK 서버의 시스템 속성({@code sun.net.httpserver.maxReqTime} 등)이라 {@code IngestMain}이 정한다.
 * Go 구현과 다른 점: JDK 서버는 연결 상태를 알려 주지 않아 connections 지표가 null이다.
 */
public final class HttpReceiver implements AutoCloseable {

    /** 원본 줄 수집 경로 (spec/openapi/ingest.yaml). */
    public static final String INGEST_PATH = "/api/v1/ingest/raw";

    private static final System.Logger LOG = System.getLogger(HttpReceiver.class.getName());
    private static final String CONTENT_TYPE_NDJSON = "application/x-ndjson";
    private static final String CONTENT_TYPE_PROBLEM = "application/problem+json";
    private static final String PROBLEM_TOO_LARGE = "urn:problem:data.ingest.payload-too-large";
    private static final String PROBLEM_BACKPRESSURE = "urn:problem:data.ingest.backpressure";
    /** 역압 응답의 Retry-After. Journal 보관 삭제 주기(1초)에 맞춘다. */
    private static final String RETRY_AFTER_SECONDS = "1";
    /** 사유마다 응답에 싣는 줄 번호 수 (IngestRejection.lines maxItems). */
    private static final int MAX_REJECTION_LINES = 10;
    /** 상한 크기 본문 하나가 풀의 버퍼를 계속 키워 두지 않게 한다. */
    private static final int MAX_POOLED_SCRATCH = 16 << 20;

    private final Endpoint ep;
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentLinkedQueue<Scratch> pool = new ConcurrentLinkedQueue<>();
    private final SecureRandom random = new SecureRandom();

    /** 요청 하나의 작업 버퍼. 풀에서 꺼내 재사용한다. */
    private static final class Scratch {
        final ByteSink body = new ByteSink(64 << 10);
        final ByteSink raw = new ByteSink(4 << 10);
        int[] lineNos = new int[256];
        final byte[] chunk = new byte[16 << 10];
    }

    private HttpReceiver(Endpoint ep, HttpServer server) {
        this.ep = ep;
        this.server = server;
    }

    /**
     * 소켓을 연다. {@link #start}로 받기 시작한다.
     *
     * @throws IOException 묶을 수 없을 때
     */
    public static HttpReceiver open(Endpoint ep) throws IOException {
        HttpServer s;
        try {
            s = HttpServer.create(new InetSocketAddress(UdpReceiver.bindHost(ep), ep.config.port()), 1024);
        } catch (IOException e) {
            throw new IOException("리스너 %s 열기: %s".formatted(ep.config.id(), e.getMessage()), e);
        }
        ep.counters.port(s.getAddress().getPort());
        HttpReceiver h = new HttpReceiver(ep, s);
        s.createContext("/", h::handle);
        s.setExecutor(h.executor);
        return h;
    }

    /** 실제로 묶인 주소. */
    public InetSocketAddress address() {
        return server.getAddress();
    }

    public void start() {
        server.start();
    }

    /** 새 요청을 막고 처리 중인 요청이 끝날 때까지(최대 {@code waitSeconds}) 기다린다. */
    public void close(int waitSeconds) {
        server.stop(waitSeconds);
        executor.close();
    }

    @Override
    public void close() {
        close(10);
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String reqId = ex.getRequestHeaders().getFirst("X-Request-Id");
            if (!validRequestId(reqId)) {
                byte[] r = new byte[16];
                random.nextBytes(r);
                reqId = HexFormat.of().formatHex(r);
            }
            ex.getResponseHeaders().set("X-Request-Id", reqId);
            if (!INGEST_PATH.equals(ex.getRequestURI().getPath())) {
                problem(ex, reqId, 404, "", "경로가 없다", "");
                return;
            }
            if (!"POST".equals(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "POST");
                problem(ex, reqId, 405, "", "메서드를 받을 수 없다", "POST만 받는다");
                return;
            }
            if (!CONTENT_TYPE_NDJSON.equals(mediaType(ex.getRequestHeaders().getFirst("Content-Type")))) {
                problem(ex, reqId, 415, "", "형식을 받을 수 없다", "Content-Type은 " + CONTENT_TYPE_NDJSON + "이어야 한다");
                return;
            }
            String enc = ex.getRequestHeaders().getFirst("Content-Encoding");
            enc = enc == null ? "" : enc.strip().toLowerCase(Locale.ROOT);
            if (!enc.isEmpty() && !enc.equals("identity") && !enc.equals("gzip")) {
                problem(ex, reqId, 415, "", "형식을 받을 수 없다", "Content-Encoding은 gzip만 받는다");
                return;
            }
            Scratch sc = pool.poll();
            if (sc == null) {
                sc = new Scratch();
            }
            try {
                ingest(ex, reqId, enc.equals("gzip"), sc);
            } finally {
                if (sc.body.capacity() <= MAX_POOLED_SCRATCH) {
                    pool.offer(sc);
                }
            }
        } catch (IOException | RuntimeException e) {
            // 연결이 끊긴 것이 대부분이다. 보내는 쪽이 다시 보낸다(at-least-once).
            LOG.log(Level.DEBUG, "요청 처리 실패 (리스너 %s): %s".formatted(ep.config.id(), e.getMessage()));
        }
    }

    /** 받은 {@code X-Request-Id}를 그대로 돌려줘도 되는가: 128자 이하, 영숫자와 {@code . _ -}만(헤더·로그 주입 방지). */
    public static boolean validRequestId(String id) {
        if (id == null || id.isEmpty() || id.length() > 128) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '_'
                    || c == '-')) {
                return false;
            }
        }
        return true;
    }

    private static String mediaType(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semi = contentType.indexOf(';');
        return (semi < 0 ? contentType : contentType.substring(0, semi)).strip().toLowerCase(Locale.ROOT);
    }

    private void ingest(HttpExchange ex, String reqId, boolean gzip, Scratch sc) throws IOException {
        var s = ep.settings;
        long max = s.httpMaxRequestBytes();
        String tooLarge = "본문이 상한 %d바이트를 넘었다 (data.ingest.http.max_request_bytes)".formatted(max);
        int status = readBody(ex.getRequestBody(), gzip, max, sc);
        if (status == 413) {
            problem(ex, reqId, 413, PROBLEM_TOO_LARGE, "본문을 받을 수 없다", tooLarge);
            return;
        }
        if (status == 400) {
            problem(ex, reqId, 400, "", "본문을 받을 수 없다", "본문을 읽을 수 없다(깨진 압축 등)");
            return;
        }
        byte[] body = sc.body.array();
        int bodyLen = sc.body.length();
        int n = countLines(body, bodyLen);
        if (n > s.httpMaxLines()) {
            problem(ex, reqId, 413, PROBLEM_TOO_LARGE, "요청이 수집 상한을 넘었다",
                    "줄 수 %d이 상한 %d를 넘었다 (data.ingest.http.max_lines)".formatted(n, s.httpMaxLines()));
            return;
        }
        InetSocketAddress remote = ex.getRemoteAddress();
        Source src = remote == null ? ep.unknown : ep.source(remote.getAddress());
        Pipeline pipe = ep.pipeline;
        Batch b = pipe.newBatch(ep.counters);
        Result result = new Result();
        int accepted = 0;
        long now = Clock.nowMicros();
        int lineNo = 0;
        for (int pos = 0; pos < bodyLen; ) {
            int nl = indexOf(body, (byte) '\n', pos, bodyLen);
            int lineEnd = nl < 0 ? bodyLen : nl;
            int ls = pos;
            pos = nl < 0 ? bodyLen : nl + 1;
            lineNo++;
            int le = lineEnd;
            if (le > ls && body[le - 1] == '\r') {
                le--;
            }
            if (isBlank(body, ls, le)) {
                continue; // 빈 줄은 건너뛰고 세지 않는다 (ingest.yaml)
            }
            if (le - ls > s.httpMaxLineBytes()) {
                result.reject(NdjsonRaw.LINE_TOO_LONG, lineNo);
                ep.counters.oversize.increment();
                continue;
            }
            sc.raw.reset();
            String reason = NdjsonRaw.extract(sc.raw, body, ls, le - ls);
            if (reason != null) {
                result.reject(reason, lineNo);
                continue;
            }
            b.add(sc.raw.array(), 0, sc.raw.length(), src, now);
            if (accepted == sc.lineNos.length) {
                sc.lineNos = java.util.Arrays.copyOf(sc.lineNos, accepted * 2);
            }
            sc.lineNos[accepted++] = lineNo;
            ep.counters.events.increment();
            ep.counters.bytes.add(sc.raw.length());
        }
        ep.registry.recv.events.addAndGet(b.size());
        ep.registry.recv.bytes.addAndGet(b.bytes());
        ep.registry.recv.batches.incrementAndGet();

        if (b.size() == 0) {
            pipe.release(b);
            writeResult(ex, result);
            return;
        }
        try {
            pipe.submitWait(b);
        } catch (Pipeline.ClosedException e) {
            // 종료 중이다. 아무 줄도 넣지 않았다.
            pipe.release(b);
            ex.getResponseHeaders().set("Retry-After", RETRY_AFTER_SECONDS);
            problem(ex, reqId, 503, PROBLEM_BACKPRESSURE, "수집 경로가 지금 받을 수 없다", "종료 중이다");
            return;
        }
        int first = b.firstUnpersistedLine();
        Exception err = b.error();
        pipe.release(b);
        if (err != null && first >= 0) {
            ex.getResponseHeaders().set("Retry-After", RETRY_AFTER_SECONDS);
            if (first == 0) {
                problem(ex, reqId, 503, PROBLEM_BACKPRESSURE, "수집 경로가 지금 받을 수 없다", journalDetail(err));
                return;
            }
            result.accepted = first;
            result.unprocessedFromLine = sc.lineNos[first];
            writeResult(ex, result);
            return;
        }
        result.accepted = accepted;
        writeResult(ex, result);
    }

    private static String journalDetail(Exception err) {
        if (err instanceof JournalWriteException j && j.reason() == JournalWriteException.Reason.NO_SPACE) {
            return "Journal 공간이 없다";
        }
        return "Journal에 쓸 수 없다";
    }

    /**
     * 본문을 {@code sc.body}에 읽는다. 압축된 채로도, 푼 뒤에도 {@code max}를 적용한다 — 푸는 도중 넘으면 바로 멈춘다
     * (압축 폭탄). 문제가 없으면 0, 아니면 HTTP 상태.
     */
    private static int readBody(InputStream raw, boolean gzip, long max, Scratch sc) {
        sc.body.reset();
        LimitedInputStream limited = new LimitedInputStream(raw, max);
        try {
            InputStream in = limited;
            if (gzip) {
                try {
                    in = new GZIPInputStream(limited, 8192);
                } catch (ZipException | java.io.EOFException e) {
                    return limited.exceeded ? 413 : 400;
                }
            }
            try (InputStream r = in) {
                int n;
                while ((n = r.read(sc.chunk)) > 0) {
                    if (sc.body.length() + (long) n > max) {
                        return 413;
                    }
                    sc.body.put(sc.chunk, 0, n);
                }
            }
            return 0;
        } catch (IOException e) {
            return limited.exceeded ? 413 : 400;
        }
    }

    /** 원본(압축) 바이트 상한을 지키는 스트림. 넘으면 예외로 멈춘다. */
    private static final class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long left;
        boolean exceeded;

        LimitedInputStream(InputStream in, long max) {
            this.in = in;
            this.left = max;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, (int) Math.min(len, left + 1));
            if (n > 0) {
                left -= n;
                if (left < 0) {
                    exceeded = true;
                    throw new IOException("본문이 상한을 넘었다");
                }
            }
            return n;
        }
    }

    /** 빈 줄이 아닌 줄 수 (data.ingest.http.max_lines의 기준). */
    private static int countLines(byte[] body, int len) {
        int n = 0;
        for (int pos = 0; pos < len; ) {
            int nl = indexOf(body, (byte) '\n', pos, len);
            int end = nl < 0 ? len : nl;
            if (!isBlank(body, pos, end)) {
                n++;
            }
            pos = nl < 0 ? len : nl + 1;
        }
        return n;
    }

    private static int indexOf(byte[] b, byte c, int from, int end) {
        for (int i = from; i < end; i++) {
            if (b[i] == c) {
                return i;
            }
        }
        return -1;
    }

    /** Go bytes.TrimSpace와 같은 ASCII 공백(\t \n \v \f \r SP). */
    private static boolean isBlank(byte[] b, int s, int e) {
        for (int i = s; i < e; i++) {
            byte c = b[i];
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r' && c != 0x0B && c != 0x0C) {
                return false;
            }
        }
        return true;
    }

    /** 응답 IngestResult. */
    private static final class Result {
        int accepted;
        int rejected;
        int unprocessedFromLine = -1;
        final List<String> reasons = new ArrayList<>();
        final List<int[]> counts = new ArrayList<>(); // [count]
        final List<List<Integer>> lines = new ArrayList<>();

        void reject(String reason, int line) {
            rejected++;
            int i = reasons.indexOf(reason);
            if (i < 0) {
                reasons.add(reason);
                counts.add(new int[] {1});
                List<Integer> l = new ArrayList<>();
                l.add(line);
                lines.add(l);
                return;
            }
            counts.get(i)[0]++;
            if (lines.get(i).size() < MAX_REJECTION_LINES) {
                lines.get(i).add(line);
            }
        }

        String toJson() {
            StringBuilder sb = new StringBuilder(128);
            sb.append("{\"accepted\":").append(accepted).append(",\"rejected\":").append(rejected)
                    .append(",\"rejections\":[");
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("{\"reason\":");
                Json.quote(sb, reasons.get(i));
                sb.append(",\"count\":").append(counts.get(i)[0]).append(",\"lines\":").append(lines.get(i)).append('}');
            }
            sb.append(']');
            if (unprocessedFromLine >= 0) {
                sb.append(",\"unprocessed_from_line\":").append(unprocessedFromLine);
            }
            return sb.append("}\n").toString();
        }
    }

    private static void writeResult(HttpExchange ex, Result r) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json");
        send(ex, 200, r.toJson());
    }

    private static void problem(HttpExchange ex, String reqId, int status, String type, String title, String detail)
            throws IOException {
        StringBuilder sb = new StringBuilder(160).append("{\"type\":");
        Json.quote(sb, type.isEmpty() ? "about:blank" : type);
        sb.append(",\"title\":");
        Json.quote(sb, title);
        sb.append(",\"status\":").append(status);
        if (!detail.isEmpty()) {
            sb.append(",\"detail\":");
            Json.quote(sb, detail);
        }
        sb.append(",\"request_id\":");
        Json.quote(sb, reqId);
        sb.append("}\n");
        ex.getResponseHeaders().set("Content-Type", CONTENT_TYPE_PROBLEM);
        send(ex, status, sb.toString());
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }
}
