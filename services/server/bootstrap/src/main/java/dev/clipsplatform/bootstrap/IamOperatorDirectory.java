package dev.clipsplatform.bootstrap;

// 알람 담당자 찾기를 계정 저장소(platform-iam)에 잇는다 (alerting.yaml assign 422 data.alerting.invalid-assignee, R2 검토 수정 FX4).
// data-alerting은 platform-iam을 모른다(같은 계층 위·아래로 묶지 않으려고 OperatorDirectory 자리만 둔다) — 조립이 잇는다.

import dev.clipsplatform.data.alerting.Operator;
import dev.clipsplatform.data.alerting.OperatorDirectory;
import dev.clipsplatform.platform.iam.Account;
import dev.clipsplatform.platform.iam.IamService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 계정 ID → 알람 모듈의 사람.
 *
 * <ul>
 *   <li>없는 계정, 다른 테넌트 → 빈 값(담당 지정은 422)
 *   <li>읽기 관리자 → {@link Operator.Role#READ_ONLY}(담당 지정은 422, 이름은 보인다)
 *   <li><b>비활성 계정</b> → 보기만 하는 사람으로 준다: 담당으로 새로 지정할 수 없고, 지난 기록에서는 이름이 그대로 보인다(AC-R9)
 * </ul>
 *
 * <p>알람 목록은 줄마다 이름을 찾는다. 줄마다 DB를 읽지 않게 짧게(10초) 기억한다 — 이름·종류가 바뀌어도 10초 안에 따라간다. 스레드 안전하다.
 */
final class IamOperatorDirectory implements OperatorDirectory {

    static final Duration TTL = Duration.ofSeconds(10);

    /** 기억 상한. 넘으면 비운다 — 계정은 많아야 수십 개라 거의 닿지 않는다. 적대적 ID로 메모리를 불리지 못하게 둔다. */
    static final int MAX_ENTRIES = 1024;

    private final IamService iam;
    private final Clock clock;
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(Optional<Account> account, Instant at) {
    }

    IamOperatorDirectory(IamService iam, Clock clock) {
        this.iam = java.util.Objects.requireNonNull(iam, "iam");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
    }

    @Override
    public Optional<Operator> find(long tenantId, String userId) {
        return account(userId).filter(account -> account.tenantId() == tenantId).map(IamOperatorDirectory::operator);
    }

    private Optional<Account> account(String userId) {
        Instant now = clock.instant();
        Cached cached = cache.get(userId);
        if (cached != null && cached.at().plus(TTL).isAfter(now)) {
            return cached.account();
        }
        Optional<Account> account = iam.findUser(userId);
        if (cache.size() >= MAX_ENTRIES) {
            cache.clear();
        }
        cache.put(userId, new Cached(account, now));
        return account;
    }

    private static Operator operator(Account account) {
        Operator.Role role = !account.active() ? Operator.Role.READ_ONLY : switch (account.kind()) {
            case SUPERADMIN -> Operator.Role.SUPER_ADMIN;
            case ADMIN -> Operator.Role.ADMIN;
            case READONLY -> Operator.Role.READ_ONLY;
        };
        return new Operator(account.tenantId(), account.userId(), Optional.of(account.displayName()), role);
    }
}
