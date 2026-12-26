/**
 * 보드 위젯의 알람 행을 눌렀을 때 화면을 떠나지 않고 여는 옆 패널(R3-24). 개체 값(IP·장비)이 옆 패널로 열리는 것과 같은 동작이다 —
 * 보던 보드와 기간을 잃지 않는다. 처리(확인·담당·해결)는 알람 화면에서 하므로 여기서는 요약만 보이고 "알람 화면에서 열기"를 둔다.
 *
 * 값은 누른 행(알람 목록 API의 한 줄) 그대로다 — 따로 묻지 않는다. 알람 이름·대상 이름은 사용자·장비가 정한 글자라
 * `sanitizeCell`을 거친 글자만 그린다.
 */
import { formatDateTime, type AlertSeverity, type ConditionState, type HandlingState } from '@web/api-client';
import { Flyout, StatusBadge, sanitizeCell, type StatusTone } from '@web/design-system';
import { PATHS } from '@web/shell';
import { CONDITION_LABEL, HANDLING_LABEL, SEVERITY_LABEL } from '../alerts/model.ts';
import type { ResultRow } from './model.ts';

const SEVERITY_TONE: Readonly<Record<AlertSeverity, StatusTone>> = {
  fatal: 'critical',
  critical: 'critical',
  high: 'serious',
  medium: 'warning',
  low: 'neutral',
  informational: 'neutral',
};

function text(value: unknown): string | null {
  return typeof value === 'string' || typeof value === 'number' ? sanitizeCell(value) : null;
}

function labelOf<K extends string>(table: Readonly<Record<K, string>>, value: unknown): string | null {
  return typeof value === 'string' && Object.hasOwn(table, value) ? table[value as K] : text(value);
}

/** 알람 화면에서 이 알람을 여는 주소. */
export function alertScreenHref(id: string): string {
  return `#${PATHS.monitorAlerts}?alert=${encodeURIComponent(id)}`;
}

export interface AlertPeekProps {
  readonly id: string;
  readonly row: ResultRow;
  readonly onClose: () => void;
}

export function AlertPeek({ id, row, onClose }: AlertPeekProps) {
  const title = text(row['rule_title']) ?? '알람';
  const severity = typeof row['severity'] === 'string' && Object.hasOwn(SEVERITY_LABEL, row['severity']) ? (row['severity'] as AlertSeverity) : null;
  const items: ReadonlyArray<readonly [string, string | null]> = [
    ['대상', text(row['scope_name']) ?? text(row['scope_id'])],
    ['처리', labelOf<HandlingState>(HANDLING_LABEL, row['handling_state'])],
    ['조건', labelOf<ConditionState>(CONDITION_LABEL, row['condition_state'])],
    ['처음', typeof row['first_at'] === 'string' ? formatDateTime(row['first_at']) : null],
    ['마지막', typeof row['last_at'] === 'string' ? formatDateTime(row['last_at']) : null],
    ['묶인 건수', typeof row['count'] === 'number' ? row['count'].toLocaleString('en-US') : null],
  ];
  return (
    <Flyout
      title={title}
      label={`알람 ${title} 요약`}
      onClose={onClose}
      size="s"
      subhead={severity === null ? undefined : <StatusBadge tone={SEVERITY_TONE[severity]} label={SEVERITY_LABEL[severity]} />}
      footer={<a href={alertScreenHref(id)}>알람 화면에서 열기 — 확인·담당·해결</a>}
    >
      <table className="ds-kvtable">
        <tbody>
          {items.map(([label, value]) => (
            <tr key={label}>
              <th scope="row">{label}</th>
              <td>{value ?? <span className="ds-nodata">—</span>}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </Flyout>
  );
}
