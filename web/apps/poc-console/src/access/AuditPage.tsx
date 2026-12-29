/**
 * System › 감사 기록 (`/system/access/audit`, J34, access-forwarding.md ⑤ §1.5). 세 계정 종류 모두 본다.
 *
 * 거르기 줄(기간 · 분류 칩 7개와 건수 · 사람 · 결과) + 표 + 옆 패널 전후(바뀐 칸 ●, 가린 칸은 이름만). 위 오른편에 무결성 검사·CSV.
 * 분류는 동작 목록(`actions`)으로 바꿔 server에 보낸다(audit.yaml). CSV·무결성 검사는 작업이라 끝날 때까지 상태를 읽는다(jobs.yaml).
 * CSV는 일반 관리자 이상이다(`export`) — 읽기 관리자에게는 단추 대신 한 줄. 막는 것은 server다.
 *
 * 감사 칸(대상 이름 등)에는 적대적 입력에서 온 글자가 있다 — 표·패널 모두 글자로만 그린다.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  auditExportDownloadUrl,
  createAuditExport,
  createAuditVerification,
  formatNumber,
  formatTimestamp,
  getJob,
  listAuditEvents,
  type AuditEvent,
  type AuditOutcome,
  type AuditVerificationResult,
  type Job,
} from '@web/api-client';
import { Button, Card, DataTable, EmptyState, Flyout, Page, ProblemView, StatusBadge, useTableColumns, type StatusTone, type TableColumn, type TableRow } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { DetailList, ListPanelHost } from '../pages/ListPanel.tsx';
import { useAuth } from './AuthGate.tsx';
import { AUDIT_CATEGORIES, OUTCOME_LABELS, auditActions, auditCategoryOf, auditDiff, has, lastHours } from './model.ts';

const PERIODS = [
  { id: '24h', label: '최근 24시간', hours: 24 },
  { id: '7d', label: '최근 7일', hours: 24 * 7 },
  { id: '30d', label: '최근 30일', hours: 24 * 30 },
] as const;
type PeriodId = (typeof PERIODS)[number]['id'];

const OUTCOME_TONES: Readonly<Record<AuditOutcome, StatusTone>> = { success: 'good', failure: 'critical', denied: 'warning' };
const JOB_POLL_MS = 700;
const LIST_LIMIT = 1000;

const COLUMNS: readonly TableColumn[] = [
  { key: 'at', label: '언제' },
  { key: 'category', label: '분류' },
  { key: 'action', label: '동작' },
  { key: 'target', label: '대상' },
  { key: 'actor', label: '누가' },
  { key: 'outcome', label: '결과', render: (value, row) => <StatusBadge tone={OUTCOME_TONES[row.values.outcome_code as AuditOutcome]} label={String(value)} /> },
  { key: 'seq', label: 'seq', numeric: true },
];

/** 작업이 끝날 때까지 읽는다. 끝나면 마지막 상태를 준다. 화면을 떠나면(`signal`) 그만 읽는다. */
async function waitJob(job: Job, signal: AbortSignal): Promise<Job> {
  let current = job;
  while (current.state === 'pending' || current.state === 'running') {
    await new Promise((resolve) => setTimeout(resolve, JOB_POLL_MS));
    if (signal.aborted) return current;
    current = await getJob(current.id, { signal });
  }
  return current;
}

export function AuditPage() {
  const auth = useAuth();
  const canExport = auth === null || has(auth.session, 'export');
  const [period, setPeriod] = useState<PeriodId>('24h');
  const [categories, setCategories] = useState<ReadonlySet<string>>(new Set());
  const [outcome, setOutcome] = useState<AuditOutcome | ''>('');
  const [actor, setActor] = useState('');
  const [selected, setSelected] = useState<string | null>(null);
  // 기간은 화면을 열 때·기간을 바꿀 때 잡는다(목록이 다시 읽혀도 끝 시각이 흔들리지 않게).
  const [range, setRange] = useState(() => lastHours(Date.now(), 24));
  // 감사 기록은 server가 쪽을 나눠 준다(앞 1000건, `has_more`) — 받은 것만 거르면 틀린 답이라 열 거르기는 끈다. 거르기는 위 거르기 줄이 server에 묻는다.
  const cols = useTableColumns('access-audit', COLUMNS, { filterable: false });

  const base = useRequest(useCallback((signal: AbortSignal, from: string, to: string, out: string, who: string) => listAuditEvents({ from, to, ...(out === '' ? {} : { outcome: out as AuditOutcome }), ...(who === '' ? {} : { actor_id: who }), limit: LIST_LIMIT }, { signal }), []));
  const filtered = useRequest(
    useCallback(
      (signal: AbortSignal, from: string, to: string, out: string, who: string, actions: readonly string[]) =>
        listAuditEvents({ from, to, actions: [...actions], ...(out === '' ? {} : { outcome: out as AuditOutcome }), ...(who === '' ? {} : { actor_id: who }), limit: LIST_LIMIT }, { signal }),
      [],
    ),
  );
  const { run: runBase } = base;
  const { run: runFiltered, reset: resetFiltered } = filtered;
  const actions = useMemo(() => auditActions(categories), [categories]);

  useEffect(() => {
    void runBase(range.from, range.to, outcome, actor);
  }, [runBase, range, outcome, actor]);
  useEffect(() => {
    if (actions.length === 0) resetFiltered();
    else void runFiltered(range.from, range.to, outcome, actor, actions);
  }, [runFiltered, resetFiltered, range, outcome, actor, actions]);

  const all = base.data?.events ?? [];
  const events = actions.length === 0 ? all : (filtered.data?.events ?? []);
  const counts = new Map<string, number>();
  for (const event of all) {
    const category = auditCategoryOf(event.action);
    if (category !== null) counts.set(category.id, (counts.get(category.id) ?? 0) + 1);
  }
  const actors = [...new Set(all.map((event) => event.actor.id))].sort();
  const meId = auth?.session.user.id ?? null;
  const actorName = (id: string): string => (id === meId ? `${id} (나)` : id);
  const rows: readonly TableRow[] = events.map((event) => ({
    key: event.id,
    values: {
      at: formatTimestamp(event.occurred_at),
      category: auditCategoryOf(event.action)?.label ?? '기타',
      action: event.action,
      target: event.target?.name ?? event.target?.resource_id ?? null,
      actor: actorName(event.actor.id),
      outcome: OUTCOME_LABELS[event.outcome],
      outcome_code: event.outcome,
      seq: event.seq ?? null,
    },
  }));
  const byId = new Map(events.map((event) => [event.id, event]));
  const current = selected === null ? null : (byId.get(selected) ?? null);
  const filtering = categories.size > 0 || outcome !== '' || actor !== '';
  const loadError = base.error ?? filtered.error;
  const truncated = (actions.length === 0 ? base.data?.page.has_more : filtered.data?.page.has_more) === true;

  return (
    <ListPanelHost open={current !== null}>
      <Page status={loadError === null ? undefined : <ProblemView error={loadError} />}>
        <div className="ds-g12">
          <Card
            list
            span={12}
            title="감사 기록"
            meta={`${formatNumber(events.length)}건${truncated ? ` (앞 ${formatNumber(LIST_LIMIT)}건)` : ''}`}
            hint="설정을 바꾼 일(수신·장비·전송·알람 룰·알림 채널·계정·시스템 설정)이 전후와 함께 남는다. 로그인 성공·실패와 원본 내보내기 요청도 남는다. 검색·원본 조회는 MVP에서 남기지 않는다."
            actions={<AuditTools period={period} range={range} actions={actions} outcome={outcome} actor={actor} canExport={canExport} />}
          >
            <div className="acc-filters" role="group" aria-label="거르기">
              <select
                className="ds-select"
                aria-label="기간"
                value={period}
                onChange={(event) => {
                  const next = PERIODS.find((candidate) => candidate.id === event.target.value) ?? PERIODS[0];
                  setPeriod(next.id);
                  setRange(lastHours(Date.now(), next.hours));
                }}
              >
                {PERIODS.map((candidate) => (
                  <option key={candidate.id} value={candidate.id}>
                    {candidate.label}
                  </option>
                ))}
              </select>
              {AUDIT_CATEGORIES.map((category) => (
                <button
                  key={category.id}
                  type="button"
                  className="acc-chip"
                  aria-pressed={categories.has(category.id)}
                  onClick={() =>
                    setCategories((currentSet) => {
                      const next = new Set(currentSet);
                      if (next.has(category.id)) next.delete(category.id);
                      else next.add(category.id);
                      return next;
                    })
                  }
                >
                  {category.label} <span className="acc-chip__count">{formatNumber(counts.get(category.id) ?? 0)}</span>
                </button>
              ))}
              <select className="ds-select" aria-label="사람" value={actor} onChange={(event) => setActor(event.target.value)}>
                <option value="">사람 전체</option>
                {actors.map((id) => (
                  <option key={id} value={id}>
                    {actorName(id)}
                  </option>
                ))}
              </select>
              <select className="ds-select" aria-label="결과" value={outcome} onChange={(event) => setOutcome(event.target.value as AuditOutcome | '')}>
                <option value="">결과 전체</option>
                <option value="success">성공</option>
                <option value="failure">실패</option>
                <option value="denied">거부</option>
              </select>
              {filtering && (
                <Button
                  variant="empty"
                  onClick={() => {
                    setCategories(new Set());
                    setOutcome('');
                    setActor('');
                  }}
                >
                  거르기 풀기
                </Button>
              )}
            </div>
            <DataTable
              label="감사 기록"
              columns={cols.columns}
              rows={rows}
              sort={cols.sort}
              onSortChange={cols.onSortChange}
              onReorder={cols.onReorder}
        control={cols.control}
              selectedKey={selected}
              onRowSelect={(row) => setSelected(row.key)}
              pageSize={50}
              empty={
                base.pending || filtered.pending ? (
                  '읽는 중…'
                ) : (
                  <EmptyState title="이 조건에 맞는 기록이 없다" detail="검색·원본 조회는 MVP에서 남기지 않는다." icon="file-text">
                    {filtering && (
                      <Button
                        variant="secondary"
                        onClick={() => {
                          setCategories(new Set());
                          setOutcome('');
                          setActor('');
                        }}
                      >
                        거르기 풀기
                      </Button>
                    )}
                  </EmptyState>
                )
              }
            />
          </Card>
        </div>
      </Page>
      {current !== null && <AuditPanel event={current} onClose={() => setSelected(null)} />}
    </ListPanelHost>
  );
}

/** 위 오른편 도구: 무결성 검사·CSV. 둘 다 작업이라 상태 한 줄을 곁에 둔다. */
function AuditTools({
  period,
  range,
  actions,
  outcome,
  actor,
  canExport,
}: {
  readonly period: PeriodId;
  readonly range: { readonly from: string; readonly to: string };
  readonly actions: readonly string[];
  readonly outcome: AuditOutcome | '';
  readonly actor: string;
  readonly canExport: boolean;
}) {
  const [verify, setVerify] = useState<{ readonly state: 'running' } | { readonly state: 'done'; readonly result: AuditVerificationResult } | { readonly state: 'error'; readonly error: unknown } | null>(null);
  const [csv, setCsv] = useState<{ readonly state: 'running' } | { readonly state: 'ready'; readonly job: Job } | { readonly state: 'error'; readonly error: unknown } | null>(null);
  // 화면을 떠나면 진행 중인 작업 읽기를 그만둔다. effect 안에서 만든다 — 개발 모드(StrictMode)는 정리를 한 번 미리 돌리므로
  // 처음 렌더에 만든 컨트롤러를 정리에서 끊으면 그 뒤 요청이 모두 끊긴 채로 나간다.
  const controller = useRef<AbortController>(new AbortController());
  useEffect(() => {
    const current = new AbortController();
    controller.current = current;
    return () => current.abort();
  }, []);
  // 거르기를 바꾸면 만든 CSV는 그 거르기의 것이 아니다.
  useEffect(() => setCsv(null), [period, actions, outcome, actor]);

  const runVerify = (): void => {
    setVerify({ state: 'running' });
    const signal = controller.current.signal;
    createAuditVerification({ from: range.from, to: range.to }, { signal })
      .then((job) => waitJob(job, signal))
      .then(
        (job) => {
          if (job.result == null) setVerify({ state: 'error', error: new Error(job.error?.message ?? '검사가 끝나지 않았다') });
          else setVerify({ state: 'done', result: job.result as unknown as AuditVerificationResult });
        },
        (error: unknown) => setVerify({ state: 'error', error }),
      );
  };
  const runCsv = (): void => {
    setCsv({ state: 'running' });
    const signal = controller.current.signal;
    createAuditExport({ from: range.from, to: range.to, ...(actions.length === 0 ? {} : { actions: [...actions] }), ...(outcome === '' ? {} : { outcome }), ...(actor === '' ? {} : { actor_id: actor }) }, globalThis.crypto.randomUUID(), { signal })
      .then((job) => waitJob(job, signal))
      .then(
        (job) => setCsv(job.state === 'succeeded' || job.state === 'partially_succeeded' ? { state: 'ready', job } : { state: 'error', error: new Error(job.error?.message ?? 'CSV를 만들지 못했다') }),
        (error: unknown) => setCsv({ state: 'error', error }),
      );
  };

  return (
    <span className="lp-actions">
      {verify?.state === 'running' && <span className="ds-text-muted">검사하는 중…</span>}
      {verify?.state === 'done' && <VerifyResult result={verify.result} />}
      {verify?.state === 'error' && <span className="ds-text-critical">검사하지 못했다</span>}
      <Button variant="secondary" icon="shield" disabled={verify?.state === 'running'} onClick={runVerify} title="이 기간 기록의 해시 체인을 다시 계산한다">
        무결성 검사
      </Button>
      {canExport ? (
        <>
          {csv?.state === 'running' && <span className="ds-text-muted">CSV 만드는 중…</span>}
          {csv?.state === 'error' && <span className="ds-text-critical">CSV를 만들지 못했다</span>}
          {csv?.state === 'ready' ? (
            <a className="ds-button" href={auditExportDownloadUrl(csv.job.id)} download>
              준비됨 · 받기
            </a>
          ) : (
            <Button variant="secondary" disabled={csv?.state === 'running'} onClick={runCsv} title="지금 거르기 그대로 CSV(최대 100만 건)">
              CSV 받기
            </Button>
          )}
        </>
      ) : (
        <span className="acc-readonly">CSV는 일반 관리자 이상</span>
      )}
    </span>
  );
}

function VerifyResult({ result }: { readonly result: AuditVerificationResult }) {
  const range = result.first_seq == null ? '기록 없음' : `seq ${formatNumber(result.first_seq)}~${formatNumber(result.last_seq ?? result.first_seq)}`;
  if (result.status === 'intact') {
    return (
      <span className="ds-text-muted" role="status">
        <StatusBadge tone="good" label="정상" /> {range} · {formatNumber(result.checked_events)}건 · 끊긴 곳·빠진 순번 없음
      </span>
    );
  }
  const missing = result.missing_seqs ?? [];
  return (
    <span role="alert">
      <StatusBadge tone="critical" label="끊김" /> {result.first_mismatch_seq == null ? '' : `seq ${formatNumber(result.first_mismatch_seq)} 해시 불일치 · `}빠진 순번 {formatNumber(missing.length)}건
      {missing.length > 0 && ` (${missing.slice(0, 5).map((seq) => formatNumber(seq)).join(', ')}${missing.length > 5 ? ' …' : ''})`} · 보관 기간 삭제는 끊김으로 세지 않는다
    </span>
  );
}

function AuditPanel({ event, onClose }: { readonly event: AuditEvent; readonly onClose: () => void }) {
  const diff = auditDiff(event.change);
  return (
    <Flyout
      title={event.target?.name ?? event.action}
      label={`감사 기록: ${event.action}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={OUTCOME_TONES[event.outcome]} label={OUTCOME_LABELS[event.outcome]} />
          <span className="ds-text-muted">{auditCategoryOf(event.action)?.label ?? '기타'}</span>
          <span className="acc-mono">{event.action}</span>
        </span>
      }
    >
      {event.reason != null && (
        <p className={`acc-banner ${event.outcome === 'success' ? '' : 'acc-banner--bad'}`}>{event.reason}</p>
      )}
      <div className="lp-section">
        <h3 className="ds-section-title">변경 전후</h3>
        {diff.length === 0 ? (
          <p className="ds-text-muted">전후 값이 없다{event.outcome === 'success' ? '' : ' — 바뀌지 않았다'}.</p>
        ) : (
          <table className="acc-diff">
            <thead>
              <tr>
                <th>칸</th>
                <th>전</th>
                <th>후</th>
              </tr>
            </thead>
            <tbody>
              {diff.map((row) => (
                <tr key={row.key} className={row.changed ? 'acc-diff__changed' : undefined}>
                  <td>{row.key}</td>
                  {row.masked ? (
                    <td colSpan={2} className="acc-diff__masked">
                      가림 — 값은 남기지 않는다
                    </td>
                  ) : (
                    <>
                      <td>{row.before ?? <span className="ds-nodata">—</span>}</td>
                      <td>{row.after ?? <span className="ds-nodata">—</span>}</td>
                    </>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">언제 · 누가</h3>
        <DetailList
          items={[
            { label: '언제', value: formatTimestamp(event.occurred_at) },
            { label: '누가', value: `${event.actor.id} (${event.actor.type})` },
            { label: '출발지', value: event.actor.source_ip ?? null },
            { label: '수단', value: event.actor.auth_method ?? null },
            { label: '대상', value: event.target == null ? null : `${event.target.resource_type} · ${event.target.resource_id ?? '—'}` },
            { label: '요청 ID', value: event.request_id == null ? null : <span className="acc-mono">{event.request_id}</span> },
            { label: 'seq', value: event.seq == null ? null : formatNumber(event.seq) },
          ]}
        />
      </div>
    </Flyout>
  );
}
