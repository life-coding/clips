/**
 * 작업대: 후보(실시간 원본 → 샘플 → 제안) 또는 로그 유형(초안 샘플)에서 시작해 편집 → 미리보기 → 저장·적용
 * (docs/ui/log-onboarding.md §3.2~§3.5).
 *
 * 실시간 원본은 server에 남지 않는다. 이 화면이 가진 것은 브라우저 버퍼(스트림)와 고른 샘플뿐이고, 고른 샘플만
 * 초안과 함께 저장된다(§2.1). 화면을 떠나면 버퍼는 사라진다. 지난 7일의 원본은 ingest가 격리 보관한 것을
 * 관리자가 불러와 본다(S5, QuarantinePanel).
 */
import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import {
  ApiError,
  DRAFT_SAMPLE_BYTES_LIMIT,
  DRAFT_SAMPLE_LIMIT,
  PREVIEW_SAMPLE_LIMIT,
  SUGGESTION_SAMPLE_LIMIT,
  activateMappingVersion,
  createLogType,
  errorCount,
  formatBytes,
  formatNumber,
  formatRatio,
  formatTimestamp,
  getCandidate,
  getLogType,
  listActivations,
  listMappingVersions,
  listOcsfClasses,
  previewMapping,
  sampleBytes,
  saveDraft,
  suggestFromPastedSample,
  suggestMapping,
  type LogSample,
  type LogTypeDetail,
  type MappingDocument,
  type MappingIssue,
  type MappingSuggestion,
  type PastedSampleRequest,
  type PastedSuggestion,
  type PreviewResponse,
  type PreviewRowStatus,
  STREAM_STATE_DETAILS,
  STREAM_STATE_LABELS,
  STREAM_STATE_TONES,
} from '@web/api-client';
import {
  Button,
  Card,
  DataTable,
  EmptyState,
  Icon,
  MetricList,
  ProblemView,
  Skeleton,
  StatTile,
  StatusBadge,
  sanitizeCell,
  type StatusTone,
  Page,
  ToolbarSlot,
  useTableColumns,
  type TableColumn,
} from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { useSessionState } from '../alerts/data.ts';
import { HelpIcon } from './HelpIcon.tsx';
import { MappingEditor } from './MappingEditor.tsx';
import { QuarantinePanel } from './QuarantinePanel.tsx';
import { acceptance, draftSamplesFrom, previewSet, toggleSample, viewHref, type SampleRejection } from './model.ts';
import { PastePanel } from './PastePanel.tsx';
import { useUnmatchedStream } from './useUnmatchedStream.ts';

export type WorkbenchSubject =
  | { readonly kind: 'candidate'; readonly candidateId: string }
  | { readonly kind: 'logType'; readonly logTypeId: string }
  /** 새 형식: 샘플 붙여넣기에서 시작한다(J44). */
  | { readonly kind: 'paste' };

/** 실시간 원본 표에 그리는 줄 수. 버퍼는 200건이지만 한 화면에는 최근 것만. */
const LIVE_ROWS = 50;
/** 적용 결과를 다시 읽는 간격과 횟수. 목은 1.5초 뒤 applied가 된다. */
const ACTIVATION_POLL_MS = 1_000;
const ACTIVATION_POLL_MAX = 30;
/** 붙여넣기부터 저장까지의 목표(MG IN-K4: 30분). 경과 시간을 이 기준으로 보인다. */
const PASTE_TARGET_MS = 30 * 60_000;
const ELAPSED_TICK_MS = 15_000;

const ROW_STATUS: Record<PreviewRowStatus, { tone: StatusTone; label: string }> = {
  ok: { tone: 'good', label: '성공' },
  partial: { tone: 'warning', label: '부분' },
  failed: { tone: 'critical', label: '실패' },
  not_identified: { tone: 'serious', label: '미식별' },
};

const REJECTION_TEXT: Record<SampleRejection, string> = {
  count: `샘플은 ${DRAFT_SAMPLE_LIMIT}건까지다`,
  bytes: `샘플 원본 합계는 ${formatBytes(DRAFT_SAMPLE_BYTES_LIMIT)}까지다`,
};

export function Workbench({ subject }: { readonly subject: WorkbenchSubject }) {
  const candidateId = subject.kind === 'candidate' ? subject.candidateId : undefined;
  // 제안·미리보기·저장·적용·되돌리기·재처리는 모두 `change`가 있어야 한다(server가 403). 읽기 관리자에게는 단추를 끄고 이유를 적는다.
  // 세션을 읽는 중이거나 못 읽었으면 끄지 않는다 — 막는 것은 server이고, 일반 관리자의 단추가 잠깐 꺼졌다 켜지지 않게.
  const session = useSessionState();
  const canChange = session.status !== 'ok' || session.session.permissions.includes('change');
  const [paused, setPaused] = useState(false);
  // 로그 유형 화면에서는 미등록 스트림을 열지 않는다(식별되는 로그는 미등록으로 오지 않는다).
  const stream = useUnmatchedStream(candidateId, paused, subject.kind === 'candidate');
  const [pasted, setPasted] = useState<PastedSuggestion | null>(null);
  // 붙여넣기 화면에서는 붙여넣은 줄이 스트림 버퍼 자리를 대신한다(미리보기·제안 대상).
  const buffered = useMemo(
    () => (pasted !== null ? pasted.samples : candidateId === undefined ? [] : (stream.buffer.get(candidateId) ?? [])),
    [pasted, stream.buffer, candidateId],
  );
  const [startedAt] = useState(() => Date.now());
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (subject.kind !== 'paste') return;
    const timer = setInterval(() => setNow(Date.now()), ELAPSED_TICK_MS);
    return () => clearInterval(timer);
  }, [subject.kind]);

  const catalog = useRequest(useCallback((signal: AbortSignal) => listOcsfClasses({ signal }), []));
  const candidate = useRequest(useCallback((signal: AbortSignal, id: string) => getCandidate(id, { signal }), []));
  const [logTypeId, setLogTypeId] = useState<string | null>(subject.kind === 'logType' ? subject.logTypeId : null);
  const detail = useRequest(useCallback((signal: AbortSignal, id: string) => getLogType(id, { signal }), []));
  const versions = useRequest(useCallback((signal: AbortSignal, id: string) => listMappingVersions(id, { signal }), []));
  const activations = useRequest(useCallback((signal: AbortSignal, id: string) => listActivations(id, { signal }), []));

  const [selected, setSelected] = useState<readonly LogSample[]>([]);
  const [rejection, setRejection] = useState<SampleRejection | null>(null);
  const [suggestion, setSuggestion] = useState<MappingSuggestion | null>(null);
  const [mapping, setMapping] = useState<MappingDocument | null>(null);
  const [edited, setEdited] = useState<ReadonlySet<number>>(() => new Set());
  const [issues, setIssues] = useState<readonly MappingIssue[]>([]);
  const [displayName, setDisplayName] = useState('');
  const [comment, setComment] = useState('');
  const [dirty, setDirty] = useState(false);
  const [actionError, setActionError] = useState<unknown>(null);
  const [busy, setBusy] = useState<'suggest' | 'paste' | 'preview' | 'save' | 'apply' | null>(null);
  const [preview, setPreview] = useState<PreviewResponse | null>(null);
  const [polls, setPolls] = useState(0);

  const { run: runCatalog } = catalog;
  const { run: runCandidate } = candidate;
  const { run: runDetail } = detail;
  const { run: runVersions } = versions;
  const { run: runActivations } = activations;

  useEffect(() => {
    void runCatalog();
    if (candidateId !== undefined) void runCandidate(candidateId);
  }, [runCatalog, runCandidate, candidateId]);
  const reloadCandidate = useCallback(() => {
    if (candidateId !== undefined) void runCandidate(candidateId);
  }, [runCandidate, candidateId]);

  const reloadLogType = useCallback(
    (id: string): void => {
      void runDetail(id);
      void runVersions(id);
      void runActivations(id);
    },
    [runDetail, runVersions, runActivations],
  );

  useEffect(() => {
    if (logTypeId !== null) reloadLogType(logTypeId);
  }, [logTypeId, reloadLogType]);

  // 로그 유형을 처음 읽으면 초안(없으면 활성)으로 편집기를 채운다. 편집 중에는 덮지 않는다.
  const loaded = detail.data;
  useEffect(() => {
    if (loaded === null || mapping !== null) return;
    const base = loaded.draft ?? loaded.active;
    if (base === null) return;
    setMapping(base.mapping);
    setSelected(base.samples);
    setIssues(base.issues);
    setDisplayName(loaded.log_type.display_name);
  }, [loaded, mapping]);

  // 적용이 대기 중이면 끝날 때까지 이력을 다시 읽는다.
  const pending = activations.data?.activations.some((activation) => activation.status === 'pending') ?? false;
  useEffect(() => {
    if (!pending || logTypeId === null || polls >= ACTIVATION_POLL_MAX) return;
    const timer = setTimeout(() => {
      setPolls((count) => count + 1);
      reloadLogType(logTypeId);
    }, ACTIVATION_POLL_MS);
    return () => clearTimeout(timer);
  }, [pending, logTypeId, polls, reloadLogType]);

  // 이전 값으로 계산한다: 빠르게 여러 번 눌러도 앞의 선택을 잃지 않게.
  const onToggleSample = (sample: LogSample): void => {
    setSelected((current) => {
      const result = toggleSample(current, sample);
      setRejection(result.rejected);
      if (result.rejected === null) setDirty(true);
      return result.selected;
    });
  };

  const runPreview = async (target: MappingDocument, samples: readonly LogSample[]): Promise<void> => {
    if (samples.length === 0) return;
    setBusy('preview');
    setActionError(null);
    try {
      const result = await previewMapping({ mapping: target, samples: [...samples] });
      setPreview(result);
      setIssues(result.issues);
    } catch (cause) {
      setActionError(cause);
    } finally {
      setBusy(null);
    }
  };

  const onSuggest = async (): Promise<void> => {
    const samples = previewSet(selected, buffered, SUGGESTION_SAMPLE_LIMIT);
    if (samples.length === 0) return;
    setBusy('suggest');
    setActionError(null);
    try {
      const result = await suggestMapping({ candidate_id: candidateId ?? null, samples });
      setSuggestion(result);
      setMapping(result.mapping);
      setEdited(new Set());
      setDirty(true);
      if (displayName === '') setDisplayName(defaultName(candidate.data?.suggested_name ?? null, result.mapping));
      setBusy(null);
      // 제안 직후 바로 미리보기를 돌려 검증 문제와 결과 한 건을 보인다.
      await runPreview(result.mapping, previewSet(selected, buffered, PREVIEW_SAMPLE_LIMIT));
    } catch (cause) {
      setActionError(cause);
      setBusy(null);
    }
  };

  /** 붙여넣은 글 → 줄·칸 분할 + 제안 → 편집기 시작값 → 같은 샘플로 바로 미리보기(J44). */
  const onPaste = async (request: PastedSampleRequest): Promise<void> => {
    setBusy('paste');
    setActionError(null);
    try {
      const result = await suggestFromPastedSample(request);
      setPasted(result);
      setSuggestion(result.suggestion);
      setMapping(result.suggestion.mapping);
      setSelected(draftSamplesFrom(result.samples));
      setEdited(new Set());
      setDirty(true);
      if (displayName === '' && request.log_name != null) setDisplayName(request.log_name);
      setBusy(null);
      await runPreview(result.suggestion.mapping, result.samples.slice(0, PREVIEW_SAMPLE_LIMIT));
    } catch (cause) {
      setActionError(cause);
      setBusy(null);
    }
  };

  const onMappingChange = (next: MappingDocument, editedIndex?: number, removedIndex?: number): void => {
    setMapping(next);
    setDirty(true);
    if (editedIndex !== undefined) setEdited((current) => new Set(current).add(editedIndex));
    if (removedIndex !== undefined) {
      setEdited((current) => new Set([...current].filter((at) => at !== removedIndex).map((at) => (at > removedIndex ? at - 1 : at))));
    }
  };

  const draft = detail.data?.draft ?? null;
  const onSave = async (): Promise<void> => {
    if (mapping === null) return;
    setBusy('save');
    setActionError(null);
    try {
      let saved: LogTypeDetail['draft'];
      if (logTypeId === null) {
        const created = await createLogType({
          display_name: displayName.trim(),
          candidate_id: candidateId ?? null,
          mapping,
          samples: [...selected],
          comment: comment === '' ? null : comment,
        });
        saved = created.draft;
        setLogTypeId(created.log_type.id);
      } else {
        saved = await saveDraft(logTypeId, {
          base_revision: draft?.revision ?? null,
          based_on_version: detail.data?.log_type.active_version ?? null,
          mapping,
          samples: [...selected],
          comment: comment === '' ? null : comment,
        });
        reloadLogType(logTypeId);
      }
      if (saved !== null) setIssues(saved.issues);
      setDirty(false);
    } catch (cause) {
      setActionError(cause);
    } finally {
      setBusy(null);
    }
  };

  const onActivate = async (version: number): Promise<void> => {
    if (logTypeId === null) return;
    setBusy('apply');
    setActionError(null);
    try {
      await activateMappingVersion(logTypeId, version, comment === '' ? undefined : comment);
      setPolls(0);
      reloadLogType(logTypeId);
    } catch (cause) {
      setActionError(cause);
    } finally {
      setBusy(null);
    }
  };

  /** 409: 다른 관리자가 먼저 고쳤다. 편집 내용을 버리고 server의 초안을 다시 읽는다. */
  const onReload = (): void => {
    if (logTypeId === null) return;
    setMapping(null);
    setSuggestion(null);
    setEdited(new Set());
    setDirty(false);
    setActionError(null);
    reloadLogType(logTypeId);
  };

  const conflict = actionError instanceof ApiError && actionError.status === 409;
  const errors = errorCount(issues);
  const previewSamples = previewSet(selected, buffered, PREVIEW_SAMPLE_LIMIT);
  const canApply = canChange && logTypeId !== null && draft !== null && !dirty && errors === 0 && !pending && busy === null;

  return (
    <Page
      toolbar={
        <ToolbarSlot>
          <a className="ds-button ds-button--empty" href={viewHref({ kind: 'list', tab: subject.kind === 'candidate' ? 'candidates' : 'registered' })}>
            <Icon name="arrow-left" size="sm" /> 목록
          </a>
          {logTypeId !== null && subject.kind !== 'logType' && (
            <a className="ds-button ds-button--empty" href={viewHref({ kind: 'logType', logTypeId })}>
              로그 유형 {logTypeId} 열기
            </a>
          )}
          {!canChange && <span className="acc-readonly">읽기 관리자 — 보기만. 제안·미리보기·저장·적용·되돌리기·격리분 재처리는 일반 관리자 이상이다.</span>}
        </ToolbarSlot>
      }
    >
    <div className="ds-g12">

      {subject.kind === 'candidate' ? (
        <>
          <Card title="후보" span={4} spanMd={12}>
            {candidate.error !== null && <ProblemView error={candidate.error} />}
            {candidate.data === null && candidate.error === null ? (
              <Skeleton lines={5} label="후보를 불러오는 중" />
            ) : candidate.data !== null ? (
              <MetricList
                items={[
                  ...(candidate.data.device_id == null ? [] : [{ label: '장비', value: `#${candidate.data.device_id}` }]),
                  ...(candidate.data.rejected_by_log_type_id == null ? [] : [{ label: '맞지 않은 로그 유형', value: candidate.data.rejected_by_log_type_id }]),
                  ...(candidate.data.module_value === undefined ? [] : [{ label: '모듈 칸 값', value: candidate.data.module_value ?? '읽지 못함' }]),
                  { label: '형식', value: `${candidate.data.format} (${Math.round(candidate.data.format_confidence * 100)}%)` },
                  { label: '헤더 패턴', value: candidate.data.signature },
                  { label: '리스너', value: `${candidate.data.listener.protocol}:${candidate.data.listener.port}` },
                  { label: '송신지', value: `${candidate.data.senders.join(', ')}${candidate.data.sender_count > candidate.data.senders.length ? ` 외 ${candidate.data.sender_count - candidate.data.senders.length}` : ''}` },
                  { label: '건수', value: formatNumber(candidate.data.event_count) },
                  { label: '처음', value: formatTimestamp(candidate.data.first_seen) },
                  { label: '마지막', value: formatTimestamp(candidate.data.last_seen) },
                ]}
              />
            ) : null}
          </Card>
          <Card
            title="실시간 원본"
            span={8}
            spanMd={12}
            meta={
              <span className="ob-inline">
                <StatusBadge tone={STREAM_STATE_TONES[stream.state]} label={STREAM_STATE_LABELS[stream.state]} title={STREAM_STATE_DETAILS[stream.state]} />
                버퍼 {buffered.length}
                {stream.suppressed > 0 && (
                  <>
                    · 건너뜀 {formatNumber(stream.suppressed)} <HelpIcon topic="suppressed" />
                  </>
                )}
                <HelpIcon topic="liveRaw" />
              </span>
            }
            actions={
              <Button variant="secondary" onClick={() => setPaused((value) => !value)}>
                <Icon name={paused ? 'play' : 'pause'} size="sm" /> {paused ? '이어 받기' : '일시정지'}
              </Button>
            }
          >
            <SampleTable
              samples={buffered.slice(0, LIVE_ROWS)}
              selectedIds={new Set(selected.map((sample) => sample.id))}
              onToggle={onToggleSample}
              empty={<EmptyState title="아직 받은 원본이 없다" detail="실시간 원본은 이 화면을 연 뒤 들어오는 것만 보인다. 지난 7일의 원본은 아래 격리 보관에서 본다." />}
            />
          </Card>
          {candidate.data !== null && candidateId !== undefined && (
            <QuarantinePanel
              candidate={candidate.data}
              canChange={canChange}
              onReload={reloadCandidate}
              renderSamples={(samples, empty) => (
                <SampleTable samples={samples} selectedIds={new Set(selected.map((sample) => sample.id))} onToggle={onToggleSample} empty={empty} />
              )}
            />
          )}
        </>
      ) : subject.kind === 'paste' ? (
        <PastePanel canChange={canChange} busy={busy === 'paste'} split={pasted?.split ?? null} detectedFormat={pasted?.suggestion.detected_format ?? null} onSubmit={(request) => void onPaste(request)} />
      ) : (
        <Card title="로그 유형" span={12}>
          {detail.error !== null && <ProblemView error={detail.error} />}
          {detail.data === null && detail.error === null ? (
            <Skeleton lines={3} label="로그 유형을 불러오는 중" />
          ) : detail.data !== null ? (
            <MetricList
              items={[
                { label: '이름', value: detail.data.log_type.display_name },
                { label: '기원', value: detail.data.log_type.origin === 'builtin' ? '기본 콘텐츠' : '사용자' },
                { label: 'OCSF class', value: `${detail.data.log_type.class_name} (${detail.data.log_type.class_uid})` },
                { label: '활성 / 초안', value: `${detail.data.log_type.active_version ?? '—'} / ${detail.data.log_type.draft_version ?? '—'}` },
                { label: 'module_id', value: detail.data.log_type.module_id === null ? '적용 시 할당' : String(detail.data.log_type.module_id) },
              ]}
            />
          ) : null}
        </Card>
      )}

      <Card
        title="고른 샘플"
        span={12}
        meta={
          <span className="ob-inline">
            {selected.length}/{DRAFT_SAMPLE_LIMIT}건 · {formatBytes(sampleBytes(selected))}/{formatBytes(DRAFT_SAMPLE_BYTES_LIMIT)} <HelpIcon topic="selectedSamples" />
          </span>
        }
        actions={
          subject.kind === 'candidate' ? (
            <Button onClick={() => void onSuggest()} disabled={!canChange || busy !== null || (selected.length === 0 && buffered.length === 0)} title={canChange ? undefined : '읽기 관리자는 바꿀 수 없다(일반 관리자 이상)'}>
              {busy === 'suggest' ? '제안 받는 중' : suggestion === null ? '매핑 제안 받기' : '다시 제안'}
            </Button>
          ) : undefined
        }
      >
        {rejection !== null && (
          <p className="ds-text-critical" role="alert">
            {REJECTION_TEXT[rejection]}
          </p>
        )}
        <SampleTable
          samples={selected}
          selectedIds={new Set(selected.map((sample) => sample.id))}
          onToggle={onToggleSample}
          empty={
            <EmptyState title="고른 샘플이 없다">
              {subject.kind === 'logType' && detail.data?.log_type.origin === 'builtin' && <HelpIcon topic="builtinNoSamples" />}
            </EmptyState>
          }
        />
      </Card>

      {actionError !== null && (
        <div className="ds-span-12">
          <ProblemView error={actionError} />
          {conflict && (
            <Button variant="secondary" onClick={onReload}>
              다시 불러오기
            </Button>
          )}
        </div>
      )}

      {mapping !== null && subject.kind === 'paste' && suggestion !== null && (
        <ProgressCard rate={acceptance(suggestion, mapping, edited)} low={lowRemaining(suggestion, mapping, edited)} elapsedMs={now - startedAt} />
      )}

      {mapping !== null && (
        <MappingEditor
          mapping={mapping}
          onChange={onMappingChange}
          catalog={catalog.data}
          suggestion={suggestion}
          edited={edited}
          issues={issues}
          sampleRow={preview?.rows.find((row) => row.status !== 'not_identified') ?? preview?.rows[0] ?? null}
        />
      )}

      {mapping !== null && (
        <PreviewCard
          preview={preview}
          sampleCount={previewSamples.length}
          busy={busy === 'preview'}
          canChange={canChange}
          onRun={() => void runPreview(mapping, previewSamples)}
        />
      )}

      {mapping !== null && (
        <Card title="저장·적용" span={6} spanMd={12} meta={dirty ? '저장 안 됨' : draft !== null ? `초안 v${draft.version} · rev ${draft.revision}` : undefined}>
          <div className="ob-save">
            <label className="ob-inline">
              이름
              <input className="ds-input ob-input--md" value={displayName} maxLength={128} onChange={(event) => setDisplayName(event.target.value)} disabled={logTypeId !== null} />
            </label>
            <label className="ob-inline">
              메모
              <input className="ds-input ob-input--md" value={comment} maxLength={512} onChange={(event) => setComment(event.target.value)} />
            </label>
            <Button onClick={() => void onSave()} disabled={!canChange || busy !== null || displayName.trim() === ''} title={canChange ? undefined : '읽기 관리자는 바꿀 수 없다(일반 관리자 이상)'}>
              {busy === 'save' ? '저장 중' : '초안 저장'}
            </Button>
            <Button
              variant="secondary"
              onClick={() => draft !== null && void onActivate(draft.version)}
              disabled={!canApply}
              title={!canChange ? '읽기 관리자는 바꿀 수 없다(일반 관리자 이상)' : errors > 0 ? `오류 ${errors}건을 고쳐야 적용할 수 있다` : dirty ? '먼저 초안을 저장한다' : undefined}
            >
              {busy === 'apply' ? '적용 요청 중' : '적용'}
            </Button>
            <HelpIcon topic="apply" />
            {errors > 0 && <StatusBadge tone="critical" label={`오류 ${errors}`} />}
          </div>
        </Card>
      )}

      {logTypeId !== null && (
        <Card title="버전·적용 이력" span={6} spanMd={12}>
          {activations.error !== null && <ProblemView error={activations.error} />}
          <VersionTable versions={versions.data?.versions ?? []} />
          <ul className="ob-history" aria-label="적용 이력">
            {(activations.data?.activations ?? []).map((activation) => (
              <li key={activation.id}>
                <StatusBadge tone={activation.status === 'applied' ? 'good' : activation.status === 'failed' ? 'critical' : 'warning'} label={ACTIVATION_LABELS[activation.status]} />
                <span>
                  {activation.kind === 'rollback' ? '되돌리기' : '적용'} v{activation.previous_version ?? '—'} → v{activation.version}
                </span>
                <span className="ds-text-muted">{formatTimestamp(activation.requested_at)}</span>
                {activation.detail !== null && <span className="ds-text-critical">{activation.detail}</span>}
              </li>
            ))}
          </ul>
          <div className="ob-save">
            {(versions.data?.versions ?? [])
              .filter((version) => version.state === 'inactive')
              .map((version) => (
                <Button key={version.version} variant="secondary" disabled={!canChange || busy !== null || pending} title={canChange ? undefined : '읽기 관리자는 바꿀 수 없다(일반 관리자 이상)'} onClick={() => void onActivate(version.version)}>
                  v{version.version}로 되돌리기
                </Button>
              ))}
          </div>
        </Card>
      )}
    </div>
    </Page>
  );
}

/** 이름 기본값. 출처를 모르는 제안(`확인 필요`)이면 비워 두어 관리자가 적게 한다. */
function defaultName(suggested: string | null, mapping: MappingDocument): string {
  if (suggested !== null) return suggested;
  const { vendor_name: vendor, product_name: product } = mapping.source;
  return [vendor, product].some((part) => part === UNKNOWN_SOURCE || part.trim() === '') ? '' : `${vendor} ${product}`;
}

/** 목·server가 출처를 알아내지 못했을 때 넣는 자리 표시 값(목 suggest.ts와 같다). */
const UNKNOWN_SOURCE = '확인 필요';

const VERSION_LABELS = { draft: '초안', active: '활성', inactive: '예전' } as const;
const ACTIVATION_LABELS = { pending: '대기', applied: '적용됨', failed: '실패' } as const;

function SampleTable({
  samples,
  selectedIds,
  onToggle,
  empty,
}: {
  readonly samples: readonly LogSample[];
  readonly selectedIds: ReadonlySet<string>;
  readonly onToggle: (sample: LogSample) => void;
  readonly empty: ReactNode;
}) {
  if (samples.length === 0) return <>{empty}</>;
  return (
    <div className="ds-table-wrap ob-scroll">
      <table className="ds-table">
        <thead>
          <tr>
            <th scope="col">수신</th>
            <th scope="col">송신지</th>
            <th scope="col">원본</th>
            <th scope="col" aria-label="샘플" />
          </tr>
        </thead>
        <tbody>
          {samples.map((sample) => {
            const chosen = selectedIds.has(sample.id);
            const raw = sanitizeCell(sample.raw) ?? '';
            return (
              <tr key={sample.id} aria-selected={chosen}>
                <td className="ob-nowrap">{formatTimestamp(sample.received_at)}</td>
                <td className="ob-nowrap">{sample.sender_ip}</td>
                <td className="ob-mono ob-ellipsis ob-raw" title={raw}>
                  {raw}
                  {sample.raw_truncated && <span className="ob-chip">잘림</span>}
                </td>
                <td>
                  <button type="button" className="ds-table__expand" aria-pressed={chosen} onClick={() => onToggle(sample)}>
                    {chosen ? '빼기' : '샘플로 고르기'}
                  </button>
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

/** 미리보기 결과 표의 열. 결과는 고른 표본 전부라 열 거르기를 켜고, 상태(성공·부분·실패)로 묶어 본다. */
const PREVIEW_COLUMNS: readonly TableColumn[] = [
  { key: 'status', label: '상태' },
  { key: 'type_uid', label: 'type_uid', numeric: true },
  { key: 'event_time', label: '시각' },
  { key: 'src_ip', label: '출발지' },
  { key: 'dst_ip', label: '목적지' },
  { key: 'errors', label: '오류' },
];

const VERSION_COLUMNS: readonly TableColumn[] = [
  { key: 'version', label: '버전', numeric: true },
  { key: 'state', label: '상태' },
  { key: 'created', label: '만든 시각' },
  { key: 'comment', label: '메모' },
];

/** 버전 표. 버전은 몇 개뿐이라 열 거르기는 끈다(정렬·옮기기·너비·열 보이기만). */
function VersionTable({ versions }: { readonly versions: Awaited<ReturnType<typeof listMappingVersions>>['versions'] }) {
  const cols = useTableColumns('mapping-versions', VERSION_COLUMNS, { filterable: false });
  return (
    <DataTable
      label="버전"
      columns={cols.columns}
      sort={cols.sort}
      onSortChange={cols.onSortChange}
      onReorder={cols.onReorder}
      control={cols.control}
      rows={versions.map((version) => ({
        key: String(version.version),
        values: { version: version.version, state: VERSION_LABELS[version.state], created: formatTimestamp(version.created_at), comment: version.comment },
      }))}
      empty={<EmptyState title="버전이 없다" />}
    />
  );
}

function PreviewCard({ preview, sampleCount, busy, canChange, onRun }: { readonly preview: PreviewResponse | null; readonly sampleCount: number; readonly busy: boolean; readonly canChange: boolean; readonly onRun: () => void }) {
  const cols = useTableColumns('mapping-preview', PREVIEW_COLUMNS, { groupable: true });
  const summary = preview?.summary;
  return (
    <Card
      title="미리보기"
      span={12}
      meta={preview === null ? `대상 ${sampleCount}건` : `${formatTimestamp(preview.evaluated_at)} · ${summary?.total ?? 0}건`}
      actions={
        <Button onClick={onRun} disabled={!canChange || busy || sampleCount === 0} title={canChange ? undefined : '읽기 관리자는 바꿀 수 없다(일반 관리자 이상)'}>
          {busy ? '실행 중' : '미리보기 실행'}
        </Button>
      }
    >
      {busy && preview === null && <Skeleton lines={4} label="미리보기를 실행하는 중" />}
      {summary !== undefined && (
        <div className="ob-summary">
          <StatTile label="성공" value={formatNumber(summary.ok)} />
          <StatTile label="부분" value={formatNumber(summary.partial)} tone="warning" toneLabel={summary.partial > 0 ? '확인' : undefined} />
          <StatTile label="실패" value={formatNumber(summary.failed)} tone="critical" toneLabel={summary.failed > 0 ? '실패' : undefined} />
          <StatTile label="미식별" value={formatNumber(summary.not_identified)} tone="serious" toneLabel={summary.not_identified > 0 ? '규칙 확인' : undefined} />
          <StatTile label="매핑률" value={summary.mapped_field_ratio === null ? null : formatRatio(summary.mapped_field_ratio)}>
            <HelpIcon topic="mappedRatio" />
          </StatTile>
        </div>
      )}
      {preview !== null && (
        <div className="ob-scroll-lg">
        <DataTable
          label="미리보기 결과"
          columns={cols.columns}
          sort={cols.sort}
          onSortChange={cols.onSortChange}
          onReorder={cols.onReorder}
          control={cols.control}
          rows={preview.rows.map((row) => ({
            key: row.sample_id,
            values: {
              status: ROW_STATUS[row.status].label,
              type_uid: row.output['type_uid'] ?? null,
              event_time: row.output['event_time'] ?? null,
              src_ip: row.output['src_ip'] ?? null,
              dst_ip: row.output['dst_ip'] ?? null,
              errors: row.errors.map((error) => `${error.field}: ${error.reason}`).join('; ') || null,
            },
            // 펼치면 변환 전(원본 필드) ↔ 후(저장 이름)를 나란히 본다.
            detail: {
              ...Object.fromEntries(Object.entries(row.input).map(([name, value]) => [`전 · ${name}`, value])),
              ...Object.fromEntries(Object.entries(row.output).map(([name, value]) => [`후 · ${name}`, value])),
              ...Object.fromEntries(Object.entries(row.unmapped).map(([name, value]) => [`unmapped · ${name}`, value])),
            },
          }))}
          empty={<EmptyState title="미리보기 결과가 없다" />}
        />
        </div>
      )}
    </Card>
  );
}

/** 아직 고치지 않은 낮은 확신도 줄 수(검토 우선 순서, J44). */
function lowRemaining(suggestion: MappingSuggestion, mapping: MappingDocument, edited: ReadonlySet<number>): number {
  return mapping.fields.filter((field, index) => {
    if (edited.has(index) || field.from.length !== 1) return false;
    return suggestion.field_suggestions.find((entry) => entry.source === field.from[0])?.level === 'low';
  }).length;
}

/** 붙여넣기 진행: 제안 수락률(목표 80%), 남은 확인 필요 줄, 경과 시간(목표 30분). */
function ProgressCard({
  rate,
  low,
  elapsedMs,
}: {
  readonly rate: ReturnType<typeof acceptance>;
  readonly low: number;
  readonly elapsedMs: number;
}) {
  const minutes = Math.floor(elapsedMs / 60_000);
  const late = elapsedMs > PASTE_TARGET_MS;
  return (
    <Card title="진행" span={12} meta={<HelpIcon topic="acceptance" />}>
      <div className="ob-summary">
        <StatTile label="제안 수락률" value={rate.ratio === null ? null : formatRatio(rate.ratio)} tone="warning" toneLabel={rate.ratio !== null && rate.ratio < 0.8 ? '80% 미만' : undefined}>
          <span className="ds-text-muted">
            {formatNumber(rate.accepted)}/{formatNumber(rate.suggested)}줄
          </span>
        </StatTile>
        <StatTile label="확인 필요" value={formatNumber(low)} tone="serious" toneLabel={low > 0 ? '낮은 확신도' : undefined} />
        <StatTile label="경과" value={`${minutes}분`} tone="warning" toneLabel={late ? '30분 넘음' : undefined}>
          <span className="ds-text-muted">목표 30분</span>
        </StatTile>
      </div>
    </Card>
  );
}
