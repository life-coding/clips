package dev.clipsplatform.bootstrap;

// 설정 백업 조립 (작업 OP2 T4, docs/spec/operations.md §4.6, OP-Q11 결정 ①): 모듈마다 내놓은 범위(BackupSection)를 아래 계층부터
// 차례로 Backups에 등록하고, 비밀 값 상자(알람 모듈의 SecretBox — 채널·전송 비밀 값이 같은 키, FW-D9)를 플랫폼의 SecretCodec으로 잇는다.
//
// 왜 여기인가: 플랫폼(platform-backup)은 위 계층의 표를 모르고, 모듈은 서로를 모른다. 전부를 아는 곳은 조립뿐이다(ADR-0001).

import dev.clipsplatform.app.visibility.report.ReportBackupSection;
import dev.clipsplatform.data.alerting.AlertingBackupSection;
import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.data.forwarding.ForwardingBackupSection;
import dev.clipsplatform.data.ingestconfig.ContentPack;
import dev.clipsplatform.data.ingestconfig.IngestConfigBackupSection;
import dev.clipsplatform.data.query.saved.SavedSearchBackupSection;
import dev.clipsplatform.device.registry.DeviceBackupSection;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.Backups;
import dev.clipsplatform.platform.backup.SecretCodec;
import dev.clipsplatform.platform.iam.IamBackupSection;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.sql.DataSource;

final class BackupAssembly {

    /** 판 문자열 무늬(RPM 판-릴리스). 파일에서 읽은 값이 이 밖이면 쓰지 않는다 — 머리·화면에 그대로 나간다. */
    static final Pattern VERSION = Pattern.compile("^[A-Za-z0-9._+~-]{1,64}$");

    /** 개발 실행(설치 판 파일 없음, jar 판 정보 없음)의 판. */
    static final String DEVELOPMENT_VERSION = "dev";

    private BackupAssembly() {
    }

    /**
     * 범위 목록. 순서 = 아래 계층 먼저(BackupSection 계약): platform → device → data → app.
     */
    static List<BackupSection> sections(Clock clock) {
        return sections(clock, () -> { });
    }

    /**
     * @param iamRestored 계정 범위 복원이 커밋된 뒤 — 떠 있는 server가 보안 정책을 바로 다시 읽게
     */
    static List<BackupSection> sections(Clock clock, Runnable iamRestored) {
        return List.of(new IamBackupSection(iamRestored), new DeviceBackupSection(), new IngestConfigBackupSection(clock,
                ContentPack.load()),
                new AlertingBackupSection(), new ForwardingBackupSection(), new SavedSearchBackupSection(),
                new ReportBackupSection());
    }

    /**
     * @param dataSource 설정 저장소와 같은 DB. 모든 모듈의 이관이 끝난 뒤에 부른다(표가 있어야 한다)
     * @param secrets 장비 키 상자. 임시 키(키 미설정 개발 실행)면 다른 프로세스가 잠근 비밀 값은 풀지 못한다 — 그만큼 {@code secrets_missing}
     */
    static Backups open(DataSource dataSource, ServerConfig config, SecretBox secrets, Clock clock) {
        return open(dataSource, config, secrets, clock, () -> { });
    }

    /** @param iamRestored 계정 범위 복원이 커밋된 뒤 부른다(떠 있는 server의 보안 정책 다시 읽기) */
    static Backups open(DataSource dataSource, ServerConfig config, SecretBox secrets, Clock clock,
            Runnable iamRestored) {
        ServerConfig.BackupConfig backup = config.backup();
        return Backups.open(dataSource, sections(clock, iamRestored), codec(secrets),
                new Backups.Settings(backup.dir(), backup.keep(), backup.referenceFiles(),
                        productVersion(config.system().versionFile()), deviceName()),
                new AuditLog(dataSource), clock);
    }

    static SecretCodec codec(SecretBox secrets) {
        return new SecretCodec() {
            @Override
            public Optional<String> reveal(String sealed) {
                return secrets.open(sealed);
            }

            @Override
            public String seal(String plain) {
                return secrets.seal(plain);
            }
        };
    }

    /**
     * 지금 판: 설치 판 파일(releases/&lt;판&gt;/VERSION) → jar의 Implementation-Version → {@value #DEVELOPMENT_VERSION}.
     */
    static String productVersion(Optional<Path> versionFile) {
        return installedVersion(versionFile)
                .or(() -> Optional.ofNullable(ServerMain.class.getPackage().getImplementationVersion())
                        .filter(text -> VERSION.matcher(text).matches()))
                .orElse(DEVELOPMENT_VERSION);
    }

    /** 설치 판 파일의 첫 줄. 없거나 무늬 밖이면 빈 값. */
    static Optional<String> installedVersion(Optional<Path> versionFile) {
        if (versionFile.isEmpty()) {
            return Optional.empty();
        }
        try {
            if (!Files.isRegularFile(versionFile.get()) || Files.size(versionFile.get()) > 256) {
                return Optional.empty();
            }
            String text = Files.readString(versionFile.get(), StandardCharsets.UTF_8).strip();
            return VERSION.matcher(text).matches() ? Optional.of(text) : Optional.empty();
        } catch (IOException e) {
            // 판을 모르면 "알 수 없음"으로 보인다. 기동·백업을 막을 일이 아니다.
            return Optional.empty();
        }
    }

    /** 장비 이름(백업 머리·목록). 이름을 풀 수 없으면 "unknown". */
    static String deviceName() {
        try {
            String name = InetAddress.getLocalHost().getHostName();
            return name.isBlank() ? "unknown" : name.strip();
        } catch (IOException e) {
            return "unknown";
        }
    }
}
