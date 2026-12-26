/**
 * 후보 상세의 **격리 보관 원본**(최근 7일)과 **격리분 재처리**(S5, IC-R9·R18, ingest-config.md §4.10).
 *
 * 처음 보는 로그 종류의 원본은 ingest 로컬 디스크에 7일(1 GiB) 보관된다. 검색에는 나오지 않고 관리자만 본다.
 * **조회마다 감사 이벤트가 남는다**(IC-N13) — 그래서 열자마자 읽지 않고 사용자가 "격리분 불러오기"를 누를 때만 읽는다.
 * 요약(줄 수·크기·기간)은 후보 응답에 이미 있어 조회 없이 보인다. 원본은 적대적 입력이라 글자로만 그린다(SampleTable).
 *
 * 격리 원본도 샘플로 고를 수 있다 — 실시간 스트림을 기다리지 않고 지난 7일의 원본으로 매핑을 만들 수 있게(§2.2 2단계).
 * 재처리는 이 후보로 만든 로그 유형을 **적용한 뒤**(후보 `registered`) 한 번만 된다. 결과는 수신 시각을 지켜 저장된다.
 */
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import {
  formatBytes,
  formatNumber,
  formatTimestamp,
  getCandidateQuarantine,
  reprocessCandidateQuarantine,
  type Candidate,
  type LogSample,
  type QuarantineEntry,
  type QuarantinePage,
  type ReprocessState,
} from '@web/api-client';
import { Button, Card, EmptyState, MetricList, ProblemView, StatusBadge, type StatusTone } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';

/** 한 번에 읽는 줄 수. 명세 상한은 200이다. */
const PAGE_SIZE = 50;
/** 재처리가 도는 동안 후보를 다시 읽는 간격. */
const REPROCESS_POLL_MS = 2_000;

const REPROCESS_BADGE: Record<ReprocessState['state'], { readonly tone: StatusTone; readonly label: string }> = {
  none: { tone: 'neutral', label: '재처리 안 함' },
  running: { tone: 'warning', label: '재처리 중' },
  done: { tone: 'good', label: '재처리 끝' },
  failed: { tone: 'critical', label: '재처리 실패' },
};

/**
 * 격리 원본 한 줄을 샘플 모양으로 바꾼다. id는 수신 시각·순번으로 만든다(명세 `LogSample.id` 글자 규칙을 지킨다).
 * 송신지가 없으면(`null`) 빈 글 대신 문서용 주소를 쓰지 않고 `0.0.0.0`으로 둔다 — 모른다는 뜻이다.
 */
export function sampleFromQuarantine(entry: QuarantineEntry, at: number, candidate: Pick<Candidate, 'id' | 'listener'>): LogSample {
  return {
    id: `q${Date.parse(entry.received_at).toString(36)}-${at.toString(36)}`.slice(0, 64),
    candidate_id: candidate.id,
    received_at: entry.received_at,
    sender_ip: entry.source_ip ?? '0.0.0.0',
    listener: { ...candidate.listener },
    raw: entry.raw,
    raw_truncated: entry.raw_truncated,
    size_bytes: entry.size_bytes,
  };
}

/** 재처리를 지금 시킬 수 있는가. 안 되면 이유(버튼 title·안내로 보인다). */
export function reprocessBlocked(candidate: Pick<Candidate, 'status' | 'quarantine' | 'reprocess'>): string | null {
  const state = candidate.reprocess?.state ?? 'none';
  if (state === 'running') return '재처리가 도는 중이다.';
  if (state === 'done') return '이미 재처리했다(후보당 한 번).';
  if (candidate.status !== 'registered') return '이 후보로 만든 로그 유형을 먼저 적용한다.';
  // 요약이 없으면(격리분을 가진 ingest에 닿지 못했다) 모르는 것이다 — 막지 않고 server가 답하게 한다.
  if (candidate.quarantine !== undefined && candidate.quarantine.lines === 0) return '재처리할 격리분이 없다.';
  return null;
}

export function QuarantinePanel({
  candidate,
  canChange = true,
  onReload,
  renderSamples,
}: {
  readonly candidate: Candidate;
  /** 읽기 관리자면 재처리 단추를 끈다(server가 403). 격리분 보기는 읽기 권한이라 그대로 둔다. */
  readonly canChange?: boolean;
  /** 재처리 상태를 보려고 후보를 다시 읽는다. */
  readonly onReload: () => void;
  /** 원본 표(Workbench의 SampleTable — 샘플 고르기 포함). 같은 표를 써야 실시간 원본과 고르는 법이 같다. */
  readonly renderSamples: (samples: readonly LogSample[], empty: ReactNode) => ReactNode;
}) {
  const [pages, setPages] = useState<readonly QuarantinePage[]>([]);
  const load = useRequest(
    useCallback((signal: AbortSignal, cursor: string | undefined) => getCandidateQuarantine(candidate.id, { cursor, limit: PAGE_SIZE }, { signal }), [candidate.id]),
  );
  const reprocess = useRequest(useCallback((signal: AbortSignal) => reprocessCandidateQuarantine(candidate.id, { signal }), [candidate.id]));
  const { data: loaded } = load;
  useEffect(() => {
    if (loaded !== null) setPages((current) => (current.some((page) => page === loaded) ? current : [...current, loaded]));
  }, [loaded]);
  const { data: started } = reprocess;
  useEffect(() => {
    if (started !== null) onReload();
  }, [started, onReload]);

  const last = pages[pages.length - 1];
  // 후보 응답이 요약·재처리 상태를 생략할 수 있다(명세: 격리분을 가진 ingest에 닿지 못하면). 불러온 쪽의 값으로 메운다.
  const state = candidate.reprocess ?? last?.reprocess ?? { state: 'none' as const };
  useEffect(() => {
    if (state.state !== 'running') return undefined;
    const timer = setInterval(onReload, REPROCESS_POLL_MS);
    return () => clearInterval(timer);
  }, [state.state, onReload]);

  const summary = candidate.quarantine ?? last?.summary;
  /** 남은 줄을 아는가. 모르면 불러오기를 막지 않고 빈 상태도 그리지 않는다. */
  const known = summary !== undefined;
  const samples = pages.flatMap((page, pageAt) => page.entries.map((entry, at) => sampleFromQuarantine(entry, pageAt * PAGE_SIZE + at, candidate)));
  const blocked = reprocessBlocked({ ...candidate, quarantine: summary, reprocess: state });
  const badge = REPROCESS_BADGE[state.state];

  return (
    <Card
      title="격리 보관 원본 · 최근 7일"
      span={12}
      meta={
        <span className="ob-inline">
          <StatusBadge tone={badge.tone} label={badge.label} title={state.error ?? undefined} />
          {last?.partial === true && <StatusBadge tone="warning" label="일부 ingest만 응답" />}
        </span>
      }
      hint="등록 장비가 보냈지만 그 장비의 로그 유형에 맞는 모듈이 없던 줄이다. 검색에는 나오지 않는다. 불러올 때마다 감사 기록이 남는다. 로그 유형을 적용한 뒤 '격리분 재처리'를 누르면 이 원본을 새 로그 유형으로 다시 읽어 저장한다(수신 시각 유지, 한 번만)."
      actions={
        <span className="ob-inline">
          <Button variant="secondary" disabled={load.pending || (known && summary.lines === 0)} onClick={() => {
            setPages([]);
            void load.run(undefined);
          }}>
            {load.pending && pages.length === 0 ? '불러오는 중' : pages.length === 0 ? '격리분 불러오기' : '처음부터 다시'}
          </Button>
          <Button disabled={!canChange || blocked !== null || reprocess.pending} title={!canChange ? '읽기 관리자는 바꿀 수 없다(일반 관리자 이상)' : (blocked ?? '격리 원본을 적용된 로그 유형으로 다시 읽어 저장한다')} onClick={() => void reprocess.run()}>
            {reprocess.pending ? '시작하는 중' : '격리분 재처리'}
          </Button>
        </span>
      }
    >
      <MetricList
        items={[
          {
            label: '남은 줄',
            value: summary === undefined ? '모름' : formatNumber(summary.lines),
            hint: summary === undefined ? '요약을 받지 못했다 — 불러오면 보인다' : formatBytes(summary.bytes),
          },
          {
            label: '기간',
            value:
              summary?.oldest_received_at == null || summary.newest_received_at == null
                ? summary === undefined
                  ? '모름'
                  : '없음'
                : `${formatTimestamp(summary.oldest_received_at)} → ${formatTimestamp(summary.newest_received_at)}`,
          },
          ...(state.state === 'none'
            ? []
            : [
                {
                  label: '재처리',
                  value: `${formatNumber(state.lines_done)} / ${formatNumber(state.lines_total)}줄`,
                  hint:
                    state.state === 'done'
                      ? `끝 ${state.finished_at == null ? '' : formatTimestamp(state.finished_at)} · 여전히 맞지 않은 줄 ${formatNumber(state.lines_unmatched)}`
                      : state.error ?? undefined,
                },
              ]),
        ]}
      />
      {blocked !== null && state.state === 'none' && (!known || summary.lines > 0) && <p className="ds-card__hint">{blocked}</p>}
      {load.error !== null && <ProblemView error={load.error} />}
      {reprocess.error !== null && <ProblemView error={reprocess.error} />}
      {pages.length > 0 &&
        renderSamples(
          samples,
          <EmptyState title="격리분이 없다" detail="지난 7일 동안 이 후보의 원본이 들어오지 않았거나, 재처리로 지워졌다." />,
        )}
      {pages.length === 0 && known && summary.lines === 0 && (
        <EmptyState title="격리분이 없다" detail="지난 7일 동안 이 후보의 원본이 들어오지 않았거나, 재처리로 지워졌다. 7일이 지난 원본은 지운 건수로만 남는다." />
      )}
      {last?.page.has_more === true && (
        <Button variant="secondary" disabled={load.pending} onClick={() => void load.run(last.page.next_cursor ?? undefined)}>
          {load.pending ? '불러오는 중' : `더 보기 (${formatNumber(samples.length)} / ${formatNumber(summary?.lines)})`}
        </Button>
      )}
    </Card>
  );
}
