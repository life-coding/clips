package dev.clipsplatform.bootstrap;

// 시스템 정보(spec/openapi/system.yaml SystemInfo, operations.md §4.8 OP-R17): 설치·업그레이드 명령이 쓴 파일에서 판·프로파일·Journal 모드·
// 마지막 업그레이드를 읽는다. 파일은 root가 쓰고 server(clips)는 읽기만 한다. 요청마다 읽는다 — 파일은 작고 화면은 몇 초마다 부른다.
// 파일 내용은 화면에 나간다 — 무늬·열거 밖 값은 null로 버린다(손으로 고친 파일·깨진 파일이 화면을 깨지 않게).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.platform.backup.BackupInfo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** 상태가 없다(파일 경로만 쥔다). 스레드 안전하다. */
final class SystemInfoReader {

    /** 설치 파일 하나의 상한. 넘으면 읽지 않는다. */
    static final long MAX_FILE_BYTES = 64 * 1024;

    private static final Set<String> PROFILES = Set.of("S", "M", "L");
    private static final Set<String> JOURNAL_MODES = Set.of("performance", "durable");
    private static final Set<String> OUTCOMES = Set.of("succeeded", "rolled_back", "failed");
    private static final int MAX_REASON = 512;

    private final ServerConfig.SystemFiles files;
    private final ZoneId zone;
    private final Supplier<Optional<BackupInfo>> lastBackup;

    /**
     * @param zone 시스템 시간대(platform.time.zone)
     * @param lastBackup 가장 최근에 만든 백업. 설정 저장소가 없으면 늘 빈 값
     */
    SystemInfoReader(ServerConfig.SystemFiles files, ZoneId zone, Supplier<Optional<BackupInfo>> lastBackup) {
        this.files = files;
        this.zone = zone;
        this.lastBackup = lastBackup;
    }

    /** SystemInfo JSON. */
    JsonObject read(Instant now) {
        JsonObject.Builder body = JsonObject.builder();
        body.put("version", BackupAssembly.installedVersion(files.versionFile())
                .or(() -> Optional.of(BackupAssembly.productVersion(Optional.empty())))
                .<Json>map(JsonString::new).orElse(JsonNull.INSTANCE));
        body.put("profile", firstLine(files.profileFile()).filter(PROFILES::contains).<Json>map(JsonString::new)
                .orElse(JsonNull.INSTANCE));
        body.put("journal_mode", journalMode().<Json>map(JsonString::new).orElse(JsonNull.INSTANCE));
        body.put("time_zone", JsonObject.builder().put("id", zone.getId()).put("utc_offset", offset(zone, now)).build());
        body.put("server_time", now.toString());
        body.put("last_backup", lastBackup.get().<Json>map(info -> JsonObject.builder().put("id", info.id())
                .put("created_at", info.createdAt().toString()).build()).orElse(JsonNull.INSTANCE));
        body.put("last_upgrade", lastUpgrade().<Json>map(value -> value).orElse(JsonNull.INSTANCE));
        return body.build();
    }

    /** {@code +09:00} 꼴. UTC도 {@code +00:00}(ZoneOffset의 "Z"가 아니라). */
    static String offset(ZoneId zone, Instant now) {
        int seconds = zone.getRules().getOffset(now).getTotalSeconds();
        int minutes = Math.abs(seconds) / 60;
        return String.format("%s%02d:%02d", seconds < 0 ? "-" : "+", minutes / 60, minutes % 60);
    }

    private Optional<String> journalMode() {
        return object(files.journalFile()).flatMap(root -> root.find("settings"))
                .filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .flatMap(settings -> settings.find("data.journal.mode")).filter(JsonString.class::isInstance)
                .map(value -> ((JsonString) value).value()).filter(JOURNAL_MODES::contains);
    }

    /** clips-upgrade가 쓴 마지막 결과. 칸이 하나라도 틀리면 통째로 버린다. */
    private Optional<JsonObject> lastUpgrade() {
        Optional<JsonObject> root = object(files.upgradeResultFile());
        if (root.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> from = text(root.get(), "from_version").filter(v -> BackupAssembly.VERSION.matcher(v).matches());
        Optional<String> to = text(root.get(), "to_version").filter(v -> BackupAssembly.VERSION.matcher(v).matches());
        Optional<String> outcome = text(root.get(), "outcome").filter(OUTCOMES::contains);
        Optional<String> finished = text(root.get(), "finished_at").filter(SystemInfoReader::instant);
        if (from.isEmpty() || to.isEmpty() || outcome.isEmpty() || finished.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> reason = text(root.get(), "reason").map(SystemInfoReader::printable)
                .map(v -> v.length() > MAX_REASON ? v.substring(0, MAX_REASON) : v);
        return Optional.of(JsonObject.builder().put("from_version", from.get()).put("to_version", to.get())
                .put("outcome", outcome.get()).put("reason", reason.<Json>map(JsonString::new).orElse(JsonNull.INSTANCE))
                .put("finished_at", Instant.parse(finished.get()).toString()).build());
    }

    private static boolean instant(String text) {
        try {
            Instant.parse(text);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /** 제어 문자를 공백으로(한 줄 사유). */
    private static String printable(String text) {
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().forEach(c -> out.appendCodePoint(Character.isISOControl(c) ? ' ' : c));
        return out.toString().strip();
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    private static Optional<JsonObject> object(Optional<Path> file) {
        return content(file).flatMap(text -> {
            try {
                return Json.parse(text) instanceof JsonObject object ? Optional.of(object) : Optional.empty();
            } catch (JsonParseException e) {
                return Optional.empty();
            }
        });
    }

    private static Optional<String> firstLine(Optional<Path> file) {
        return content(file).map(text -> text.strip().split("\\R", 2)[0].strip());
    }

    private static Optional<String> content(Optional<Path> file) {
        if (file.isEmpty()) {
            return Optional.empty();
        }
        try {
            if (!Files.isRegularFile(file.get()) || Files.size(file.get()) > MAX_FILE_BYTES) {
                return Optional.empty();
            }
            return Optional.of(Files.readString(file.get(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            // 읽을 수 없으면(권한·지워짐) 그 칸을 null로 보인다. 화면 전체를 실패시키지 않는다.
            return Optional.empty();
        }
    }
}
