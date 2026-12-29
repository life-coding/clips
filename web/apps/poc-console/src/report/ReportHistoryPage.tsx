/**
 * Report › 이력(`/report/history`, J40, RP-R7·R8·R9). 목록 + 오른쪽 상세(J36 틀 — 행을 누르면 화면을 떠나지 않고 옆 패널).
 *
 * - 줄 = 보고서 한 부(실행). 덮어쓰지 않는다 — 다시 시도·다시 보내기도 새 줄·같은 줄의 발송 추가로 남는다.
 * - 상세: 무엇을(템플릿·판·기간·비교 기간·시간대·형식) · 결과(상태·이유·항목별 실패·걸린 시간) · 파일(받기 — 지웠으면 "파일 없음") · 발송(받는 사람별)
 *   · 동작: **받기**, **같은 조건으로 열기**(숫자는 지금 다시 계산), **다시 시도**(실패·건너뜀), **다시 보내기**(이미 만든 파일, 이번만 쓸 받는 사람).
 * - 주소 `?run=<id>`면 그 줄의 패널을 연다 — 보고서 메일의 콘솔 링크가 이 주소다(server `ReportMailer`, J40에서 화면 경로로 정함).
 * - 도는 줄이 있으면 3초마다 다시 읽는다(`X-Background: 1`). 시각은 시스템 시간대(RP-D3)로 적는다.
 * - 읽기 관리자: 목록·상세 보기와 만들어진 파일 받기(access.md §4.2). 다시 시도·다시 보내기를 숨긴다. 막는 것은 server다.
 */
import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  BACKGROUND_HEADERS,
  REPORT_RUN_STATE_LABELS,
  REPORT_RUN_STATE_TONES,
  apiUrl,
  deliverReportRun,
  listNotificationChannels,
  listReportRuns,
  listReportSchedules,
  reportFileUrl,
  reportRunActive,
  reportRunRetryable,
  retryReportRun,
  type ReportRun,
} from '@web/api-client';
import { PATHS } from '@web/shell';
import { Button, Card, DataTable, EmptyState, Flyout, Page, ProblemView, StatusBadge, useTableColumns, type TableColumn, type TableRow } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { NoMailChannel } from '../alerting/NoMailChannel.tsx';
import { DetailList, FieldError, ListPanelHost } from '../pages/ListPanel.tsx';
import { learnSystemTimeZone } from '../content/report.ts';
import {
  FORMAT_LABELS,
  compareText,
  deliveryText,
  elapsedText,
  filesText,
  historyHref,
  idParam,
  instantText,
  outcomeText,
  parseRecipients,
  reopenHref,
  runPeriodText,
  sizeText,
  triggerText,
} from './model.ts';
import { useReportRights } from './ReportActions.tsx';
import { progressText, useReportJob } from './useReportJob.ts';
import './report.css';

const POLL_MS = 3_000;

const COLUMNS: readonly TableColumn[] = [
  { key: 'created', label: '만든 때' },
  { key: 'template', label: '보고서' },
  { key: 'period', label: '기간' },
  { key: 'formats', label: '형식' },
  // 만든 주체·걸린 시간·크기는 옆 패널에서 본다 — 기본으로 숨긴다(여섯).
  { key: 'trigger', label: '만든 주체', defaultHidden: true },
  {
    key: 'state',
    label: '상태',
    render: (value, row) => <StatusBadge tone={REPORT_RUN_STATE_TONES[row.values.state_code as ReportRun['state']]} label={String(value)} />,
  },
  { key: 'elapsed', label: '걸린 시간', numeric: true, defaultHidden: true },
  { key: 'size', label: '크기', defaultHidden: true },
  { key: 'delivery', label: '발송' },
];

function writeHash(runId: string | null): void {
  const next = historyHref(runId ?? undefined);
  if (globalThis.location !== undefined && globalThis.location.hash !== next) globalThis.history?.replaceState(null, '', next);
}

export function ReportHistoryPage() {
  const rights = useReportRights();
  const [selected, setSelectedState] = useState<string | null>(() => idParam(globalThis.location?.hash ?? '', 'run'));
  // 이력은 최근 200부만 받는다 — 받은 것만 거르면 틀린 답이라 열 거르기는 끈다. 저장 열쇠 v2: 기본 열을 줄였다(2026-12-29).
  const cols = useTableColumns('report-history.v2', COLUMNS, { filterable: false });
  const runs = useRequest(useCallback((signal: AbortSignal, background: boolean) => listReportRuns({ limit: 200 }, { signal, ...(background ? { headers: BACKGROUND_HEADERS } : {}) }), []));
  const schedules = useRequest(useCallback((signal: AbortSignal) => listReportSchedules({ signal }), []));
  const { run: loadRuns } = runs;

  useEffect(() => {
    void loadRuns(false);
    void schedules.run();
    // 예약 이름(만든 주체 칸)은 열 때 한 번이면 된다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  // 메일 링크·뒤로 가기로 `?run=`이 바뀌면 그 줄을 연다.
  useEffect(() => {
    const onHash = (): void => setSelectedState(idParam(globalThis.location.hash, 'run'));
    globalThis.addEventListener('hashchange', onHash);
    return () => globalThis.removeEventListener('hashchange', onHash);
  }, []);

  const list = useMemo(() => runs.data?.runs ?? [], [runs.data]);
  const active = list.some(reportRunActive);
  useEffect(() => {
    if (!active) return undefined;
    const timer = setInterval(() => {
      if (globalThis.document?.hidden !== true) void loadRuns(true);
    }, POLL_MS);
    return () => clearInterval(timer);
  }, [active, loadRuns]);
  useEffect(() => {
    learnSystemTimeZone(list[0]?.time_zone);
  }, [list]);

  const scheduleNames = useMemo(() => new Map((schedules.data?.schedules ?? []).map((schedule) => [schedule.id, schedule.name])), [schedules.data]);
  const setSelected = (runId: string | null): void => {
    setSelectedState(runId);
    writeHash(runId);
  };

  const rows: readonly TableRow[] = list.map((run) => ({
    key: run.id,
    values: {
      created: instantText(run.created_at),
      template: run.template.title,
      period: runPeriodText(run),
      formats: run.formats.map((format) => FORMAT_LABELS[format]).join(' · '),
      trigger: triggerText(run, scheduleNames),
      state: REPORT_RUN_STATE_LABELS[run.state],
      state_code: run.state,
      elapsed: elapsedText(run.elapsed_ms),
      size: filesText(run),
      delivery: deliveryText(run),
    },
  }));
  const current = selected === null ? null : (list.find((run) => run.id === selected) ?? null);

  return (
    <ListPanelHost open={current !== null}>
      <Page status={runs.error === null ? undefined : <ProblemView error={runs.error} />}>
        <div className="ds-g12">
          <Card
            list
            span={12}
            title="보고서 이력"
            meta={`${list.length}부`}
            hint="만든 보고서 한 부가 한 줄이다. 덮어쓰지 않는다 — 다시 시도·다시 보내기도 남는다. 파일은 1년 보관(영역 상한 5 GiB)하고 지운 뒤에도 줄은 남는다."
            actions={!rights.canChange ? <span className="acc-readonly">읽기 관리자 — 보기·받기만</span> : undefined}
          >
            {runs.data !== null && list.length === 0 ? (
              <EmptyState title="아직 만든 보고서가 없다" detail="Report 화면 머리의 PDF·Excel 받기나 예약이 만든 보고서가 여기에 쌓인다." icon="file-text" />
            ) : (
              <DataTable
                label="보고서 이력"
                columns={cols.columns}
                rows={rows}
                sort={cols.sort}
                onSortChange={cols.onSortChange}
                onReorder={cols.onReorder}
        control={cols.control}
                selectedKey={current?.id ?? null}
                onRowSelect={(row) => setSelected(row.key === selected ? null : row.key)}
                empty={runs.pending ? '읽는 중…' : '이력이 없다.'}
              />
            )}
          </Card>
        </div>
      </Page>
      {current !== null && (
        <RunPanel
          key={current.id}
          run={current}
          scheduleNames={scheduleNames}
          canDownload={rights.canDownload}
          canChange={rights.canChange}
          onClose={() => setSelected(null)}
          onChanged={(runId) => {
            void loadRuns(false);
            if (runId !== undefined) setSelected(runId);
          }}
        />
      )}
      {selected !== null && current === null && runs.data !== null && (
        <Flyout title="이력 줄" label="보고서 이력 줄" onClose={() => setSelected(null)}>
          <p className="acc-banner acc-banner--warn" role="status">
            이 실행({selected})을 이력에서 찾지 못했다 — 최근 200부만 보인다.
          </p>
        </Flyout>
      )}
    </ListPanelHost>
  );
}

function RunPanel({
  run,
  scheduleNames,
  canDownload,
  canChange,
  onClose,
  onChanged,
}: {
  readonly run: ReportRun;
  readonly scheduleNames: ReadonlyMap<string, string>;
  readonly canDownload: boolean;
  readonly canChange: boolean;
  readonly onClose: () => void;
  readonly onChanged: (runId?: string) => void;
}) {
  const [resend, setResend] = useState(false);
  const retry = useReportJob((next) => onChanged(next.id));
  const retrying = retry.state.phase === 'running';

  return (
    <Flyout
      title={`${run.template.title} · ${runPeriodText(run)}`}
      label={`보고서 이력: ${run.template.title}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={REPORT_RUN_STATE_TONES[run.state]} label={REPORT_RUN_STATE_LABELS[run.state]} />
          <span className="ds-text-muted">
            {run.id} · {triggerText(run, scheduleNames)}
          </span>
        </span>
      }
      footer={
        <>
          <a className="ds-button ds-button--secondary" href={reopenHref(run)} title="이 템플릿·기간으로 Report 화면을 연다. 숫자는 지금 다시 계산한다">
            같은 조건으로 열기
          </a>
          {canChange && reportRunRetryable(run) && (
            <Button icon="refresh-cw" disabled={retrying} onClick={() => retry.start((signal) => retryReportRun(run.id, { signal }))}>
              다시 시도
            </Button>
          )}
          {canChange && run.files.some((file) => file.available) && (
            <Button variant="secondary" icon="send" onClick={() => setResend((open) => !open)}>
              다시 보내기
            </Button>
          )}
        </>
      }
    >
      {reportRunActive(run) && (
        <p className="acc-banner acc-banner--warn" role="status">
          만드는 중 — 끝나면 이 패널이 바뀐다.
        </p>
      )}
      {run.state === 'failed' || run.state === 'skipped' ? (
        <p className="acc-banner acc-banner--bad" role="status">
          {run.reason ?? (run.state === 'failed' ? '만들지 못했다.' : '건너뛰었다.')}
          {run.retry_at !== null && <> 다시 할 시각: {instantText(run.retry_at)}</>}
        </p>
      ) : null}
      {retry.state.phase !== 'idle' && (
        <p className={retry.state.phase === 'error' ? 'acc-banner acc-banner--bad' : 'acc-banner acc-banner--good'} role="status">
          {retry.state.phase === 'running'
            ? `다시 시도 — ${progressText(retry.state) ?? ''}`
            : retry.state.phase === 'done'
              ? `다시 시도 — ${outcomeText(retry.state.run)}`
              : `다시 시도 실패 — ${retry.state.error instanceof Error ? retry.state.error.message : ''}`}
        </p>
      )}
      {resend && <ResendForm run={run} onClose={() => setResend(false)} onSent={() => onChanged()} />}
      <div className="lp-section">
        <h3 className="ds-section-title">무엇을</h3>
        <DetailList
          items={[
            { label: '템플릿', value: `${run.template.title} (${run.template.id} · 판 ${run.template.version})` },
            { label: '기간', value: `${runPeriodText(run)} [${instantText(run.from)} ~ ${instantText(run.to)})` },
            { label: '비교 기간', value: compareText(run) },
            { label: '시간대', value: run.time_zone },
            { label: '형식', value: run.formats.map((format) => FORMAT_LABELS[format]).join(' · ') },
            { label: '끈 항목', value: run.disabled_items.length === 0 ? '없음' : run.disabled_items.join(', ') },
          ]}
        />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">결과</h3>
        <DetailList
          items={[
            { label: '만든 때', value: instantText(run.created_at) },
            { label: '끝난 때', value: instantText(run.finished_at) },
            { label: '걸린 시간', value: elapsedText(run.elapsed_ms) },
          ]}
        />
        {run.item_errors.length > 0 && (
          <>
            <p className="ds-card__hint">만들지 못한 항목 — 파일의 그 칸에 이유가 적혀 있다.</p>
            <ul className="rp-list">
              {run.item_errors.map((item) => (
                <li key={item.widget_id}>
                  <strong>{item.title}</strong> — {item.reason}
                </li>
              ))}
            </ul>
          </>
        )}
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">파일</h3>
        {run.files.length === 0 ? (
          <p className="ds-text-muted">파일 없음{reportRunActive(run) ? ' — 만드는 중' : ''}.</p>
        ) : (
          <ul className="rp-list">
            {run.files.map((file) => (
              <li key={file.format}>
                <strong>{FORMAT_LABELS[file.format]}</strong> {sizeText(file.size_bytes)}{' '}
                {!file.available ? (
                  <span className="ds-text-muted">— 지웠다({instantText(file.deleted_at) ?? '보관 기간'}). 같은 조건으로 다시 만들 수 있다.</span>
                ) : canDownload ? (
                  <a href={apiUrl(reportFileUrl(run.id, file.format))} download>
                    받기
                  </a>
                ) : null}
                <span className="rp-hash" title="sha256">
                  {file.sha256.slice(0, 12)}…
                </span>
              </li>
            ))}
          </ul>
        )}
        {run.files.some((file) => file.available) && (
          <p className="ds-card__hint">받는 파일은 만든 때 그대로다(다시 계산하지 않는다). 지금 숫자는 "같은 조건으로 열기"가 다시 계산한다 — 늦게 들어온 로그가 있으면 다를 수 있다.</p>
        )}
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">발송 {run.deliveries.length > 0 ? `${run.deliveries.length}건` : ''}</h3>
        {run.deliveries.length === 0 ? (
          <p className="ds-text-muted">메일로 보내지 않았다{run.trigger.kind === 'manual' ? ' — 화면에서 받은 보고서다' : ''}.</p>
        ) : (
          <table className="acc-diff">
            <thead>
              <tr>
                <th>받는 사람</th>
                <th>결과</th>
                <th>첨부</th>
                <th>시도</th>
                <th>때</th>
              </tr>
            </thead>
            <tbody>
              {run.deliveries.map((delivery, at) => (
                <tr key={`${delivery.recipient}-${at}`}>
                  <td>{delivery.recipient}</td>
                  <td>
                    <StatusBadge tone={delivery.result === 'accepted' ? 'good' : 'critical'} label={delivery.result === 'accepted' ? '넘김' : delivery.result === 'rejected' ? `거절${delivery.category === null ? '' : ` · ${delivery.category}`}` : `실패${delivery.category === null ? '' : ` · ${delivery.category}`}`} />
                  </td>
                  <td>{delivery.attached ? '첨부' : '링크만(첨부 상한)'}</td>
                  <td>{delivery.attempts}</td>
                  <td>{instantText(delivery.at)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
      {run.trigger.schedule_id !== null && (
        <p className="lp-actions">
          <a href={`#${PATHS.reportSchedules}?schedule=${encodeURIComponent(run.trigger.schedule_id)}`}>예약 보기 — {scheduleNames.get(run.trigger.schedule_id) ?? run.trigger.schedule_id}</a>
        </p>
      )}
      {!canChange && <p className="acc-readonly">읽기 관리자 — 보기·받기만. 다시 시도·다시 보내기는 일반 관리자 이상이다.</p>}
    </Flyout>
  );
}

/** 다시 보내기(RP-R7): 이미 만든 파일을 이번만 쓸 받는 사람에게. 감사에 받는 사람이 남는다. */
function ResendForm({ run, onClose, onSent }: { readonly run: ReportRun; readonly onClose: () => void; readonly onSent: () => void }) {
  const channels = useRequest(useCallback((signal: AbortSignal) => listNotificationChannels({ signal }), []));
  const [channelId, setChannelId] = useState('');
  const [text, setText] = useState('');
  const [touched, setTouched] = useState(false);
  const job = useReportJob(() => onSent());
  const { run: loadChannels } = channels;
  useEffect(() => {
    void loadChannels();
  }, [loadChannels]);
  const mail = (channels.data?.channels ?? []).filter((channel) => channel.channel_type === 'email');
  const chosen = channelId.length > 0 ? channelId : (mail[0]?.id ?? '');
  const recipients = parseRecipients(text);

  const send = (): void => {
    setTouched(true);
    if (recipients.errors.length > 0 || chosen.length === 0) return;
    job.start((signal) => deliverReportRun(run.id, { channel_id: chosen, recipients: [...recipients.list] }, { signal }));
  };

  return (
    <div className="rp-box" role="group" aria-label="다시 보내기">
      <h3 className="ds-section-title">다시 보내기 — 이미 만든 파일 그대로</h3>
      {channels.error !== null && <ProblemView error={channels.error} />}
      {channels.data !== null && mail.length === 0 ? (
        <NoMailChannel />
      ) : (
        <label className="ds-field">
          <span>메일 서버</span>
          <select className="ds-input" value={chosen} onChange={(event) => setChannelId(event.target.value)}>
            {mail.map((channel) => (
              <option key={channel.id} value={channel.id}>
                {channel.name}
                {channel.email === undefined ? '' : ` (${channel.email.smtp_host})`}
              </option>
            ))}
          </select>
        </label>
      )}
      <label className="ds-field">
        <span>받는 사람(이번만, 줄마다 하나 — 최대 50명)</span>
        <textarea className="ds-input" rows={3} value={text} maxLength={50 * 256} onChange={(event) => setText(event.target.value)} onBlur={() => setTouched(true)} />
      </label>
      <FieldError messages={touched ? recipients.errors : undefined} />
      {job.state.phase === 'error' && <ProblemView error={job.state.error} />}
      {job.state.phase === 'done' && <p className="acc-banner acc-banner--good">보냈다 — {deliveryText(job.state.run) ?? ''}</p>}
      <span className="lp-actions">
        <Button variant="secondary" onClick={onClose}>
          닫기
        </Button>
        <Button icon="send" disabled={job.state.phase === 'running' || mail.length === 0} onClick={send}>
          {job.state.phase === 'running' ? (progressText(job.state) ?? '보내는 중') : '보내기'}
        </Button>
      </span>
    </div>
  );
}
