package dev.clipsplatform.data.query.ir;

import java.util.Objects;

/**
 * 집계 뒤 조건 하나 (spec/ir/README.md §3.6, aggregation.schema.json {@code HavingCondition}, S13). 그룹을 묶고 지표를 계산한 다음,
 * 정렬·limit 앞에서 모든 조건(and)에 맞는 그룹만 남긴다.
 *
 * @param key 지표 칸 이름(alias 또는 §5 기본 이름). 차원 이름은 검사기가 4.16으로 거절한다
 * @param op 비교 연산
 * @param value 비교할 리터럴. 수 지표에는 int64·double, 시각 지표에는 timestamp(3.38)
 */
public record HavingCondition(String key, CompareOp op, Literal value) {

    public HavingCondition {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(op, "op");
        Objects.requireNonNull(value, "value");
    }
}
