package dev.clipsplatform.data.realtime;

// 적재한 실시간 룰 하나(alerting.yaml RealtimeRule을 평가할 수 있는 모양으로 푼 것). 룰 적재(RuleSnapshotReader)가 만들고
// 평가 스레드(RuleEngine)가 읽는다. 불변이다.

/** 컴파일한 룰. 불변이다. */
final class CompiledRule {

    /** 센 단위(alerting.yaml RealtimeRule.scope). */
    enum Scope {
        TENANT("tenant"), SITE("site"), DEVICE("device");

        final String wire;

        Scope(String wire) {
            this.wire = wire;
        }

        /** 모르는 값이면 빈 값 대신 예외 — 부르는 쪽이 룰 오류로 바꾼다. */
        static Scope of(String wire) throws FilterCompiler.RuleRejected {
            for (Scope scope : values()) {
                if (scope.wire.equals(wire)) {
                    return scope;
                }
            }
            throw new FilterCompiler.RuleRejected("scope는 tenant·site·device 중 하나다");
        }
    }

    final String ruleId;
    /** 룰 판 — 바뀌면 창·키 상태를 버린다(realtime-alerting.md §2 "판이 바뀐 룰"). */
    final int ruleVersion;
    /** 이 룰을 평가할 테넌트(ADR-0002). 레코드 tenant_id가 같을 때만 센다. */
    final long tenantId;
    final Scope scope;
    /** 모든 장비인가({@code device_type_codes: null}, 즉 {@code "*"}). */
    private final boolean allDevices;
    private final int[] deviceTypes;
    /** 셀 로그. */
    final Condition filter;
    /** 조건 해소 로그(AL-D24). 없으면 null — 평가 경로에서 Optional을 만들지 않으려고(coding-rules §4 Java 예외 조항). */
    final Condition clearFilter;
    /** 미끄럼 창 길이(초) = 1초 칸 수. */
    final int windowSeconds;
    final long countGte;
    private final FieldRef[] groupBy;
    /** 억제 창(초). */
    final long suppressSeconds;

    /**
     * @param deviceTypes 장비 유형 코드. 빈 값이면 모든 장비
     */
    CompiledRule(String ruleId, int ruleVersion, long tenantId, Scope scope, java.util.Optional<int[]> deviceTypes,
            Condition filter, java.util.Optional<Condition> clearFilter, int windowSeconds, long countGte,
            FieldRef[] groupBy, long suppressSeconds) {
        this.ruleId = ruleId;
        this.ruleVersion = ruleVersion;
        this.tenantId = tenantId;
        this.scope = scope;
        this.allDevices = deviceTypes.isEmpty();
        this.deviceTypes = deviceTypes.map(int[]::clone).orElse(new int[0]);
        this.filter = filter;
        this.clearFilter = clearFilter.orElse(null);
        this.windowSeconds = windowSeconds;
        this.countGte = countGte;
        this.groupBy = groupBy.clone();
        this.suppressSeconds = suppressSeconds;
    }

    /** 레코드 헤더가 이 룰의 대상인가(테넌트·장비 유형). 필터보다 먼저 본다(realtime-alerting.md §6). */
    boolean appliesTo(int recordTenant, int recordDeviceType) {
        if (Integer.toUnsignedLong(recordTenant) != tenantId) {
            return false;
        }
        if (allDevices) {
            return true;
        }
        for (int code : deviceTypes) {
            if (code == recordDeviceType) {
                return true;
            }
        }
        return false;
    }

    /** 같은 룰 같은 테넌트인가. */
    boolean sameIdentity(CompiledRule other) {
        return ruleId.equals(other.ruleId) && tenantId == other.tenantId;
    }

    /** 상태를 이어 써도 되는가: 판·창 길이·단위가 같다(임계·억제 창만 바뀐 덮어쓰기는 창을 유지한다 — §2). */
    boolean keepsStateOf(CompiledRule previous) {
        return sameIdentity(previous) && ruleVersion == previous.ruleVersion && windowSeconds == previous.windowSeconds
                && scope == previous.scope && sameGroupBy(previous);
    }

    private boolean sameGroupBy(CompiledRule previous) {
        if (groupBy.length != previous.groupBy.length) {
            return false;
        }
        for (int i = 0; i < groupBy.length; i++) {
            if (groupBy[i].id() != previous.groupBy[i].id()) {
                return false;
            }
        }
        return true;
    }

    FieldRef groupField(int index) {
        return groupBy[index];
    }

    int groupCount() {
        return groupBy.length;
    }

    @Override
    public String toString() {
        return "CompiledRule[" + ruleId + " v" + ruleVersion + " tenant=" + tenantId + "]";
    }
}
