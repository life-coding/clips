package dev.clipsplatform.data.ingest.recv;

import dev.clipsplatform.data.ingest.config.IngestConfig;
import dev.clipsplatform.data.ingest.config.IngestSettings;
import dev.clipsplatform.data.ingest.metrics.ListenerCounters;
import dev.clipsplatform.data.ingest.metrics.Registry;
import dev.clipsplatform.data.ingest.parse.Catalog;
import dev.clipsplatform.data.ingest.parse.RecordFlags;
import dev.clipsplatform.data.ingest.parse.Source;
import dev.clipsplatform.data.ingest.pipeline.Pipeline;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 리스너 하나의 공통 부분: 설정, 카운터, 장비 식별 표.
 *
 * <p>장비 식별 v0(docs/architecture.md §4.1, spec/openapi/ingest.yaml "장비 식별과 테넌트"): 송신 주소가 등록 장비면 그
 * 장비의 tenant·site·device_id를, 아니면 리스너의 장비 종류로 파싱하되 device_id = 0과 FLAG_DEVICE_UNKNOWN을 세워
 * 보존한다(격리). 로그 본문이나 HTTP 본문의 장비·테넌트 값은 위조할 수 있으므로 쓰지 않는다.
 *
 * <p>표는 기동 시 만들고 읽기만 하므로 여러 스레드가 함께 써도 안전하다.
 */
public final class Endpoint {

    final IngestConfig.Listener config;
    final IngestSettings settings;
    final ListenerCounters counters;
    final Pipeline pipeline;
    final Registry registry;
    private final Map<InetAddress, Source> known = new HashMap<>();
    final Source unknown;

    /**
     * @throws IllegalArgumentException 리스너·장비의 장비 종류를 다루는 파서가 없을 때
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "지표·파이프라인은 공유하는 협력 객체다(복사할 값이 아니다)")
    public Endpoint(Catalog catalog, IngestConfig.Listener l, IngestSettings s, List<IngestConfig.Device> devices,
                    Registry registry, Pipeline pipeline) {
        this.config = l;
        this.settings = s;
        this.registry = registry;
        this.pipeline = pipeline;
        this.counters = new ListenerCounters(l.id(), l.protocol(), l.port());
        this.unknown = sourceFor(catalog, l, l.deviceType(), 0, 0, 0).withFlags(RecordFlags.DEVICE_UNKNOWN);
        for (IngestConfig.Device d : devices) {
            String type = d.deviceType().isEmpty() ? l.deviceType() : d.deviceType();
            known.put(unmap(IngestConfig.numericAddress("devices", d.addr())), sourceFor(catalog, l, type, d.tenantId(), d.siteId(), d.deviceId()));
        }
    }

    private static Source sourceFor(Catalog catalog, IngestConfig.Listener l, String deviceTypeName, int tenant,
                                    int site, long deviceId) {
        int code = catalog.deviceTypeCode(deviceTypeName).orElseThrow(() -> new IllegalArgumentException(
                "리스너 %s: 모르는 장비 종류 \"%s\"".formatted(l.id(), deviceTypeName)));
        try {
            return new Source(catalog.parserFor(code, l.formatVersion()), tenant, site, deviceId, code, 0);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("리스너 %s: %s".formatted(l.id(), e.getMessage()), e);
        }
    }

    /** 이 리스너의 카운터. */
    public ListenerCounters counters() {
        return counters;
    }

    /** 송신 주소의 장비 식별 결과. 미등록이면 격리 Source이고 미등록 주소로 센다. */
    Source source(InetAddress addr) {
        if (addr == null) {
            return unknown;
        }
        InetAddress a = unmap(addr);
        Source src = known.get(a);
        if (src != null) {
            return src;
        }
        registry.noteUnregistered(a);
        return unknown;
    }

    /** IPv4-mapped IPv6(::ffff:a.b.c.d)는 IPv4로 본다. 듀얼 스택 소켓이 그렇게 알려 줄 수 있다. */
    static InetAddress unmap(InetAddress a) {
        if (!(a instanceof Inet6Address)) {
            return a;
        }
        byte[] b = a.getAddress();
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return a;
            }
        }
        if (b[10] != (byte) 0xff || b[11] != (byte) 0xff) {
            return a;
        }
        try {
            return Inet4Address.getByAddress(new byte[] {b[12], b[13], b[14], b[15]});
        } catch (UnknownHostException e) {
            return a; // 4바이트 주소라 일어나지 않는다
        }
    }

    /** 끝의 줄바꿈(LF, CRLF) 길이를 뺀 길이. 많은 송신기가 메시지 끝에 LF를 붙인다. */
    static int trimEol(byte[] b, int off, int len) {
        while (len > 0 && (b[off + len - 1] == '\n' || b[off + len - 1] == '\r')) {
            len--;
        }
        return len;
    }
}
