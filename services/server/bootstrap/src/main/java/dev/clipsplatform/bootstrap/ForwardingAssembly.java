package dev.clipsplatform.bootstrap;

// 전송 모듈 조립 (작업 H32): 전송 규칙 표 마이그레이션 → 리비전·이름 표 → 공개·내부 API, forwarder 지표 수집.
//
// 왜 여기인가: data-forwarding은 HTTP·인증을 모른다. 요청한 사람(세션의 주체)을 Actor로 바꾸고, 내부 포트(/internal/forwarding/*)에
// 꽂고, 검색 필드 목록(범위 조건의 필드 검사)과 비밀 값 키(알람과 같은 키)를 넘기는 것은 조립의 몫이다.

import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.platform.internalauth.InternalToken;
import dev.clipsplatform.data.forwarding.Actor;
import dev.clipsplatform.data.forwarding.Forwarding;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.authz.AccountKind;
import dev.clipsplatform.platform.iam.Principal;
import java.time.Clock;
import java.util.Optional;
import javax.sql.DataSource;

/** 열린 전송 모듈. {@link #close()}로 스레드를 멈춘다. */
final class ForwardingAssembly implements AutoCloseable {

    /** 인증 전 개발 우회 모드의 사용자(알람 Operator.development()와 같은 이름). */
    static final String DEVELOPMENT_ACTOR = "development";

    private final Forwarding forwarding;

    private ForwardingAssembly(Forwarding forwarding) {
        this.forwarding = forwarding;
    }

    /**
     * @param dataSource 설정 저장소와 같은 DB. platform 스키마(감사)는 알람 조립이 이미 올렸다
     * @param fields 검색 필드 목록(범위 조건의 필드 이름 검사 — 별칭 포함)
     * @param internalToken forwarder 내부 API에 보낼 공유 토큰(FX10)
     * @throws dev.clipsplatform.data.forwarding.ForwardingStorageException 마이그레이션 실패
     */
    static ForwardingAssembly start(DataSource dataSource, IngestConfig ingest, ServerConfig.ForwardingSettings settings,
            SecretBox secrets, FieldRegistry fields, InternalToken internalToken, Clock clock) {
        Forwarding forwarding = Forwarding.start(dataSource, ingest, new AuditLog(dataSource),
                new Forwarding.Settings(settings.maxEnabledRules(), settings.forwarderUrl(), secrets,
                        name -> fields.find(name).isPresent(), internalToken),
                clock);
        return new ForwardingAssembly(forwarding);
    }

    Forwarding forwarding() {
        return forwarding;
    }

    /**
     * 요청한 사람. 로그인한 주체가 있으면 그 사람(읽기 관리자는 바꿀 수 없다), 없으면(개발 우회) 기본 테넌트의 관리자.
     * 권한 판정은 필터가 이미 했다(platform-authz, forwarding:rule:* → view·change).
     */
    static Actor actor(Optional<Principal> principal) {
        if (principal.isEmpty()) {
            return new Actor(0, DEVELOPMENT_ACTOR, true);
        }
        Principal who = principal.get();
        return new Actor(who.tenantId(), who.userId(), who.kind() != AccountKind.READONLY);
    }

    @Override
    public void close() {
        forwarding.close();
    }
}
