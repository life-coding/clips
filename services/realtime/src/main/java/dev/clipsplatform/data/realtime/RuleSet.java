package dev.clipsplatform.data.realtime;

// 스냅샷 하나를 적재한 결과: 평가할 룰 + 싣지 못한 룰(상태 error) (realtime-alerting.md §2 "범위 밖 룰은 그 룰만 싣지 않는다").

import java.util.List;

/**
 * 룰 묶음. 불변이다.
 *
 * @param revision 알람 룰 리비전
 * @param keyLimit 룰 하나의 키 상한(AL-N8)
 * @param rules 평가할 룰
 * @param errors 싣지 못한 룰의 상태
 */
record RuleSet(long revision, int keyLimit, List<CompiledRule> rules, List<RuleStatus> errors) {

    RuleSet {
        rules = List.copyOf(rules);
        errors = List.copyOf(errors);
    }
}
