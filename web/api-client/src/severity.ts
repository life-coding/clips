/**
 * 심각도 표시 이름 — **한 곳**(J41, A27 보고: 알람 심각도가 화면에 `high` 같은 영문 값으로 보였다).
 *
 * 눈금은 OCSF `severity_id`다(alerting.yaml `Severity`의 이름 = id 1~6, schema/dictionaries/severity.json `scale` 0~6·99).
 * 알람은 이름(`high`)을, 로그의 `severity` 칸은 번호(4)를 쓴다 — 둘 다 이 표로 같은 한국어가 된다.
 * 서버 사전(`GET /api/v1/dictionaries/severity`)의 라벨은 OCSF 기계 이름(영문)이라 화면 글자로 쓰지 않는다.
 */

/** OCSF 이름 → id. 열거 값 그대로(alerting.yaml `Severity`, 사전 `scale`). */
export const SEVERITY_IDS: Readonly<Record<string, number>> = Object.freeze({
  unknown: 0,
  informational: 1,
  low: 2,
  medium: 3,
  high: 4,
  critical: 5,
  fatal: 6,
  other: 99,
});

/** id → 한국어 이름. OCSF caption(Informational·Low·Medium·High·Critical·Fatal)을 옮긴 것이다. */
export const SEVERITY_KO: Readonly<Record<number, string>> = Object.freeze({
  0: '알 수 없음',
  1: '정보',
  2: '낮음',
  3: '중간',
  4: '높음',
  5: '심각',
  6: '치명',
  99: '기타',
});

/** 이름(`high`)이나 번호(4, `"4"`)를 OCSF id로. 모르면 `null`. 대소문자를 가리지 않는다(사전 라벨이 대문자일 때가 있다). */
export function severityId(value: unknown): number | null {
  if (typeof value === 'number') return Number.isInteger(value) && Object.hasOwn(SEVERITY_KO, value) ? value : null;
  if (typeof value !== 'string') return null;
  const text = value.trim();
  if (/^[0-9]{1,2}$/.test(text)) return severityId(Number(text));
  const key = text.toLowerCase();
  return Object.hasOwn(SEVERITY_IDS, key) ? (SEVERITY_IDS[key] ?? null) : null;
}

/** 심각도 값 → 한국어 이름. 모르는 값은 `null`(부르는 쪽이 원래 값을 글자로 보인다). */
export function severityLabel(value: unknown): string | null {
  const id = severityId(value);
  return id === null ? null : (SEVERITY_KO[id] ?? null);
}
