/**
 * 계열 색의 뜻 고정(J14-8, docs/ui/security-boards-design.md §7.1). J12 계열 4색에 **값의 뜻**을 묶는다 — 화면마다 계열 순서로 돌려
 * 쓰지 않는다(색은 값을 따른다). 공통 필드의 정규 라벨·코드값에만 붙인다(장비 유형으로 고르지 않는다, ADR-0009).
 *
 * 이 표는 화면 상수다. 콘텐츠 상수(`series_map`)로 옮기는 일은 명세 S11 후보다 — 옮기면 이 파일을 지우고 콘텐츠에서 읽는다.
 * TODO(J15): S11 `series_map`이 들어오면 콘텐츠에서 읽는다.
 */
import { OTHER_COLOR } from '@web/design-system';

const S1 = 'var(--series-1)';
const S2 = 'var(--series-2)';
const S3 = 'var(--series-3)';
const S4 = 'var(--series-4)';

type ColorOf = (value: unknown) => string;

const BLOCKED = new Set(['deny', 'reset', 'drop', 'rate_limit', 'quarantine']);

/** 칸 이름 → 값 → 색. 표에 없는 값은 중립 회색(기타·unknown). */
const FIXED: Readonly<Record<string, ColorOf>> = {
  // 조치: 허용 파랑 · 차단 묶음 주황(blocked_action 상수와 같은 묶음) · 탐지만 호박.
  action: (value) => (value === 'allow' ? S1 : typeof value === 'string' && BLOCKED.has(value) ? S2 : value === 'detect' ? S4 : OTHER_COLOR),
  category: (value) => ({ traffic: S1, threat: S2, ddos: S3, metrics: S4 } as Record<string, string>)[String(value)] ?? OTHER_COLOR,
  direction: (value) => (value === 'inbound' ? S1 : value === 'outbound' ? S2 : OTHER_COLOR),
  stat_direction: (value) => (value === 'inbound' ? S1 : value === 'outbound' ? S2 : OTHER_COLOR),
  // 프로토콜(IANA 번호): TCP · UDP · ICMP(v4·v6 같은 색) · 기타.
  proto: (value) => (value === 6 ? S1 : value === 17 ? S2 : value === 1 || value === 58 ? S3 : S4),
  outcome: (value) => (value === 'rx' ? S1 : value === 'drop' ? S2 : value === 'tx' ? S3 : OTHER_COLOR),
};

/** 값이 정해지지 않은 칸(존·국가·공격명)은 많은 3개까지 계열 1~3, 나머지는 "기타"(§7.1 마지막 줄). */
const FREE_SLOTS = [S1, S2, S3] as const;
/** 뜻이 고정된 칸에서 계열로 그릴 값 수 상한. 나머지는 "기타". */
const MAX_FIXED_SERIES = 6;

export interface SeriesPaint {
  readonly color: string;
  /** 같은 색을 앞 값과 나눠 쓰는 값(차단 묶음의 deny·drop 등) — 옅게·점선으로 구분한다. */
  readonly muted: boolean;
}

export interface PaletteEntry {
  readonly key: string;
  readonly value: unknown;
  readonly total: number;
}

/**
 * 계열 값들의 색. 돌려준 지도의 **키 순서가 그리는·쌓는 순서**이고, 지도에 없는 키는 "기타"로 접는다.
 * - 뜻이 고정된 칸: 색 표 순서(계열 1 → 4 → 회색), 같은 색 안에서는 많은 순. 같은 색의 둘째부터 `muted`.
 * - 그 밖: 많은 3개, 키 순서로 색(기간을 바꿔 순위가 바뀌어도 같은 값은 같은 색).
 */
export function palette(column: string | undefined, entries: readonly PaletteEntry[]): ReadonlyMap<string, SeriesPaint> {
  const fixed = column === undefined ? undefined : FIXED[column];
  const out = new Map<string, SeriesPaint>();
  if (fixed !== undefined) {
    const rank = (color: string): number => [S1, S2, S3, S4, OTHER_COLOR].indexOf(color);
    const ordered = [...entries]
      .sort((a, b) => b.total - a.total)
      .slice(0, MAX_FIXED_SERIES)
      .sort((a, b) => rank(fixed(a.value)) - rank(fixed(b.value)) || b.total - a.total);
    const used = new Set<string>();
    for (const entry of ordered) {
      const color = fixed(entry.value);
      out.set(entry.key, { color, muted: used.has(color) && color !== OTHER_COLOR });
      used.add(color);
    }
    return out;
  }
  const top = [...entries].sort((a, b) => b.total - a.total).slice(0, FREE_SLOTS.length).sort((a, b) => a.key.localeCompare(b.key));
  top.forEach((entry, at) => out.set(entry.key, { color: FREE_SLOTS[at] ?? OTHER_COLOR, muted: false }));
  return out;
}
