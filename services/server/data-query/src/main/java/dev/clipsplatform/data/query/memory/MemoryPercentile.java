package dev.clipsplatform.data.query.memory;

// 정확한 백분위(spec/ir/README.md §3.5 3.32). 기준 구현이 쓰고, 엔진 대조 시험이 근사 값의 순위 오차(3.33)를 잴 때도 쓴다.

import java.util.Arrays;
import java.util.List;

/** 선형 보간 백분위(Hyndman–Fan 7, NumPy 기본, ClickHouse {@code quantileExactInclusive}). 상태가 없어 스레드 안전하다. */
public final class MemoryPercentile {

    private MemoryPercentile() {
    }

    /**
     * @param values 값(순서 무관, 비어 있지 않음, NaN 없음)
     * @param p 1~99
     * @return x⌊h⌋ + (h − ⌊h⌋)(x⌈h⌉ − x⌊h⌋), h = (n − 1) × p ÷ 100. n = 1이면 그 값
     * @throws IllegalArgumentException 값이 비었다
     */
    public static double exact(List<Double> values, int p) {
        return atLevel(values, p / 100.0);
    }

    /**
     * 수준(0~1)의 선형 보간 백분위. 계산 순서는 ClickHouse {@code quantileExactInclusive}와 같다(h = level × (n − 1) + 1, 정수 부분
     * i, x[i−1] + (h − i)(x[i] − x[i−1])) — 수학적으로 3.32와 같은 식이고, 부동소수 마지막 자리까지 저장소 엔진과 같게 하려는 것이다.
     */
    public static double atLevel(List<Double> values, double level) {
        if (values.isEmpty()) {
            throw new IllegalArgumentException("백분위 입력이 비었다");
        }
        double[] sorted = new double[values.size()];
        for (int i = 0; i < sorted.length; i++) {
            sorted[i] = values.get(i);
        }
        Arrays.sort(sorted);
        double h = level * (sorted.length - 1) + 1;
        long index = (long) h;
        if (index >= sorted.length) {
            return sorted[sorted.length - 1];
        }
        if (index < 1) {
            return sorted[0];
        }
        int i = (int) index;
        return sorted[i - 1] + (h - index) * (sorted[i] - sorted[i - 1]);
    }

    /**
     * 3.33 계약 검사(엔진 대조 시험용): {@code value}가 수준 [(p − 1)/100 − 1/n, (p + 1)/100 + 1/n]의 정확 백분위 사이인가.
     * 1/n(표본 하나의 순위)을 더 여는 이유: 표본 수가 적으면 ±1% 창이 두 표본 사이에 들어가, 표본 값을 돌려주는 스케치(t-digest 등)는
     * 창에 닿을 수 없다 — 순위 오차의 보통 정의(εn 순위 안)도 표본 하나의 단위를 갖는다.
     */
    public static boolean withinRankError(List<Double> values, int p, double value) {
        double slack = 1.0 / values.size();
        double lower = atLevel(values, Math.max(0, (p - 1) / 100.0 - slack));
        double upper = atLevel(values, Math.min(1, (p + 1) / 100.0 + slack));
        return value >= lower && value <= upper;
    }
}
