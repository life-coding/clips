/**
 * 목록: 미등록 후보(카운터) | 등록됨 (docs/ui/log-onboarding.md §3.1).
 *
 * 후보 카운터는 5초마다 다시 읽는다. 원본은 여기서 받지 않는다 — 후보를 열면 그 후보의 스트림만 구독한다.
 *
 * J36(사용자 피드백 2026-12-23): 위의 상태 타일 4칸을 없앴다 — 숫자는 탭에만 둔다. "미등록 건수"는 무엇을 센 것인지
 * 헷갈려 뺐고, 초안은 1개 이상일 때만 탭 옆에 작게 보인다. 행을 누르면 **오른쪽 패널**에 상세가 열리고(알람과 같은 틀),
 * 무시·매핑 만들기·매핑 편집으로 이어진다. 매핑 편집 자체는 원본 스트림·샘플·미리보기 표가 함께 필요한 넓은 작업이라
 * 작업대(같은 경로의 `?c=`·`?t=`)에 남긴다. 읽기 관리자(`change` 없음)는 바꾸는 단추를 보지 않는다.
 */
import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  formatNumber,
  formatTimestamp,
  getLogType,
  listActivations,
  listCandidates,
  listLogTypes,
  listMappingVersions,
  setCandidateStatus,
  type Candidate,
  type CandidateStatus,
  type LogType,
} from '@web/api-client';
import {
  Button,
  Card,
  DataTable,
  ListToolbar,
  matchesFilter,
  useTableColumns,
  type TableColumn,
  type TableRow,
  EmptyState,
  Flyout,
  ProblemView,
  Page,
  Skeleton,
  StatusBadge,
  Tabs,
  ToolbarSlot,
  type StatusTone,
  sanitizeCell,
} from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { HelpIcon } from './HelpIcon.tsx';
import { viewHref } from './model.ts';
import { DetailList, ListPanelHost, useCanChange } from '../pages/ListPanel.tsx';

const COUNTER_REFRESH_MS = 5_000;

const STATUS_LABELS: Record<CandidateStatus, string> = { new: '새로 보임', ignored: '무시함', drafting: '초안 있음', registered: '등록됨' };
const STATUS_TONES: Record<CandidateStatus, StatusTone> = { new: 'warning', ignored: 'neutral', drafting: 'neutral', registered: 'good' };

const FORMAT_LABELS: Record<Candidate['format'], string> = { cef: 'CEF', leef: 'LEEF', json: 'JSON', csv: 'CSV', kv: 'key=value', unknown: '알 수 없음' };

/** 열 차례(docs/ui/list-screen.md). 사용자가 순서·보임을 바꾸면 남는다. */
const LOG_TYPE_COLUMNS: readonly TableColumn[] = [
  // 행을 한 번 누르면(또는 Enter) 옆 패널에 상세가 열린다 — DataTable `onRowSelect`(J38).
  { key: 'name', label: '이름' },
  { key: 'source', label: '출처' },
  { key: 'class', label: 'OCSF class' },
  { key: 'format', label: '형식' },
  { key: 'active', label: '활성', numeric: true },
  { key: 'draft', label: '초안', numeric: true },
  { key: 'origin', label: '기원' },
  { key: 'module', label: 'module_id', numeric: true },
];

/** 한 쪽에 보일 행 수. 목록 화면은 모두 같은 값을 쓴다(list-screen.md §5.3). */
const LIST_PAGE_SIZE = 25;

export function OnboardingList({ tab, onTab }: { readonly tab: 'candidates' | 'registered'; readonly onTab: (tab: 'candidates' | 'registered') => void }) {
  const candidates = useRequest(useCallback((signal: AbortSignal) => listCandidates({}, { signal }), []));
  const logTypes = useRequest(useCallback((signal: AbortSignal) => listLogTypes({ limit: 1000 }, { signal }), []));
  const ignore = useRequest(useCallback((_signal: AbortSignal, id: string) => setCandidateStatus(id, 'ignored'), []));
  const canChange = useCanChange();
  /** 옆 패널: 후보 하나 또는 로그 유형 하나. 탭을 바꾸면 닫는다(다른 목록의 행이라). 폼이 없어 미저장 확인이 필요 없다. */
  const [panel, setPanel] = useState<{ readonly kind: 'candidate' | 'logType'; readonly id: string } | null>(null);

  const { run: runCandidates } = candidates;
  const { run: runLogTypes } = logTypes;
  useEffect(() => {
    void runCandidates();
    void runLogTypes();
    const timer = setInterval(() => void runCandidates(), COUNTER_REFRESH_MS);
    return () => clearInterval(timer);
  }, [runCandidates, runLogTypes]);

  const list = useMemo(() => candidates.data?.candidates ?? [], [candidates.data]);
  const types = useMemo(() => logTypes.data?.log_types ?? [], [logTypes.data]);
  const logTypeCols = useTableColumns('log-types', LOG_TYPE_COLUMNS);
  const [typeFilter, setTypeFilter] = useState('');
  const logTypeRows: readonly TableRow[] = useMemo(
    () =>
      types.map((logType) => ({
        key: logType.id,
        values: {
          name: logType.display_name,
          source: [logType.source.product_name, logType.source.log_name].filter(Boolean).join(' / '),
          class: `${logType.class_name} (${logType.class_uid})`,
          format: FORMAT_LABELS[logType.format],
          active: logType.active_version,
          draft: logType.draft_version,
          origin: logType.origin === 'builtin' ? '기본' : '사용자',
          module: logType.module_id,
        },
      })),
    [types],
  );
  const shownLogTypes = useMemo(
    () => logTypeRows.filter((row) => matchesFilter([row.values.name as string, row.values.source as string, row.values.class as string, row.values.format as string], typeFilter)),
    [logTypeRows, typeFilter],
  );

  // 초안이 있는 유형 수. 0이면 아무것도 보이지 않는다(사용자 피드백 2026-12-23).
  const drafts = useMemo(() => types.filter((logType) => logType.draft_version !== null).length, [types]);
  const panelCandidate = panel?.kind === 'candidate' ? (list.find((candidate) => candidate.id === panel.id) ?? null) : null;
  const panelLogType = panel?.kind === 'logType' ? (types.find((logType) => logType.id === panel.id) ?? null) : null;

  const onIgnore = async (id: string): Promise<void> => {
    await ignore.run(id);
    await runCandidates();
  };

  return (
    <ListPanelHost open={panelCandidate !== null || panelLogType !== null}>
    <Page
      toolbar={
        <>
          <ToolbarSlot>
            <Tabs
              label="목록"
              selected={tab}
              onSelect={(next) => {
                setPanel(null);
                onTab(next);
              }}
              tabs={[
                { id: 'candidates', label: `미등록 후보 ${list.length}`, icon: 'inbox' },
                { id: 'registered', label: `등록됨 ${types.length}`, icon: 'list-plus' },
              ]}
            />
            <HelpIcon topic="candidates" />
            {drafts > 0 && (
              <span className="ob-drafts" title="매핑 초안을 저장했지만 아직 적용하지 않은 로그 유형 수. 등록됨 탭의 '초안' 열에 버전이 있다.">
                초안 {formatNumber(drafts)}
              </span>
            )}
          </ToolbarSlot>
          <ToolbarSlot end>
            {candidates.data !== null && <span className="ds-text-muted ob-meta">카운터 시작 {formatTimestamp(candidates.data.counters.since)}</span>}
            {canChange && (
              // J44: 장비 로그 몇 줄을 붙여넣어 새 형식을 정의한다(미등록 후보가 없어도 시작할 수 있다).
              <a className="ds-button" href={viewHref({ kind: 'paste' })} title="장비 로그 몇 줄을 붙여넣으면 칸을 나누고 매핑을 제안한다">
                새 형식
              </a>
            )}
          </ToolbarSlot>
        </>
      }
    >
    <div className="ds-g12">

      {tab === 'candidates' ? (
        <Card list title="미등록 후보" span={12} meta={candidates.pending ? '갱신 중' : undefined}>
          {candidates.error !== null && <ProblemView error={candidates.error} />}
          {ignore.error !== null && <ProblemView error={ignore.error} />}
          {candidates.data === null && candidates.error === null ? (
            <Skeleton lines={4} label="미등록 후보를 불러오는 중" />
          ) : list.length === 0 ? (
            <EmptyState icon="inbox" title="미등록 로그가 없다" detail="들어오는 로그가 모두 등록된 유형으로 식별되고 있다." />
          ) : (
            <CandidateTable
              candidates={list}
              canChange={canChange}
              selectedId={panel?.kind === 'candidate' ? panel.id : null}
              onOpen={(id) => setPanel({ kind: 'candidate', id })}
              onIgnore={(id) => void onIgnore(id)}
            />
          )}
        </Card>
      ) : (
        <Card
          title="등록된 로그 유형"
          span={12}
          // 개수는 한 곳에서만(list-screen.md §3.2).
          meta={typeFilter === '' ? `${logTypeRows.length}개` : `${logTypeRows.length}개 중 ${shownLogTypes.length}개`}
          actions={
            <ListToolbar
              search={{ value: typeFilter, onChange: setTypeFilter, fields: '이름 · 출처 · OCSF class · 형식', total: logTypeRows.length, shown: shownLogTypes.length }}
            />
          }
        >
          {logTypes.error !== null && <ProblemView error={logTypes.error} />}
          {logTypes.data === null && logTypes.error === null ? (
            <Skeleton lines={4} label="로그 유형을 불러오는 중" />
          ) : (
            <DataTable
              label="등록된 로그 유형"
              columns={logTypeCols.columns}
              selectedKey={panel?.kind === 'logType' ? panel.id : null}
              onRowSelect={(row) => setPanel({ kind: 'logType', id: row.key })}
              sort={logTypeCols.sort}
              onSortChange={logTypeCols.onSortChange}
              onReorder={logTypeCols.onReorder}
        control={logTypeCols.control}
              pageSize={LIST_PAGE_SIZE}
              rows={shownLogTypes}
              // 매핑 편집은 넓은 작업대로 간다(이 화면을 떠난다). 상세는 행을 눌러 옆 패널에서 본다.
              rowLink={(row) => ({ href: viewHref({ kind: 'logType', logTypeId: row.key }), label: canChange ? '매핑 편집' : '매핑 보기' })}
              empty={<EmptyState icon="list-plus" title="등록된 로그 유형이 없다" />}
            />
          )}
        </Card>
      )}
    </div>
    </Page>
      {panelCandidate !== null && (
        <CandidatePanel key={`c-${panelCandidate.id}`} candidate={panelCandidate} canChange={canChange} pending={ignore.pending} onIgnore={(id) => void onIgnore(id)} onClose={() => setPanel(null)} />
      )}
      {panelLogType !== null && <LogTypePanel key={`t-${panelLogType.id}`} logType={panelLogType} canChange={canChange} onClose={() => setPanel(null)} />}
    </ListPanelHost>
  );
}

/** 후보의 다음 일: 초안이 없으면 매핑 만들기, 있으면 그 초안 열기. 둘 다 작업대로 간다. */
function candidateHref(candidate: Candidate): string {
  return viewHref(candidate.log_type_id === null ? { kind: 'candidate', candidateId: candidate.id } : { kind: 'logType', logTypeId: candidate.log_type_id });
}

/**
 * 후보 표의 열. 처음에는 server가 정한 차례(마지막으로 본 순)이고, 열 머리를 누르면 정렬한다(누르기 세 번째에 원래 차례로).
 * 기본 여섯 — 리스너·처음은 숨겨 두고 열 머리 `⋮`에서 켠다.
 */
const CANDIDATE_COLUMNS: readonly TableColumn[] = [
  // 칸 값은 라벨(거르기·묶기가 그 글을 보인다), 배지 색은 코드로.
  { key: 'status', label: '상태', render: (value, row) => <StatusBadge tone={STATUS_TONES[row.values.status_code as CandidateStatus]} label={String(value)} /> },
  { key: 'format', label: '형식' },
  // 헤더 패턴은 장비가 보낸 값에서 나왔다 — 제어문자를 다듬어 글자로만 그린다.
  {
    key: 'signature',
    label: '헤더 패턴',
    render: (value) => {
      const text = sanitizeCell(value) ?? '';
      return (
        <span className="ob-mono" title={text}>
          {text}
        </span>
      );
    },
  },
  { key: 'listener', label: '리스너', defaultHidden: true },
  {
    key: 'senders',
    label: '송신지',
    render: (_value, row) => {
      const candidate = row.values.candidate as Candidate;
      return (
        <span title={candidate.senders.join(', ')}>
          {candidate.senders[0] ?? '—'}
          {candidate.sender_count > 1 && <span className="ds-text-muted"> 외 {candidate.sender_count - 1}</span>}
        </span>
      );
    },
  },
  { key: 'count', label: '건수', numeric: true, render: (value) => formatNumber(value as number) },
  { key: 'first', label: '처음', defaultHidden: true },
  { key: 'last', label: '마지막' },
];

function CandidateTable({
  candidates,
  canChange,
  selectedId,
  onOpen,
  onIgnore,
}: {
  readonly candidates: readonly Candidate[];
  readonly canChange: boolean;
  /** 옆 패널에 열린 후보. 그 행에 띠를 그린다. */
  readonly selectedId: string | null;
  readonly onOpen: (id: string) => void;
  readonly onIgnore: (id: string) => void;
}) {
  // 후보 목록은 server가 쪽을 나눠 준다(PageInfo) — 받은 쪽만 거르면 틀린 답이라 열 거르기는 끈다.
  const cols = useTableColumns('log-candidates', CANDIDATE_COLUMNS, { filterable: false });
  const rows: readonly TableRow[] = candidates.map((candidate) => ({
    key: candidate.id,
    values: {
      candidate,
      status: STATUS_LABELS[candidate.status],
      status_code: candidate.status,
      format: FORMAT_LABELS[candidate.format],
      signature: candidate.signature,
      listener: `${candidate.listener.protocol}:${candidate.listener.port}`,
      senders: candidate.senders[0] ?? null,
      count: candidate.event_count,
      first: formatTimestamp(candidate.first_seen),
      last: formatTimestamp(candidate.last_seen),
    },
  }));
  const byKey = new Map(candidates.map((candidate) => [candidate.id, candidate]));
  return (
    <DataTable
      label="미등록 후보"
      columns={cols.columns}
      sort={cols.sort}
      onSortChange={cols.onSortChange}
      onReorder={cols.onReorder}
      control={cols.control}
      rows={rows}
      selectedKey={selectedId}
      onRowSelect={(row) => onOpen(row.key)}
      detailTitle={(row) => `후보 ${String(row.values.signature).slice(0, 40)}`}
      empty={null}
      rowActions={(row) => {
        const candidate = byKey.get(row.key);
        if (candidate === undefined || !canChange) return null;
        return (
          <span className="ob-actions">
            <a className="ds-table__link" href={candidateHref(candidate)}>
              {candidate.log_type_id === null ? '매핑 만들기' : '초안 열기'}
            </a>
            {candidate.status === 'new' && (
              <Button variant="secondary" onClick={() => onIgnore(candidate.id)}>
                무시
              </Button>
            )}
          </span>
        );
      }}
    />
  );
}

/** 미등록 후보 상세(옆 패널). 목록 행 값 그대로 — 원본은 여기서 받지 않는다(작업대에서 그 후보의 스트림만 연다). */
function CandidatePanel({
  candidate,
  canChange,
  pending,
  onIgnore,
  onClose,
}: {
  readonly candidate: Candidate;
  readonly canChange: boolean;
  readonly pending: boolean;
  readonly onIgnore: (id: string) => void;
  readonly onClose: () => void;
}) {
  return (
    <Flyout
      title={candidate.suggested_name ?? `${FORMAT_LABELS[candidate.format]} 후보`}
      label={`미등록 후보 상세: ${candidate.id}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={STATUS_TONES[candidate.status]} label={STATUS_LABELS[candidate.status]} />
          <span className="ds-text-muted">
            {candidate.listener.protocol}:{candidate.listener.port}
          </span>
        </span>
      }
      footer={
        canChange ? (
          <>
            {candidate.status === 'new' && (
              <Button variant="secondary" disabled={pending} onClick={() => onIgnore(candidate.id)} title="목록에서 흐리게 둔다. 같은 모양의 로그가 다시 와도 새로 알리지 않는다.">
                무시
              </Button>
            )}
            <a className="ds-button" href={candidateHref(candidate)}>
              {candidate.log_type_id === null ? '매핑 만들기' : '초안 열기'}
            </a>
          </>
        ) : undefined
      }
    >
      <div className="lp-section">
        <DetailList
          items={[
            { label: '헤더 패턴', value: <span className="ob-mono">{candidate.signature}</span> },
            { label: '형식', value: `${FORMAT_LABELS[candidate.format]} (확신 ${candidate.format_confidence})` },
            { label: '건수', value: formatNumber(candidate.event_count) },
            { label: '송신지', value: `${candidate.senders.join(', ')}${candidate.sender_count > candidate.senders.length ? ` 외 ${formatNumber(candidate.sender_count - candidate.senders.length)}` : ''}` },
            { label: '처음', value: formatTimestamp(candidate.first_seen) },
            { label: '마지막', value: formatTimestamp(candidate.last_seen) },
            { label: '초안', value: candidate.log_type_id ?? '없음' },
          ]}
        />
      </div>
      <p className="ds-card__hint lp-section">
        매핑은 작업대에서 만든다 — 이 후보로 들어오는 원본을 실시간으로 받아 샘플을 고르고, 제안·미리보기를 넓은 표로 본다.
        {!canChange && ' 읽기 관리자는 볼 수만 있다.'}
      </p>
    </Flyout>
  );
}

/** 등록된 로그 유형 상세(옆 패널): 지금 적용 버전·초안·버전 이력·최근 적용. 매핑 편집은 작업대로 이어진다. */
function LogTypePanel({ logType, canChange, onClose }: { readonly logType: LogType; readonly canChange: boolean; readonly onClose: () => void }) {
  const versions = useRequest(useCallback((signal: AbortSignal, id: string) => listMappingVersions(id, { signal }), []));
  const activations = useRequest(useCallback((signal: AbortSignal, id: string) => listActivations(id, { signal }), []));
  const detail = useRequest(useCallback((signal: AbortSignal, id: string) => getLogType(id, { signal }), []));
  const { run: runVersions } = versions;
  const { run: runActivations } = activations;
  const { run: runDetail } = detail;
  useEffect(() => {
    void runDetail(logType.id);
    void runVersions(logType.id);
    void runActivations(logType.id);
  }, [logType.id, runDetail, runVersions, runActivations]);
  const source = [logType.source.vendor_name, logType.source.product_name, logType.source.log_name].filter(Boolean).join(' / ');
  const recent = (activations.data?.activations ?? []).slice(0, 5);
  const draftIssues = detail.data?.draft?.issues.filter((issue) => issue.severity === 'error').length ?? null;

  return (
    <Flyout
      title={logType.display_name}
      label={`로그 유형 상세: ${logType.display_name}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={logType.active_version === null ? 'warning' : 'good'} label={logType.active_version === null ? '적용 전' : `v${logType.active_version} 적용 중`} />
          {logType.draft_version !== null && <StatusBadge tone="neutral" label={`초안 v${logType.draft_version}`} />}
          <span className="ds-text-muted">{logType.origin === 'builtin' ? '기본 제공' : '사용자 등록'}</span>
        </span>
      }
      footer={
        <a className="ds-button" href={viewHref({ kind: 'logType', logTypeId: logType.id })}>
          {canChange ? (logType.draft_version === null ? '매핑 편집' : '초안 이어서 편집') : '매핑 보기'}
        </a>
      }
    >
      <div className="lp-section">
        <DetailList
          items={[
            { label: 'ID', value: <span className="ob-mono">{logType.id}</span> },
            { label: '출처', value: source },
            { label: 'OCSF class', value: `${logType.class_name} (${logType.class_uid})` },
            { label: '형식', value: FORMAT_LABELS[logType.format] },
            { label: 'module_id', value: logType.module_id === null ? null : String(logType.module_id) },
            { label: '고친 시각', value: formatTimestamp(logType.updated_at) },
            ...(draftIssues === null ? [] : [{ label: '초안 오류', value: draftIssues === 0 ? '없음' : `${formatNumber(draftIssues)}건 — 적용 전에 고친다` }]),
          ]}
        />
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">버전</h3>
        {versions.error !== null && <ProblemView error={versions.error} />}
        {versions.data === null && versions.error === null ? (
          <Skeleton lines={2} label="버전을 불러오는 중" />
        ) : (
          <DetailList
            items={(versions.data?.versions ?? []).map((version) => ({
              label: `v${version.version} · ${version.state}`,
              value: `${formatTimestamp(version.created_at)} · ${version.created_by}${version.comment === null ? '' : ` · ${version.comment}`}${version.issue_count > 0 ? ` · 오류 ${version.issue_count}` : ''}`,
            }))}
          />
        )}
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">최근 적용</h3>
        {activations.error !== null && <ProblemView error={activations.error} />}
        {recent.length === 0 ? (
          <p className="ds-card__hint">{activations.data === null ? '불러오는 중' : '적용한 적이 없다.'}</p>
        ) : (
          <DetailList
            items={recent.map((entry) => ({
              label: `${entry.kind === 'rollback' ? '되돌림' : '적용'} v${entry.version}`,
              value: `${entry.status === 'applied' ? '반영됨' : entry.status === 'failed' ? `실패 — ${entry.detail ?? ''}` : '반영 대기'} · ${formatTimestamp(entry.requested_at)} · ${entry.requested_by}`,
            }))}
          />
        )}
      </div>
    </Flyout>
  );
}
