package dev.clipsplatform.data.alerting;

// 상태 평가기가 1초마다 받는 입력 (alerting.md §4.1 "server 상태 평가기", §4.2.3·§4.2.4, 작업 H32).
//
// 이 모듈은 지표를 모으지 않는다 — 수집기(app-visibility-ops)와 전송 상태(data-forwarding)를 조립(bootstrap)이 이 모양으로
// 옮겨 준다(alerting.md §5.2 #4 "수집기 지표는 인터페이스로 받는다"). 값이 없는 것(모른다)은 빈 값이고 0으로 채우지 않는다
// (ops-metrics.yaml CollectStatus "null과 0을 섞지 않는다") — 모르는 동안은 판정하지 않는다(발동도 해소도 하지 않는다).

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;

/**
 * 한 번 읽은 입력. 불변이다.
 *
 * @param processes 지표 수집 한 회차(수집기). 아직 수집하지 않았으면 빈 값
 * @param devices 장비별 마지막 수신 시각. ingest 표를 지금 모르면 빈 값
 * @param forwarder forwarder 전송 상태. 전송 모듈이 없는 구성이면 빈 값
 */
public record HealthReading(Optional<ProcessRound> processes, Optional<List<DeviceReading>> devices,
        Optional<ForwarderReading> forwarder, Optional<AuditReading> audit) {

    /** 아무것도 모른다. */
    public static final HealthReading EMPTY = new HealthReading(Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.empty());

    public HealthReading {
        devices = devices.map(List::copyOf);
    }

    /** 감사 적체를 모를 때(감사 조립이 없다 — 시험·옛 조립). */
    public HealthReading(Optional<ProcessRound> processes, Optional<List<DeviceReading>> devices,
            Optional<ForwarderReading> forwarder) {
        this(processes, devices, forwarder, Optional.empty());
    }

    /**
     * 감사 아웃박스 적체(access.md §4.4.3, AC-R21, 작업 P5). 본체(ClickHouse) 전달이 멈추면 감사는 아웃박스에 조용히 쌓인다.
     *
     * @param pending 아직 본체에 넣지 못한 감사 수
     * @param oldestPendingAt 그중 가장 오래된 것이 일어난 시각. 없으면 빈 값
     */
    public record AuditReading(long pending, Optional<Instant> oldestPendingAt) {
    }

    /**
     * 수집 한 회차.
     *
     * @param sequence 수집 순번. 같으면 같은 회차다 — 연속 실패를 두 번 세지 않는다
     * @param processes 수집 대상마다(server 자신 제외, 쓰지 않는 구성{@code not_configured} 제외)
     */
    public record ProcessRound(long sequence, List<ProcessReading> processes) {

        public ProcessRound {
            processes = List.copyOf(processes);
        }
    }

    /**
     * 프로세스 하나의 이번 회차.
     *
     * @param process 역할 이름(ops-metrics.yaml ProcessName)
     * @param instance 같은 역할 안의 구분 이름
     * @param failed 수집 실패({@code unreachable}·{@code error}). {@code stale}은 실패가 아니다 — 화면 표시와 알람 판정을
     *     나눈다(alerting.md §4.2.4 #2)
     * @param diskUsage 파티션 이름 → 사용률(0~1). 이 회차에 값이 있는 것만
     * @param storeLagSeconds store 소비자 지연(초). 이 프로세스가 내지 않으면 빈 값
     * @param dropping 이번 회차에 수신 역압이 섰거나 UDP 버림이 늘었다. 모르면 빈 값
     * @param realtimeLagSeconds realtime 소비자 지연(초). 이 프로세스가 내지 않으면 빈 값
     * @param rollupErrorsTotal 롤업(MV) 오류 누적 수(io.store_rollup_errors_total, H39). 이 프로세스가 내지 않거나 모르면 빈 값
     * @param retentionEarlyDeletedDaysTotal 디스크 상한이 보관 기간 안의 날을 지운 누적 수
     *     (io.store_retention_early_deleted_days_total, FX11). 이 프로세스가 내지 않거나 디스크 상한이 없으면 빈 값
     */
    public record ProcessReading(String process, Optional<String> instance, boolean failed,
            Map<String, Double> diskUsage, OptionalDouble storeLagSeconds, Optional<Boolean> dropping,
            OptionalDouble realtimeLagSeconds, OptionalLong rollupErrorsTotal, OptionalLong retentionEarlyDeletedDaysTotal) {

        public ProcessReading {
            diskUsage = Map.copyOf(diskUsage);
        }

        /** 보관 기간보다 일찍 지운 수를 모르는 읽기(디스크 상한이 없는 프로세스). */
        public ProcessReading(String process, Optional<String> instance, boolean failed,
                Map<String, Double> diskUsage, OptionalDouble storeLagSeconds, Optional<Boolean> dropping,
                OptionalDouble realtimeLagSeconds, OptionalLong rollupErrorsTotal) {
            this(process, instance, failed, diskUsage, storeLagSeconds, dropping, realtimeLagSeconds, rollupErrorsTotal,
                    OptionalLong.empty());
        }

        /** 롤업 오류 수를 모르는 읽기(롤업이 없는 프로세스). */
        public ProcessReading(String process, Optional<String> instance, boolean failed,
                Map<String, Double> diskUsage, OptionalDouble storeLagSeconds, Optional<Boolean> dropping,
                OptionalDouble realtimeLagSeconds) {
            this(process, instance, failed, diskUsage, storeLagSeconds, dropping, realtimeLagSeconds,
                    OptionalLong.empty());
        }

        /** 알람 대상 값({@code scope_id}): {@code process} 또는 {@code process/instance}. */
        public String label() {
            return instance.map(name -> process + "/" + name).orElse(process);
        }
    }

    /**
     * 장비 하나의 수신.
     *
     * @param tenantId 장비의 테넌트
     * @param deviceId 장비 번호
     * @param lastReceivedAt 마지막 수신 시각. 한 번도 받지 않았으면 빈 값(그 장비는 끊김을 판정하지 않는다 — 기준이 없다)
     */
    public record DeviceReading(long tenantId, long deviceId, Optional<Instant> lastReceivedAt) {
    }

    /**
     * forwarder 하나.
     *
     * @param label 알람 대상 값({@code forwarder} 또는 {@code forwarder/instance})
     * @param expected 켜진 전송 규칙이 있다 — forwarder가 떠 있어야 하는 구성이다. 없으면 멈춤을 판정하지 않는다
     * @param lastCollectedAt 지표를 마지막으로 받은 시각. 이 server가 뜬 뒤 한 번도 못 받았으면 빈 값
     * @param since 이 입력을 내는 쪽이 지켜보기 시작한 시각(한 번도 못 받았을 때의 기준)
     * @param rules 규칙별 지표. 이번에 받지 못했으면 비어 있다
     */
    public record ForwarderReading(String label, boolean expected, Optional<Instant> lastCollectedAt, Instant since,
            List<ForwardRuleReading> rules) {

        public ForwarderReading {
            rules = List.copyOf(rules);
        }
    }

    /**
     * 전송 규칙 하나의 지표(ops-metrics.yaml ForwardRuleMetrics 중 판정 입력만).
     *
     * @param tenantId 규칙의 테넌트(규칙 표에서 붙인다 — 지표에는 없다)
     * @param ruleId 규칙 번호
     * @param udp 대상 프로토콜이 UDP다(끊김을 알 수 없다 — FW-D3)
     * @param disconnectedSince 끊긴 시각. 연결돼 있으면 빈 값
     * @param holdRatio 보류 한도 사용률
     * @param gapsTotal 잃은 구간 수(누적)
     */
    public record ForwardRuleReading(long tenantId, long ruleId, boolean udp, Optional<Instant> disconnectedSince,
            OptionalDouble holdRatio, OptionalLong gapsTotal) {
    }
}
