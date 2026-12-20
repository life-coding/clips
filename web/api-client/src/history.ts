/**
 * "최근 N분" 추이 — **미결정 O2의 임시 처리.**
 *
 * `spec/openapi/README.md` §미결정 **O2**: 서버 측 지표 이력 조회 엔드포인트가 없다.
 * 그래서 추이는 클라이언트가 SSE 스냅샷을 **메모리에 누적해서** 그린다.
 * **새로고침하면 이력이 사라진다.** 화면은 이 사실을 그대로 알려야 한다.
 *
 * O2가 정해지면(이력 조회가 생기면) 이 모듈은 초기값을 서버에서 받는 것으로 바뀐다.
 */

/** 누적 창 길이. 화면의 "최근 5분". */
export const HISTORY_WINDOW_SECONDS = 300;

export interface HistoryPoint {
  /** `collected_at`의 epoch 초(소수 허용). uPlot의 x축 단위다. */
  readonly t: number;
  /** 계열 이름 → 값. `null`은 "값을 모른다"이고 0이 아니다. */
  readonly values: Readonly<Record<string, number | null>>;
}

export interface History {
  readonly windowSeconds: number;
  readonly points: readonly HistoryPoint[];
  /** 이 이력이 메모리에만 있다는 사실. 화면이 그대로 보여준다. */
  readonly clientSideOnly: true;
}

export function emptyHistory(windowSeconds = HISTORY_WINDOW_SECONDS): History {
  return { windowSeconds, points: [], clientSideOnly: true };
}

/**
 * 점 하나를 누적한다. 창을 벗어난 점은 버린다.
 * 같은 시각이 다시 오면(재연결 후 같은 스냅샷) 덮어쓴다.
 */
export function appendPoint(history: History, point: HistoryPoint): History {
  const last = history.points.at(-1);
  const kept =
    last && last.t === point.t ? history.points.slice(0, -1) : history.points;
  const cutoff = point.t - history.windowSeconds;
  const points = [...kept, point].filter((p) => p.t > cutoff);
  return { ...history, points };
}

/** 이력이 비어 끊긴 구간을 만든다. 연결이 끊긴 동안은 값을 그리지 않는다. */
export function appendGap(history: History, t: number): History {
  return appendPoint(history, { t, values: {} });
}

/**
 * uPlot이 받는 모양으로 바꾼다: `[xs, series1, series2, ...]`.
 * 없는 값은 `null`로 둔다 — uPlot은 `null`에서 선을 끊는다.
 */
export function toSeriesData(
  history: History,
  seriesNames: readonly string[],
): readonly (readonly (number | null)[])[] {
  const xs = history.points.map((p) => p.t);
  const series = seriesNames.map((name) =>
    history.points.map((p) => (name in p.values ? (p.values[name] ?? null) : null)),
  );
  return [xs, ...series];
}

/** 이력에 실제 값이 하나라도 있는가. 없으면 차트 대신 "데이터 없음"을 그린다. */
export function hasAnyValue(history: History, seriesNames: readonly string[]): boolean {
  return history.points.some((p) => seriesNames.some((name) => p.values[name] != null));
}
