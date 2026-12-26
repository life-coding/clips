/**
 * 원본 보관 기간(작업 FX11, mvp-goals ST-G3, system.yaml §7). Monitor › System의 저장 공간 묶음 안.
 *
 * 묶음(원본 표)마다 **설정 일수**와 **실제 보관 일수**(가장 오래된 날부터 오늘까지)를 나란히 보인다. 디스크 상한은 보관 기간과 무관하게
 * 가장 오래된 날을 지운다 — 실제가 설정보다 적으면 고객이 아는 보관 기간과 다르다(아직 덜 쌓였을 수도 있다. 일찍 지웠으면 알람
 * `sys.retention_early_delete`가 뜬다). 롤업(통계)은 보기만 한다.
 *
 * 바꾸기는 최상위 관리자만(줄이면 로그가 지워져 되돌릴 수 없다). 순서: 일수 고치기 → **미리 보기**(지울 날·크기) → 지울 날이 있으면
 * "지울 양을 확인했다"를 골라야 적용된다. 적용은 감사에 남는다. 막는 것은 server다(409·422) — 화면은 먼저 알려 주는 편의다.
 */
import { useCallback, useEffect, useState } from 'react';
import {
  RETENTION_MAX_DAYS,
  RETENTION_MIN_DAYS,
  formatBytes,
  formatNumber,
  getRetention,
  previewRetention,
  updateRetention,
  type LogRetention,
  type RetentionPreview,
  type RetentionSettings,
} from '@web/api-client';
import { Button, Card, ProblemView, StatusBadge, type StatusTone } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import './retention.css';

/** 다시 읽는 간격. 날 단위 값이라 자주 볼 까닭이 없다(일별 저장 사용량과 같다). */
const REFRESH_MS = 5 * 60_000;

/** 화면에 보이는 묶음 이름. 모르는 묶음(새 카테고리)은 이름 그대로다 — 장비별 분기를 두지 않는다. */
const GROUP_LABELS: Readonly<Record<string, string>> = {
  traffic: '트래픽',
  threat: '위협',
  ddos: 'DDoS',
  metrics: '카운터·상태',
  auth_vpn: 'VPN 인증',
  system: '시스템·관리',
  file_malware: '파일·악성코드',
  raw: '원문(분류 전)',
};

const INTERVAL_LABELS: Readonly<Record<string, string>> = { '1m': '1분', '1h': '1시간', '1d': '1일' };

export const groupLabel = (group: string): string => GROUP_LABELS[group] ?? group;

/** 실제 보관 상태. `short` = 실제 < 설정(덜 쌓였거나 일찍 지웠다), `empty` = 데이터 없음, `unknown` = 설정을 읽지 못함. */
export type RetentionState = 'ok' | 'short' | 'empty' | 'unknown';

export function retentionState(row: LogRetention): RetentionState {
  if (row.retention_days === null) return 'unknown';
  if (row.retained_days === null) return 'empty';
  return row.retained_days < row.retention_days ? 'short' : 'ok';
}

const STATE_BADGE: Readonly<Record<RetentionState, { tone: StatusTone; label: string }>> = {
  ok: { tone: 'good', label: '채움' },
  short: { tone: 'warning', label: '설정보다 적음' },
  empty: { tone: 'neutral', label: '데이터 없음' },
  unknown: { tone: 'serious', label: '설정을 읽지 못함' },
};

/**
 * 고친 칸 → 보낼 값(지금과 다른 묶음만). 칸이 정수가 아니거나 범위 밖이면 `errors`에 묶음 이름을 담는다.
 */
export function draftChanges(
  settings: RetentionSettings,
  draft: Readonly<Record<string, string>>,
): { readonly logs: Record<string, number>; readonly errors: readonly string[] } {
  const logs: Record<string, number> = {};
  const errors: string[] = [];
  for (const row of settings.logs) {
    const text = draft[row.group];
    if (text === undefined) continue;
    const value = Number(text.trim());
    if (text.trim() === '' || !Number.isInteger(value) || value < RETENTION_MIN_DAYS || value > RETENTION_MAX_DAYS) {
      errors.push(row.group);
      continue;
    }
    if (value !== row.retention_days) logs[row.group] = value;
  }
  return { logs, errors };
}

/** 미리 보기 요약 한 줄. */
export function previewSummary(preview: RetentionPreview): string {
  const days = preview.changes.reduce((sum, change) => sum + change.delete_days, 0);
  if (days === 0) return '지워질 날이 없다 — 바로 적용할 수 있다.';
  return `${formatNumber(days)}일치 · ${formatBytes(preview.delete_bytes, 1)} · ${formatNumber(preview.delete_rows)}행이 지워진다. 되돌릴 수 없다.`;
}

export function RetentionCard({ canChange }: { readonly canChange: boolean }) {
  const settings = useRequest(useCallback((signal: AbortSignal) => getRetention({ signal }), []), { keepDataOnError: true });
  const { run } = settings;
  useEffect(() => {
    void run();
    const timer = setInterval(() => {
      if (globalThis.document?.hidden !== true) void run();
    }, REFRESH_MS);
    return () => clearInterval(timer);
  }, [run]);
  const [editing, setEditing] = useState(false);

  return (
    <Card
      span={12}
      title="원본 보관 기간"
      unit="일"
      hint="묶음(원본 표)마다 설정 일수와 실제로 남아 있는 일수(가장 오래된 날 → 오늘, UTC). 디스크가 상한에 닿으면 보관 기간과 무관하게 가장 오래된 날부터 지운다 — 실제가 설정보다 적으면 그 때문이거나 아직 덜 쌓였다."
      actions={
        canChange && settings.data !== null && !editing ? (
          <Button variant="secondary" icon="pencil" onClick={() => setEditing(true)}>
            보관 기간 바꾸기
          </Button>
        ) : undefined
      }
    >
      {settings.error !== null && <ProblemView error={settings.error} />}
      {settings.data !== null &&
        (editing ? (
          <RetentionEditor
            settings={settings.data}
            onDone={(next) => {
              setEditing(false);
              if (next) void run();
            }}
          />
        ) : (
          <RetentionTable settings={settings.data} />
        ))}
    </Card>
  );
}

function RetentionTable({ settings }: { readonly settings: RetentionSettings }) {
  return (
    <>
      <table className="rt-table">
        <thead>
          <tr>
            <th scope="col">묶음</th>
            <th scope="col" className="rt-num">설정</th>
            <th scope="col" className="rt-num">실제 보관</th>
            <th scope="col">가장 오래된 날</th>
            <th scope="col" className="rt-num">크기</th>
            <th scope="col">상태</th>
          </tr>
        </thead>
        <tbody>
          {settings.logs.map((row) => {
            const badge = STATE_BADGE[retentionState(row)];
            return (
              <tr key={row.group}>
                <th scope="row">
                  {groupLabel(row.group)} <span className="ds-text-muted">{row.table}</span>
                </th>
                <td className="rt-num">
                  {row.retention_days === null ? '–' : `${formatNumber(row.retention_days)}일`}
                  {row.retention_days !== null && row.retention_days !== row.default_days && (
                    <span className="ds-text-muted"> (기본 {formatNumber(row.default_days)})</span>
                  )}
                </td>
                <td className="rt-num">{row.retained_days === null ? '–' : `${formatNumber(row.retained_days)}일`}</td>
                <td>{row.oldest_day ?? '–'}</td>
                <td className="rt-num">{formatBytes(row.bytes, 1)}</td>
                <td>
                  <StatusBadge tone={badge.tone} label={badge.label} />
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
      <p className="ds-card__hint">
        롤업(통계·대시보드) 보관은 보기만 한다:{' '}
        {settings.rollups.map((rollup) => `${INTERVAL_LABELS[rollup.interval] ?? rollup.interval} ${formatNumber(rollup.retention_days)}일`).join(' · ')}.
      </p>
    </>
  );
}

function RetentionEditor({ settings, onDone }: { readonly settings: RetentionSettings; readonly onDone: (changed: boolean) => void }) {
  const [draft, setDraft] = useState<Record<string, string>>(() =>
    Object.fromEntries(settings.logs.map((row) => [row.group, row.retention_days === null ? '' : String(row.retention_days)])),
  );
  const [confirmed, setConfirmed] = useState(false);
  const { logs, errors } = draftChanges(settings, draft);
  const changed = Object.keys(logs).length > 0;
  const preview = useRequest(useCallback((signal: AbortSignal, target: Record<string, number>) => previewRetention(target, { signal }), []));
  const apply = useRequest(
    useCallback((signal: AbortSignal, target: Record<string, number>, confirm: boolean) => updateRetention(target, confirm, { signal }), []),
  );
  const previewData = preview.data;
  const deletes = previewData !== null && previewData.changes.some((change) => change.delete_days > 0);
  const previewFresh = previewData !== null && sameChanges(previewData, logs);

  useEffect(() => {
    if (apply.data !== null) onDone(true);
  }, [apply.data, onDone]);

  const edit = (group: string, value: string): void => {
    setDraft((current) => ({ ...current, [group]: value }));
    setConfirmed(false);
  };

  return (
    <div className="rt-editor" role="group" aria-label="보관 기간 바꾸기">
      <table className="rt-table">
        <thead>
          <tr>
            <th scope="col">묶음</th>
            <th scope="col" className="rt-num">지금</th>
            <th scope="col">새 일수({RETENTION_MIN_DAYS}~{RETENTION_MAX_DAYS})</th>
            <th scope="col" className="rt-num">지워질 날</th>
          </tr>
        </thead>
        <tbody>
          {settings.logs.map((row) => {
            const change = previewFresh ? previewData.changes.find((item) => item.group === row.group) : undefined;
            const bad = errors.includes(row.group);
            return (
              <tr key={row.group}>
                <th scope="row">{groupLabel(row.group)}</th>
                <td className="rt-num">{row.retention_days === null ? '–' : `${formatNumber(row.retention_days)}일`}</td>
                <td>
                  <input
                    className={`ds-input rt-days${bad ? ' rt-days--bad' : ''}`}
                    type="number"
                    inputMode="numeric"
                    min={RETENTION_MIN_DAYS}
                    max={RETENTION_MAX_DAYS}
                    aria-label={`${groupLabel(row.group)} 새 보관 일수`}
                    aria-invalid={bad}
                    value={draft[row.group] ?? ''}
                    onChange={(event) => edit(row.group, event.target.value)}
                  />
                </td>
                <td className="rt-num">
                  {change === undefined ? '–' : change.delete_days === 0 ? '없음' : `${formatNumber(change.delete_days)}일 · ${formatBytes(change.delete_bytes, 1)}`}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
      {errors.length > 0 && (
        <p className="rt-banner rt-banner--bad" role="alert">
          보관 일수는 {RETENTION_MIN_DAYS}~{RETENTION_MAX_DAYS} 사이의 정수다: {errors.map(groupLabel).join(', ')}
        </p>
      )}
      {preview.error !== null && <ProblemView error={preview.error} />}
      {apply.error !== null && <ProblemView error={apply.error} />}
      {previewFresh && (
        <p className={`rt-banner${deletes ? ' rt-banner--warn' : ''}`} role="status">
          {previewSummary(previewData)}
        </p>
      )}
      {previewFresh && deletes && (
        <label className="rt-confirm">
          <input type="checkbox" checked={confirmed} onChange={(event) => setConfirmed(event.target.checked)} /> 지워질 양을 확인했다 — 줄인 일수보다
          오래된 로그를 지운다
        </label>
      )}
      <span className="rt-actions">
        <Button variant="secondary" onClick={() => onDone(false)}>
          취소
        </Button>
        <Button variant="secondary" disabled={!changed || errors.length > 0 || preview.pending} onClick={() => void preview.run(logs)}>
          미리 보기
        </Button>
        <Button
          disabled={!changed || errors.length > 0 || !previewFresh || (deletes && !confirmed) || apply.pending}
          onClick={() => void apply.run(logs, deletes && confirmed)}
        >
          적용
        </Button>
      </span>
    </div>
  );
}

/** 미리 보기가 지금 고친 값과 같은 것인가(고친 뒤 다시 미리 보아야 적용할 수 있다). */
function sameChanges(preview: RetentionPreview, logs: Readonly<Record<string, number>>): boolean {
  const groups = Object.keys(logs);
  return preview.changes.length === groups.length && preview.changes.every((change) => logs[change.group] === change.to_days);
}
