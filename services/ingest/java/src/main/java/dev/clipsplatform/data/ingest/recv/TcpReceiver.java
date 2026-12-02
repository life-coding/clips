package dev.clipsplatform.data.ingest.recv;

import dev.clipsplatform.data.ingest.parse.Source;
import dev.clipsplatform.data.ingest.pipeline.Batch;
import dev.clipsplatform.data.ingest.pipeline.Pipeline;
import java.io.IOException;
import java.io.InputStream;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Syslog TCP 수신기 (RFC 6587).
 *
 * <p>프레이밍은 메시지마다 판별한다: '숫자열 SP'로 시작하면 octet-counting(§3.4.1), 아니면 줄바꿈(non-transparent,
 * §3.4.2). 한 연결에서 섞여 와도 따라간다. Go 구현과 같은 판별 규칙이다(D1 결정: 첫 바이트가 숫자인 것만으로는
 * octet-counting으로 보지 않는다 — DPX·TG CSV 본문이 숫자로 시작한다).
 *
 * <p>역압: 배치를 파이프라인에 넘기는 {@link Pipeline#submit}이 막히면 이 연결은 다음 읽기를 하지 않는다. 커널 수신
 * 버퍼가 차면 TCP 창이 닫혀 송신자가 느려진다 (docs/architecture.md §4.1).
 *
 * <p><b>가상 스레드</b>: 연결마다 가상 스레드 하나가 블로킹 읽기를 한다. 연결 수(기본 상한 1024)만큼 플랫폼 스레드를
 * 두면 스택 메모리가 크고, 셀렉터 기반 비동기 코드는 프레이밍 상태 기계를 콜백으로 쪼개야 한다. 가상 스레드는 블로킹
 * 코드 그대로 연결 수에 비례하는 비용이 작다(E1 결과 절). 파싱은 이 스레드에서 하지 않는다(파이프라인의 플랫폼 스레드).
 */
public final class TcpReceiver implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(TcpReceiver.class.getName());

    /**
     * RFC 6587 octet-counting MSG-LEN의 자릿수 상한. 메시지 상한이 1MiB(7자리) 이하이므로 넉넉하고, 이보다 길면 프레임이
     * 아니다.
     */
    static final int MAX_OCTET_COUNT_DIGITS = 10;

    /** 읽기 한 번의 크기. 읽기 한 번에 들어온 완성 메시지들이 배치 하나가 된다. */
    static final int READ_CHUNK = 64 << 10;

    /** 블로킹 읽기가 종료 여부·유휴 시간을 다시 보는 간격. */
    private static final int POLL_MILLIS = 250;

    private final Endpoint ep;
    private final ServerSocket server;
    private final ExecutorService connections = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private volatile boolean closing;
    private Thread acceptor;

    private TcpReceiver(Endpoint ep, ServerSocket server) {
        this.ep = ep;
        this.server = server;
    }

    /**
     * 소켓을 연다. {@link #start}로 받기 시작한다.
     *
     * @throws IOException 묶을 수 없을 때
     */
    public static TcpReceiver open(Endpoint ep) throws IOException {
        ServerSocket s = new ServerSocket();
        try {
            s.bind(new InetSocketAddress(UdpReceiver.bindHost(ep), ep.config.port()), 1024);
        } catch (IOException e) {
            s.close();
            throw new IOException("리스너 %s 열기: %s".formatted(ep.config.id(), e.getMessage()), e);
        }
        ep.counters.port(s.getLocalPort());
        ep.counters.connectionsKnown(true);
        return new TcpReceiver(ep, s);
    }

    /** 실제로 묶인 주소. */
    public InetSocketAddress address() {
        return (InetSocketAddress) server.getLocalSocketAddress();
    }

    /** 연결을 받는 스레드를 띄운다. */
    public void start() {
        acceptor = Thread.ofPlatform().name("ingest-tcp-" + ep.config.id()).unstarted(this::acceptLoop);
        acceptor.start();
    }

    private void acceptLoop() {
        while (!closing) {
            Socket c;
            try {
                c = server.accept();
            } catch (IOException e) {
                if (!closing) {
                    LOG.log(Level.ERROR, "리스너 %s accept 실패: %s".formatted(ep.config.id(), e.getMessage()));
                }
                return;
            }
            if (ep.counters.connections.incrementAndGet() > ep.settings.tcpMaxConnections()) {
                // 연결 수 상한(자원 고갈 방지). 세고 바로 닫는다.
                ep.counters.connections.decrementAndGet();
                ep.counters.connRejected.increment();
                closeQuietly(c);
                continue;
            }
            open.add(c);
            try {
                connections.execute(() -> serveConnection(c));
            } catch (RuntimeException e) {
                open.remove(c);
                ep.counters.connections.decrementAndGet();
                closeQuietly(c);
            }
        }
    }

    private static void closeQuietly(Socket c) {
        try {
            c.close();
        } catch (IOException e) {
            // 읽기 전용 연결이다. 닫기 실패로 잃을 데이터가 없다.
            LOG.log(Level.DEBUG, "연결 닫기 실패: " + e.getMessage());
        }
    }

    private void serveConnection(Socket c) {
        try {
            Source src = ep.source(c.getInetAddress());
            new Framer(this, ep, src).run(c);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "TCP 연결을 끝냈다 (리스너 %s): %s".formatted(ep.config.id(), e.getMessage()));
        } catch (Pipeline.ClosedException e) {
            LOG.log(Level.DEBUG, "종료 중이라 TCP 연결을 끝냈다");
        } finally {
            open.remove(c);
            ep.counters.connections.decrementAndGet();
            closeQuietly(c);
        }
    }

    /**
     * 새 연결을 막고, 열린 연결이 이미 읽은 완성 메시지를 파이프라인에 넘기고 끝날 때까지 기다린다.
     */
    @Override
    public void close() throws IOException {
        closing = true;
        IOException err = null;
        try {
            server.close();
        } catch (IOException e) {
            err = e;
        }
        if (acceptor != null) {
            try {
                acceptor.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // 연결 스레드는 POLL_MILLIS 안에 closing을 보고 남은 배치를 넘긴 뒤 끝난다.
        connections.shutdown();
        try {
            if (!connections.awaitTermination(30, TimeUnit.SECONDS)) {
                open.forEach(TcpReceiver::closeQuietly);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (err != null) {
            throw err;
        }
    }

    /**
     * 연결 하나의 RFC 6587 프레임 해석 상태. 연결을 맡은 가상 스레드 하나만 쓴다(공유하지 않는다).
     */
    private static final class Framer {
        private final TcpReceiver owner;
        private final Endpoint ep;
        private final Source src;
        private final int max;
        /** [r, w)가 아직 처리하지 않은 바이트. */
        private final byte[] buf;
        private int r;
        private int w;
        /** 이번 읽기의 수신 시각. 읽기 한 번에 들어온 메시지는 같은 시각을 쓴다. */
        private long now;
        /** octet-counting 상한 초과 프레임의 남은 바이트(버린다). */
        private long skip;
        /** 줄바꿈 프레이밍 상한 초과 줄을 다음 LF까지 버리는 중. */
        private boolean discard;

        Framer(TcpReceiver owner, Endpoint ep, Source src) {
            this.owner = owner;
            this.ep = ep;
            this.src = src;
            this.max = ep.settings.syslogMaxMessageBytes();
            this.buf = new byte[max + MAX_OCTET_COUNT_DIGITS + 1 + READ_CHUNK];
        }

        void run(Socket c) throws IOException, Pipeline.ClosedException {
            c.setSoTimeout(POLL_MILLIS);
            InputStream in = c.getInputStream();
            long idleNanos = ep.settings.tcpIdleTimeout().toNanos();
            long lastData = System.nanoTime();
            while (true) {
                if (w == buf.length) {
                    // 처리하지 못한 바이트가 버퍼를 다 채웠다. 프레임 상한 + 머리보다 크게 잡았으므로 여기 오면 구현 실수다.
                    throw new IOException("프레임 버퍼가 찼다");
                }
                int n;
                boolean eof = false;
                try {
                    n = in.read(buf, w, buf.length - w);
                    if (n < 0) {
                        n = 0;
                        eof = true;
                    } else {
                        lastData = System.nanoTime();
                    }
                } catch (SocketTimeoutException e) {
                    n = 0;
                    if (!owner.closing && System.nanoTime() - lastData < idleNanos) {
                        continue; // 아직 기다린다
                    }
                    eof = true; // 종료 중이거나 유휴 상한(slowloris 방지)
                } catch (SocketException e) {
                    n = 0;
                    eof = true; // 상대가 끊었다(RST)
                }
                now = Clock.nowMicros();
                w += n;
                ep.registry.recv.bytes.addAndGet(n);
                Batch b = ep.pipeline.newBatch(ep.counters);
                IOException frameErr = null;
                try {
                    frames(b);
                } catch (IOException e) {
                    frameErr = e;
                }
                if (b.size() > 0) {
                    ep.registry.recv.batches.incrementAndGet();
                    ep.pipeline.submit(b);
                } else {
                    ep.pipeline.release(b);
                }
                if (frameErr != null) {
                    throw frameErr;
                }
                // 남은 조각을 앞으로 당긴다.
                System.arraycopy(buf, r, buf, 0, w - r);
                w -= r;
                r = 0;
                if (eof) {
                    if (w > 0 || skip > 0) {
                        ep.counters.truncated.increment(); // 프레임 중간에서 끊겼다. 잘린 메시지는 넣지 않고 센다
                    }
                    return;
                }
            }
        }

        /** 버퍼의 완성 프레임을 배치에 넣는다. 프레이밍 오류(되돌릴 수 없는 상태)면 예외다. */
        private void frames(Batch b) throws IOException {
            while (r < w) {
                if (skip > 0) {
                    int n = (int) Math.min(skip, w - r);
                    skip -= n;
                    r += n;
                    continue;
                }
                if (discard) {
                    int i = indexOfLf(r, w);
                    if (i < 0) {
                        r = w;
                        return;
                    }
                    r = i + 1;
                    discard = false;
                    continue;
                }
                int kind = octetCounted(r, w);
                if (kind == MORE) {
                    return; // 길이 칸인지 아직 알 수 없다
                }
                if (kind == OCTET) {
                    if (!octet(b)) {
                        return;
                    }
                    continue;
                }
                int i = indexOfLf(r, w);
                if (i < 0) {
                    if (w - r > max) {
                        ep.counters.oversize.increment();
                        discard = true;
                        r = w;
                    }
                    return; // 줄이 아직 끝나지 않았다
                }
                if (i - r > max) {
                    ep.counters.oversize.increment(); // 한 번에 다 온 긴 줄. 세고 버린다
                } else {
                    emit(b, r, i - r);
                }
                r = i + 1;
            }
        }

        private int indexOfLf(int from, int to) {
            for (int i = from; i < to; i++) {
                if (buf[i] == '\n') {
                    return i;
                }
            }
            return -1;
        }

        private static final int LINE = 0;
        private static final int OCTET = 1;
        private static final int MORE = 2;

        /**
         * 프레임이 octet-counting('MSG-LEN SP')으로 시작하는가. 1~9로 시작하는 숫자열 바로 뒤에 SP가 와야 한다.
         * 숫자만 왔으면 바이트가 더 와야 판별할 수 있다(MORE).
         */
        private int octetCounted(int from, int to) {
            byte c0 = buf[from];
            if (c0 < '1' || c0 > '9') {
                return LINE;
            }
            for (int i = 1; from + i < to && i <= MAX_OCTET_COUNT_DIGITS; i++) {
                byte c = buf[from + i];
                if (c == ' ') {
                    return OCTET;
                }
                if (c < '0' || c > '9') {
                    return LINE;
                }
            }
            return to - from <= MAX_OCTET_COUNT_DIGITS ? MORE : LINE;
        }

        /** 'MSG-LEN SP MSG' 하나를 읽는다. 바이트가 더 와야 하면 false. */
        private boolean octet(Batch b) throws IOException {
            int sp = -1;
            for (int i = r; i < w && i <= r + MAX_OCTET_COUNT_DIGITS; i++) {
                if (buf[i] == ' ') {
                    sp = i;
                    break;
                }
            }
            if (sp < 0) {
                if (w - r > MAX_OCTET_COUNT_DIGITS) {
                    throw new IOException("octet-counting 길이 칸이 %d자리를 넘는다".formatted(MAX_OCTET_COUNT_DIGITS));
                }
                return false;
            }
            long length = 0;
            for (int i = r; i < sp; i++) {
                byte c = buf[i];
                if (c < '0' || c > '9') {
                    throw new IOException("octet-counting 길이 칸에 숫자가 아닌 바이트가 있다");
                }
                length = length * 10 + (c - '0');
            }
            if (length > max) {
                // 상한을 넘는 프레임은 길이를 아니까 건너뛰고 다음 프레임부터 계속 읽는다.
                ep.counters.oversize.increment();
                skip = length;
                r = sp + 1;
                return true;
            }
            if (w - (sp + 1) < length) {
                return false;
            }
            emit(b, sp + 1, (int) length);
            r = sp + 1 + (int) length;
            return true;
        }

        private void emit(Batch b, int off, int len) {
            len = Endpoint.trimEol(buf, off, len);
            if (len == 0) {
                return;
            }
            ep.counters.events.increment();
            ep.counters.bytes.add(len);
            ep.registry.recv.events.incrementAndGet();
            b.add(buf, off, len, src, now);
        }
    }
}
