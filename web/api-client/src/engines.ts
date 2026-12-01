/**
 * 엔진 이름 — **미결정 O1의 하드코딩 자리. 여기 한 곳만 있다.**
 *
 * `spec/openapi/README.md` §미결정 **O1**: v0에는 엔진 목록 조회 엔드포인트
 * (`GET /api/v1/query/engines`)가 없고 `EngineName`은 열거로 닫혀 있지 않다.
 * 그래서 콘솔은 PoC의 두 이름을 **안다고 가정한다.**
 *
 * O1이 정해지면(엔진 목록 또는 capability 조회가 생기면) 이 파일만 고친다.
 * 화면과 클라이언트의 다른 곳에 엔진 이름 문자열을 적지 않는다.
 */
import type { components } from './generated/data-query.js';

export type EngineName = components['schemas']['EngineName'];

/** 미결정 O1 동안 콘솔이 안다고 가정하는 엔진 이름. */
export const KNOWN_ENGINES = ['clickhouse', 'lucene'] as const satisfies readonly EngineName[];

export type KnownEngine = (typeof KNOWN_ENGINES)[number];

/** 사람이 읽는 이름. 명세에 라벨이 없으므로 화면 표기만 여기서 정한다. */
export const ENGINE_LABELS: Record<KnownEngine, string> = {
  clickhouse: 'ClickHouse',
  lucene: 'Lucene',
};

export function engineLabel(engine: string): string {
  return (ENGINE_LABELS as Record<string, string | undefined>)[engine] ?? engine;
}

/** 화면의 엔진 선택 값. `compare`는 `POST /api/v1/query/compare`를 쓴다. */
export type EngineSelection = KnownEngine | 'compare';

export const ENGINE_SELECTIONS: readonly EngineSelection[] = [...KNOWN_ENGINES, 'compare'];

export function engineSelectionLabel(selection: EngineSelection): string {
  return selection === 'compare' ? '양쪽 비교' : engineLabel(selection);
}
