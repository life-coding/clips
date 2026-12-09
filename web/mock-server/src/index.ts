/**
 * 목 서버 실행 진입점.
 *
 * ```
 * pnpm --filter @web/mock-server start            # 기본 포트 8787
 * MOCK_PORT=9000 pnpm --filter @web/mock-server start
 * MOCK_DOWN=store-clickhouse,journal pnpm ... start   # 수집 실패 상황 재현
 * MOCK_INGEST_INSTANCES=go,java MOCK_DOWN=ingest/java pnpm ... start   # ingest 둘(S4)
 * MOCK_CONTENT_UNAVAILABLE=store.category.metrics pnpm ... start   # 카운터 저장 전(F11 전) 콘텐츠 화면
 * ```
 *
 * 실행 방법과 시나리오는 web/README.md에도 적혀 있다.
 */
import type { OpsMetricsComponents } from '@web/api-client';
import { startMockServer } from './server.ts';
import type { MockScenario } from './state.ts';

type CollectStatus = OpsMetricsComponents['schemas']['CollectStatus'];

const DEFAULT_PORT = 8787;
const DEFAULT_HOST = '127.0.0.1';

const COLLECT_STATUSES: readonly CollectStatus[] = [
  'ok',
  'stale',
  'unreachable',
  'error',
  'not_configured',
];

/**
 * `MOCK_DOWN`을 수집 상태 덮어쓰기로 바꾼다.
 *
 * 형식: `<프로세스>[:<상태>]`를 쉼표로 이은 것. 상태를 생략하면 `unreachable`이다.
 * 예: `MOCK_DOWN=journal,store-clickhouse:stale`
 */
function readScenario(raw: string | undefined): MockScenario {
  if (raw === undefined || raw.trim().length === 0) {
    return { processStatusOverrides: {} };
  }
  const overrides: Record<string, CollectStatus> = {};
  for (const entry of raw.split(',')) {
    const [process, statusText] = entry.trim().split(':');
    if (process === undefined || process.length === 0) continue;
    const status = COLLECT_STATUSES.find((candidate) => candidate === statusText);
    if (statusText !== undefined && status === undefined) {
      throw new Error(
        `MOCK_DOWN의 상태가 명세에 없다: ${statusText} (쓸 수 있는 값: ${COLLECT_STATUSES.join(', ')})`,
      );
    }
    overrides[process] = status ?? 'unreachable';
  }
  return { processStatusOverrides: overrides };
}

function readPort(raw: string | undefined): number {
  if (raw === undefined) return DEFAULT_PORT;
  const port = Number(raw);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error(`MOCK_PORT가 포트 번호가 아니다: ${raw}`);
  }
  return port;
}

/**
 * `MOCK_INGEST_INSTANCES`를 ingest instance 목록으로 바꾼다 (S4 언어 스파이크 재현).
 * 예: `MOCK_INGEST_INSTANCES=go,java`. 비우면 ingest 하나(instance 생략).
 */
function readIngestInstances(raw: string | undefined): readonly string[] {
  if (raw === undefined) return [];
  const names = raw.split(',').map((name) => name.trim()).filter((name) => name.length > 0);
  for (const name of names) {
    if (!/^[a-z][a-z0-9-]{0,63}$/.test(name)) {
      throw new Error(`MOCK_INGEST_INSTANCES의 이름이 올바르지 않다: ${name.slice(0, 64)}`);
    }
  }
  return [...new Set(names)];
}

/**
 * `MOCK_CONTENT_UNAVAILABLE`을 못 하는 콘텐츠 기능 목록으로 바꾼다(spec/content/README.md §4.5). 예:
 * `store.category.metrics`(카운터 저장 전), `ir.metric.min,ir.metric.max`(S7 지표를 엔진이 못 할 때).
 */
function readContentUnavailable(raw: string | undefined): readonly string[] {
  const names = (raw ?? '').split(',').map((name) => name.trim()).filter((name) => name.length > 0);
  for (const name of names) {
    if (!/^[a-z][a-z0-9_]*(\.[a-z0-9_]+)+$/.test(name)) {
      throw new Error(`MOCK_CONTENT_UNAVAILABLE의 값이 기능 이름이 아니다: ${name.slice(0, 64)}`);
    }
  }
  return names;
}

const scenario = {
  ...readScenario(process.env['MOCK_DOWN']),
  ingestInstances: readIngestInstances(process.env['MOCK_INGEST_INSTANCES']),
  contentUnavailable: readContentUnavailable(process.env['MOCK_CONTENT_UNAVAILABLE']),
};
const running = await startMockServer({
  port: readPort(process.env['MOCK_PORT']),
  host: process.env['MOCK_HOST'] ?? DEFAULT_HOST,
  scenario,
});

const overridden = Object.entries(scenario.processStatusOverrides);
console.log(`[mock] http://${process.env['MOCK_HOST'] ?? DEFAULT_HOST}:${running.port}`);
console.log('[mock] 구현: spec/openapi/data-query.yaml, ops-metrics.yaml, log-onboarding.yaml, device-registry.yaml, ingest-config.yaml (콘솔이 쓰는 경로)');
if (overridden.length > 0) {
  console.log(
    `[mock] 수집 상태 덮어쓰기: ${overridden.map(([k, v]) => `${k}=${v}`).join(', ')}`,
  );
}

// 터미널에서 Ctrl+C로 멈출 때 열린 SSE 연결까지 닫는다.
for (const signal of ['SIGINT', 'SIGTERM'] as const) {
  process.on(signal, () => {
    void running.close().then(
      () => process.exit(0),
      (error: unknown) => {
        console.error('[mock] 종료 중 오류:', error);
        process.exit(1);
      },
    );
  });
}
