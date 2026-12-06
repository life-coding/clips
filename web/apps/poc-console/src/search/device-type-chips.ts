/**
 * 범위 고르기의 장비 유형 칩 목록 (J9, A8 사용자 결정 2026-12-06): **기간 안에 저장된 로그가 있는 유형만** 건수와 함께 보인다.
 *
 * 목록은 `GET /api/v1/logs/device-types`(H8, 일 단위 요약)에서 온다. 건수는:
 * - 범위 트리 건수(`stats/query`, 지금 기간 정확히)가 있으면 그 값을 쓴다 — 카테고리·모듈 건수와 같은 기준이어야 칩끼리 비교된다.
 * - 아직 없으면 요약의 `event_count`(UTC 날짜로 넓힌 `covered` 구간 — 요청 기간보다 넓을 수 있다)를 쓰고 그렇다고 밝힌다.
 *
 * 고른 유형이 기간 안에 로그가 없으면(기간을 바꿨다 등) 칩을 숨기지 않고 "기간 안 로그 없음"으로 남긴다 — 숨기면 고른 조건을 풀 수 없다.
 * 요약 API를 못 쓰면(실패·옛 서버) 사전 전체로 돌아간다(J9 이전 동작).
 * 표시 이름은 사전 → 응답의 `display_name`·`name` 순이고, 사전에 없는 0 아닌 코드(폐기 코드)는 "(삭제된 유형) 코드"다(H8 남은 문제 3).
 * 라벨을 지어내지 않는다 — 코드는 늘 툴팁에 남긴다. 장비 이름을 이 파일에 쓰지 않는다(ADR-0009).
 */
import type { DeviceTypePresenceResponse, Dictionary } from '@web/api-client';
import { entryName, sortedEntries, type ScopeCounts } from './catalog.ts';

/** `device_type` 0(미지정)의 표시 이름. 응답의 `name`은 `OTHER`이고 사전에 표시 이름이 없다(H8 남은 문제 1). */
export const OTHER_LABEL = '미분류';

export interface DeviceTypeChip {
  readonly code: number;
  readonly label: string;
  /** 칩의 건수. `null`이면 아직 모른다("—"). */
  readonly count: number | null;
  /** 건수가 요약(날짜 단위, 요청 기간보다 넓을 수 있다)에서 왔는가. */
  readonly approximate: boolean;
  /** 기간 안에 로그가 있는가. 고른 칩만 `false`일 수 있다. */
  readonly present: boolean;
  /** 로그를 보낸 장비 수(요약). 모르면 `null`. */
  readonly deviceCount: number | null;
  readonly title: string;
}

export type ChipSource =
  /** 요약 API로 걸렀다. */
  | 'presence'
  /** 요약을 받는 중이다. 칩 대신 "확인 중"을 보인다. */
  | 'loading'
  /** 요약을 못 받아 사전 전체를 보인다. */
  | 'dictionary';

export interface DeviceTypeChips {
  readonly source: ChipSource;
  readonly chips: readonly DeviceTypeChip[];
}

function labelFor(code: number, dictionary: Dictionary | undefined, fallback: { name?: string | null; display_name?: string | null } | null): string {
  if (code === 0) return OTHER_LABEL;
  const entry = dictionary?.entries.find((candidate) => Number(candidate.code) === code);
  if (entry !== undefined) return entryName(entry);
  const fromApi = fallback?.display_name ?? fallback?.name ?? null;
  return fromApi ?? `(삭제된 유형) ${code}`;
}

export interface ChipInput {
  readonly presence: DeviceTypePresenceResponse | null;
  readonly presenceLoading: boolean;
  /** 요약 요청이 실패했는가(오류 자체는 화면이 따로 보인다). */
  readonly presenceFailed: boolean;
  readonly dictionary: Dictionary | undefined;
  readonly counts: ScopeCounts | null;
  readonly selected: readonly number[];
}

export function deviceTypeChips(input: ChipInput): DeviceTypeChips {
  const { presence, dictionary, counts, selected } = input;
  const exact = (code: number): number | null => (counts === null ? null : (counts.byDeviceType.get(code) ?? 0));

  if (presence === null) {
    if (input.presenceLoading && !input.presenceFailed) {
      // 고른 칩은 받는 동안에도 남긴다(풀 수 있게).
      return { source: 'loading', chips: selected.map((code) => absentChip(code, dictionary)) };
    }
    // 요약을 못 쓴다: J9 이전처럼 사전 전체 + 정확한 건수.
    return {
      source: 'dictionary',
      chips: sortedEntries(dictionary).map((entry) => {
        const code = Number(entry.code);
        return {
          code,
          label: entryName(entry),
          count: exact(code),
          approximate: false,
          present: true,
          deviceCount: null,
          title: `${entry.label} (코드 ${code})`,
        };
      }),
    };
  }

  const chips: DeviceTypeChip[] = presence.items.map((item) => {
    const code = item.device_type;
    const precise = exact(code);
    const label = labelFor(code, dictionary, item);
    const devices = item.device_count ?? null;
    const countNote =
      precise === null
        ? `건수 ${item.event_count.toLocaleString('ko-KR')}는 ${presence.covered.from.slice(0, 10)}~${presence.covered.to.slice(0, 10)} 날짜 단위 요약 — 고른 기간보다 넓을 수 있다`
        : '건수는 지금 기간';
    return {
      code,
      label,
      count: precise ?? item.event_count,
      approximate: precise === null,
      present: true,
      deviceCount: devices,
      title: `${label} (코드 ${code})${devices === null ? '' : ` · 장비 ${devices.toLocaleString('ko-KR')}대`} · ${countNote}`,
    };
  });
  for (const code of selected) {
    if (!chips.some((chip) => chip.code === code)) chips.push(absentChip(code, dictionary));
  }
  return { source: 'presence', chips };
}

function absentChip(code: number, dictionary: Dictionary | undefined): DeviceTypeChip {
  const label = labelFor(code, dictionary, null);
  return {
    code,
    label,
    count: 0,
    approximate: false,
    present: false,
    deviceCount: null,
    title: `${label} (코드 ${code}) · 기간 안 로그 없음 — 눌러서 풀 수 있다`,
  };
}
