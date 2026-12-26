package dev.clipsplatform.bootstrap;

// 계정·세션·판정 조립 (작업 P3, docs/spec/access.md §4.5.3·§4.6). 세 갈래다:
//   1) 정상: PostgreSQL이 있다 → platform-iam 세션 + 인증·권한 필터. 첫 기동이면 최상위 관리자를 만든다(§4.3.5).
//   2) 개발 우회(platform.iam.development_bypass=true, 루프백 전용): 필터를 끄고 개발용 사용자로 연다. 기본은 꺼짐.
//   3) 둘 다 아니다(PostgreSQL 없음): 계정 저장소가 없어 아무도 인증할 수 없다 — 모든 /api 요청을 503으로 막는다(기본 거부).

import dev.clipsplatform.app.visibility.ops.OpsActor;
import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.RequestIdentity;
import dev.clipsplatform.data.alerting.Operator;
import dev.clipsplatform.data.alerting.OperatorDirectory;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.saved.SavedSearchActor;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.authz.AccessClass;
import dev.clipsplatform.platform.authz.AccessTable;
import dev.clipsplatform.platform.authz.Authorizer;
import dev.clipsplatform.platform.iam.IamService;
import dev.clipsplatform.platform.iam.PasswordHasher;
import dev.clipsplatform.platform.iam.Principal;
import dev.clipsplatform.platform.job.JobActor;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/** 조립 결과. 불변이고 스레드 안전하다. */
final class AccessAssembly {

    private static final System.Logger LOG = System.getLogger(AccessAssembly.class.getName());

    private enum Mode { SESSION, DEVELOPMENT_BYPASS, UNAVAILABLE }

    private final Mode mode;
    private final Optional<IamService> iam;
    private final Optional<AccessGate> gate;
    private final Optional<AccessApi> api;
    private final RequestIdentity identity;

    private AccessAssembly(Mode mode, Optional<IamService> iam, Optional<AccessGate> gate) {
        this.mode = mode;
        this.iam = iam;
        this.gate = gate;
        this.api = iam.map(AccessApi::new);
        this.identity = mode == Mode.SESSION ? new SessionIdentity(iam.orElseThrow()) : RequestIdentity.development();
    }

    /**
     * 설정대로 조립한다.
     *
     * @param dataSource 설정 저장소의 DB. 없으면 계정 저장소가 없다
     * @param publicUrl 콘솔 주소(platform.http.public_url) — CSRF 검사가 받아 줄 출처에 더한다
     * @throws dev.clipsplatform.platform.iam.IamStorageException DB·1회용 비밀번호 파일 실패 — 기동을 멈춘다
     */
    static AccessAssembly start(ServerConfig.IamSettings settings, Optional<DataSource> dataSource,
            Optional<String> publicUrl, Clock clock) {
        Optional<IamService> iam = dataSource.map(source -> IamService.start(source, new AuditLog(source), clock,
                new IamService.Settings(settings.initialPasswordFile(), PasswordHasher.PRODUCTION_ITERATIONS)));
        iam.ifPresent(IamService::ensureSuperadmin);
        if (settings.developmentBypass()) {
            LOG.log(System.Logger.Level.WARNING, "개발용 인증 우회가 켜졌다(platform.iam.development_bypass) — 로그인 없이 "
                    + "모든 경로가 열린다. 루프백 바인딩에서만 허용한다");
            return new AccessAssembly(Mode.DEVELOPMENT_BYPASS, iam, Optional.empty());
        }
        if (iam.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "계정 저장소(PostgreSQL)가 없어 아무도 로그인할 수 없다 — /api 요청은 503이다");
            return new AccessAssembly(Mode.UNAVAILABLE, iam, Optional.empty());
        }
        List<String> origins = new ArrayList<>(settings.allowedOrigins());
        publicUrl.flatMap(AccessGate::originOf).ifPresent(origins::add);
        AccessTable table = AccessTable.load();
        LOG.log(System.Logger.Level.INFO, "인증·권한 필터를 켰다: 판정 표 {0}줄, 추가 허용 출처 {1}",
                String.valueOf(table.size()), origins);
        return new AccessAssembly(Mode.SESSION, iam, Optional.of(new AccessGate(table, iam.get()::authenticate,
                origins)));
    }

    /** 테스트용: 개발 우회(설정 저장소 없이 HTTP만 볼 때). */
    static AccessAssembly developmentBypass() {
        return new AccessAssembly(Mode.DEVELOPMENT_BYPASS, Optional.empty(), Optional.empty());
    }

    /**
     * 요청을 통과시킬지 본다.
     *
     * <p>{@code /api/} 밖의 경로도 막는다(정상 모드) — 표에 없으니 기본 거부다.
     */
    AccessGate.Decision check(ApiRequest request) {
        return switch (mode) {
            case SESSION -> gate.orElseThrow().check(request);
            case DEVELOPMENT_BYPASS -> AccessGate.Decision.allow(iam.flatMap(service -> AccessGate.sessionToken(request)
                    .flatMap(token -> service.authenticate(token, true))));
            case UNAVAILABLE -> AccessGate.Decision.deny(Problems.of(503, "urn:problem:common.service-unavailable",
                    "하위 구성요소를 쓸 수 없다", "계정 저장소(PostgreSQL)가 구성되지 않아 인증할 수 없다",
                    Problems.requestId(request)));
        };
    }

    /**
     * 오래 가는 응답(SSE)이 세션을 다시 볼 때: 처음과 같은 규칙으로 다시 판정한다(세션·비밀번호 변경 요구·경로 분류). 유휴 시계는 늘리지
     * 않는다 — 사람이 보고 있지 않아도 스트림은 돈다. 로그아웃·만료·비활성화·종류 변경 뒤면 거짓이다(AC-R6).
     *
     * @param headersOnly 처음 요청의 메서드·경로·헤더(쿠키)
     */
    boolean stillAllowed(ApiRequest headersOnly) {
        return check(headersOnly.withHeader(AccessGate.BACKGROUND_HEADER, "1")).denial().isEmpty();
    }

    /** 설정 복원이 커밋된 뒤: 보안 정책(감사 보관 일수 포함)을 바로 다시 읽는다. 계정 저장소가 없으면 할 일이 없다. */
    void reloadSecuritySettings() {
        iam.ifPresent(IamService::reloadSecuritySettings);
    }

    /** 감사 보관 일수(보안 정책, AC-R20). 계정 저장소가 없으면 빈 값. 감사 조립(AuditAssembly)이 본체 TTL을 맞춘다. */
    java.util.OptionalInt auditRetentionDays() {
        return iam.map(service -> java.util.OptionalInt.of(service.securitySettings().auditRetentionDays()))
                .orElse(java.util.OptionalInt.empty());
    }

    /**
     * 알람 담당자 찾기(R2 검토 수정 — 개발용 목록 대신 계정 저장소). 개발 우회 모드면 개발용 사용자({@link Operator#DEVELOPMENT_ID})도
     * 찾는다 — 로그인 없이 "나에게 담당"을 누를 수 있게. 계정 저장소가 없으면 개발용 목록이다(그때는 알람도 뜨지 않는다 — PostgreSQL 없음).
     */
    OperatorDirectory operators(Clock clock) {
        if (iam.isEmpty()) {
            return OperatorDirectory.development();
        }
        IamOperatorDirectory accounts = new IamOperatorDirectory(iam.get(), clock);
        if (mode != Mode.DEVELOPMENT_BYPASS) {
            return accounts;
        }
        return (tenantId, userId) -> Operator.DEVELOPMENT_ID.equals(userId)
                ? Optional.of(new Operator(tenantId, userId, Optional.empty(), Operator.Role.ADMIN))
                : accounts.find(tenantId, userId);
    }

    /** 계정 API(access.yaml). 계정 저장소가 없으면 빈 값. */
    Optional<AccessApi> api() {
        return api;
    }

    /** 검색·통계·운영 API가 테넌트를 받는 곳(RequestIdentity). */
    RequestIdentity identity() {
        return identity;
    }

    /**
     * 알람 API의 사용자(data-alerting {@link Operator}). 로그인한 주체가 있으면 그 사람, 없으면(개발 우회) 개발용 사용자.
     *
     * <p>알람 모듈은 지금 "읽기 관리자는 못 바꾼다" 한 줄만 본다(Operator.canChange). 판정은 필터가 이미 했다.
     */
    static Operator operator(Optional<Principal> principal) {
        if (principal.isEmpty()) {
            return Operator.development();
        }
        Principal who = principal.get();
        Operator.Role role = switch (who.kind()) {
            case SUPERADMIN -> Operator.Role.SUPER_ADMIN;
            case ADMIN -> Operator.Role.ADMIN;
            case READONLY -> Operator.Role.READ_ONLY;
        };
        return new Operator(who.tenantId(), who.userId(), Optional.of(who.displayName()), role);
    }

    /** 운영·수신 설정 API의 사람(감사 주체·출발지 IP). 개발 우회 모드면 개발용 주체다. */
    static OpsActor opsActor(Optional<Principal> principal, Optional<String> sourceIp) {
        return new OpsActor(principal.map(Principal::userId).orElse(OpsActor.DEVELOPMENT), sourceIp);
    }

    /**
     * 작업·내보내기 API의 요청자 — 작업의 주인과 감사 주체·출발지 IP가 된다. 개발 우회 모드면 개발용 사용자다(알람 미리보기 작업의
     * 개발용 주체와 같은 ID라, 우회 모드에서 만든 작업을 같은 사람이 본다).
     */
    static JobActor jobActor(Optional<Principal> principal, Optional<String> sourceIp) {
        return JobActor.user(principal.map(Principal::userId).orElse(Operator.DEVELOPMENT_ID), sourceIp);
    }

    /**
     * 저장된 검색 API의 사람(J42). 공유 검색은 권한 집합에 {@code change}가 있어야 만든다 — 경로 분류(view)로는 가를 수 없어
     * 처리기가 본다(data-query.yaml createSavedSearch). 개발 우회 모드면 개발용 사용자(공유 가능)다.
     */
    static SavedSearchActor savedSearchActor(Optional<Principal> principal) {
        if (principal.isEmpty()) {
            return new SavedSearchActor("development", "개발 사용자", true);
        }
        Principal who = principal.get();
        return new SavedSearchActor(who.userId(), who.displayName(), Authorizer.allows(who, AccessClass.CHANGE));
    }

    /**
     * 세션의 주체에서 테넌트를 정한다 — 테넌트의 유일한 출처라는 RequestIdentity의 설계를 지킨다(access.md §4.5.3 6번).
     *
     * <p>필터가 이미 같은 요청을 인증했다. 여기서는 유휴 시계를 다시 늘리지 않게 {@link IamService#peek}을 쓴다.
     * 필터와 처리기 사이에 세션이 끝났으면(드물다) 처리를 멈춘다 — 다른 테넌트로 넘어가는 일은 없다.
     */
    private record SessionIdentity(IamService iam) implements RequestIdentity {

        @Override
        public QueryCaller callerOf(ApiRequest request, String requestId) {
            Principal principal = AccessGate.sessionToken(request).flatMap(iam::peek)
                    .orElseThrow(() -> new IllegalStateException("요청 처리 중 세션이 끝났다: request_id=" + requestId));
            if (principal.tenantId() < 0 || principal.tenantId() > Integer.MAX_VALUE) {
                throw new IllegalStateException("테넌트 ID가 범위를 벗어났다: " + principal.tenantId());
            }
            return new QueryCaller((int) principal.tenantId(), Set.of(), requestId);
        }
    }
}
