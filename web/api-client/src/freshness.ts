/**
 * 숫자의 신선도 — "롤업 기준 hh:mm(최대 n분 지연)" (작업 H39, MG PA-5·P4, data-query.yaml `StatsMeta.data_as_of`).
 *
 * 롤업은 원본 INSERT 때 함께 채워지므로 롤업·원본 모두 `data_as_of`(응답 시각 − 저장 지연)까지 반영돼 있다. 그 뒤에 발생한
 * 로그는 아직 숫자에 없다. 서버가 값을 모르면(`null`·생략) 표시하지 않는다 — 0 지연으로 보이면 안 된다.
 */

/** 신선도 표시에 필요한 meta 칸. StatsMeta가 이 모양이다. */
export interface FreshnessMeta {
  readonly from_rollup?: boolean | null;
  readonly data_as_of?: string | null;
}

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

/** 지연(초). 모르면 `null`. 화면이 "눈에 띄게 늦다"를 가를 때 쓴다. */
export function freshnessDelaySeconds(meta: FreshnessMeta, now: number): number | null {
  if (meta.data_as_of === undefined || meta.data_as_of === null) return null;
  const asOf = Date.parse(meta.data_as_of);
  return Number.isNaN(asOf) ? null : Math.max(0, Math.floor((now - asOf) / 1000));
}

/**
 * 표시 문구. `now`는 epoch 밀리초(시험이 고정한다). 모르면 `null`.
 *
 * 지연은 분 단위로 올림한다 — "최대" 지연이므로 작게 말하지 않는다. 1분이 안 되면 "1분 안".
 */
export function freshnessText(meta: FreshnessMeta, now: number): string | null {
  const seconds = freshnessDelaySeconds(meta, now);
  if (seconds === null || meta.data_as_of === undefined || meta.data_as_of === null) return null;
  const at = new Date(Date.parse(meta.data_as_of));
  const delay = seconds < 60 ? '1분 안' : `최대 ${Math.ceil(seconds / 60)}분`;
  const basis = meta.from_rollup === true ? '롤업 기준' : '자료 기준';
  return `${basis} ${pad2(at.getHours())}:${pad2(at.getMinutes())}(${delay} 지연)`;
}
