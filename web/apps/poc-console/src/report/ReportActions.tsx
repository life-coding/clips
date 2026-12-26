/**
 * Report 보드 머리의 **PDF 받기 · Excel 받기 · 예약**(J40, report.md §4.9, RP-R3·R4).
 *
 * - 받기 = 지금 보는 탭 보드(템플릿)·기간 그대로 server가 파일을 만든다(`POST /api/v1/reports/runs` → 작업 → 진행 → 받기). 끝나면 브라우저가
 *   파일을 직접 받는다(링크 — 메모리에 올리지 않는다). 결과는 이력에 남는다(같은 줄로 다시 받을 수 있다).
 * - 예약 = Report › 예약의 새 예약 패널을 이 템플릿·이 기간의 주기(지난주 → 매주 월 09:00)로 채워 연다.
 * - **읽기 관리자는 보기·받기만**(access.md §4.2): 새로 만들기·예약을 숨기고 "보기만"을 적는다. 만들어진 파일은 이력에서 받는다. 숨김은 편의이고 막는 것은 server다.
 */
import { useEffect, useRef } from 'react';
import { apiUrl, availableReportFiles, createReportRun, reportFileUrl, type ReportFormat, type ReportRun } from '@web/api-client';
import { Icon } from '@web/design-system';
import { useAuth } from '../access/AuthGate.tsx';
import { has } from '../access/model.ts';
import type { ReportPreset } from '../content/report.ts';
import { FORMAT_LABELS, historyHref, outcomeText, schedulesHref } from './model.ts';
import { progressText, useReportJob } from './useReportJob.ts';
import './report.css';

/**
 * 보고서 권한(reports.yaml §5). 만들기(머리의 PDF·Excel 받기 = 새로 만든다)는 `change`, 만들어진 파일 받기는 `view`(access.md §4.2 —
 * 집계 문서라 보기로 둔다), 예약 쓰기·다시 보내기는 `change`.
 * 세션이 없으면(로그인 문 밖 — 시험·개발 우회 없음) 연다 — 다른 화면(전송 규칙)과 같은 규칙이고, 막는 것은 server다.
 */
export function useReportRights(): { readonly canDownload: boolean; readonly canChange: boolean } {
  const auth = useAuth();
  if (auth === null) return { canDownload: true, canChange: true };
  return { canDownload: has(auth.session, 'view'), canChange: has(auth.session, 'change') };
}

/** 브라우저가 파일을 받게 한다(링크를 눌러 준다). 팝업 차단과 상관없이 같은 창의 내려받기다. */
export function downloadFile(runId: string, format: ReportFormat): void {
  const anchor = document.createElement('a');
  anchor.href = apiUrl(reportFileUrl(runId, format));
  anchor.download = '';
  anchor.rel = 'noopener';
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
}

export interface ReportActionsProps {
  readonly templateId: string;
  readonly range: { readonly fromMs: number; readonly toMs: number } | null;
  /** 지금 기간이 맞는 프리셋(예약 주기 기본값). 직접 지정이면 `null`. */
  readonly preset: ReportPreset | null;
}

export function ReportActions({ templateId, range, preset }: ReportActionsProps) {
  const rights = useReportRights();
  const pdf = useReportJob((run) => autoDownload(run, 'pdf'));
  const xlsx = useReportJob((run) => autoDownload(run, 'xlsx'));
  // 같은 결과를 두 번 내려받지 않는다(다시 그려도).
  const fetched = useRef(new Set<string>());

  function autoDownload(run: ReportRun, format: ReportFormat): void {
    if (fetched.current.has(run.id)) return;
    if (!availableReportFiles(run).some((file) => file.format === format)) return;
    fetched.current.add(run.id);
    downloadFile(run.id, format);
  }

  // 템플릿(탭)·기간이 바뀌면 지난 결과 줄을 지운다 — 다른 조건의 결과를 지금 것처럼 보이지 않게.
  const { reset: resetPdf } = pdf;
  const { reset: resetXlsx } = xlsx;
  const key = `${templateId}|${range?.fromMs ?? ''}|${range?.toMs ?? ''}`;
  useEffect(() => {
    resetPdf();
    resetXlsx();
  }, [key, resetPdf, resetXlsx]);

  if (!rights.canChange) {
    return (
      <span className="rp-readonly" title="읽기 관리자는 만들어진 보고서를 이력에서 보고 받는다 — 새로 만들기(PDF·Excel 받기)와 예약은 일반 관리자 이상">
        읽기 관리자 — 보기만
      </span>
    );
  }

  const run = (format: ReportFormat): void => {
    if (range === null) return;
    const job = format === 'pdf' ? pdf : xlsx;
    job.start((signal) =>
      createReportRun({ template_id: templateId, from: new Date(range.fromMs).toISOString(), to: new Date(range.toMs).toISOString(), formats: [format] }, { signal }),
    );
  };

  return (
    <>
      {rights.canChange &&
        ([['pdf', pdf], ['xlsx', xlsx]] as const).map(([format, job]) => (
          <span key={format} className="rp-get">
            <button
              type="button"
              className="cb-iconbutton"
              disabled={range === null || job.state.phase === 'running'}
              onClick={() => run(format)}
              title={`지금 보는 탭·기간 그대로 server가 ${FORMAT_LABELS[format]} 파일을 만든다(이력에 남는다)`}
            >
              <Icon name={job.state.phase === 'running' ? 'loader-circle' : 'file-text'} size="sm" />
              <span>{FORMAT_LABELS[format]} 받기</span>
            </button>
            <JobLine state={job.state} format={format} />
          </span>
        ))}
      {rights.canChange && (
        <a
          className="cb-iconbutton"
          href={schedulesHref({ new: '1', template: templateId, ...(preset === null ? {} : { preset }) })}
          title="이 보고서를 정해진 시각에 만들어 메일로 보낸다(Report › 예약)"
        >
          <Icon name="calendar" size="sm" />
          <span>예약</span>
        </a>
      )}
    </>
  );
}

function JobLine({ state, format }: { readonly state: ReturnType<typeof useReportJob>['state']; readonly format: ReportFormat }) {
  if (state.phase === 'idle') return null;
  if (state.phase === 'running') {
    return (
      <span className="rp-job" role="status">
        {progressText(state)}
      </span>
    );
  }
  if (state.phase === 'error') {
    return (
      <span className="rp-job rp-job--bad" role="alert">
        못 만들었다 — {state.error instanceof Error ? state.error.message : '알 수 없는 오류'}
        {state.run !== null && <a href={historyHref(state.run.id)}>이력</a>}
      </span>
    );
  }
  const file = availableReportFiles(state.run).find((candidate) => candidate.format === format);
  return (
    <span className={state.run.state === 'failed' ? 'rp-job rp-job--bad' : 'rp-job'} role="status">
      {outcomeText(state.run)}
      {file !== undefined && (
        <a href={apiUrl(reportFileUrl(state.run.id, format))} download>
          다시 받기
        </a>
      )}
      <a href={historyHref(state.run.id)}>이력</a>
    </span>
  );
}
