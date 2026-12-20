package dev.clipsplatform.data.ingest.app;

import dev.clipsplatform.data.ingest.config.IngestConfig;
import dev.clipsplatform.data.ingest.config.IngestSettings;
import dev.clipsplatform.data.ingest.metrics.Registry;
import dev.clipsplatform.data.ingest.parse.Catalog;
import dev.clipsplatform.data.ingest.pipeline.Pipeline;
import dev.clipsplatform.data.ingest.recv.Endpoint;
import dev.clipsplatform.data.ingest.recv.HttpReceiver;
import dev.clipsplatform.data.ingest.recv.TcpReceiver;
import dev.clipsplatform.data.ingest.recv.UdpReceiver;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 프로세스가 연 수신 리스너 전부(설정 파일로 연 것 + {@code /internal/listeners}로 연 것). 여닫기를 맡는다.
 *
 * <p>추가·중지는 이 객체의 잠금으로 한 번에 하나씩 한다 — 같은 포트를 두 요청이 동시에 열지 않게
 * (ops-metrics.yaml {@code /internal/listeners} "동시성"). 목록 조회도 같은 잠금을 잡지만 복사만 하므로 짧다.
 *
 * <p>API로 연 리스너는 저장하지 않는다(v0). 다시 띄우면 설정 파일의 리스너만 돌아온다.
 */
final class Listeners {

    private static final System.Logger LOG = System.getLogger(Listeners.class.getName());

    /** 이 아래 포트는 특권 포트다. API로는 열지 않는다(root 권한에 기대는 설정을 원격으로 만들지 않는다). */
    static final int MIN_API_PORT = 1024;

    /** recv_buffer_bytes 상한. {@code data.ingest.udp.recv_buffer_bytes}의 상한과 같다. */
    static final int MAX_RECV_BUFFER_BYTES = 1 << 30;

    static final String PROBLEM_PORT_IN_USE = "urn:problem:data.ops.listener-port-in-use";
    static final String PROBLEM_REJECTED = "urn:problem:data.ingest.listener-rejected";
    static final String PROBLEM_UNAVAILABLE = "urn:problem:common.service-unavailable";
    static final String PROBLEM_INTERNAL = "urn:problem:common.internal-error";

    /** 리스너를 열 수 없다. HTTP 문제 응답으로 그대로 옮긴다. {@code detail}에는 입력 값을 넣지 않는다(검증 전 값일 수 있다). */
    static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;
        final String type;
        final String title;

        Rejected(int status, String type, String title, String detail) {
            super(detail);
            this.status = status;
            this.type = type;
            this.title = title;
        }

        static Rejected unprocessable(String detail) {
            return new Rejected(422, PROBLEM_REJECTED, "리스너를 열 수 없다", detail);
        }

        static Rejected conflict(String detail) {
            return new Rejected(409, PROBLEM_PORT_IN_USE, "그 포트에 이미 리스너가 있다", detail);
        }
    }

    /**
     * API로 받은 리스너 요청(ListenerSpec + 파서 선택 칸). 모양 검사(400)는 {@code ListenerApi}가 끝냈다.
     *
     * @param name            비면 id
     * @param bind            비면 모든 인터페이스
     * @param tlsProfile      비면 없음
     * @param recvBufferBytes 0이면 프로세스 기본값
     * @param deviceType      파서 선택 키. 비면 422
     * @param formatVersion   비면 장비 종류를 다루는 파서가 하나일 때 그것
     */
    record Spec(String name, String protocol, String bind, int port, String tlsProfile, int recvBufferBytes,
                String deviceType, String formatVersion) {
    }

    /** 열려 있는 리스너 하나. */
    record Running(IngestConfig.Listener config, String name, Endpoint endpoint, Closer closer,
                   InetSocketAddress address, Instant since) {

        String bind() {
            return config.bind().isEmpty() ? "0.0.0.0" : config.bind();
        }
    }

    @FunctionalInterface
    interface Closer {
        void close() throws IOException;
    }

    private final Catalog catalog;
    private final IngestSettings settings;
    private final List<IngestConfig.Device> devices;
    private final Registry registry;
    private final Pipeline pipeline;
    private final Map<String, Running> byId = new LinkedHashMap<>();
    private boolean closed;

    Listeners(Catalog catalog, IngestSettings settings, List<IngestConfig.Device> devices, Registry registry,
              Pipeline pipeline) {
        this.catalog = catalog;
        this.settings = settings;
        this.devices = List.copyOf(devices);
        this.registry = registry;
        this.pipeline = pipeline;
    }

    /**
     * 설정 파일의 리스너를 연다. 기동 때만 부른다. 상한은 설정 검사({@link IngestConfig#parse})가 이미 봤다.
     *
     * @throws IOException 소켓을 열 수 없을 때
     * @throws IllegalArgumentException 장비 종류·파서가 생성물에 없을 때
     */
    synchronized void openConfigured(IngestConfig.Listener l) throws IOException {
        Running r = open(l, l.id());
        LOG.log(Level.INFO, "리스너를 열었다: %s %s %s (장비 종류 %s)".formatted(l.id(), l.protocol(), r.address(),
                l.deviceType()));
    }

    /**
     * API 요청으로 리스너를 연다. 소켓 바인드가 끝난 뒤에 돌아온다. 열지 못하면 아무것도 남기지 않는다.
     *
     * <p>검사 순서는 종료 중(503) → 값(422, 장비 종류·파서 선택 포함) → 중복(409) → 상한(422) → 소켓 열기다
     * (모양 400은 {@code ListenerApi}가 먼저 봤다). ingest-go(D2)와 같은 순서라 같은 요청에 두 구현이 같은 코드를 낸다.
     *
     * @throws Rejected 409(같은 protocol·port, OS 주소 사용 중), 422(특권 포트, 바인드 주소, 프로토콜, tls_profile,
     *                  장비 종류, 상한), 503(종료 중), 500(그 밖의 소켓 오류)
     */
    synchronized Running add(Spec s, String requestId) throws Rejected {
        if (closed) {
            throw new Rejected(503, PROBLEM_UNAVAILABLE, "지금 처리할 수 없다", "프로세스가 종료 중이다");
        }
        if (s.protocol().equals("tls")) {
            throw Rejected.unprocessable("이 구현은 tls 리스너를 지원하지 않는다(단계 2)");
        }
        if (!s.tlsProfile().isEmpty()) {
            throw Rejected.unprocessable("모르는 tls_profile이다(tls 프로파일이 설정되어 있지 않다)");
        }
        if (s.port() < MIN_API_PORT) {
            throw Rejected.unprocessable("특권 포트(%d 미만)는 열지 않는다".formatted(MIN_API_PORT));
        }
        if (s.recvBufferBytes() > MAX_RECV_BUFFER_BYTES) {
            throw Rejected.unprocessable("recv_buffer_bytes는 %d 이하여야 한다".formatted(MAX_RECV_BUFFER_BYTES));
        }
        checkBind(s.bind());
        if (s.deviceType().isEmpty()) {
            throw Rejected.unprocessable("device_type이 필요하다(파서 선택 키)");
        }
        checkParser(s.deviceType(), s.formatVersion());
        for (Running r : byId.values()) {
            if (r.config().protocol().equals(s.protocol()) && r.address().getPort() == s.port()) {
                throw Rejected.conflict("%s/%d 리스너가 이미 있다 (id %s)".formatted(s.protocol(), s.port(),
                        r.config().id()));
            }
        }
        // 권고 형식 <protocol>-<port>. 위에서 protocol·port가 겹치지 않음을 봤으므로 설정 파일의 id와만 겹칠 수 있다.
        String id = s.protocol() + "-" + s.port();
        if (byId.containsKey(id)) {
            throw Rejected.conflict("id %s가 다른 리스너에 쓰이고 있다".formatted(id));
        }
        if (byId.size() >= settings.listenersMax()) {
            throw Rejected.unprocessable("리스너 수 상한 %d개에 닿았다 (%s)".formatted(settings.listenersMax(),
                    IngestSettings.KEY_LISTENERS_MAX));
        }
        IngestConfig.Listener l = new IngestConfig.Listener(id, s.protocol(), s.bind(), s.port(), s.deviceType(),
                s.formatVersion(), s.recvBufferBytes(), true);
        Running r;
        try {
            r = open(l, s.name().isEmpty() ? id : s.name());
        } catch (IllegalArgumentException e) {
            // 리스너의 파서는 checkParser가 봤다. 여기 오는 것은 등록 장비(devices)의 장비 종류가 이 포맷 버전으로
            // 파서를 고르지 못한 경우다. 받은 값은 되돌려 쓰지 않는다.
            throw Rejected.unprocessable("등록 장비의 장비 종류에 맞는 파서가 이 format_version에 없다");
        } catch (IOException e) {
            throw fromSocketError(e, s);
        }
        LOG.log(Level.INFO, "API로 리스너를 열었다: %s %s (장비 종류 %s, 요청 %s)".formatted(id, r.address(),
                s.deviceType(), requestId));
        return r;
    }

    /**
     * 장비 종류가 사전에 있고 그 장비 종류·포맷 버전으로 파서를 하나로 고를 수 있어야 한다. 소켓을 열 때({@link Endpoint})도
     * 보지만, 그때는 중복·상한 검사 뒤라 값 오류(422)가 409에 가려진다. 그래서 값 검사 단계에서 먼저 본다.
     * {@code detail}에 받은 값(format_version)을 넣지 않는다.
     */
    private void checkParser(String deviceType, String formatVersion) throws Rejected {
        OptionalInt code = catalog.deviceTypeCode(deviceType);
        if (code.isEmpty()) {
            throw Rejected.unprocessable("장비 종류 사전에 없는 device_type이다");
        }
        try {
            catalog.parserFor(code.getAsInt(), formatVersion);
        } catch (IllegalArgumentException e) {
            throw Rejected.unprocessable("파서를 하나로 고를 수 없다(맞는 파서가 없거나 둘 이상이다. format_version을 확인한다)");
        }
    }

    /** 바인드 주소: IP 리터럴이고 이 호스트의 주소여야 한다. 호스트 이름은 이름 조회를 부르므로 받지 않는다. */
    private static void checkBind(String bind) throws Rejected {
        if (bind.isEmpty()) {
            return;
        }
        InetAddress a;
        try {
            a = IngestConfig.numericAddress("bind", bind);
        } catch (IllegalArgumentException e) {
            throw Rejected.unprocessable("bind는 IP 리터럴이어야 한다(호스트 이름을 받지 않는다)");
        }
        boolean local;
        try {
            local = a.isAnyLocalAddress() || a.isLoopbackAddress() || NetworkInterface.getByInetAddress(a) != null;
        } catch (SocketException e) {
            local = false;
        }
        if (!local) {
            throw Rejected.unprocessable("bind 주소가 이 호스트에 없다");
        }
    }

    private static Rejected fromSocketError(IOException e, Spec s) {
        String msg = String.valueOf(rootMessage(e));
        if (msg.contains("ermission denied") || msg.contains("ccess denied")) {
            return Rejected.unprocessable("소켓을 열 권한이 없다");
        }
        if (hasCause(e, BindException.class)) {
            if (msg.contains("assign requested address")) {
                return Rejected.unprocessable("bind 주소가 이 호스트에 없다");
            }
            return Rejected.conflict("OS가 %s/%d를 이미 쓰고 있다".formatted(s.protocol(), s.port()));
        }
        LOG.log(Level.WARNING, "리스너 %s/%d를 열지 못했다: %s".formatted(s.protocol(), s.port(), msg));
        return new Rejected(500, PROBLEM_INTERNAL, "서버 오류", "소켓을 열지 못했다");
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) {
                return true;
            }
        }
        return false;
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null) {
            c = c.getCause();
        }
        return c.getMessage();
    }

    /** 잠금을 잡은 채 부른다. 실패하면 연 것을 닫는다. */
    private Running open(IngestConfig.Listener l, String name) throws IOException {
        Endpoint ep = new Endpoint(catalog, l, settings, devices, registry, pipeline);
        Running r;
        switch (l.protocol()) {
            case "udp" -> {
                UdpReceiver u = UdpReceiver.open(ep);
                r = started(u, () -> new Running(l, name, ep, u::close, u.address(), Instant.now()), u::start);
            }
            case "tcp" -> {
                TcpReceiver t = TcpReceiver.open(ep);
                r = started(t, () -> new Running(l, name, ep, t::close, t.address(), Instant.now()), t::start);
            }
            case "http" -> {
                HttpReceiver h = HttpReceiver.open(ep);
                int wait = (int) Math.max(1, settings.shutdownTimeout().toSeconds());
                r = started(h, () -> new Running(l, name, ep, () -> h.close(wait), h.address(), Instant.now()),
                        h::start);
            }
            default -> throw new IllegalArgumentException("모르는 protocol " + l.protocol());
        }
        byId.put(l.id(), r);
        registry.addListener(ep.counters());
        return r;
    }

    private interface Make {
        Running make() throws IOException;
    }

    /** 연 소켓으로 Running을 만들고 받기 시작한다. 그 사이에 실패하면 소켓을 닫는다(포트를 붙잡아 두지 않는다). */
    private static Running started(AutoCloseable socket, Make make, Runnable start) throws IOException {
        try {
            Running r = make.make();
            start.run();
            return r;
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (Exception closeErr) {
                e.addSuppressed(closeErr);
            }
            throw e;
        }
    }

    /**
     * 리스너를 닫고 목록에서 뺀다. 없으면 아무것도 하지 않는다(멱등). 받는 쪽이 이미 읽은 메시지는 파이프라인에 넘긴 뒤
     * 돌아온다.
     *
     * @return 닫았으면 true, 없었으면 false
     * @throws IOException 소켓을 닫다가 오류가 났을 때. 그래도 목록에서는 빠진다
     */
    synchronized boolean remove(String id, String requestId) throws IOException {
        Running r = byId.remove(id);
        if (r == null) {
            return false;
        }
        try {
            r.closer().close();
        } finally {
            registry.removeListener(r.endpoint().counters());
            LOG.log(Level.INFO, "리스너를 닫았다: %s (요청 %s)".formatted(id, requestId));
        }
        return true;
    }

    /** 열린 리스너(연 순서). */
    synchronized List<Running> list() {
        return List.copyOf(byId.values());
    }

    synchronized Optional<Running> get(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    /**
     * 모두 닫는다(종료). 이후 {@link #add}는 503이다. HTTP → TCP → UDP 순서다: 응답을 기다리는 쪽을 먼저 끝낸다.
     * 오류는 {@code errs}에 모은다.
     */
    synchronized void closeAll(List<Exception> errs) {
        closed = true;
        List<Running> all = new ArrayList<>(byId.values());
        all.sort(Comparator.comparingInt(r -> switch (r.config().protocol()) {
            case "http" -> 0;
            case "tcp" -> 1;
            default -> 2;
        }));
        for (Running r : all) {
            try {
                r.closer().close();
            } catch (IOException | RuntimeException e) {
                errs.add(e);
            }
        }
        byId.clear();
    }
}
