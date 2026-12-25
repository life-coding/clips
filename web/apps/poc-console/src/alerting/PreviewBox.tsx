/**
 * "지난 7일이었다면 몇 번" 미리보기(AL-K3, alerting.md §4.7, AL-D26). 룰 패널 안에서 돈다 — 화면을 떠나지 않는다.
 *
 * - 누르면 작업을 만들고(`POST /api/v1/alert-rules/preview`) 0.5초마다 진행을 읽는다(`GET /api/v1/jobs/{id}`). 취소가 있다.
 * - 결과: 알림 횟수(억제 창 적용 뒤) · 근사 안내(고정 버킷이라 실제보다 조금 적을 수 있다) · **환산**(60초를 넘어 지난 24시간 × 7) ·
 *   날짜별 막대 · 가장 많이 걸린 묶음 키 5개 · 처음 몇 건.
 * - 결과를 받은 뒤 초안이 바뀌면 "조건이 바뀌었다"를 보인다(지난 결과를 지금 초안의 것으로 읽지 않게).
 * 묶음 키 값은 로그에서 온 글자(적대적 입력)다 — 글자로만 그린다.
 */
import { useEffect, useRef, useState } from 'react';
import { cancelJob, formatNumber, formatTimestamp, getJob, previewAlertRule, type AlertRulePreviewResult, type AlertRuleSpec, type Job } from '@web/api-client';
import { Button, ProblemView, StatusBadge, sanitizeCell } from '@web/design-system';
import { kindReasonsText, kindText } from './model.ts';

const POLL_MS = 500;

type State =
  | { readonly kind: 'idle' }
  | { readonly kind: 'running'; readonly job: Job | null }
  | { readonly kind: 'done'; readonly key: string; readonly result: AlertRulePreviewResult }
  | { readonly kind: 'cancelled' }
  | { readonly kind: 'error'; readonly error: unknown };

export interface PreviewBoxProps {
  /** 보낼 룰 초안. `null`이면 돌릴 수 없다(`blocked`가 이유). */
  readonly spec: AlertRuleSpec | null;
  readonly blocked: string | null;
  /** 결과가 나오면 알린다(패널이 종류 표시를 server 판정으로 바꾼다). */
  readonly onResult?: (result: AlertRulePreviewResult | null) => void;
}

function groupText(values: readonly { readonly field: string; readonly value: string }[]): string {
  if (values.length === 0) return '(묶음 키 없음)';
  return values.map((value) => `${value.field}=${value.value}`).join(' · ');
}

export function PreviewBox({ spec, blocked, onResult }: PreviewBoxProps) {
  const [state, setState] = useState<State>({ kind: 'idle' });
  const jobId = useRef<string | null>(null);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const key = JSON.stringify(spec);
  const notify = useRef(onResult);
  notify.current = onResult;

  useEffect(
    () => () => {
      if (timer.current !== null) clearTimeout(timer.current);
      // 패널을 닫으면 돌던 작업을 끊는다 — 동시에 1개뿐인 작업 자리를 비운다(§4.7 "부하").
      if (jobId.current !== null) void cancelJob(jobId.current).catch(() => undefined);
    },
    [],
  );

  const poll = (id: string, sentKey: string): void => {
    timer.current = setTimeout(() => {
      getJob(id).then(
        (job) => {
          if (jobId.current !== id) return;
          if (job.state === 'succeeded' || job.state === 'partially_succeeded') {
            jobId.current = null;
            const result = job.result as unknown as AlertRulePreviewResult;
            setState({ kind: 'done', key: sentKey, result });
            notify.current?.(result);
          } else if (job.state === 'failed') {
            jobId.current = null;
            setState({ kind: 'error', error: new Error(job.error?.message ?? '미리보기가 실패했다') });
          } else if (job.state === 'cancelled') {
            jobId.current = null;
            setState({ kind: 'cancelled' });
          } else {
            setState({ kind: 'running', job });
            poll(id, sentKey);
          }
        },
        (error: unknown) => {
          jobId.current = null;
          setState({ kind: 'error', error });
        },
      );
    }, POLL_MS);
  };

  const start = (): void => {
    if (spec === null) return;
    const sentKey = key;
    setState({ kind: 'running', job: null });
    notify.current?.(null);
    previewAlertRule({ rule: spec, days: 7 }).then(
      (job) => {
        jobId.current = job.id;
        setState({ kind: 'running', job });
        poll(job.id, sentKey);
      },
      (error: unknown) => setState({ kind: 'error', error }),
    );
  };

  const cancel = (): void => {
    const id = jobId.current;
    if (timer.current !== null) clearTimeout(timer.current);
    jobId.current = null;
    setState({ kind: 'cancelled' });
    if (id !== null) void cancelJob(id).catch(() => undefined);
  };

  const running = state.kind === 'running';
  const progress = state.kind === 'running' ? (state.job?.progress ?? null) : null;
  const percent = progress?.total == null || progress.total === 0 ? null : Math.round((progress.done / progress.total) * 100);
  const stale = state.kind === 'done' && state.key !== key;

  return (
    <section className="als-preview" aria-label="지난 7일 미리보기">
      <div className="als-preview__head">
        <strong>지난 7일이었다면</strong>
        <span className="ds-text-muted">저장하기 전에 과거 로그로 시험 삼아 센다. 많으면 임계를 고쳐 다시 돌린다.</span>
        <span className="als-spacer" />
        {running ? (
          <Button variant="secondary" onClick={cancel}>
            취소
          </Button>
        ) : (
          <Button variant="secondary" icon="refresh-cw" disabled={spec === null} title={blocked ?? undefined} onClick={start}>
            {state.kind === 'done' ? '다시 돌리기' : '7일 미리보기'}
          </Button>
        )}
      </div>
      {spec === null && blocked !== null && state.kind === 'idle' && <p className="fw-hint">{blocked}</p>}
      {running && (
        <div className="als-progress" role="status" aria-live="polite">
          <span className="als-progress__bar" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent ?? undefined} aria-label="미리보기 진행">
            <span style={{ width: `${percent ?? 5}%` }} />
          </span>
          <span className="ds-text-muted">
            세는 중{percent === null ? '' : ` · ${percent}%`} — 60초를 넘으면 지난 24시간으로 세어 7일로 환산한다
          </span>
        </div>
      )}
      {state.kind === 'cancelled' && <p className="fw-hint">취소했다.</p>}
      {state.kind === 'error' && <ProblemView error={state.error} />}
      {state.kind === 'done' && <PreviewResultView result={state.result} stale={stale} />}
    </section>
  );
}

function PreviewResultView({ result, stale }: { readonly result: AlertRulePreviewResult; readonly stale: boolean }) {
  const max = Math.max(1, ...result.per_day.map((day) => day.notifications));
  return (
    <div className={stale ? 'als-result als-result--stale' : 'als-result'}>
      {stale && (
        <p className="acc-banner acc-banner--warn" role="status">
          조건이 바뀌었다 — 아래는 바뀌기 전 초안의 결과다. 다시 돌린다.
        </p>
      )}
      <p className="als-result__total" role="status">
        <strong>{formatNumber(result.notifications_total)}번</strong> 알렸을 것
        {result.firings_total != null && result.firings_total !== result.notifications_total && (
          <span className="ds-text-muted"> · 임계를 넘은 구간 {formatNumber(result.firings_total)}번 → 억제 창으로 묶음</span>
        )}
        {result.extrapolated && <StatusBadge tone="warning" label="환산" title="60초 상한을 넘어 지난 24시간 결과에 7을 곱했다(AL-D26)" />}
      </p>
      <p className="fw-hint">
        {result.extrapolated ? `지난 24시간(${formatTimestamp(result.evaluated_range.from)} ~)을 세어 7일로 환산한 값이다. ` : ''}
        {result.approximate ? '고정 구간으로 센 근사다 — 실제(미끄럼 창)는 이보다 조금 많을 수 있다.' : ''} 저장하면 {kindText(result.kind, null)}
        {result.kind === 'periodic' && (result.kind_reasons ?? []).length > 0 ? ` — ${kindReasonsText(result.kind_reasons ?? [])}` : ''}.
      </p>
      <div className="als-days" role="img" aria-label={`날짜별 알림 수: ${result.per_day.map((day) => `${day.date.slice(5)} ${day.notifications}`).join(', ')}`}>
        {result.per_day.map((day) => (
          <span key={day.date} className="als-days__col" title={`${day.date} · ${day.notifications}번`}>
            <span className="als-days__value">{day.notifications}</span>
            <span className="als-days__bar" style={{ height: `${Math.round((day.notifications / max) * 100)}%` }} />
            <span className="als-days__date">{day.date.slice(5)}</span>
          </span>
        ))}
      </div>
      {result.top_keys.length > 0 && (
        <div className="als-result__list">
          <h4 className="ds-section-title">가장 많이 걸린 묶음 키</h4>
          <ol>
            {result.top_keys.map((entry) => (
              <li key={groupText(entry.group_values)}>
                <span className="als-mono">{sanitizeCell(groupText(entry.group_values))}</span>
                <span className="ds-text-muted">{formatNumber(entry.notifications)}번</span>
              </li>
            ))}
          </ol>
        </div>
      )}
      {result.examples.length > 0 && (
        <div className="als-result__list">
          <h4 className="ds-section-title">처음 몇 건</h4>
          <ul>
            {result.examples.map((example) => (
              <li key={`${example.at}-${groupText(example.group_values)}`}>
                <span>{formatTimestamp(example.at)}</span>
                <span className="als-mono">{sanitizeCell(groupText(example.group_values))}</span>
                <span className="ds-text-muted">{formatNumber(example.count)}건</span>
              </li>
            ))}
          </ul>
        </div>
      )}
      {result.notifications_total === 0 && <p className="ds-text-muted">{result.extrapolated ? '지난 24시간' : '지난 7일'}에는 한 번도 걸리지 않았다 — 조건이 너무 좁거나 임계가 높을 수 있다.</p>}
    </div>
  );
}
