package dev.clipsplatform.data.lucene;

// 정확한 백분위(spec/ir/README.md §3.5 3.32, 선형 보간 Hyndman–Fan 7). 기준 구현(data-query MemoryPercentile)과 같은 계산 순서
// — ClickHouse quantileExactInclusive와 같다(h = level × (n − 1) + 1) — 라서 부동소수 마지막 자리까지 같은 값을 낸다.

import java.util.Arrays;

/** 상태가 없다. 스레드 안전하다. */
final class Percentile {

    private Percentile() {
    }

    /**
     * 백분위 한 칸의 입력 값. 늘어나는 double 배열 — 값마다 객체를 만들지 않는다(값 하나 8바이트, 메모리 상한은 Aggregator가 센다).
     * 스레드 안전하지 않다(집계 한 번 안에서만 쓴다).
     */
    static final class Values {

        private double[] values = new double[16];
        private int size;

        void add(double value) {
            if (size == values.length) {
                values = Arrays.copyOf(values, values.length * 2);
            }
            values[size++] = value;
        }

        int size() {
            return size;
        }

        /**
         * @param p 1~99
         * @return x[i−1] + (h − i)(x[i] − x[i−1]), h = p/100 × (n − 1) + 1, i = ⌊h⌋. 값이 하나면 그 값
         */
        double exact(int p) {
            double[] sorted = Arrays.copyOf(values, size);
            Arrays.sort(sorted);
            double h = (p / 100.0) * (sorted.length - 1) + 1;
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
    }
}
