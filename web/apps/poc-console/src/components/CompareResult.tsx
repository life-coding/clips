/**
 * 비교 모드 결과 (`POST /api/v1/query/compare`). 검색·통계 화면이 함께 쓴다.
 *
 * 명세의 규칙을 그대로 지킨다 (data-query.yaml `CompareResponse`):
 * - 한쪽 엔진이 없거나 실패해도 200이다. 그 엔진의 `status`와 `problem`을 보여준다.
 * - **`results_match`가 `null`이면 "비교할 수 없다"다.** `false`(다르다)와 다르게 표시한다.
 * - 이 화면의 숫자는 체감 확인용이다. 판정의 주 근거는 bench(I)다 (J1 메모).
 */
import {
  NO_DATA,
  engineLabel,
  formatNumber,
  type CompareEngineResult,
  type CompareResponse,
} from '@web/api-client';
import { Card, DataTable, StatusBadge, useTableColumns, type StatusTone, type TableColumn } from '@web/design-system';

const STATUS_LABELS: Record<CompareEngineResult['status'], string> = {
  ok: '실행했다',
  unavailable: '엔진이 등록되지 않았다',
  error: '실행 중 실패했다',
  timeout: '시간 초과',
};

const STATUS_TONES: Record<CompareEngineResult['status'], StatusTone> = {
  ok: 'good',
  unavailable: 'neutral',
  error: 'critical',
  timeout: 'serious',
};

function matchBadge(response: CompareResponse) {
  if (response.results_match === null) {
    return (
      <StatusBadge
        tone="neutral"
        label="비교 불가"
        title="실행에 성공한 엔진이 2개 미만이거나 compare_mode가 none이다. '다르다'가 아니다."
      />
    );
  }
  return response.results_match ? (
    <StatusBadge tone="good" label="결과 일치" />
  ) : (
    <StatusBadge tone="critical" label="결과 불일치" title={response.mismatch_reason ?? undefined} />
  );
}

/** 엔진 비교 표의 열. 엔진은 둘셋뿐이라 열 거르기·묶기는 끈다(정렬·옮기기·너비·열 보이기만). */
const COMPARE_COLUMNS: readonly TableColumn[] = [
  { key: 'engine', label: '엔진' },
  { key: 'status', label: '상태' },
  { key: 'took_ms', label: '응답 시간(ms)', numeric: true, sortBy: 'took_ms_n' },
  { key: 'scanned_rows', label: '스캔 행', numeric: true, sortBy: 'scanned_rows_n' },
  { key: 'returned_rows', label: '반환 행', numeric: true, sortBy: 'returned_rows_n' },
  { key: 'from_rollup', label: '집계 원천' },
  { key: 'note', label: '비고' },
];

export function CompareResult({ response }: { readonly response: CompareResponse }) {
  const cols = useTableColumns('engine-compare', COMPARE_COLUMNS, { filterable: false });
  const fastest = response.engines
    .filter((entry) => entry.status === 'ok' && entry.took_ms != null)
    .sort((a, b) => (a.took_ms ?? 0) - (b.took_ms ?? 0))[0];

  return (
    <Card
      title="엔진 비교"
      hint={`비교 기준: ${response.compare_mode ?? 'rows'}. 응답 시간은 서버가 잰 값이고, 브라우저 왕복 시간은 들어 있지 않다.`}
      actions={matchBadge(response)}
    >
      {response.mismatch_reason != null && (
        <p className="ds-card__hint ds-text-critical">
          {response.mismatch_reason}
        </p>
      )}
      <DataTable
        label="엔진 비교"
        columns={cols.columns}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        onReorder={cols.onReorder}
        control={cols.control}
        rows={response.engines.map((entry) => ({
          key: entry.engine,
          values: {
            engine: `${engineLabel(entry.engine)}${entry === fastest ? ' (가장 빠름)' : ''}`,
            status: STATUS_LABELS[entry.status],
            // null은 "모른다"다. 0으로 보여주지 않는다.
            took_ms: entry.took_ms == null ? null : formatNumber(entry.took_ms),
            took_ms_n: entry.took_ms ?? null,
            scanned_rows: entry.scanned_rows == null ? null : formatNumber(entry.scanned_rows),
            scanned_rows_n: entry.scanned_rows ?? null,
            returned_rows: entry.returned_rows == null ? null : formatNumber(entry.returned_rows),
            returned_rows_n: entry.returned_rows ?? null,
            from_rollup:
              entry.from_rollup == null
                ? null
                : entry.from_rollup
                  ? '롤업'
                  : '원본 테이블',
            note: entry.problem?.detail ?? entry.problem?.title ?? null,
          },
          detail: entry.problem === null || entry.problem === undefined ? undefined : {
            type: entry.problem.type ?? NO_DATA,
            title: entry.problem.title,
            status: entry.problem.status,
            detail: entry.problem.detail ?? NO_DATA,
            request_id: entry.problem.request_id ?? NO_DATA,
          },
        }))}
        empty={<span>엔진 결과가 없다.</span>}
      />
      <div className="ds-row" style={{ marginTop: 'var(--space-2)', gap: 'var(--space-2)' }}>
        {response.engines.map((entry) => (
          <StatusBadge
            key={`badge-${entry.engine}`}
            tone={STATUS_TONES[entry.status]}
            label={`${engineLabel(entry.engine)}: ${STATUS_LABELS[entry.status]}`}
          />
        ))}
      </div>
      {response.request_id !== undefined && (
        <p className="ds-problem__meta">X-Request-Id: {response.request_id}</p>
      )}
    </Card>
  );
}
