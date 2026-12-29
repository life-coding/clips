/**
 * Report › 예약(`/report/schedules`, J40, RP-R4·R5·R6, report.md S1). 목록 + 오른쪽 상세(J36 틀).
 *
 * - 목록: 이름 · 보고서 · 주기 · 형식 · 받는 사람 · 다음 실행 · 마지막 결과 · 켜짐.
 * - 오른쪽 상세 = 고치기 폼: 이름, 보고서(템플릿 = Report 탭 보드), 주기(매일·매주 요일·매월 날 + HH:mm, 시스템 시간대), 보낼 기간(주기에 맞는
 *   달력 기간 — 고르지 않는다), 형식(PDF·Excel), 메일 서버(알림 통지 채널 중 메일), 받는 사람(1~50), 켜기. **지금 한 번 보내 보기**는 저장 전
 *   (본문 그대로 `/schedule-tests`)·후(`/schedules/{id}/test`) 모두 되고, 결과(보냄·크기·걸린 시간 또는 이유)를 그 자리에 보인다.
 * - 주소: `?schedule=<id>` 그 예약, `?new=1&template=<보드>&preset=<프리셋>` 새 예약(Report 머리 "예약"이 연다 — 받는 사람 = 내 메일).
 * - 예약 저장·지우기는 감사에 남는다(RP-D8 — server가 한다). 읽기 관리자는 목록·상세 보기만(폼 잠금, 단추 숨김).
 */
import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react';
import {
  REPORT_RUN_STATE_LABELS,
  REPORT_RUN_STATE_TONES,
  createReportSchedule,
  deleteReportSchedule,
  listContentBoards,
  listNotificationChannels,
  listReportSchedules,
  testReportSchedule,
  testUnsavedReportSchedule,
  updateReportSchedule,
  type ReportCadence,
  type ReportFormat,
  type ReportRunState,
  type ReportSchedule,
} from '@web/api-client';
import { Button, Card, DataTable, EmptyState, Flyout, Page, ProblemView, SegmentedControl, StatusBadge, useTableColumns, type TableColumn, type TableRow } from '@web/design-system';
import { useAuth } from '../access/AuthGate.tsx';
import { useRequest } from '../hooks/useRequest.ts';
import { NoMailChannel } from '../alerting/NoMailChannel.tsx';
import { DetailList, FieldError, ListPanelHost, confirmDiscard } from '../pages/ListPanel.tsx';
import { learnSystemTimeZone, systemTimeZone } from '../content/report.ts';
import {
  FORMAT_LABELS,
  MAX_RECIPIENTS,
  WEEKDAY_LABELS,
  cadencePeriodText,
  cadenceText,
  draftOf,
  historyHref,
  idParam,
  instantText,
  newDraft,
  newScheduleRequest,
  outcomeText,
  parseRecipients,
  schedulesHref,
  specOf,
  withKind,
  type ScheduleDraft,
} from './model.ts';
import { useReportRights } from './ReportActions.tsx';
import { progressText, useReportJob } from './useReportJob.ts';
import './report.css';

type PanelState = { readonly kind: 'view'; readonly id: string } | { readonly kind: 'new'; readonly template: string | null; readonly preset: ReturnType<typeof newScheduleRequest> };

function panelFromHash(hash: string): PanelState | null {
  const request = newScheduleRequest(hash);
  if (request !== null) return { kind: 'new', template: request.template, preset: request };
  const id = idParam(hash, 'schedule');
  return id === null ? null : { kind: 'view', id };
}

function writeHash(panel: PanelState | null): void {
  const next = panel === null ? schedulesHref() : panel.kind === 'view' ? schedulesHref({ schedule: panel.id }) : schedulesHref({ new: '1', ...(panel.template === null ? {} : { template: panel.template }) });
  if (globalThis.location !== undefined && globalThis.location.hash !== next) globalThis.history?.replaceState(null, '', next);
}

const COLUMNS: readonly TableColumn[] = [
  { key: 'name', label: '이름' },
  { key: 'template', label: '보고서' },
  { key: 'cadence', label: '주기' },
  { key: 'formats', label: '형식', defaultHidden: true },
  { key: 'recipients', label: '받는 사람', numeric: true },
  { key: 'next', label: '다음 실행' },
  {
    key: 'last',
    label: '마지막 결과',
    render: (value, row) => {
      const state = row.values.last_state as ReportRunState;
      return value === null ? <span className="ds-text-muted">—</span> : <StatusBadge tone={REPORT_RUN_STATE_TONES[state]} label={String(value)} />;
    },
  },
  { key: 'enabled', label: '켜짐' },
];

export function ReportSchedulesPage() {
  const rights = useReportRights();
  const auth = useAuth();
  const [panel, setPanelState] = useState<PanelState | null>(() => {
    const initial = panelFromHash(globalThis.location?.hash ?? '');
    return initial?.kind === 'new' && !rights.canChange ? null : initial;
  });
  const [saved, setSaved] = useState<string | null>(null);
  const dirty = useRef(false);
  // 저장 열쇠 v2: 기본 열을 일곱으로 줄였다(형식은 옆 패널, 2026-12-29). 옛 저장값이 새 기본을 덮지 않게.
  const cols = useTableColumns('report-schedules.v2', COLUMNS);
  const schedules = useRequest(useCallback((signal: AbortSignal) => listReportSchedules({ signal }), []));
  const boards = useRequest(useCallback((signal: AbortSignal) => listContentBoards('report', { signal }), []));
  const channels = useRequest(useCallback((signal: AbortSignal) => listNotificationChannels({ signal }), []));
  const { run: loadSchedules } = schedules;

  useEffect(() => {
    void loadSchedules();
    void boards.run();
    void channels.run();
    // 템플릿·채널 목록은 화면을 열 때 한 번이면 된다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const list = useMemo(() => schedules.data?.schedules ?? [], [schedules.data]);
  useEffect(() => {
    learnSystemTimeZone(list[0]?.time_zone);
  }, [list]);
  const templates = useMemo(() => (boards.data?.items ?? []).filter((board) => board.menu?.section === 'report').map((board) => ({ id: board.id, title: board.title })), [boards.data]);
  const titles = useMemo(() => new Map(templates.map((template) => [template.id, template.title])), [templates]);
  const mailChannels = useMemo(() => (channels.data?.channels ?? []).filter((channel) => channel.channel_type === 'email'), [channels.data]);
  const channelNames = useMemo(() => new Map((channels.data?.channels ?? []).map((channel) => [channel.id, channel.name])), [channels.data]);

  const setPanel = (next: PanelState | null): void => {
    if (!confirmDiscard(dirty.current)) return;
    dirty.current = false;
    setPanelState(next);
    writeHash(next);
  };

  const rows: readonly TableRow[] = list.map((schedule) => ({
    key: schedule.id,
    values: {
      name: schedule.name,
      template: titles.get(schedule.template_id) ?? schedule.template_id,
      cadence: cadenceText(schedule.cadence),
      formats: schedule.formats.map((format) => FORMAT_LABELS[format]).join(' · '),
      recipients: schedule.recipients.length,
      next: schedule.enabled ? instantText(schedule.next_run_at) : '꺼 둠',
      last: schedule.last_run === null ? null : REPORT_RUN_STATE_LABELS[schedule.last_run.state],
      last_state: schedule.last_run?.state ?? null,
      enabled: schedule.enabled ? '켜짐' : '꺼짐',
    },
  }));

  const current = panel?.kind === 'view' ? (list.find((schedule) => schedule.id === panel.id) ?? null) : null;
  const newTemplate = panel?.kind === 'new' ? (panel.template !== null && titles.has(panel.template) ? panel.template : (templates[0]?.id ?? null)) : null;
  const myEmail = auth?.session.user.email ?? null;
  const ready = boards.data !== null && channels.data !== null;

  return (
    <ListPanelHost open={panel !== null}>
      <Page status={schedules.error === null ? undefined : <ProblemView error={schedules.error} />}>
        {saved !== null && (
          <p className="acc-banner acc-banner--good" role="status">
            {saved}
            <Button variant="empty" onClick={() => setSaved(null)}>
              닫기
            </Button>
          </p>
        )}
        {channels.data !== null && mailChannels.length === 0 && (
          <NoMailChannel role="status" />
        )}
        <div className="ds-g12">
          <Card
            list
            span={12}
            title="보고서 예약"
            meta={`${list.length}개 · 시간대 ${systemTimeZone()}`}
            hint="정해진 시각에 직전 달력 기간(어제·지난주·지난달)의 보고서를 만들어 메일로 보낸다. 서버가 꺼져 있었으면 켜진 뒤 24시간 안이면 한 번만 보낸다. 예약 저장·지우기는 감사에 남는다."
            actions={
              rights.canChange ? (
                <Button icon="plus" disabled={templates.length === 0} onClick={() => setPanel({ kind: 'new', template: null, preset: null })}>
                  새 예약
                </Button>
              ) : (
                <span className="acc-readonly">읽기 관리자 — 보기만</span>
              )
            }
          >
            {schedules.data !== null && list.length === 0 ? (
              <EmptyState title="예약이 없다" detail={rights.canChange ? 'Report 화면 머리의 "예약"이나 "새 예약"으로 만든다 — 기본은 매주 월요일 09:00, 지난주 보고서.' : '예약은 일반 관리자가 만든다.'} icon="calendar" />
            ) : (
              <DataTable
                label="보고서 예약"
                columns={cols.columns}
                rows={rows}
                sort={cols.sort}
                onSortChange={cols.onSortChange}
                onReorder={cols.onReorder}
        control={cols.control}
                selectedKey={current?.id ?? null}
                onRowSelect={(row) => {
                  if (panel?.kind === 'view' && panel.id === row.key) return;
                  setPanel({ kind: 'view', id: row.key });
                }}
                empty={schedules.pending ? '읽는 중…' : '예약이 없다.'}
              />
            )}
          </Card>
        </div>
      </Page>
      {panel?.kind === 'new' && ready && newTemplate !== null && (
        <ScheduleEditor
          key={`new-${newTemplate}`}
          initial={newDraft(newTemplate, titles.get(newTemplate) ?? newTemplate, panel.preset?.preset ?? null, myEmail, mailChannels[0]?.id ?? '')}
          schedule={null}
          templates={templates}
          channels={mailChannels}
          channelNames={channelNames}
          canChange={rights.canChange}
          onDirty={(value) => {
            dirty.current = value;
          }}
          onClose={() => setPanel(null)}
          onSaved={(schedule, message) => {
            dirty.current = false;
            setSaved(message);
            void loadSchedules();
            setPanelState({ kind: 'view', id: schedule.id });
            writeHash({ kind: 'view', id: schedule.id });
          }}
          onDeleted={() => undefined}
        />
      )}
      {current !== null && ready && (
        <ScheduleEditor
          key={`${current.id}-${current.updated_at}`}
          initial={draftOf(current)}
          schedule={current}
          templates={templates}
          channels={mailChannels}
          channelNames={channelNames}
          canChange={rights.canChange}
          onDirty={(value) => {
            dirty.current = value;
          }}
          onClose={() => setPanel(null)}
          onSaved={(_schedule, message) => {
            dirty.current = false;
            setSaved(message);
            void loadSchedules();
          }}
          onDeleted={(name) => {
            dirty.current = false;
            setSaved(`지웠다 — ${name}. 이력은 남는다.`);
            setPanelState(null);
            writeHash(null);
            void loadSchedules();
          }}
        />
      )}
      {panel?.kind === 'view' && current === null && schedules.data !== null && (
        <Flyout title="예약" label="보고서 예약" onClose={() => setPanel(null)}>
          <p className="acc-banner acc-banner--warn">이 예약({panel.id})이 없다 — 지웠을 수 있다.</p>
        </Flyout>
      )}
    </ListPanelHost>
  );
}

interface EditorProps {
  readonly initial: ScheduleDraft;
  readonly schedule: ReportSchedule | null;
  readonly templates: readonly { readonly id: string; readonly title: string }[];
  readonly channels: readonly { readonly id: string; readonly name: string; readonly email?: { readonly smtp_host: string } }[];
  readonly channelNames: ReadonlyMap<string, string>;
  readonly canChange: boolean;
  readonly onDirty: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onSaved: (schedule: ReportSchedule, message: string) => void;
  readonly onDeleted: (name: string) => void;
}

function ScheduleEditor({ initial, schedule, templates, channels, channelNames, canChange, onDirty, onClose, onSaved, onDeleted }: EditorProps) {
  const [draft, setDraft] = useState<ScheduleDraft>(initial);
  const [touched, setTouched] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const test = useReportJob();
  const ids = useId();
  const locked = !canChange;
  const checked = specOf(draft);
  const recipients = parseRecipients(draft.recipients);
  const changed = JSON.stringify(draft) !== JSON.stringify(initial);

  const set = (patch: Partial<ScheduleDraft>): void => {
    setDraft((current) => ({ ...current, ...patch }));
    onDirty(true);
  };
  const setCadence = (patch: Partial<ReportCadence>): void => set({ cadence: { ...draft.cadence, ...patch } });
  const toggleFormat = (format: ReportFormat): void => set({ formats: draft.formats.includes(format) ? draft.formats.filter((value) => value !== format) : [...draft.formats, format].sort() });

  const save = (): void => {
    setTouched(true);
    if (checked.spec === null) return;
    setSaving(true);
    setError(null);
    (schedule === null ? createReportSchedule(checked.spec) : updateReportSchedule(schedule.id, checked.spec)).then(
      (result) => {
        setSaving(false);
        onSaved(result, `저장했다 — ${result.name} · ${cadenceText(result.cadence)}${result.next_run_at === null ? ' · 꺼 둠' : ` · 다음 실행 ${instantText(result.next_run_at) ?? ''}`}`);
      },
      (cause: unknown) => {
        setSaving(false);
        setError(cause);
      },
    );
  };

  const sendTest = (): void => {
    setTouched(true);
    if (checked.spec === null) return;
    const spec = checked.spec;
    // 저장한 예약을 고치지 않았으면 저장본으로, 아니면(저장 전·고치는 중) 화면의 내용 그대로 보내 본다(RP-R6).
    test.start((signal) => (schedule !== null && !changed ? testReportSchedule(schedule.id, { signal }) : testUnsavedReportSchedule(spec, { signal })));
  };

  const remove = (): void => {
    if (schedule === null) return;
    setSaving(true);
    deleteReportSchedule(schedule.id).then(
      () => onDeleted(schedule.name),
      (cause: unknown) => {
        setSaving(false);
        setError(cause);
      },
    );
  };

  const errorsOf = (key: string): readonly string[] | undefined => (touched ? checked.errors[key] : undefined);

  return (
    <Flyout
      title={schedule === null ? '새 예약' : schedule.name}
      label={schedule === null ? '새 보고서 예약' : `보고서 예약: ${schedule.name}`}
      onClose={() => {
        if (confirmDiscard(changed && canChange)) {
          onDirty(false);
          onClose();
        }
      }}
      subhead={
        schedule === null ? (
          <span className="ds-text-muted">시각은 시스템 시간대({systemTimeZone()})다.</span>
        ) : (
          <span className="lp-actions">
            <StatusBadge tone={schedule.enabled ? 'good' : 'neutral'} label={schedule.enabled ? '켜짐' : '꺼 둠'} />
            <span className="ds-text-muted">
              {schedule.id} · 소유자 {schedule.owner.display_name ?? schedule.owner.user_id}
            </span>
          </span>
        )
      }
      footer={
        canChange ? (
          <>
            {schedule !== null && (
              <Button variant="danger" disabled={saving} onClick={() => setConfirmDelete(true)}>
                지우기…
              </Button>
            )}
            <Button variant="secondary" icon="send" disabled={test.state.phase === 'running'} onClick={sendTest} title="주기에 맞는 지난 기간으로 한 번 만들어 받는 사람에게 보낸다(이력에 남는다)">
              지금 한 번 보내 보기
            </Button>
            <Button disabled={saving || (schedule !== null && !changed)} onClick={save}>
              {schedule === null ? '저장' : '바꾼 것 저장'}
            </Button>
          </>
        ) : undefined
      }
    >
      {error !== null && <ProblemView error={error} />}
      {confirmDelete && schedule !== null && (
        <div className="acc-confirm" role="alert">
          <span>지우면 다음 실행부터 보내지 않는다. 이미 만든 보고서(이력)는 남는다. 감사에 남는다.</span>
          <span className="acc-confirm__actions">
            <Button variant="secondary" onClick={() => setConfirmDelete(false)}>
              취소
            </Button>
            <Button variant="danger" disabled={saving} onClick={remove}>
              지우기
            </Button>
          </span>
        </div>
      )}
      {test.state.phase !== 'idle' && (
        <p className={test.state.phase === 'error' || (test.state.phase === 'done' && test.state.run.state === 'failed') ? 'acc-banner acc-banner--bad' : test.state.phase === 'done' ? 'acc-banner acc-banner--good' : 'acc-banner acc-banner--warn'} role="status">
          {test.state.phase === 'running'
            ? `보내 보는 중 — ${progressText(test.state) ?? ''}`
            : test.state.phase === 'done'
              ? `보내 봄 — ${outcomeText(test.state.run)}`
              : `보내 보기 실패 — ${test.state.error instanceof Error ? test.state.error.message : ''}`}
          {(test.state.phase === 'done' || (test.state.phase === 'error' && test.state.run !== null)) && (
            <a href={historyHref(test.state.phase === 'done' ? test.state.run.id : (test.state.run?.id ?? ''))}> 이력에서 보기</a>
          )}
        </p>
      )}
      <fieldset className="rp-form" disabled={locked}>
        <label className="ds-field" htmlFor={`${ids}-name`}>
          <span>이름</span>
          <input id={`${ids}-name`} className="ds-input" value={draft.name} maxLength={100} onChange={(event) => set({ name: event.target.value })} />
        </label>
        <FieldError messages={errorsOf('name')} />
        <label className="ds-field" htmlFor={`${ids}-template`}>
          <span>보고서</span>
          <select id={`${ids}-template`} className="ds-input" value={draft.templateId} onChange={(event) => set({ templateId: event.target.value })}>
            {templates.map((template) => (
              <option key={template.id} value={template.id}>
                {template.title}
              </option>
            ))}
            {!templates.some((template) => template.id === draft.templateId) && <option value={draft.templateId}>{draft.templateId}</option>}
          </select>
        </label>
        <div className="ds-field">
          <span>주기</span>
          <SegmentedControl<ReportCadence['kind']>
            ariaLabel="주기"
            value={draft.cadence.kind}
            options={[
              { value: 'daily', label: '매일' },
              { value: 'weekly', label: '매주' },
              { value: 'monthly', label: '매월' },
            ]}
            onChange={(kind) => set({ cadence: withKind(draft.cadence, kind) })}
          />
        </div>
        <div className="rp-row">
          {draft.cadence.kind === 'weekly' && (
            <label className="ds-field" htmlFor={`${ids}-weekday`}>
              <span>요일</span>
              <select id={`${ids}-weekday`} className="ds-input" value={draft.cadence.weekday ?? 1} onChange={(event) => setCadence({ weekday: Number(event.target.value) })}>
                {WEEKDAY_LABELS.map((label, at) => (
                  <option key={label} value={at + 1}>
                    {label}요일
                  </option>
                ))}
              </select>
            </label>
          )}
          {draft.cadence.kind === 'monthly' && (
            <label className="ds-field" htmlFor={`${ids}-day`}>
              <span>날</span>
              <select
                id={`${ids}-day`}
                className="ds-input"
                value={String(draft.cadence.day ?? 1)}
                onChange={(event) => setCadence({ day: event.target.value === 'last' ? 'last' : Number(event.target.value) })}
              >
                {Array.from({ length: 28 }, (_, at) => (
                  <option key={at + 1} value={String(at + 1)}>
                    {at + 1}일
                  </option>
                ))}
                <option value="last">말일</option>
              </select>
            </label>
          )}
          <label className="ds-field" htmlFor={`${ids}-time`}>
            <span>시각</span>
            <input id={`${ids}-time`} className="ds-input" type="time" value={draft.cadence.time} onChange={(event) => setCadence({ time: event.target.value.slice(0, 5) })} />
          </label>
        </div>
        <FieldError messages={errorsOf('time')} />
        <p className="ds-card__hint">
          보낼 기간: {cadencePeriodText(draft.cadence)} — 주기에 맞는 직전 달력 기간이다. 비교는 그 앞 같은 달력 단위다.
        </p>
        <div className="ds-field">
          <span>형식</span>
          <span className="lp-actions">
            {(['pdf', 'xlsx'] as const).map((format) => (
              <label key={format} className="rp-check">
                <input type="checkbox" checked={draft.formats.includes(format)} onChange={() => toggleFormat(format)} />
                {FORMAT_LABELS[format]}
              </label>
            ))}
          </span>
        </div>
        <FieldError messages={errorsOf('formats')} />
        {channels.length === 0 ? (
          <NoMailChannel />
        ) : (
          <label className="ds-field" htmlFor={`${ids}-channel`}>
            <span>메일 서버(알림 통지 채널)</span>
            <select id={`${ids}-channel`} className="ds-input" value={draft.channelId} onChange={(event) => set({ channelId: event.target.value })}>
              {draft.channelId === '' && <option value="">고른다</option>}
              {channels.map((channel) => (
                <option key={channel.id} value={channel.id}>
                  {channel.name}
                  {channel.email === undefined ? '' : ` (${channel.email.smtp_host})`}
                </option>
              ))}
              {draft.channelId !== '' && !channels.some((channel) => channel.id === draft.channelId) && <option value={draft.channelId}>{channelNames.get(draft.channelId) ?? draft.channelId}(메일 아님·없음)</option>}
            </select>
          </label>
        )}
        <FieldError messages={errorsOf('channel')} />
        <label className="ds-field" htmlFor={`${ids}-recipients`}>
          <span>
            받는 사람 ({recipients.list.length}/{MAX_RECIPIENTS}) — 줄마다 하나, 계정이 없어도 된다
          </span>
          <textarea id={`${ids}-recipients`} className="ds-input" rows={4} value={draft.recipients} maxLength={MAX_RECIPIENTS * 256} onChange={(event) => set({ recipients: event.target.value })} />
        </label>
        <FieldError messages={errorsOf('recipients')} />
        <label className="rp-check">
          <input type="checkbox" checked={draft.enabled} onChange={(event) => set({ enabled: event.target.checked })} />
          켜기 — 끄면 다음 실행을 만들지 않는다
        </label>
      </fieldset>
      {schedule !== null && (
        <div className="lp-section">
          <h3 className="ds-section-title">지금</h3>
          <DetailList
            items={[
              { label: '다음 실행', value: schedule.next_run_at === null ? '꺼 둠' : instantText(schedule.next_run_at) },
              {
                label: '마지막 결과',
                value:
                  schedule.last_run === null ? '아직 없음' : (
                    <a href={historyHref(schedule.last_run.id)}>
                      {REPORT_RUN_STATE_LABELS[schedule.last_run.state]}
                      {schedule.last_run.finished_at === null ? '' : ` · ${instantText(schedule.last_run.finished_at) ?? ''}`}
                    </a>
                  ),
              },
              { label: '시간대', value: schedule.time_zone },
              { label: '바꾼 때', value: instantText(schedule.updated_at) },
            ]}
          />
        </div>
      )}
      {locked && <p className="acc-readonly">읽기 관리자 — 보기만. 예약 만들기·바꾸기·지우기·보내 보기는 일반 관리자 이상이다.</p>}
    </Flyout>
  );
}
