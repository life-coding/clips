package dev.clipsplatform.app.visibility.ops;

// 지표를 모을 프로세스 하나. 설정 값 `process[/instance]=http://host:port` 한 항목에 대응한다(bootstrap README §2).

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 수집 대상.
 *
 * <p>{@code process}는 대상이 응답에 적어야 하는 역할 이름이다(ops-metrics.yaml {@code ProcessName}). 응답의
 * {@code process}가 이 값과 다르면 다른 프로세스가 그 포트에 떠 있는 것이므로 수집 실패({@code error})로 본다 —
 * 포트를 잘못 적은 설정이 다른 프로세스의 지표를 엉뚱한 이름으로 보여 주지 않게 하기 위해서다.
 *
 * <p>같은 역할이 여럿이면(ingest Go·Java) {@code instance}로 가른다. ingest 구현은 {@code instance}를 내지
 * 않으므로 server가 설정의 값으로 채운다.
 *
 * @param process 역할 이름. {@code server}는 쓸 수 없다(server 자신은 언제나 들어간다)
 * @param instance 같은 역할 안의 구분 이름
 * @param baseUrl {@code http://host:port}. 비어 있으면 이 구성에서 쓰지 않는 프로세스다({@code not_configured})
 */
public record ScrapeTarget(String process, Optional<String> instance, Optional<URI> baseUrl) {

    /** server 자신의 역할 이름. 설정의 대상에는 쓸 수 없다. */
    public static final String SERVER_PROCESS = "server";

    /** ops-metrics.yaml {@code ProcessName}. */
    private static final Pattern PROCESS = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");

    /** {@code instance}는 명세상 64자 이하 문자열이다. 로그·화면에 그대로 나가므로 안전한 문자로 좁힌다. */
    private static final Pattern INSTANCE = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    /** 대상 수 상한. 1초마다 모두를 부르므로 많을 이유가 없다. */
    static final int MAX_TARGETS = 32;

    public ScrapeTarget {
        if (!PROCESS.matcher(process).matches()) {
            throw new IllegalArgumentException("프로세스 이름은 소문자로 시작하는 소문자·숫자·붙임표 32자 이내다: "
                    + process);
        }
        if (instance.isPresent() && !INSTANCE.matcher(instance.get()).matches()) {
            throw new IllegalArgumentException("instance는 소문자·숫자·_·- 64자 이내다: " + instance.get());
        }
        baseUrl.ifPresent(ScrapeTarget::checkBaseUrl);
    }

    /** 사람이 읽는 이름(로그·오류 문장). {@code ingest/go} 꼴. */
    public String label() {
        return instance.map(name -> process + "/" + name).orElse(process);
    }

    /**
     * 설정 값을 읽는다.
     *
     * <p>형식: 쉼표로 가른 {@code process[/instance]=url}. url이 비면 {@code not_configured} 대상이다.
     * 빈 문자열은 대상 없음(server 자신만 모은다)이다.
     *
     * @throws IllegalArgumentException 형식이 틀렸거나, 이름이 겹치거나, {@code server}를 적었거나, 상한을 넘었다
     */
    public static List<ScrapeTarget> parseList(String text) {
        List<ScrapeTarget> targets = new ArrayList<>();
        if (text.isBlank()) {
            return targets;
        }
        Set<String> labels = new HashSet<>();
        for (String part : text.split(",", -1)) {
            String item = part.strip();
            int eq = item.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("대상은 process[/instance]=url 꼴이다");
            }
            String name = item.substring(0, eq).strip();
            String url = item.substring(eq + 1).strip();
            int slash = name.indexOf('/');
            String process = slash < 0 ? name : name.substring(0, slash);
            Optional<String> instance = slash < 0 ? Optional.empty() : Optional.of(name.substring(slash + 1));
            if (SERVER_PROCESS.equals(process)) {
                throw new IllegalArgumentException("server는 대상에 적지 않는다. server 자신의 지표는 언제나 모은다");
            }
            ScrapeTarget target = new ScrapeTarget(process, instance,
                    url.isEmpty() ? Optional.empty() : Optional.of(uri(url)));
            if (!labels.add(target.label())) {
                throw new IllegalArgumentException("대상 이름이 겹친다: " + target.label());
            }
            targets.add(target);
        }
        if (targets.size() > MAX_TARGETS) {
            throw new IllegalArgumentException("대상은 " + MAX_TARGETS + "개까지다");
        }
        return List.copyOf(targets);
    }

    private static URI uri(String text) {
        try {
            return new URI(text);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("주소를 읽을 수 없다: " + e.getReason(), e);
        }
    }

    /**
     * {@code http://host:port}만 받는다. 경로·질의를 받지 않는 이유: 지표 경로는 명세가 {@code /internal/metrics}로
     * 고정했고, 사용자 정보(user:pass@)가 들어간 주소가 로그에 남지 않게 하기 위해서다.
     */
    static void checkBaseUrl(URI url) {
        if (!"http".equals(url.getScheme())) {
            // v0의 /internal은 루프백 평문이다(mTLS는 단계 2). 다른 스킴을 조용히 받지 않는다.
            throw new IllegalArgumentException("주소는 http://host:port 꼴이다");
        }
        boolean bare = url.getHost() != null && url.getPort() > 0 && url.getRawUserInfo() == null
                && (url.getRawPath() == null || url.getRawPath().isEmpty() || "/".equals(url.getRawPath()))
                && url.getRawQuery() == null && url.getRawFragment() == null;
        if (!bare) {
            throw new IllegalArgumentException("주소는 경로·질의·사용자 정보 없이 http://host:port 꼴이다");
        }
    }
}
