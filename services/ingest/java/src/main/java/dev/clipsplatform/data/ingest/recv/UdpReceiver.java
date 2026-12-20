package dev.clipsplatform.data.ingest.recv;

import dev.clipsplatform.data.ingest.metrics.KernelDrops;
import dev.clipsplatform.data.ingest.parse.Source;
import dev.clipsplatform.data.ingest.pipeline.Batch;
import dev.clipsplatform.data.ingest.pipeline.Pipeline;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.concurrent.TimeUnit;

/**
 * Syslog UDP 수신기 (RFC 5426: 데이터그램 하나 = 메시지 하나). 스레드 하나가 받는다.
 *
 * <p>UDP에는 역압이 없다. 파이프라인이 막히면 이 스레드가 멈추고 커널 소켓 버퍼가 차서 커널이 버린다. 그 수는
 * /proc/net/udp의 drops로 센다(udp_dropped_total, docs/architecture.md §4.1).
 *
 * <p>할당: 데이터그램은 direct 버퍼 하나로 받아 배치 버퍼로 한 번 복사한다. 송신 주소 객체는 JDK가 같은 송신자면
 * 재사용하므로(DatagramChannelImpl의 송신자 캐시) 직전 주소와 참조가 같으면 장비 표를 다시 찾지 않는다.
 */
public final class UdpReceiver implements AutoCloseable {

    /** 배치의 첫 메시지 뒤 이만큼 지나면 덜 찬 배치도 넘긴다. 느린 송신에서 지연을 이 값으로 묶는다. */
    static final long FLUSH_AFTER_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    /** 배치가 비었을 때 종료 여부를 다시 보는 간격. */
    private static final long IDLE_SELECT_MILLIS = 200;

    private final Endpoint ep;
    private final DatagramChannel channel;
    private final Selector selector;
    private volatile boolean closing;
    private Thread thread;

    private UdpReceiver(Endpoint ep, DatagramChannel channel, Selector selector) {
        this.ep = ep;
        this.channel = channel;
        this.selector = selector;
    }

    /**
     * 소켓을 연다. {@link #start}로 받기 시작한다.
     *
     * @throws IOException 묶을 수 없을 때
     */
    public static UdpReceiver open(Endpoint ep) throws IOException {
        DatagramChannel ch = DatagramChannel.open();
        try {
            int bufBytes = ep.config.recvBufferBytes() != 0 ? ep.config.recvBufferBytes()
                    : ep.settings.udpRecvBufferBytes();
            if (bufBytes > 0) {
                // 커널이 rmem_max로 깎을 수 있다. 깎여도 받을 수는 있으므로 기동을 막지 않는다.
                ch.setOption(StandardSocketOptions.SO_RCVBUF, bufBytes);
            }
            ch.bind(new InetSocketAddress(bindHost(ep), ep.config.port()));
            ch.configureBlocking(false);
            Selector sel = Selector.open();
            ch.register(sel, SelectionKey.OP_READ);
            int port = ((InetSocketAddress) ch.getLocalAddress()).getPort();
            ep.counters.port(port);
            ep.counters.kernelDrops(() -> KernelDrops.udp(port));
            return new UdpReceiver(ep, ch, sel);
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw new IOException("리스너 %s 열기: %s".formatted(ep.config.id(), e.getMessage()), e);
        }
    }

    static String bindHost(Endpoint ep) {
        return ep.config.bind().isEmpty() ? "0.0.0.0" : ep.config.bind();
    }

    /** 실제로 묶인 주소. */
    public InetSocketAddress address() throws IOException {
        return (InetSocketAddress) channel.getLocalAddress();
    }

    /** 받는 스레드를 띄운다. */
    public void start() {
        thread = Thread.ofPlatform().name("ingest-udp-" + ep.config.id()).unstarted(this::serve);
        thread.start();
    }

    private void serve() {
        int maxMsg = ep.settings.syslogMaxMessageBytes();
        // 한 바이트 더 받을 자리를 준다: 상한보다 큰 데이터그램을 잘린 채 받아들이지 않고 알아본다.
        ByteBuffer rx = ByteBuffer.allocateDirect(maxMsg + 1);
        Pipeline pipe = ep.pipeline;
        Batch b = pipe.newBatch(ep.counters);
        long batchStarted = 0;
        SocketAddress lastFrom = null;
        Source src = ep.unknown;
        try {
            while (!closing) {
                rx.clear();
                SocketAddress from = channel.receive(rx);
                if (from == null) {
                    if (b.size() > 0) {
                        long wait = FLUSH_AFTER_NANOS - (System.nanoTime() - batchStarted);
                        if (wait <= 0) {
                            b = flush(b);
                            continue;
                        }
                        selector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(wait)));
                    } else {
                        selector.select(IDLE_SELECT_MILLIS);
                    }
                    selector.selectedKeys().clear();
                    continue;
                }
                rx.flip();
                int n = rx.remaining();
                if (n > maxMsg) {
                    ep.counters.oversize.increment();
                    continue;
                }
                while (rx.remaining() > 0) { // 끝의 줄바꿈(LF, CRLF)을 벗긴다
                    byte last = rx.get(rx.limit() - 1);
                    if (last != '\n' && last != '\r') {
                        break;
                    }
                    rx.limit(rx.limit() - 1);
                }
                if (rx.remaining() == 0) {
                    continue; // 빈 데이터그램. 보존할 내용이 없다
                }
                // 같은 송신자가 이어 보내는 것이 보통이라 직전 주소와 같으면 표를 다시 찾지 않는다.
                if (from != lastFrom) {
                    lastFrom = from;
                    src = ep.source(((InetSocketAddress) from).getAddress());
                }
                ep.counters.events.increment();
                ep.counters.bytes.add(n);
                ep.registry.recv.events.incrementAndGet();
                ep.registry.recv.bytes.addAndGet(n);
                if (b.size() == 0) {
                    batchStarted = System.nanoTime();
                }
                b.add(rx, src, Clock.nowMicros());
                if (b.size() >= ep.settings.batchMaxLines()) {
                    b = flush(b);
                }
            }
        } catch (IOException e) {
            if (!closing) {
                System.getLogger(UdpReceiver.class.getName()).log(System.Logger.Level.ERROR,
                        "리스너 %s 읽기 실패: %s".formatted(ep.config.id(), e.getMessage()));
            }
        } catch (Pipeline.ClosedException e) {
            return; // 종료 중이다. 남은 배치는 넣을 곳이 없다(아래에서 센다)
        } finally {
            if (b.size() > 0) {
                try {
                    pipe.submit(b);
                } catch (Pipeline.ClosedException e) {
                    ep.registry.recv.dropped.addAndGet(b.size());
                }
            }
        }
    }

    private Batch flush(Batch b) throws Pipeline.ClosedException {
        ep.registry.recv.batches.incrementAndGet();
        ep.pipeline.submit(b);
        return ep.pipeline.newBatch(ep.counters);
    }

    /** 받기를 멈추고 소켓을 닫는다. 모아 둔 배치는 파이프라인에 넘긴 뒤 끝난다. */
    @Override
    public void close() throws IOException {
        closing = true;
        selector.wakeup();
        if (thread != null) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            selector.close();
        } finally {
            channel.close();
        }
    }
}
