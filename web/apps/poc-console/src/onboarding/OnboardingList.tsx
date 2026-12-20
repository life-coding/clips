/**
 * 목록: 미등록 후보(카운터) | 등록됨 (docs/ui/log-onboarding.md §3.1).
 *
 * 후보 카운터는 5초마다 다시 읽는다. 원본은 여기서 받지 않는다 — 후보를 열면 그 후보의 스트림만 구독한다.
 */
import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  formatNumber,
  formatTimestamp,
  listCandidates,
  listLogTypes,
  setCandidateStatus,
  type Candidate,
  type CandidateStatus,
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
  ProblemView,
  Page,
  Skeleton,
  StatTile,
  StatusBadge,
  Tabs,
  ToolbarSlot,
  type StatusTone,
} from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { HelpIcon } from './HelpIcon.tsx';
import { viewHref } from './model.ts';

const COUNTER_REFRESH_MS = 5_000;

const STATUS_LABELS: Record<CandidateStatus, string> = { new: '새로 보임', ignored: '무시함', drafting: '초안 있음', registered: '등록됨' };
const STATUS_TONES: Record<CandidateStatus, StatusTone> = { new: 'warning', ignored: 'neutral', drafting: 'neutral', registered: 'good' };

const FORMAT_LABELS: Record<Candidate['format'], string> = { cef: 'CEF', leef: 'LEEF', json: 'JSON', csv: 'CSV', kv: 'key=value', unknown: '알 수 없음' };

/** 열 차례(docs/ui/list-screen.md). 사용자가 순서·보임을 바꾸면 남는다. */
const LOG_TYPE_COLUMNS: readonly TableColumn[] = [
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

  const totals = useMemo(
    () => ({
      fresh: list.filter((candidate) => candidate.status === 'new').length,
      events: list.reduce((sum, candidate) => sum + candidate.event_count, 0),
      drafts: types.filter((logType) => logType.draft_version !== null).length,
    }),
    [list, types],
  );

  const onIgnore = async (id: string): Promise<void> => {
    await ignore.run(id);
    await runCandidates();
  };

  return (
    <Page
      toolbar={
        <>
          <ToolbarSlot>
            <Tabs
              label="목록"
              selected={tab}
              onSelect={onTab}
              tabs={[
                { id: 'candidates', label: `미등록 후보 ${list.length}`, icon: 'inbox' },
                { id: 'registered', label: `등록됨 ${types.length}`, icon: 'list-plus' },
              ]}
            />
            <HelpIcon topic="candidates" />
          </ToolbarSlot>
          {candidates.data !== null && (
            <ToolbarSlot end>
              <span className="ds-text-muted ob-meta">카운터 시작 {formatTimestamp(candidates.data.counters.since)}</span>
            </ToolbarSlot>
          )}
        </>
      }
    >
    <div className="ds-g12">
      <div className="ds-span-12 ds-grid ds-grid--tiles-4 ob-tiles">
      <StatTileCell label="미등록 후보" value={candidates.data === null ? null : totals.fresh} tone={totals.fresh > 0 ? 'warning' : undefined} />
      <StatTileCell label="미등록 건수" value={candidates.data === null ? null : totals.events} help />
      <StatTileCell label="초안" value={logTypes.data === null ? null : totals.drafts} />
      <StatTileCell label="등록된 유형" value={logTypes.data === null ? null : types.length} />
      </div>

      {tab === 'candidates' ? (
        <Card title="미등록 후보" span={12} meta={candidates.pending ? '갱신 중' : undefined}>
          {candidates.error !== null && <ProblemView error={candidates.error} />}
          {ignore.error !== null && <ProblemView error={ignore.error} />}
          {candidates.data === null && candidates.error === null ? (
            <Skeleton lines={4} label="미등록 후보를 불러오는 중" />
          ) : list.length === 0 ? (
            <EmptyState icon="inbox" title="미등록 로그가 없다" detail="들어오는 로그가 모두 등록된 유형으로 식별되고 있다." />
          ) : (
            <CandidateTable candidates={list} onIgnore={(id) => void onIgnore(id)} />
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
              actions={logTypeCols.settings}
            />
          }
        >
          {logTypes.error !== null && <ProblemView error={logTypes.error} />}
          {logTypes.data === null && logTypes.error === null ? (
            <Skeleton lines={4} label="로그 유형을 불러오는 중" />
          ) : (
            <DataTable
              columns={logTypeCols.columns}
              sort={logTypeCols.sort}
              onSortChange={logTypeCols.onSortChange}
              onReorder={logTypeCols.onReorder}
              pageSize={LIST_PAGE_SIZE}
              rows={shownLogTypes}
              rowLink={(row) => ({ href: viewHref({ kind: 'logType', logTypeId: row.key }), label: '열기' })}
              empty={<EmptyState icon="list-plus" title="등록된 로그 유형이 없다" />}
            />
          )}
        </Card>
      )}
    </div>
    </Page>
  );
}

function StatTileCell({ label, value, tone, help }: { readonly label: string; readonly value: number | null; readonly tone?: 'warning'; readonly help?: boolean }) {
  // 타일이 곧 그리드 칸이다(감싸지 않는다). 그래야 같은 줄 타일 높이가 같아진다(레이아웃 규칙 3).
  return (
    <StatTile
      label={label}
      value={value === null ? null : formatNumber(value)}
      kpi
      tone={tone}
      toneLabel={tone === undefined ? undefined : '확인'}
      labelExtra={help === true ? <HelpIcon topic="unmatchedCount" /> : undefined}
    />
  );
}

function CandidateTable({ candidates, onIgnore }: { readonly candidates: readonly Candidate[]; readonly onIgnore: (id: string) => void }) {
  return (
    <div className="ds-table-wrap">
      <table className="ds-table">
        <thead>
          <tr>
            <th scope="col">상태</th>
            <th scope="col">형식</th>
            <th scope="col">헤더 패턴</th>
            <th scope="col">리스너</th>
            <th scope="col">송신지</th>
            <th scope="col" className="th--numeric">건수</th>
            <th scope="col">처음</th>
            <th scope="col">마지막</th>
            <th scope="col" aria-label="동작" />
          </tr>
        </thead>
        <tbody>
          {candidates.map((candidate) => (
            <tr key={candidate.id}>
              <td>
                <StatusBadge tone={STATUS_TONES[candidate.status]} label={STATUS_LABELS[candidate.status]} />
              </td>
              <td>{FORMAT_LABELS[candidate.format]}</td>
              <td className="ob-mono ob-ellipsis" title={candidate.signature}>
                {candidate.signature}
              </td>
              <td>
                {candidate.listener.protocol}:{candidate.listener.port}
              </td>
              <td title={candidate.senders.join(', ')}>
                {candidate.senders[0] ?? '—'}
                {candidate.sender_count > 1 && <span className="ds-text-muted"> 외 {candidate.sender_count - 1}</span>}
              </td>
              <td className="td--numeric">{formatNumber(candidate.event_count)}</td>
              <td>{formatTimestamp(candidate.first_seen)}</td>
              <td>{formatTimestamp(candidate.last_seen)}</td>
              <td className="ob-actions">
                <a className="ds-table__link" href={viewHref(candidate.log_type_id === null ? { kind: 'candidate', candidateId: candidate.id } : { kind: 'logType', logTypeId: candidate.log_type_id })}>
                  {candidate.log_type_id === null ? '매핑 만들기' : '초안 열기'}
                </a>
                {candidate.status === 'new' && (
                  <Button variant="secondary" onClick={() => onIgnore(candidate.id)}>
                    무시
                  </Button>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
