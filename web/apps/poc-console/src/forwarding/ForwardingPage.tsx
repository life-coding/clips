/**
 * System › 로그 전송 (`/system/forwarding`, J34, access-forwarding.md ⑥ §1.3·§1.4, forwarding.md §4.14).
 *
 * 숫자 띠 4칸(켜진 규칙 n/상한 · 보내는 양 · 가장 나쁜 상태 · 잃은 구간) + 규칙 표(상태·이름·대상·범위·형식·EPS·지연·적체·보류 %·잃은 구간).
 * 행을 한 번 누르면 오른쪽에 규칙 상세(무슨 일·할 일 → 지금 → 보류 한도 → 잃은 구간 → 설정 요약 → 관련 알람·감사), "＋ 새 전송"은 넓은 옆 패널
 * (RuleEditor)이다. 화면을 떠나지 않는다(AF-D2). 주소: `?new=1` 새 전송, `?peek=rule:<id>` 그 규칙의 옆 패널(Monitor › 시스템 상태 카드가 연다).
 *
 * 상태는 5초마다 다시 읽는다(`X-Background: 1` — 세션 유휴 시계를 늘리지 않는다). forwarder 지표가 없으면 0이 아니라 "데이터 없음"이다.
 * 읽기 관리자는 목록·상태·잃은 구간만 보고, 새 전송·켜기/끄기·고치기·지우기는 숨긴다(AC-R12). 막는 것은 server다.
 * 만들기 흐름의 클릭 수와 걸린 시간을 저장 띠에 남긴다(FW-K1 2분 기준 — 실제 측정은 사용성 시험에서).
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  BACKGROUND_HEADERS,
  deleteForwardRule,
  disableForwardRule,
  enableForwardRule,
  formatNumber,
  formatTimestamp,
  getForwardingStatus,
  listDevices,
  listDeviceTypes,
  listForwardRules,
  type ForwardRule,
  type ForwardRuleStatus,
} from '@web/api-client';
import { PATHS } from '@web/shell';
import { Button, Card, DataTable, EmptyState, Flyout, Page, ProblemView, StatTile, StatusBadge, useTableColumns, type TableColumn, type TableRow } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { DetailList, ListPanelHost, confirmDiscard } from '../pages/ListPanel.tsx';
import { searchLink } from '../alerts/links.ts';
import { useAuth } from '../access/AuthGate.tsx';
import { has } from '../access/model.ts';
import { RuleEditor } from './RuleEditor.tsx';
import {
  FORMAT_LABELS,
  STATE_LABELS,
  STATE_TONES,
  TEMPLATES,
  bytesRate,
  clockText,
  countText,
  destText,
  draftOf,
  durationText,
  emptyDraft,
  scopeText,
  situation,
  worstState,
  type TemplateId,
} from './model.ts';
import './forwarding.css';

const STATUS_POLL_MS = 5_000;
const FRESH_MS = 2_000;
/** FW-K1: 처음 쓰는 보안 담당자가 2분 안에. */
const TARGET_MS = 120_000;

type PanelState =
  | { readonly kind: 'view'; readonly ruleId: number }
  | { readonly kind: 'new'; readonly template: TemplateId }
  | { readonly kind: 'edit'; readonly ruleId: number }
  | { readonly kind: 'delete'; readonly ruleId: number };

/** 주소의 `?new=1`·`?peek=rule:<id>` → 처음 패널. 모르는 값은 무시한다(주소는 외부 입력). */
export function panelFromHash(hash: string): PanelState | null {
  const at = hash.indexOf('?');
  const params = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1));
  if (params.get('new') === '1') return { kind: 'new', template: 'tcp' };
  const peek = /^rule:([1-9][0-9]{0,15})$/.exec(params.get('peek') ?? '');
  return peek === null ? null : { kind: 'view', ruleId: Number(peek[1]) };
}

function writeHash(panel: PanelState | null): void {
  const query = panel === null ? '' : panel.kind === 'new' ? '?new=1' : `?peek=rule:${panel.ruleId}`;
  const next = `#${PATHS.forwarding}${query}`;
  if (globalThis.location !== undefined && globalThis.location.hash !== next) globalThis.history?.replaceState(null, '', next);
}

const COLUMNS: readonly TableColumn[] = [
  {
    key: 'state',
    label: '상태',
    render: (value, row) => {
      const code = row.values.state_code as keyof typeof STATE_TONES | 'unknown';
      if (code === 'unknown') return <StatusBadge tone="neutral" label="데이터 없음" title="forwarder 지표를 받지 못했다" />;
      return <StatusBadge tone={STATE_TONES[code]} label={String(value)} />;
    },
  },
  { key: 'name', label: '이름' },
  { key: 'dest', label: '대상' },
  { key: 'scope', label: '범위' },
  // 형식·지연은 옆 패널에서 본다 — 기본으로 숨긴다(가로 스크롤 없이 여덟).
  { key: 'format', label: '형식', defaultHidden: true },
  { key: 'eps', label: 'EPS', numeric: true, sortBy: 'eps_n' },
  { key: 'latency', label: '지연 p95', numeric: true, title: '수신 → 송신 지연(목표 5초)', sortBy: 'latency_n', defaultHidden: true },
  { key: 'lag', label: '적체' },
  { key: 'hold', label: '보류 %', numeric: true, sortBy: 'hold_n', title: '보류 한도(4시간 또는 spill 50% 중 먼저 닿는 쪽)를 쓴 비율' },
  {
    key: 'gaps',
    label: '잃은 구간',
    render: (value, row) =>
      (row.values.gaps_count as number) > 0 ? <StatusBadge tone="critical" label={String(value)} /> : <span className="ds-text-muted">{value === null ? '—' : String(value)}</span>,
  },
];

export function ForwardingPage() {
  const auth = useAuth();
  const canChange = auth === null || has(auth.session, 'change');
  const [panel, setPanelState] = useState<PanelState | null>(() => {
    const initial = panelFromHash(globalThis.location?.hash ?? '');
    return initial?.kind === 'new' && !canChange ? null : initial;
  });
  const [saved, setSaved] = useState<string | null>(null);
  const [fresh, setFresh] = useState<number | null>(null);
  const [actionError, setActionError] = useState<unknown>(null);
  const dirty = useRef(false);
  // 만들기 흐름 재기: "＋ 새 전송"을 누른 때부터 저장까지(⑦ §1.3 셈). 패널 안 누르기를 센다(입력 칸 누르기도 1).
  const flow = useRef<{ startMs: number; clicks: number } | null>(null);
  // 저장 열쇠 v2: 기본 열을 줄였다(2026-12-29). 옛 저장값이 새 기본을 덮지 않게.
  const cols = useTableColumns('forwarding-rules.v2', COLUMNS);

  const rules = useRequest(useCallback((signal: AbortSignal) => listForwardRules({ signal }), []));
  const status = useRequest(useCallback((signal: AbortSignal) => getForwardingStatus({ signal, headers: BACKGROUND_HEADERS }), []));
  const types = useRequest(useCallback((signal: AbortSignal) => listDeviceTypes({}, { signal }), []));
  const devices = useRequest(useCallback((signal: AbortSignal) => listDevices({ limit: 1000 }, { signal }), []));
  const { run: runRules } = rules;
  const { run: runStatus } = status;

  useEffect(() => {
    void runRules();
    void runStatus();
    void types.run();
    void devices.run();
    // 참조 목록(장비 유형·장비)은 화면을 열 때 한 번이면 된다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  useEffect(() => {
    const timer = setInterval(() => {
      if (globalThis.document?.hidden !== true) void runStatus();
    }, STATUS_POLL_MS);
    return () => clearInterval(timer);
  }, [runStatus]);
  useEffect(() => {
    if (fresh === null) return undefined;
    const timer = setTimeout(() => setFresh(null), FRESH_MS);
    return () => clearTimeout(timer);
  }, [fresh]);

  const setPanel = useCallback((next: PanelState | null): void => {
    if (!confirmDiscard(dirty.current)) return;
    dirty.current = false;
    if (next?.kind === 'new') flow.current = { startMs: Date.now(), clicks: 1 };
    else if (next === null || next.kind !== 'edit') flow.current = null;
    setPanelState(next);
    writeHash(next);
  }, []);

  const typeList = useMemo(() => types.data?.device_types ?? [], [types.data]);
  const deviceList = useMemo(() => devices.data?.devices ?? [], [devices.data]);
  const typeNames = useMemo(() => new Map(typeList.map((type) => [type.code, type.name])), [typeList]);
  const deviceNames = useMemo(() => new Map(deviceList.map((device) => [device.id, device.name])), [deviceList]);
  const ruleList = rules.data?.rules ?? [];
  const max = rules.data?.max_enabled_rules ?? null;
  const statusById = new Map((status.data?.rules ?? []).map((row) => [row.rule_id, row]));
  const forwarderDown = status.data !== null && (status.data.rules.length > 0 ? status.data.rules.every((row) => row.metrics === null) : status.data.forwarders.every((f) => f.state === 'unknown'));
  const enabledCount = ruleList.filter((rule) => rule.enabled !== false).length;
  const metrics = [...statusById.values()].map((row) => row.metrics).filter((m) => m !== null);
  const totalEps = metrics.reduce((sum, m) => sum + (m.eps ?? 0), 0);
  const totalBytes = metrics.reduce((sum, m) => sum + (m.bytes_per_sec ?? 0), 0);
  const worst = worstState(metrics.map((m) => m.state));
  const gapsTotal = metrics.reduce((sum, m) => sum + (m.gaps_total ?? 0), 0);
  const statusKnown = status.data !== null && !forwarderDown;

  const rows: readonly TableRow[] = ruleList.map((rule) => {
    const row = statusById.get(rule.rule_id);
    const m = row?.metrics ?? null;
    const state = m?.state ?? (rule.enabled === false ? 'paused' : null);
    const since = m?.disconnected_since == null ? null : Math.round((Date.now() - Date.parse(m.disconnected_since)) / 1000);
    return {
      key: String(rule.rule_id),
      values: {
        state: state === null ? '데이터 없음' : `${STATE_LABELS[state]}${state === 'reconnecting' && since !== null ? ` · ${durationText(since)}` : ''}`,
        state_code: state ?? 'unknown',
        name: rule.name ?? destText(rule),
        dest: destText(rule),
        scope: scopeText(rule.scope, typeNames, deviceNames),
        format: FORMAT_LABELS[rule.format?.kind ?? 'raw'],
        eps: m === null ? null : formatNumber(m.eps ?? null),
        eps_n: m?.eps ?? null,
        latency: m?.e2e_latency_p95_ms == null ? null : `${(m.e2e_latency_p95_ms / 1000).toFixed(1)} s`,
        latency_n: m?.e2e_latency_p95_ms ?? null,
        lag: m === null ? null : (m.lag_seconds ?? 0) === 0 ? '0' : `${durationText(m.lag_seconds ?? 0) ?? ''} · ${countText(m.lag_records ?? null) ?? ''}`,
        hold: m?.hold_ratio == null ? null : `${Math.round(m.hold_ratio * 100)}%`,
        hold_n: m?.hold_ratio ?? null,
        gaps: m === null ? null : (m.gaps_total ?? 0) === 0 ? '0' : `${m.gaps_total ?? 0}개 · 약 ${countText((m.gaps ?? []).reduce((sum, gap) => sum + gap.records, 0)) ?? ''}`,
        gaps_count: m?.gaps_total ?? 0,
      },
    };
  });

  const panelRule = panel === null || panel.kind === 'new' ? null : (ruleList.find((rule) => rule.rule_id === panel.ruleId) ?? null);
  const loadError = rules.error ?? null;
  const openNew = (template: TemplateId = 'tcp'): void => setPanel({ kind: 'new', template });

  const onSaved = (rule: ForwardRule, tested: boolean): void => {
    const measured = flow.current;
    const scope = scopeText(rule.scope, typeNames, deviceNames);
    const time = measured === null ? '' : ` · 클릭 ${measured.clicks} · 걸린 시간 ${clockText(Date.now() - measured.startMs)} / ${clockText(TARGET_MS)}`;
    setSaved(`저장했다 — 지금부터의 ${scope === '전체' ? '' : `${scope} `}로그를 ${destText(rule)}로 보낸다${tested ? '' : ' (테스트 전송 없이 저장)'}${rule.enabled === false ? ' · 꺼 둔 채로' : ''}${time}`);
    dirty.current = false;
    flow.current = null;
    setPanelState(null);
    writeHash(null);
    setFresh(rule.rule_id);
    void runRules();
    void runStatus();
  };

  const toggle = (rule: ForwardRule): void => {
    setActionError(null);
    (rule.enabled === false ? enableForwardRule(rule.rule_id) : disableForwardRule(rule.rule_id)).then(
      () => {
        void runRules();
        void runStatus();
      },
      (error: unknown) => setActionError(error),
    );
  };

  const empty = rules.data !== null && ruleList.length === 0;

  return (
    <ListPanelHost open={panel !== null} wide={panel?.kind === 'new' || panel?.kind === 'edit'}>
      <div
        className="fw-measure"
        onClickCapture={(event) => {
          // 패널 안의 누르기만 센다(목록·메뉴 누르기는 만들기 흐름이 아니다).
          if (flow.current !== null && event.target instanceof Element && event.target.closest('.ds-flyout') !== null) flow.current.clicks += 1;
        }}
      >
        <Page status={loadError === null ? undefined : <ProblemView error={loadError} />}>
          {saved !== null && (
            <p className="acc-banner acc-banner--good" role="status">
              {saved}
              <Button variant="empty" onClick={() => setSaved(null)}>
                닫기
              </Button>
            </p>
          )}
          {forwarderDown && (
            <p className="acc-banner acc-banner--warn" role="status">
              지표를 기다리는 중 — forwarder가 답하지 않는다. 규칙은 저장되지만 돌아올 때까지 보내지 않는다 → <a href={`#${PATHS.monitorSystem}`}>Monitor › 시스템 상태</a>
            </p>
          )}
          {actionError !== null && <ProblemView error={actionError} />}
          <section className="ds-grid ds-grid--tiles-4" aria-label="전송 요약">
            <StatTile label="켜진 규칙" value={rules.data === null ? null : `${enabledCount} / ${max ?? '—'}`} hint="켜진 규칙 상한(FW-D4)" />
            <StatTile label="보내는 양" value={statusKnown ? `${formatNumber(totalEps)} EPS` : null} delta={statusKnown ? (bytesRate(totalBytes) ?? undefined) : undefined} />
            <StatTile
              label="가장 나쁜 상태"
              value={statusKnown ? (worst === null ? '규칙 없음' : STATE_LABELS[worst]) : null}
              tone={worst === 'reconnecting' || worst === 'error' ? 'critical' : worst === 'catching_up' ? 'warning' : 'neutral'}
              toneLabel={worst === 'reconnecting' ? '끊김' : worst === 'error' ? '오류' : worst === 'catching_up' ? '따라잡기' : undefined}
            />
            <StatTile label="잃은 구간" value={statusKnown ? formatNumber(gapsTotal) : null} tone={gapsTotal > 0 ? 'critical' : 'neutral'} toneLabel={gapsTotal > 0 ? '유실' : undefined} />
          </section>
          <div className="ds-g12">
            <Card
              list
              span={12}
              title="전송 규칙"
              meta={`${formatNumber(ruleList.length)}개`}
              hint="수신 원본을 규칙마다 SIEM·보관 서버로 보낸다. 대상이 끊겨도 보류 한도(4시간 또는 spill 50%) 안에서는 잃지 않고, 돌아오면 끊긴 곳부터 보낸다. 새 규칙은 저장한 순간부터 보낸다."
              actions={
                <span className="lp-actions">
                  {cols.settings}
                  {canChange ? (
                    <Button icon="plus" onClick={() => openNew()}>
                      새 전송
                    </Button>
                  ) : (
                    <span className="acc-readonly">읽기 관리자 — 보기만</span>
                  )}
                </span>
              }
            >
              {empty ? (
                <EmptyState title="아직 보내는 곳이 없다" detail={canChange ? '템플릿을 고르면 주소만 넣고 시작한다.' : '전송 규칙은 일반 관리자가 만든다.'} icon="send">
                  {canChange && (
                    <div className="fw-templates fw-templates--empty">
                      {TEMPLATES.filter((template) => template.id !== 'blank').map((template) => (
                        <button key={template.id} type="button" className="fw-template" onClick={() => openNew(template.id)}>
                          <strong>{template.label}</strong>
                          <span>{template.detail}</span>
                        </button>
                      ))}
                    </div>
                  )}
                </EmptyState>
              ) : (
                <DataTable
                  label="전송 규칙"
                  columns={cols.columns}
                  rows={rows}
                  sort={cols.sort}
                  onSortChange={cols.onSortChange}
                  onReorder={cols.onReorder}
        control={cols.control}
                  selectedKey={panel !== null && panel.kind !== 'new' ? String(panel.ruleId) : null}
                  onRowSelect={(row) => {
                    if (panel?.kind === 'view' && String(panel.ruleId) === row.key) return;
                    setPanel({ kind: 'view', ruleId: Number(row.key) });
                  }}
                  rowClassName={(row) => (fresh !== null && row.key === String(fresh) ? 'fw-row--fresh' : undefined)}
                  empty={rules.pending ? '읽는 중…' : '규칙이 없다.'}
                />
              )}
            </Card>
          </div>
        </Page>
        {panel?.kind === 'new' && (
          <RuleEditor
            key={`new-${panel.template}`}
            initial={emptyDraft(panel.template)}
            types={typeList}
            devices={deviceList}
            onDirty={(value) => {
              dirty.current = value;
            }}
            onClose={() => setPanel(null)}
            onSaved={onSaved}
          />
        )}
        {panel?.kind === 'edit' && panelRule !== null && (
          <EditHost
            rule={panelRule}
            typeList={typeList}
            deviceList={deviceList}
            onDirty={(value) => {
              dirty.current = value;
            }}
            onClose={() => setPanel({ kind: 'view', ruleId: panelRule.rule_id })}
            onSaved={onSaved}
          />
        )}
        {(panel?.kind === 'view' || panel?.kind === 'delete') && panelRule !== null && (
          <RulePanel
            key={panelRule.rule_id}
            rule={panelRule}
            status={statusById.get(panelRule.rule_id) ?? null}
            scope={scopeText(panelRule.scope, typeNames, deviceNames)}
            canChange={canChange}
            confirmDelete={panel.kind === 'delete'}
            onClose={() => setPanel(null)}
            onEdit={() => setPanel({ kind: 'edit', ruleId: panelRule.rule_id })}
            onToggle={() => toggle(panelRule)}
            onAskDelete={(ask) => setPanel(ask ? { kind: 'delete', ruleId: panelRule.rule_id } : { kind: 'view', ruleId: panelRule.rule_id })}
            onDeleted={() => {
              setPanel(null);
              setSaved(`지웠다 — ${panelRule.name ?? destText(panelRule)}. 보류가 풀렸다.`);
              void runRules();
              void runStatus();
            }}
          />
        )}
      </div>
    </ListPanelHost>
  );
}

function EditHost({
  rule,
  typeList,
  deviceList,
  onDirty,
  onClose,
  onSaved,
}: {
  readonly rule: ForwardRule;
  readonly typeList: Parameters<typeof RuleEditor>[0]['types'];
  readonly deviceList: Parameters<typeof RuleEditor>[0]['devices'];
  readonly onDirty: (dirty: boolean) => void;
  readonly onClose: () => void;
  readonly onSaved: (rule: ForwardRule, tested: boolean) => void;
}) {
  const draft = draftOf(rule);
  if (draft === null) {
    return (
      <Flyout title={`고치기: ${rule.name ?? destText(rule)}`} label="전송 규칙 고치기" onClose={onClose}>
        <p className="acc-banner acc-banner--warn">이 규칙의 범위는 화면에서 만들 수 없는 조건식이다 — 화면에서 고치면 조건이 바뀌므로 고치지 않는다.</p>
      </Flyout>
    );
  }
  return <RuleEditor key={`edit-${rule.rule_id}`} initial={draft} rule={rule} types={typeList} devices={deviceList} onDirty={onDirty} onClose={onClose} onSaved={onSaved} />;
}

function HoldBar({ ratio }: { readonly ratio: number | null }) {
  if (ratio === null) return <span className="ds-nodata">—</span>;
  const percent = Math.round(Math.min(1, Math.max(0, ratio)) * 100);
  return (
    <span className="fw-hold" role="meter" aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent} aria-label="보류 한도 사용률">
      <span className={percent >= 80 ? 'fw-hold__bar fw-hold__bar--high' : 'fw-hold__bar'} style={{ width: `${percent}%` }} />
      <span className="fw-hold__text">{percent}% · 한도 4시간 또는 spill 50% 중 먼저 닿는 쪽</span>
    </span>
  );
}

function RulePanel({
  rule,
  status,
  scope,
  canChange,
  confirmDelete,
  onClose,
  onEdit,
  onToggle,
  onAskDelete,
  onDeleted,
}: {
  readonly rule: ForwardRule;
  readonly status: ForwardRuleStatus | null;
  readonly scope: string;
  readonly canChange: boolean;
  readonly confirmDelete: boolean;
  readonly onClose: () => void;
  readonly onEdit: () => void;
  readonly onToggle: () => void;
  readonly onAskDelete: (ask: boolean) => void;
  readonly onDeleted: () => void;
}) {
  const [deleting, setDeleting] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const m = status?.metrics ?? null;
  const now = Date.now();
  const box = situation(m, rule, now);
  const state = m?.state ?? (rule.enabled === false ? 'paused' : null);
  const gaps = m?.gaps ?? [];
  const remove = (): void => {
    setDeleting(true);
    deleteForwardRule(rule.rule_id).then(onDeleted, (cause: unknown) => {
      setDeleting(false);
      setError(cause);
    });
  };

  return (
    <Flyout
      title={rule.name ?? destText(rule)}
      label={`전송 규칙: ${rule.name ?? destText(rule)}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          {state === null ? <StatusBadge tone="neutral" label="데이터 없음" /> : <StatusBadge tone={STATE_TONES[state]} label={STATE_LABELS[state]} />}
          <span className="ds-text-muted">#{rule.rule_id} · {destText(rule)}</span>
        </span>
      }
      footer={
        canChange ? (
          <>
            <Button variant="danger" onClick={() => onAskDelete(true)}>
              지우기…
            </Button>
            <Button variant="secondary" onClick={onToggle}>
              {rule.enabled === false ? '켜기' : '끄기'}
            </Button>
            <Button icon="pencil" onClick={onEdit}>
              고치기
            </Button>
          </>
        ) : undefined
      }
    >
      <p className={`acc-banner acc-banner--${box.tone === 'info' ? 'warn' : box.tone}`} role="status">
        <span>
          {box.title}
          {box.todo !== null && (
            <>
              <br />
              {box.todo}
            </>
          )}
        </span>
      </p>
      {error !== null && <ProblemView error={error} />}
      {confirmDelete && (
        <div className="acc-confirm" role="alert">
          <span>지우면 보류가 풀리고 보내던 위치를 잃는다 — 다시 만들면 지금부터만 보낸다.</span>
          <span className="acc-confirm__actions">
            <Button variant="secondary" onClick={() => onAskDelete(false)}>
              취소
            </Button>
            <Button variant="danger" disabled={deleting} onClick={remove}>
              지우기
            </Button>
          </span>
        </div>
      )}
      <div className="lp-section">
        <h3 className="ds-section-title">지금</h3>
        <DetailList
          items={[
            { label: '전송률', value: m === null ? null : `${formatNumber(m.eps ?? null)} EPS · ${bytesRate(m.bytes_per_sec) ?? '—'}` },
            { label: '지연 p95', value: m?.e2e_latency_p95_ms == null ? null : `${(m.e2e_latency_p95_ms / 1000).toFixed(1)} s (목표 5 s)` },
            { label: '적체', value: m === null ? null : `${durationText(m.lag_seconds ?? 0) ?? '—'} · ${countText(m.lag_records ?? null) ?? '—'}` },
            { label: '보낸 건수', value: m === null ? null : countText(m.sent_records_total ?? null) },
            { label: '보내기 실패', value: m === null ? null : formatNumber(m.send_errors_total ?? null) },
            { label: '마지막 오류', value: m?.last_error == null ? null : `${m.last_error}${m.last_error_at == null ? '' : ` · ${formatTimestamp(m.last_error_at)}`}` },
          ]}
        />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">보류 한도</h3>
        <HoldBar ratio={m?.hold_ratio ?? null} />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">잃은 구간 {gaps.length > 0 ? `${m?.gaps_total ?? gaps.length}개` : ''}</h3>
        {gaps.length === 0 ? (
          <p className="ds-text-muted">없음 — 빠진 곳 없이 보냈다.</p>
        ) : (
          <>
            <p className="ds-card__hint">한도를 넘은 앞부분이 지워졌고 남은 곳부터 자동으로 이어 보냈다. 필요하면 검색에서 그 구간을 내보낸다. 건수는 상한이다(범위 밖 레코드 포함).</p>
            <table className="acc-diff">
              <thead>
                <tr>
                  <th>구간(발생 시각 근사)</th>
                  <th>약</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {gaps.map((gap) => {
                  const from = gap.from_time == null ? null : Date.parse(gap.from_time);
                  const to = gap.to_time == null ? null : Date.parse(gap.to_time);
                  return (
                    <tr key={`${gap.generation ?? ''}-${gap.from_offset}`}>
                      <td>
                        {formatTimestamp(gap.from_time ?? null)} ~ {formatTimestamp(gap.to_time ?? null)}
                      </td>
                      <td>{countText(gap.records)}</td>
                      <td>{from !== null && to !== null && <a href={searchLink((rule.scope ?? null) as never, { fromMs: from, toMs: to })}>검색에서 열기</a>}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </>
        )}
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">설정</h3>
        <DetailList
          items={[
            { label: '대상', value: destText(rule) },
            { label: '범위', value: scope },
            { label: '형식', value: FORMAT_LABELS[rule.format?.kind ?? 'raw'] },
            { label: '메시지 구분', value: rule.dest.protocol === 'udp' ? '—(UDP)' : rule.advanced?.framing === 'octet' ? '길이 접두' : '줄바꿈(LF)' },
            { label: '켜짐', value: rule.enabled === false ? '꺼 둠 — 위치를 지키고 보류한다' : '켜짐' },
            { label: '만든 때', value: rule.created_at == null ? null : `${formatTimestamp(rule.created_at)}${rule.created_by == null ? '' : ` · ${rule.created_by}`}` },
          ]}
        />
      </div>
      <p className="lp-actions">
        <a href={`#${PATHS.monitorAlerts}`}>관련 알람 — Monitor › 알람</a>
        <a href={`#${PATHS.accessAudit}`}>감사 기록 — System › 감사 기록</a>
      </p>
      {!canChange && <p className="acc-readonly">읽기 관리자 — 보기만. 켜기·끄기·고치기·지우기는 일반 관리자 이상이다.</p>}
    </Flyout>
  );
}
