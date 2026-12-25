/**
 * 질의 실행 정보 — **결과 위에 항상 표시한다** (J1 화면 2·3 "측정 표시").
 *
 * 응답 시간·스캔 행 수·반환 행 수·사용한 엔진은 저장소 비교의 근거다 (data-query.yaml
 * §측정값을 응답에 담는다). `scanned_rows`가 `null`이면 **엔진이 그 값을 모른다**는 뜻이고
 * 0이 아니다 — 그래서 "데이터 없음"으로 적는다.
 *
 * 콘솔에서 잰 숫자(브라우저 왕복 시간)는 여기 넣지 않는다. 판정의 주 근거는 bench(I)다 (J1 메모).
 */
import {
  NO_DATA,
  engineLabel,
  formatNumber,
  freshnessText,
  type SearchMeta,
  type StatsMeta,
} from '@web/api-client';
import { StatusBadge } from './primitives.tsx';

export interface QueryMetaBarProps {
  readonly meta: SearchMeta | StatsMeta;
  /** 통계 화면은 롤업 사용 여부도 보여준다. */
  readonly showRollup?: boolean;
  /**
   * `store_took_ms`(저장소 안에서 잰 시간)도 보여준다. `took_ms`와 나란히 두어야 네트워크를 뺀 값과
   * 비교할 수 있다(data-query.yaml `ExecutionMetaBase.store_took_ms`).
   */
  readonly showStoreTime?: boolean;
}

function rollupText(meta: SearchMeta | StatsMeta): string {
  const stats = meta as StatsMeta;
  if (stats.from_rollup === undefined || stats.from_rollup === null) {
    // 롤업 개념이 없는 엔진(Lucene)은 null이다. "원본을 썼다"가 아니다.
    return '알 수 없음';
  }
  if (!stats.from_rollup) return '원본 테이블';
  return stats.rollup_interval == null ? '롤업' : `롤업 ${stats.rollup_interval}`;
}

export function QueryMetaBar({ meta, showRollup = false, showStoreTime = false }: QueryMetaBarProps) {
  return (
    <div className="ds-row ds-meta">
      <StatusBadge
        tone="good"
        label={`엔진 ${engineLabel(meta.engine)}`}
        title={
          meta.engine_default_used === true
            ? '요청에 engine이 없어서 서버가 기본 엔진을 골랐다'
            : '화면이 고른 엔진'
        }
      />
      {meta.engine_default_used === true && (
        <span className="ds-meta__label">서버 기본 엔진</span>
      )}
      <Metric label="응답 시간" value={`${formatNumber(meta.took_ms)} ms`} hint="서버 측정값" />
      {showStoreTime && (
        <Metric
          label="저장소 시간"
          value={meta.store_took_ms == null ? NO_DATA : `${formatNumber(meta.store_took_ms)} ms`}
          hint={
            meta.store_took_ms == null
              ? '엔진이 저장소 안의 실행 시간을 주지 않았다 (0이 아니다)'
              : '저장소 프로세스 안에서 잰 시간. server ↔ 저장소 왕복을 뺀 값이다'
          }
        />
      )}
      <Metric
        label="스캔 행"
        value={meta.scanned_rows == null ? NO_DATA : formatNumber(meta.scanned_rows)}
        hint={meta.scanned_rows == null ? '엔진이 이 값을 모른다 (0이 아니다)' : undefined}
      />
      <Metric label="반환 행" value={formatNumber(meta.returned_rows)} />
      {showRollup && <Metric label="집계 원천" value={rollupText(meta)} />}
      {showRollup && <Freshness meta={meta} />}
      {meta.truncated && (
        <StatusBadge tone="warning" label="결과가 잘렸다" title="실행 계층의 상한에 걸렸다" />
      )}
      {meta.limit_applied != null && (
        <Metric label="적용 limit" value={formatNumber(meta.limit_applied)} />
      )}
      {(meta.warnings ?? []).map((warning) => (
        <StatusBadge key={warning} tone="warning" label={warning} />
      ))}
    </div>
  );
}

/** 자료 기준 시각(H39) — 서버가 모르면 그리지 않는다. 그 뒤에 발생한 로그는 숫자에 없다. */
function Freshness({ meta }: { readonly meta: SearchMeta | StatsMeta }) {
  const text = freshnessText(meta as StatsMeta, Date.now());
  if (text === null) return null;
  return <Metric label="신선도" value={text} hint="이 시각 뒤에 발생한 로그는 아직 저장되지 않아 숫자에 없다" />;
}

function Metric({
  label,
  value,
  hint,
}: {
  readonly label: string;
  readonly value: string;
  readonly hint?: string;
}) {
  return (
    <span title={hint}>
      <span className="ds-meta__label">{label} </span>
      <strong className="ds-meta__value">{value}</strong>
    </span>
  );
}
