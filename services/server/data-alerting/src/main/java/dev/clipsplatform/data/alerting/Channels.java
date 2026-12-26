package dev.clipsplatform.data.alerting;

// 통지 채널 저장 (alerting.yaml /api/v1/notification-channels, alerting.md §4.6, AL-D13·AL-N9).
//
// 비밀 값(SMTP 비밀번호, Webhook 서명 키, 추가 헤더 값)은 config(jsonb)가 아니라 secrets(암호문)에 둔다. 응답·로그·감사에는
// 비밀 값이 나가지 않고 *_set·header_names만 나간다. 채널 설정 변경은 관리자만(읽기 관리자 403), 감사한다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** 채널 저장소. 스레드 안전하다. */
final class Channels {

    static final String EMAIL = "email";
    static final String WEBHOOK = "webhook";
    /** 화면 알림. 채널 행을 만들지 않는다 — 늘 간다(alerting.yaml "통지"). 통지 기록의 channel_id다. */
    static final String CONSOLE = "console";

    private static final int MAX_CHANNELS = 256;
    private static final Pattern CHANNEL_TYPE = Pattern.compile("^[a-z][a-z0-9_]{0,31}$");
    /** 메일 주소. 헤더 주입을 막으려고 공백·제어 문자·꺾쇠·쉼표를 받지 않는다(받는 사람이 SMTP 명령에 그대로 들어간다). */
    static final Pattern EMAIL_ADDRESS = Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[A-Za-z0-9.-]{1,253}$");
    private static final Pattern HOST = Pattern.compile("^[A-Za-z0-9._:\\-\\[\\]]{1,253}$");
    private static final Pattern HEADER_NAME = Pattern.compile("^[A-Za-z0-9-]{1,64}$");
    /** 둘 수 없는 추가 헤더: 계약(Content-Type·X-Webhook-*·Host·Content-Length) + JDK HttpClient가 막는 이름. */
    private static final Set<String> FORBIDDEN_HEADERS = Set.of("content-type", "host", "content-length", "connection",
            "expect", "upgrade", "transfer-encoding");

    private final DataSource dataSource;
    private final SecretBox secrets;
    private final AddressPolicy addresses;
    private final AuditTrail audit;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    Channels(DataSource dataSource, SecretBox secrets, AddressPolicy addresses, AuditTrail audit, Clock clock) {
        this.dataSource = dataSource;
        this.secrets = secrets;
        this.addresses = addresses;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * 저장된 채널 하나(비밀 값을 푼 것 — 발송기만 쓴다. 응답·로그에 내보내지 않는다).
     *
     * @param config 비밀 아닌 설정(email 또는 webhook 객체 모양)
     * @param password SMTP 비밀번호
     * @param signingSecret Webhook 서명 키
     * @param headers Webhook 추가 헤더(값은 비밀)
     */
    record Channel(String id, long tenantId, String name, String type, boolean enabled, JsonObject config,
            Optional<String> password, Optional<String> signingSecret, Map<String, String> headers,
            Optional<JsonObject> lastTest, Instant createdAt, Instant updatedAt) {

        Channel {
            headers = Map.copyOf(headers);
        }

        /** 비밀을 뺀 응답 모양(alerting.yaml NotificationChannel). */
        JsonObject toJson() {
            JsonObject.Builder settings = JsonObject.builder();
            config.members().forEach(settings::put);
            if (EMAIL.equals(type)) {
                settings.put("password_set", password.isPresent());
            } else {
                settings.put("header_names", Fields.textArray(List.copyOf(new java.util.TreeSet<>(headers.keySet()))));
                settings.put("signing_secret_set", signingSecret.isPresent());
            }
            return JsonObject.builder()
                    .put("id", id)
                    .put("name", name)
                    .put("channel_type", type)
                    .put("enabled", enabled)
                    .put(type, settings.build())
                    .put("last_test", Fields.nullable(lastTest))
                    .put("created_at", createdAt.toString())
                    .put("updated_at", updatedAt.toString())
                    .build();
        }

        /** 감사에서 가린 칸 이름(값이 있는 비밀 칸). */
        List<String> maskedFields() {
            List<String> masked = new ArrayList<>();
            password.ifPresent(ignored -> masked.add("email.password"));
            signingSecret.ifPresent(ignored -> masked.add("webhook.signing_secret"));
            if (!headers.isEmpty()) {
                masked.add("webhook.headers");
            }
            return masked;
        }
    }

    JsonObject list(Operator operator) {
        return Tx.plain(dataSource, "채널 목록", tx -> {
            List<Json> items = new ArrayList<>();
            try (PreparedStatement statement = tx.prepareStatement(
                    "SELECT * FROM data.notification_channel WHERE tenant_id = ? ORDER BY name, id LIMIT ?")) {
                statement.setLong(1, operator.tenantId());
                statement.setInt(2, MAX_CHANNELS);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        items.add(read(rows).toJson());
                    }
                }
            }
            return JsonObject.builder().put("channels", dev.clipsplatform.data.query.json.JsonArray.of(items)).build();
        });
    }

    Optional<Channel> find(long tenantId, String id) {
        return Tx.plain(dataSource, "채널 조회", tx -> find(tx, tenantId, id, false));
    }

    Channel get(Operator operator, String id) throws Rejection {
        return find(operator.tenantId(), id).orElseThrow(() -> Rejection.notFound("그런 채널이 없다"));
    }

    Channel create(Operator operator, Optional<String> requestId, String body) throws Rejection {
        requireChange(operator);
        JsonObject spec = parse(body);
        return Tx.run(dataSource, "채널 만들기", tx -> {
            Draft draft = validate(spec, Optional.empty());
            if (count(tx, operator.tenantId()) >= MAX_CHANNELS) {
                throw Rejection.channelRejected("", "채널은 " + MAX_CHANNELS + "개까지다");
            }
            String id = "ch-" + HexFormat.of().formatHex(randomBytes(6));
            Instant now = now();
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.notification_channel (id, "
                    + "tenant_id, name, channel_type, config, secrets, enabled, created_at, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?) ON CONFLICT (tenant_id, name) DO NOTHING")) {
                statement.setString(1, id);
                statement.setLong(2, operator.tenantId());
                statement.setString(3, draft.name());
                statement.setString(4, draft.type());
                statement.setString(5, draft.config().toJson());
                statement.setString(6, secrets.seal(draft.secretsJson().toJson()));
                statement.setBoolean(7, draft.enabled());
                statement.setTimestamp(8, Timestamp.from(now));
                statement.setTimestamp(9, Timestamp.from(now));
                if (statement.executeUpdate() == 0) {
                    throw Rejection.conflict("common.conflict", "현재 상태와 충돌한다", "같은 이름의 채널이 있다");
                }
            }
            Channel created = find(tx, operator.tenantId(), id, false).orElseThrow();
            audit.inTransaction(tx, operator, requestId, new AuditTrail.Change(AuditTrail.CHANNEL_WRITE,
                    "notification_channel", id, created.name(), Optional.empty(),
                    Optional.of(created.toJson().toJson()), created.maskedFields()));
            return created;
        });
    }

    Channel update(Operator operator, Optional<String> requestId, String id, String body) throws Rejection {
        requireChange(operator);
        JsonObject spec = parse(body);
        return Tx.run(dataSource, "채널 고치기", tx -> {
            Channel before = find(tx, operator.tenantId(), id, true)
                    .orElseThrow(() -> Rejection.notFound("그런 채널이 없다"));
            Draft draft = validate(spec, Optional.of(before));
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.notification_channel SET name = ?, "
                    + "config = ?::jsonb, secrets = ?, enabled = ?, updated_at = ? WHERE tenant_id = ? AND id = ? "
                    + "AND NOT EXISTS (SELECT 1 FROM data.notification_channel other WHERE other.tenant_id = ? "
                    + "AND other.name = ? AND other.id <> ?)")) {
                statement.setString(1, draft.name());
                statement.setString(2, draft.config().toJson());
                statement.setString(3, secrets.seal(draft.secretsJson().toJson()));
                statement.setBoolean(4, draft.enabled());
                statement.setTimestamp(5, Timestamp.from(now()));
                statement.setLong(6, operator.tenantId());
                statement.setString(7, id);
                statement.setLong(8, operator.tenantId());
                statement.setString(9, draft.name());
                statement.setString(10, id);
                if (statement.executeUpdate() == 0) {
                    throw Rejection.conflict("common.conflict", "현재 상태와 충돌한다", "같은 이름의 채널이 있다");
                }
            }
            Channel after = find(tx, operator.tenantId(), id, false).orElseThrow();
            List<String> masked = new ArrayList<>(new LinkedHashSet<>(concat(before.maskedFields(), after.maskedFields())));
            audit.inTransaction(tx, operator, requestId, new AuditTrail.Change(AuditTrail.CHANNEL_WRITE,
                    "notification_channel", id, after.name(), Optional.of(before.toJson().toJson()),
                    Optional.of(after.toJson().toJson()), masked));
            return after;
        });
    }

    /** 지우기. 룰이 쓰고 있으면 409와 쓰는 룰 목록 — 조용히 빼면 통지가 끊긴다(alerting.yaml deleteNotificationChannel). */
    void delete(Operator operator, Optional<String> requestId, String id) throws Rejection {
        requireChange(operator);
        Tx.run(dataSource, "채널 지우기", tx -> {
            Channel before = find(tx, operator.tenantId(), id, true)
                    .orElseThrow(() -> Rejection.notFound("그런 채널이 없다"));
            List<String> users = Rules.rulesUsingChannel(tx, operator.tenantId(), id);
            if (!users.isEmpty()) {
                List<Rejection.Item> items = new ArrayList<>();
                for (String rule : users) {
                    items.add(new Rejection.Item("", "룰 " + rule + "이 이 채널을 쓴다"));
                }
                throw new Rejection(409, "data.alerting.channel-in-use", "룰이 쓰는 채널은 지울 수 없다",
                        "룰에서 이 채널을 먼저 뺀다", items);
            }
            try (PreparedStatement statement = tx.prepareStatement(
                    "DELETE FROM data.notification_channel WHERE tenant_id = ? AND id = ?")) {
                statement.setLong(1, operator.tenantId());
                statement.setString(2, id);
                statement.executeUpdate();
            }
            audit.inTransaction(tx, operator, requestId, new AuditTrail.Change(AuditTrail.CHANNEL_WRITE,
                    "notification_channel", id, before.name(), Optional.of(before.toJson().toJson()), Optional.empty(),
                    before.maskedFields()));
            return null;
        });
    }

    /** 시험 발송 결과를 채널에 남긴다(NotificationChannel.last_test). */
    void recordTest(long tenantId, String id, JsonObject result) {
        Tx.plain(dataSource, "시험 발송 결과 기록", tx -> {
            try (PreparedStatement statement = tx.prepareStatement(
                    "UPDATE data.notification_channel SET last_test = ?::jsonb WHERE tenant_id = ? AND id = ?")) {
                statement.setString(1, result.toJson());
                statement.setLong(2, tenantId);
                statement.setString(3, id);
                return statement.executeUpdate();
            }
        });
    }

    // ---------------------------------------------------------------- 검증

    /** 저장할 값. */
    private record Draft(String name, String type, boolean enabled, JsonObject config, JsonObject secretsJson) {
    }

    private Draft validate(JsonObject spec, Optional<Channel> existing) throws Rejection {
        for (String field : spec.names()) {
            if (!Set.of("name", "channel_type", "enabled", EMAIL, WEBHOOK).contains(field)) {
                throw Rejection.badRequest("/" + field, "모르는 칸이다");
            }
        }
        String name = Fields.text(spec, "name").filter(text -> !text.isBlank() && text.length() <= 64)
                .orElseThrow(() -> Rejection.badRequest("/name", "이름은 1~64자다"));
        String type = Fields.text(spec, "channel_type").filter(text -> CHANNEL_TYPE.matcher(text).matches())
                .orElseThrow(() -> Rejection.badRequest("/channel_type", "채널 종류 모양이 틀렸다"));
        if (!EMAIL.equals(type) && !WEBHOOK.equals(type)) {
            throw Rejection.channelRejected("/channel_type", "만들 수 있는 채널은 email·webhook이다(console은 늘 간다)");
        }
        if (existing.isPresent() && !existing.get().type().equals(type)) {
            throw Rejection.channelRejected("/channel_type", "채널 종류는 바꿀 수 없다");
        }
        String other = EMAIL.equals(type) ? WEBHOOK : EMAIL;
        if (Fields.present(spec, other)) {
            throw Rejection.channelRejected("/" + other, "channel_type에 맞는 설정 하나만 담는다");
        }
        if (Fields.member(spec, "enabled").isPresent() && Fields.bool(spec, "enabled").isEmpty()) {
            throw Rejection.badRequest("/enabled", "참·거짓이어야 한다");
        }
        boolean enabled = Fields.bool(spec, "enabled").orElse(true);
        JsonObject settings = Fields.object(spec, type)
                .orElseThrow(() -> Rejection.badRequest("/" + type, type + " 설정이 없다"));
        return EMAIL.equals(type) ? email(name, enabled, settings, existing) : webhook(name, enabled, settings, existing);
    }

    private static Draft email(String name, boolean enabled, JsonObject settings, Optional<Channel> existing)
            throws Rejection {
        allowOnly(settings, "/email", Set.of("smtp_host", "smtp_port", "starttls", "username", "password",
                "password_set", "from_address", "recipients"));
        String host = Fields.text(settings, "smtp_host").filter(text -> HOST.matcher(text).matches())
                .orElseThrow(() -> Rejection.badRequest("/email/smtp_host", "호스트 이름 또는 IP다"));
        checkRelay(host);
        long port = Fields.integer(settings, "smtp_port").filter(value -> value >= 1 && value <= 65_535)
                .orElseThrow(() -> Rejection.badRequest("/email/smtp_port", "1~65535다"));
        boolean starttls = Fields.bool(settings, "starttls")
                .orElseThrow(() -> Rejection.badRequest("/email/starttls", "참·거짓이어야 한다"));
        Optional<String> username = Fields.text(settings, "username");
        if (username.filter(text -> text.length() > 256 || hasControl(text)).isPresent()) {
            throw Rejection.badRequest("/email/username", "256자까지, 제어 문자 없이");
        }
        String from = Fields.text(settings, "from_address").filter(text -> EMAIL_ADDRESS.matcher(text).matches())
                .orElseThrow(() -> Rejection.channelRejected("/email/from_address", "메일 주소 모양이 틀렸다"));
        List<String> recipients = Fields.texts(settings, "recipients")
                .filter(list -> !list.isEmpty() && list.size() <= 50 && new LinkedHashSet<>(list).size() == list.size())
                .orElseThrow(() -> Rejection.badRequest("/email/recipients", "겹치지 않는 메일 주소 1~50개다"));
        for (int i = 0; i < recipients.size(); i++) {
            if (!EMAIL_ADDRESS.matcher(recipients.get(i)).matches()) {
                throw Rejection.channelRejected("/email/recipients/" + i, "메일 주소 모양이 틀렸다");
            }
        }
        // 비밀번호: 생략하면 그대로, 빈 문자열이면 지운다(alerting.yaml updateNotificationChannel).
        Optional<String> password = existing.flatMap(Channel::password);
        if (password.isPresent() && !Fields.present(settings, "password") && existing
                .flatMap(channel -> Fields.text(channel.config(), "smtp_host"))
                .filter(before -> !before.equalsIgnoreCase(host)).isPresent()) {
            // 비밀번호는 릴레이에 AUTH로 그대로 간다. 릴레이를 바꾸면서 옛 비밀번호를 이어 쓰면 쓰기 전용 비밀이 새 릴레이로 새어 나간다.
            throw Rejection.channelRejected("/email/password", "smtp_host를 바꾸면 비밀번호를 다시 넣거나 지운다");
        }
        if (Fields.present(settings, "password")) {
            String given = Fields.text(settings, "password").filter(text -> text.length() <= 1024)
                    .orElseThrow(() -> Rejection.badRequest("/email/password", "1024자까지의 문자열이다"));
            password = given.isEmpty() ? Optional.empty() : Optional.of(given);
        }
        JsonObject config = JsonObject.builder().put("smtp_host", host).put("smtp_port", port)
                .put("starttls", starttls).put("username", Fields.nullableText(username)).put("from_address", from)
                .put("recipients", Fields.textArray(recipients)).build();
        JsonObject.Builder secret = JsonObject.builder();
        password.ifPresent(value -> secret.put("password", value));
        return new Draft(name, EMAIL, enabled, config, secret.build());
    }

    private Draft webhook(String name, boolean enabled, JsonObject settings, Optional<Channel> existing)
            throws Rejection {
        allowOnly(settings, "/webhook", Set.of("url", "allow_http", "headers", "header_names", "signing_secret",
                "signing_secret_set"));
        String url = Fields.text(settings, "url").filter(text -> text.length() <= 2048)
                .orElseThrow(() -> Rejection.badRequest("/webhook/url", "URL이 없다"));
        boolean allowHttp = Fields.bool(settings, "allow_http").orElse(false);
        checkUrl(url, allowHttp);
        Map<String, String> headers = existing.map(Channel::headers).orElse(Map.of());
        if (!headers.isEmpty() && !Fields.present(settings, "headers") && existing
                .flatMap(channel -> Fields.text(channel.config(), "url"))
                .filter(before -> !origin(before).equals(origin(url))).isPresent()) {
            // 추가 헤더 값(인증 토큰 등)은 받는 쪽에 평문으로 간다. 보내는 곳을 바꾸면서 옛 값을 이어 쓰면 쓰기 전용 비밀이 새 대상에
            // 그대로 간다. 서명 키는 대상에 가지 않으므로(서명만 간다) 이어 쓴다.
            throw Rejection.channelRejected("/webhook/headers", "URL의 출처(scheme·host·port)를 바꾸면 추가 헤더를 다시 넣거나 {}로 지운다");
        }
        if (Fields.present(settings, "headers")) {
            headers = headers(Fields.object(settings, "headers")
                    .orElseThrow(() -> Rejection.badRequest("/webhook/headers", "이름 → 값 객체다")));
        }
        Optional<String> secret = existing.flatMap(Channel::signingSecret);
        if (Fields.present(settings, "signing_secret")) {
            secret = Optional.of(Fields.text(settings, "signing_secret")
                    .filter(text -> text.length() >= 32 && text.length() <= 256)
                    .orElseThrow(() -> Rejection.badRequest("/webhook/signing_secret", "서명 키는 32~256자다")));
        }
        if (secret.isEmpty()) {
            throw Rejection.badRequest("/webhook/signing_secret", "만들 때 서명 키가 있어야 한다");
        }
        JsonObject config = JsonObject.builder().put("url", url).put("allow_http", allowHttp).build();
        JsonObject.Builder headerJson = JsonObject.builder();
        headers.forEach(headerJson::put);
        JsonObject secrets = JsonObject.builder().put("signing_secret", secret.get()).put("headers", headerJson.build())
                .build();
        return new Draft(name, WEBHOOK, enabled, config, secrets);
    }

    /** 메일 릴레이 주소 규칙(링크 로컬·미지정 거절). 보낼 때 이름 풀이 결과로 다시 본다(SmtpSender). */
    private static void checkRelay(String host) throws Rejection {
        AddressPolicy relay = AddressPolicy.relay();
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (!relay.allowed(address)) {
                    throw Rejection.channelRejected("/email/smtp_host", "링크 로컬·미지정 주소로는 보내지 않는다");
                }
            }
        } catch (UnknownHostException e) {
            // 지금 이름을 풀 수 없다(내부 DNS가 아직 없을 수 있다). 저장은 받고, 보낼 때 다시 풀어 dns 실패로 기록한다.
            return;
        }
    }

    /** 저장 때의 URL 규칙(alerting.yaml "안전 규칙"). 보낼 때 이름 풀이 결과로 다시 본다(WebhookSender). */
    private void checkUrl(String url, boolean allowHttp) throws Rejection {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw Rejection.channelRejected("/webhook/url", "URL 모양이 틀렸다");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !("http".equals(scheme) && allowHttp)) {
            throw Rejection.channelRejected("/webhook/url", "https만 받는다(http는 allow_http를 켤 때만)");
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            // 사용자 정보(아이디:비밀번호@)는 비밀 아닌 설정에 비밀이 섞이므로 받지 않는다 — 추가 헤더(쓰기 전용)로 넣는다.
            throw Rejection.channelRejected("/webhook/url", "호스트가 있고 사용자 정보·조각이 없는 URL이어야 한다");
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (!addresses.allowed(address)) {
                    throw Rejection.channelRejected("/webhook/url", "링크 로컬·루프백·미지정 주소로는 보내지 않는다");
                }
            }
        } catch (UnknownHostException e) {
            // 지금 이름을 풀 수 없다(내부 DNS가 아직 없을 수 있다). 저장은 받고, 보낼 때 다시 풀어 dns 실패로 기록한다.
            return;
        }
    }

    /**
     * URL의 출처 {@code scheme://host:port}(소문자, 기본 포트를 채운다). 저장된 URL은 이미 검사를 지났다. 모양이 틀리면 URL 그대로를
     * 돌려준다 — 비교가 "다르다"로 가서 비밀을 이어 쓰지 않는 쪽이 된다.
     */
    static String origin(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort() >= 0 ? uri.getPort() : "http".equals(scheme) ? 80 : 443;
            return scheme + "://" + host + ":" + port;
        } catch (URISyntaxException e) {
            return url;
        }
    }

    private static Map<String, String> headers(JsonObject object) throws Rejection {
        if (object.names().size() > 16) {
            throw Rejection.badRequest("/webhook/headers", "추가 헤더는 16개까지다");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : object.names()) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HEADER_NAME.matcher(name).matches() || FORBIDDEN_HEADERS.contains(lower)
                    || lower.startsWith("x-webhook-")) {
                throw Rejection.channelRejected("/webhook/headers", "둘 수 없는 헤더 이름이다");
            }
            String value = Fields.text(object, name).filter(text -> text.length() <= 1024 && !hasControl(text))
                    .orElseThrow(() -> Rejection.badRequest("/webhook/headers", "헤더 값은 제어 문자 없는 1024자까지다"));
            headers.put(name, value);
        }
        return headers;
    }

    private static void allowOnly(JsonObject object, String pointer, Set<String> allowed) throws Rejection {
        for (String name : object.names()) {
            if (!allowed.contains(name)) {
                throw Rejection.badRequest(pointer + "/" + name, "모르는 칸이다");
            }
        }
    }

    /** 줄바꿈 등 제어 문자 — 헤더·SMTP 명령에 들어가면 주입이 된다. */
    static boolean hasControl(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- 읽기

    private Optional<Channel> find(Connection tx, long tenantId, String id, boolean forUpdate) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM data.notification_channel "
                + "WHERE tenant_id = ? AND id = ?" + (forUpdate ? " FOR UPDATE" : ""))) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    private Channel read(ResultSet row) throws SQLException {
        JsonObject config = Rules.jsonObject(row.getString("config"));
        JsonObject secret = Optional.ofNullable(row.getString("secrets")).flatMap(secrets::open).flatMap(text -> {
            try {
                return Json.parse(text) instanceof JsonObject object ? Optional.of(object) : Optional.empty();
            } catch (JsonParseException e) {
                return Optional.<JsonObject>empty();
            }
        }).orElse(JsonObject.builder().build());
        Map<String, String> headers = new LinkedHashMap<>();
        Optional<JsonObject> headerJson = Fields.object(secret, "headers");
        if (headerJson.isPresent()) {
            for (String name : headerJson.get().names()) {
                Fields.text(headerJson.get(), name).ifPresent(value -> headers.put(name, value));
            }
        }
        String lastTest = row.getString("last_test");
        return new Channel(row.getString("id"), row.getLong("tenant_id"), row.getString("name"),
                row.getString("channel_type"), row.getBoolean("enabled"), config, Fields.text(secret, "password"),
                Fields.text(secret, "signing_secret"), headers,
                lastTest == null ? Optional.empty() : Optional.of(Rules.jsonObject(lastTest)),
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());
    }

    private static int count(Connection tx, long tenantId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT count(*) FROM data.notification_channel WHERE tenant_id = ?")) {
            statement.setLong(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static JsonObject parse(String body) throws Rejection {
        return Fields.requestObject(body);
    }

    private static void requireChange(Operator operator) throws Rejection {
        if (!operator.canChange()) {
            throw Rejection.forbidden();
        }
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    private byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        random.nextBytes(bytes);
        return bytes;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
