/**
 * Report › 받기·예약·이력(J40, docs/spec/report.md 확정 v1 §4.9, reports.yaml)의 규칙 — 순수 함수만 둔다. 테스트 `j40-report.test.tsx`.
 *
 * - 화면 경로(J40 결정): Report 보드 `#/report?tab=…`, 예약 `#/report/schedules[?schedule=<id>|?new=1&template=<보드>&preset=<프리셋>]`,
 *   이력 `#/report/history[?run=<id>]`. 메일 링크(server `ReportMailer`)는 `<public_url>/#/report/history?run=<id>`여야 이 화면이 연다.
 * - 시각·기간 글자는 **시스템 시간대**(RP-D3)다 — content/report.ts가 계산한다.
 * - 받는 사람 검사는 **안내**다. 막는 것은 server다(`422 app.report.schedule-rejected`, docs/coding-rules.md §3.3).
 */
import type { ReportCadence, ReportFormat, ReportRun, ReportSchedule, ReportScheduleSpec } from '@web/api-client';
import { PATHS } from '@web/shell';
import { describeInstant, describeRange, dayCount, type ReportPreset } from '../content/report.ts';

export const MAX_RECIPIENTS = 50;
const MAX_ADDRESS = 254;
/**
 * 메일 주소 모양(안내용). server는 알림 채널과 같은 규칙(`Channels.EMAIL_ADDRESS`)으로 다시 본다. 제어 문자·공백·꺾쇠는 받지 않는다 —
 * 메일 머리(RCPT TO)에 들어가는 값이다.
 */
// 제어 문자를 일부러 막는다(메일 머리 주입 방지) — 정규식 안의 제어 문자 범위가 그 목적이다.
// eslint-disable-next-line no-control-regex
const EMAIL = /^[^\s@<>()",;:\\[\]\u0000-\u001f\u007f]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$/;

export const FORMAT_LABELS: Readonly<Record<ReportFormat, string>> = { pdf: 'PDF', xlsx: 'Excel' };

/** 메일 채널이 없을 때(RP-R5 S1 ②). 채널은 알람 통지 채널(메일)을 같이 쓴다(RP-D11) — 안내 옆 링크가 채널 화면으로 간다(J41 `NoMailChannel`). */
export const NO_MAIL_CHANNEL = '메일 서버가 없다 — 알람 통지 채널(메일)에 사내 SMTP 릴레이를 먼저 등록한다. 보고서는 그 채널의 메일 서버로 보낸다.';

export const WEEKDAY_LABELS: readonly string[] = ['월', '화', '수', '목', '금', '토', '일'];

// ---------------------------------------------------------------- 경로

/** 예약 화면 주소. */
export function schedulesHref(params: Readonly<Record<string, string>> = {}): string {
  const search = new URLSearchParams(params).toString();
  return `#${PATHS.reportSchedules}${search.length > 0 ? `?${search}` : ''}`;
}

/** 이력 화면 주소. `runId`면 그 줄의 오른쪽 상세를 연다(메일 링크와 같은 모양). */
export function historyHref(runId?: string): string {
  return `#${PATHS.reportHistory}${runId === undefined ? '' : `?run=${encodeURIComponent(runId)}`}`;
}

/**
 * 같은 조건으로 열기(RP-R8): 그 템플릿 보드·그 기간. 콘텐츠 보드 주소(`#/board/<id>`)로 주면 앱이 탭 화면 주소로 바꾼다(routes.ts `rewriteBoardHref`).
 * 숫자는 지금 다시 계산한다 — 화면 머리가 그것을 적는다.
 */
export function reopenHref(run: Pick<ReportRun, 'template' | 'from' | 'to'>): string {
  const search = new URLSearchParams({ from: run.from, to: run.to });
  return `#/board/${encodeURIComponent(run.template.id)}?${search.toString()}`;
}

/** 주소의 `?key=` 하나. 외부 입력이라 ID 모양(`^[a-z0-9]{1,64}$`)만 받는다. */
export function idParam(hash: string, key: string): string | null {
  const at = hash.indexOf('?');
  const value = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1)).get(key);
  return value !== null && /^[a-z0-9]{1,64}$/.test(value) ? value : null;
}

/** 주소의 새 예약 요청(`?new=1&template=&preset=`). 템플릿 id는 콘텐츠 id 모양만. */
export function newScheduleRequest(hash: string): { readonly template: string | null; readonly preset: ReportPreset | null } | null {
  const at = hash.indexOf('?');
  const params = new URLSearchParams(at < 0 ? '' : hash.slice(at + 1));
  if (params.get('new') !== '1') return null;
  const template = params.get('template');
  const preset = params.get('preset');
  return {
    template: template !== null && template.length <= 128 && /^[a-z][a-z0-9_]*(\.[a-z0-9_]+)+$/.test(template) ? template : null,
    preset: preset === 'yesterday' || preset === 'last_week' || preset === 'last_month' ? preset : null,
  };
}

// ---------------------------------------------------------------- 주기

/** 지금 보던 기간 → 예약 주기 기본값(report.md S1: 지난주면 매주 월요일 09:00). */
export function defaultCadence(preset: ReportPreset | null): ReportCadence {
  if (preset === 'yesterday') return { kind: 'daily', time: '09:00' };
  if (preset === 'last_month') return { kind: 'monthly', time: '09:00', day: 1 };
  return { kind: 'weekly', time: '09:00', weekday: 1 };
}

/** 주기 글자: "매주 월 09:00", "매월 말일 09:00". */
export function cadenceText(cadence: ReportCadence): string {
  switch (cadence.kind) {
    case 'daily':
      return `매일 ${cadence.time}`;
    case 'weekly':
      return `매주 ${WEEKDAY_LABELS[(cadence.weekday ?? 1) - 1] ?? '?'} ${cadence.time}`;
    case 'monthly':
      return `매월 ${cadence.day === 'last' ? '말일' : `${cadence.day ?? 1}일`} ${cadence.time}`;
    default:
      return '';
  }
}

/** 주기가 보낼 기간 글자(RP-R4 — 실행 시각 기준 직전 달력 기간). */
export function cadencePeriodText(cadence: Pick<ReportCadence, 'kind'>): string {
  return cadence.kind === 'daily' ? '어제(0시~24시)' : cadence.kind === 'weekly' ? '지난주(월~일)' : '지난달(1일~말일)';
}

/** 주기 종류를 바꿀 때 다른 종류의 칸을 지운다(server는 다른 종류의 칸을 주면 422). */
export function withKind(cadence: ReportCadence, kind: ReportCadence['kind']): ReportCadence {
  if (kind === 'daily') return { kind, time: cadence.time };
  if (kind === 'weekly') return { kind, time: cadence.time, weekday: cadence.weekday ?? 1 };
  return { kind, time: cadence.time, day: cadence.day ?? 1 };
}

// ---------------------------------------------------------------- 받는 사람

/**
 * 받는 사람 글 → 주소 목록과 칸 아래 오류. 쉼표·세미콜론·줄바꿈으로 나눈다. 같은 주소는 한 번만(대소문자 무시) — server는 겹치면 거절한다.
 */
export function parseRecipients(text: string): { readonly list: readonly string[]; readonly errors: readonly string[] } {
  const list: string[] = [];
  const errors: string[] = [];
  const seen = new Set<string>();
  for (const raw of text.split(/[,;\n\r]+/)) {
    const address = raw.trim();
    if (address.length === 0) continue;
    if (address.length > MAX_ADDRESS || !EMAIL.test(address)) {
      errors.push(`메일 주소 모양이 아니다: ${address.slice(0, 64)}`);
      continue;
    }
    const key = address.toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    list.push(address);
  }
  if (list.length === 0 && errors.length === 0) errors.push('받는 사람을 한 명 이상 적는다');
  if (list.length > MAX_RECIPIENTS) errors.push(`받는 사람은 ${MAX_RECIPIENTS}명까지다(지금 ${list.length}명)`);
  return { list, errors };
}

// ---------------------------------------------------------------- 예약 초안

export interface ScheduleDraft {
  readonly name: string;
  readonly templateId: string;
  readonly cadence: ReportCadence;
  readonly formats: readonly ReportFormat[];
  readonly channelId: string;
  readonly recipients: string;
  readonly enabled: boolean;
}

export function draftOf(schedule: ReportSchedule): ScheduleDraft {
  return {
    name: schedule.name,
    templateId: schedule.template_id,
    cadence: schedule.cadence,
    formats: schedule.formats,
    channelId: schedule.channel_id,
    recipients: schedule.recipients.join('\n'),
    enabled: schedule.enabled,
  };
}

/** 새 예약 초안(report.md S1 ①: 템플릿·주기·기간·형식 PDF·받는 사람 = 내 메일). */
export function newDraft(templateId: string, templateTitle: string, preset: ReportPreset | null, myEmail: string | null, channelId: string): ScheduleDraft {
  const cadence = defaultCadence(preset);
  const unit = cadence.kind === 'daily' ? '일간' : cadence.kind === 'weekly' ? '주간' : '월간';
  return { name: `${unit} ${templateTitle}`.slice(0, 100), templateId, cadence, formats: ['pdf'], channelId, recipients: myEmail ?? '', enabled: true };
}

/** 초안 → 요청 본문과 칸별 오류. 오류가 있으면 `spec`은 `null`. */
export function specOf(draft: ScheduleDraft): { readonly spec: ReportScheduleSpec | null; readonly errors: Readonly<Record<string, readonly string[]>> } {
  const errors: Record<string, string[]> = {};
  const name = draft.name.trim();
  if (name.length < 1 || name.length > 100) errors['name'] = ['이름은 1~100자다'];
  if (!/^([01][0-9]|2[0-3]):[0-5][0-9]$/.test(draft.cadence.time)) errors['time'] = ['시각은 HH:mm(24시간)이다'];
  if (draft.formats.length === 0) errors['formats'] = ['형식을 하나 이상 고른다'];
  if (draft.channelId.length === 0) errors['channel'] = ['메일 서버(알림 채널)를 고른다'];
  const recipients = parseRecipients(draft.recipients);
  if (recipients.errors.length > 0) errors['recipients'] = [...recipients.errors];
  if (Object.keys(errors).length > 0) return { spec: null, errors };
  return {
    spec: {
      name,
      template_id: draft.templateId,
      cadence: withKind(draft.cadence, draft.cadence.kind),
      formats: [...draft.formats],
      channel_id: draft.channelId,
      recipients: [...recipients.list],
      enabled: draft.enabled,
    },
    errors,
  };
}

// ---------------------------------------------------------------- 이력 글자

/** 실행 기간 글자(시스템 시간대). 비교 기간 날 수가 다르면 둘 다 적는다(reports.yaml §2). */
export function runPeriodText(run: Pick<ReportRun, 'from' | 'to'>): string {
  return describeRange({ fromMs: Date.parse(run.from), toMs: Date.parse(run.to) });
}

export function compareText(run: Pick<ReportRun, 'from' | 'to' | 'compare_from' | 'compare_to'>): string {
  const range = { fromMs: Date.parse(run.from), toMs: Date.parse(run.to) };
  const compare = { fromMs: Date.parse(run.compare_from), toMs: Date.parse(run.compare_to) };
  const days = dayCount(range);
  const compareDays = dayCount(compare);
  return `${describeRange(compare)}${days === compareDays ? '' : ` (${compareDays}일 — 이번 ${days}일)`}`;
}

/** 시각 글자(시스템 시간대). 없으면 `null`. */
export function instantText(value: string | null | undefined): string | null {
  if (value === null || value === undefined) return null;
  const ms = Date.parse(value);
  return Number.isFinite(ms) ? describeInstant(ms) : null;
}

/** 만든 주체: 예약 이름 · 사람 · 다시 시도 · 보내 보기. */
export function triggerText(run: Pick<ReportRun, 'trigger'>, scheduleNames: ReadonlyMap<string, string>): string {
  const { trigger } = run;
  const schedule = trigger.schedule_id === null ? null : (scheduleNames.get(trigger.schedule_id) ?? `예약 ${trigger.schedule_id}`);
  // 만든 사람은 계정 이름으로(FX4 — 실행 기록의 user_name, 감사와 같다). 옛 기록·지운 계정이라 이름이 없으면 ID.
  const person = trigger.user_name ?? trigger.user_id ?? null;
  switch (trigger.kind) {
    case 'schedule':
      return schedule ?? '예약';
    case 'test':
      return `보내 보기${schedule === null ? '(저장 전)' : ` · ${schedule}`}`;
    case 'retry':
      return `다시 시도${schedule === null ? '' : ` · ${schedule}`}${person === null ? '' : ` · ${person}`}`;
    case 'manual':
      return person ?? '사람';
    default:
      return '';
  }
}

export function sizeText(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

export function elapsedText(ms: number | null): string | null {
  if (ms === null) return null;
  if (ms < 1000) return `${ms} ms`;
  const seconds = Math.round(ms / 1000);
  return seconds < 60 ? `${seconds}초` : `${Math.floor(seconds / 60)}분 ${seconds % 60}초`;
}

/** 파일 크기 요약: "PDF 0.8 MB · Excel 102 KB". 지운 파일은 "지움". */
export function filesText(run: Pick<ReportRun, 'files'>): string | null {
  if (run.files.length === 0) return null;
  return run.files.map((file) => `${FORMAT_LABELS[file.format]} ${file.available ? sizeText(file.size_bytes) : '지움'}`).join(' · ');
}

/** 발송 요약: "2명 넘김", "1명 넘김 · 1명 거절". 발송이 없으면 `null`. */
export function deliveryText(run: Pick<ReportRun, 'deliveries'>): string | null {
  if (run.deliveries.length === 0) return null;
  const accepted = run.deliveries.filter((delivery) => delivery.result === 'accepted').length;
  const failed = run.deliveries.length - accepted;
  return [accepted > 0 ? `${accepted}명 넘김` : null, failed > 0 ? `${failed}명 실패` : null].filter((part) => part !== null).join(' · ');
}

/** 받기·보내 보기 결과 한 줄(report.md S1 ③: "보냄 — PDF 0.8 MB, Excel 0.1 MB, 생성 12초"). */
export function outcomeText(run: ReportRun): string {
  const files = filesText(run);
  const elapsed = elapsedText(run.elapsed_ms);
  const head = run.state === 'failed' ? `실패 — ${run.reason ?? '이유 없음'}` : run.state === 'skipped' ? `건너뜀 — ${run.reason ?? ''}` : run.state === 'partially_succeeded' ? '일부 성공' : '다 됨';
  const sent = deliveryText(run);
  return [head, files, elapsed === null ? null : `생성 ${elapsed}`, sent].filter((part) => part !== null && part !== '').join(' · ');
}
