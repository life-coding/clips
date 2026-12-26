/**
 * 원본 내보내기 (`SS-R17`).
 *
 * 사용자가 요구한 것은 둘이었다 — **화면에서 원본을 보는 것**(이미 된다: 문서를 펼치면 `raw`가 나온다)과
 * **원본으로 내보내는 것**(이것이 그 두 번째다).
 *
 * ## 왜 단추 하나가 아니라 팝오버인가
 *
 * 내보내기는 되돌릴 수 없고 시간이 걸린다. 무엇을(대상) 어떤 모양으로(형식) 내보낼지 고르지 않고 바로
 * 시작하면, 잘못 고른 것을 1 GiB 다 만든 뒤에야 안다.
 *
 * ## 왜 진행률이 바이트인가
 *
 * 상한이 **크기**이기 때문이다(`SS-D16`: 1 GiB, 건수 상한 없음). 진행률을 건수로 보이면 사용자가 보는
 * 숫자와 멈추는 기준의 단위가 달라 "몇 건이면 끝나나"를 알 수 없다.
 *
 * ## 끊긴 결과를 실패로 그리지 않는다
 *
 * 1 GiB에 닿아 끊긴 작업은 `partially_succeeded`다. **받을 파일이 있고 전부가 아닐 뿐**이라, 받기 단추를
 * 그대로 두고 "어디까지 나갔는지"와 이어받는 방법을 함께 보인다.
 *
 * ## 시작 전에 크기를 보인다 (J42, SR-G4)
 *
 * 팝오버를 열면 서버가 어림한 크기("약 N MiB")를 보인다. 만들기의 사전 검사와 **같은 계산**이라(H29 추정기), 1 GiB를 넘는다고
 * 나오면 시작해도 거절된다 — 시작하기 전에 기간·조건을 좁히게 한다. 서버가 모르면(5초 상한, 엔진이 건수를 모름) 모른다고 적는다.
 */
import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ApiError,
  JOB_STATE_LABELS,
  JOB_STATE_TONES,
  cancelJob,
  createExport,
  downloadable,
  estimateLogExport,
  exportDownloadUrl,
  formatBytes,
  getJob,
  newRequestId,
  running,
  type ExportJobResult,
  type LogExportEstimate,
  type Job,
  type LogExportFormat,
  type LogExportTarget,
  type TimeRange,
} from '@web/api-client';
import { Button, PopoverButton, ProblemView, StatusBadge } from '@web/design-system';
import { useAuth } from '../access/AuthGate.tsx';
import { has } from '../access/model.ts';

/** 읽기 관리자처럼 `export` 권한이 없을 때 단추에 다는 이유. server도 403으로 막는다. */
export const NO_EXPORT_REASON = '내보내기 권한이 없다(읽기 관리자 — 보기만). 내보내기는 export 권한이 있는 관리자만 한다';

/** 작업이 server에 없다(만료·지워짐). */
export function isGone(cause: unknown): boolean {
  return cause instanceof ApiError && (cause.status === 404 || cause.status === 410);
}

/** 상태를 얼마나 자주 다시 볼까. 너무 잦으면 서버를 때리고, 너무 드물면 멈춘 것처럼 보인다. */
const POLL_MS = 1000;

/**
 * 고를 수 있는 대상. MVP server는 `search`만 실행하고 격리분·미분류는 `422 logs.export.unsupported-target`으로 거절한다
 * (data-query.yaml "대상", FX4) — 누르면 실패할 선택지는 보이지 않는다. server가 받기 시작하면 여기에 더한다.
 */
export const EXPORT_TARGETS: ReadonlyArray<{ readonly value: LogExportTarget; readonly label: string; readonly hint: string }> = [
  { value: 'search', label: '검색 결과', hint: '지금 조건에 걸리는 저장된 원본' },
];

const FORMATS: ReadonlyArray<{ readonly value: LogExportFormat; readonly label: string; readonly hint: string }> = [
  { value: 'raw', label: '원본 그대로', hint: '받은 줄 그대로. 줄 단위 텍스트' },
  { value: 'raw_ndjson', label: '원본 + 메타', hint: '줄마다 JSON(원본·시각)' },
];

export interface ExportButtonProps {
  /** 지금 조건. 빈 문자열이면 "조건 없음"이다. */
  readonly dsl: string;
  /** 지금 기간. 절대 시각이어야 한다 — 작업은 나중에 돌므로 상대 기간을 넘기면 뜻이 달라진다. */
  readonly timeRange: TimeRange;
  /** 고른 엔진. 기본 엔진이면 비운다. */
  readonly engine?: string;
  /** 내보낼 수 없는 상태(예제 IR을 보는 중). 이유를 함께 준다. */
  readonly disabledReason?: string;
}

export function ExportButton({ dsl, timeRange, engine, disabledReason }: ExportButtonProps) {
  // 세션을 모르면(인증 없는 개발 server) 단추를 두고 server가 판정하게 한다 — 숨기기는 편의다(SearchRuleMenu와 같다).
  const auth = useAuth();
  const blocked = auth !== null && !has(auth.session, 'export') ? NO_EXPORT_REASON : disabledReason;
  const [job, setJob] = useState<Job | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const [target, setTarget] = useState<LogExportTarget>('search');
  const [format, setFormat] = useState<LogExportFormat>('raw');

  // 단추를 두 번 눌러도 작업이 하나만 생기게 하는 열쇠(ADR-0007 §결정 4).
  // 조건이 바뀌면 새 열쇠를 쓴다 — 같은 열쇠로 다른 조건을 보내면 먼저 만든 작업이 돌아온다. 엔진도 요청의 일부다.
  const keyRef = useRef<string>(newRequestId());
  useEffect(() => {
    keyRef.current = newRequestId();
  }, [dsl, timeRange.from, timeRange.to, target, format, engine]);

  // 도는 동안만 상태를 다시 본다. 끝나면 멈춘다 — 끝난 작업을 계속 물으면 서버만 때린다.
  useEffect(() => {
    if (job === null || !running(job)) return undefined;
    let alive = true;
    const timer = setInterval(() => {
      void getJob(job.id)
        .then((next) => {
          if (alive) setJob(next);
        })
        .catch((cause: unknown) => {
          if (!alive) return;
          setError(cause);
          // 작업이 없어졌으면(만료·지워짐 404·410) 더 묻지 않는다 — 끝없이 물으면 server만 때린다. 다른 실패(잠깐 끊김)는 계속 묻는다.
          if (isGone(cause)) {
            alive = false;
            clearInterval(timer);
          }
        });
    }, POLL_MS);
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, [job]);

  const start = useCallback(() => {
    setBusy(true);
    setError(null);
    void createExport(
      { target, format, dsl, time_range: timeRange, ...(engine === undefined ? {} : { engine }) },
      keyRef.current,
    )
      .then(setJob)
      .catch((cause: unknown) => setError(cause))
      .finally(() => setBusy(false));
  }, [target, format, dsl, timeRange, engine]);

  const stop = useCallback(() => {
    if (job === null) return;
    void cancelJob(job.id)
      .then(setJob)
      .catch((cause: unknown) => setError(cause));
  }, [job]);

  const label = job !== null && running(job) ? '내보내는 중' : '내보내기';
  return (
    <PopoverButton
      label={label}
      icon="arrow-down"
      panelLabel="원본 내보내기"
      align="end"
      width={340}
      disabled={blocked !== undefined}
      title={blocked}
    >
      {() => (
        <div className="exp">
          <p className="exp__lead">
            지금 조건에 걸리는 <strong>원본 그대로</strong>를 파일로 내보낸다. 보이는 쪽이 아니라{' '}
            <strong>조건 전체</strong>가 대상이다.
          </p>

          <ExportEstimate dsl={dsl} timeRange={timeRange} engine={engine} target={target} />

          {EXPORT_TARGETS.length > 1 && <Choice legend="무엇을" options={EXPORT_TARGETS} value={target} onChange={setTarget} disabled={busy} />}
          <Choice legend="어떤 모양으로" options={FORMATS} value={format} onChange={setFormat} disabled={busy} />

          <p className="exp__note">
            크기 상한은 <strong>1 GiB</strong>다. 넘으면 거기서 끊고 <em>어디부터 이어받을지</em>를 알려준다.
            만든 파일은 <strong>7일</strong> 뒤 지워진다.
          </p>

          {error !== null && <ProblemView error={error} />}

          {job === null ? (
            <Button onClick={start} disabled={busy}>
              {busy ? '만드는 중…' : '내보내기 시작'}
            </Button>
          ) : (
            <JobCard job={job} onCancel={stop} onRestart={() => setJob(null)} />
          )}
        </div>
      )}
    </PopoverButton>
  );
}

/** 팝오버가 열려 있는 동안 조건이 바뀌면 다시 어림한다. 열 때마다 한 번 — 입력마다 묻지 않는다(조건은 실행해야 바뀐다). */
function ExportEstimate({
  dsl,
  timeRange,
  engine,
  target,
}: {
  readonly dsl: string;
  readonly timeRange: TimeRange;
  readonly engine: string | undefined;
  readonly target: LogExportTarget;
}) {
  const [estimate, setEstimate] = useState<{ key: string; value: LogExportEstimate | null; error: unknown } | null>(null);
  const key = `${target}|${dsl}|${timeRange.from}|${timeRange.to}|${engine ?? ''}`;
  useEffect(() => {
    const controller = new AbortController();
    estimateLogExport(
      { target, dsl, time_range: timeRange, ...(engine === undefined ? {} : { engine }) },
      { signal: controller.signal },
    ).then(
      (value) => setEstimate({ key, value, error: null }),
      (error: unknown) => {
        if (!controller.signal.aborted) setEstimate({ key, value: null, error });
      },
    );
    return () => controller.abort();
    // key가 조건 전체를 대표한다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);

  if (estimate === null || estimate.key !== key) {
    return (
      <p className="exp__estimate exp__estimate--pending" role="status">
        크기를 어림하는 중…
      </p>
    );
  }
  if (estimate.value === null) {
    return (
      <p className="exp__estimate" role="status">
        크기를 어림하지 못했다. 시작하면 서버가 다시 본다.
      </p>
    );
  }
  const { estimated_bytes: bytes, limit_bytes: limit, exceeds_limit: exceeds, range_clamped: clamped } = estimate.value;
  return (
    <p className={exceeds ? 'exp__estimate exp__estimate--over' : 'exp__estimate'} role="status">
      {bytes === null ? (
        <>크기를 어림할 수 없다(엔진이 건수를 모르거나 5초 안에 세지 못했다).</>
      ) : (
        <>
          약 <strong>{formatBytes(bytes)}</strong>
          {exceeds ? (
            <> — 상한 {formatBytes(limit)}을 넘는다. 기간을 좁히거나 조건을 더한다.</>
          ) : (
            <> · 상한 {formatBytes(limit)}</>
          )}
        </>
      )}
      {clamped && <> 보관 기간 밖 부분은 뺐다.</>}
    </p>
  );
}

function Choice<T extends string>({
  legend,
  options,
  value,
  onChange,
  disabled,
}: {
  readonly legend: string;
  readonly options: ReadonlyArray<{ readonly value: T; readonly label: string; readonly hint: string }>;
  readonly value: T;
  readonly onChange: (next: T) => void;
  readonly disabled: boolean;
}) {
  return (
    <fieldset className="exp__choice" disabled={disabled}>
      <legend className="exp__legend">{legend}</legend>
      {options.map((option) => (
        <label key={option.value} className="exp__option">
          <input
            type="radio"
            name={legend}
            checked={value === option.value}
            onChange={() => onChange(option.value)}
          />
          <span className="exp__option-label">{option.label}</span>
          <span className="exp__option-hint">{option.hint}</span>
        </label>
      ))}
    </fieldset>
  );
}

/** 작업 하나의 진행과 결과. */
function JobCard({
  job,
  onCancel,
  onRestart,
}: {
  readonly job: Job;
  readonly onCancel: () => void;
  readonly onRestart: () => void;
}) {
  // 끝나지 않은 작업의 result는 null이다(jobs.yaml) — 없음과 같이 다룬다.
  const result = job.result == null ? undefined : (job.result as ExportJobResult);
  const done = job.progress?.done ?? 0;
  return (
    <div className="exp__job">
      <div className="exp__job-head">
        <StatusBadge tone={JOB_STATE_TONES[job.state]} label={JOB_STATE_LABELS[job.state]} />
        {/* 진행률 단위는 바이트다 — 상한과 단위가 같아야 "얼마나 남았나"를 알 수 있다. */}
        {running(job) && <span className="exp__job-bytes">{formatBytes(done)}</span>}
        {(job.attempt ?? 1) > 1 && (
          <span className="exp__job-retry" title="앞선 시도가 끊겨 다시 돌고 있다">
            {job.attempt}번째 시도
          </span>
        )}
      </div>

      {result !== undefined && (
        <dl className="exp__result">
          <dt>크기</dt>
          <dd>{formatBytes(result.bytes)}</dd>
          {result.rows !== undefined && (
            <>
              <dt>건수</dt>
              <dd>{result.rows.toLocaleString('ko-KR')}건</dd>
            </>
          )}
          <dt>받을 수 있는 때까지</dt>
          <dd>{new Date(result.download_expires_at).toLocaleString('ko-KR')}</dd>
        </dl>
      )}

      {/* 끊긴 것을 실패처럼 보이지 않게 한다 — 받을 파일은 있다. */}
      {result?.truncated === true && (
        <p className="exp__truncated">
          상한(1 GiB)에 닿아 <strong>여기까지만</strong> 담았다.
          {result.resume_from != null && (
            <>
              {' '}
              이어받으려면 기간 시작을 <code>{new Date(result.resume_from).toLocaleString('ko-KR')}</code>로 두고
              다시 내보낸다.
            </>
          )}
        </p>
      )}

      {result?.range_clamped === true && (
        <p className="exp__clamped">
          요청한 기간 일부가 <strong>보관 기간 밖</strong>이라 범위를 잘랐다.
        </p>
      )}

      {job.error != null && (
        <p className="exp__error" role="alert">
          {job.error.message}
        </p>
      )}

      <div className="exp__job-actions">
        {running(job) && (
          <Button variant="secondary" onClick={onCancel}>
            취소
          </Button>
        )}
        {downloadable(job) && (
          // fetch로 받지 않는다 — 1 GiB를 메모리에 올리면 브라우저가 죽는다. 브라우저가 직접 받게 둔다.
          <a className="ds-button" href={exportDownloadUrl(job.id)} download>
            파일 받기
          </a>
        )}
        {!running(job) && (
          <Button variant="empty" onClick={onRestart}>
            새로 내보내기
          </Button>
        )}
      </div>
    </div>
  );
}
