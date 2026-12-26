/**
 * 로그 값 한 칸 — 결과 표·상세 패널·값 팝오버·칩이 같은 규칙으로 그린다 (docs/ui/search.md §3.4·§3.7).
 *
 * - 값은 적대적 입력이다. `sanitizeCell`을 거친 글자만 React 텍스트로 넣는다(HTML로 해석하지 않는다).
 * - `null`·`undefined`는 "값 없음"이라 "—"로 그린다. 빈 칸이나 0으로 그리지 않는다.
 * - 코드값 필드(`label_dictionary`)는 사전 라벨을 보이고 원래 코드는 툴팁에 둔다. 사전에 없으면 코드 그대로다.
 * - `severity`·`action`은 색 배지다(§3.7).
 * - 시각 필드(`type: timestamp`)는 지역 시각 `YYYY-MM-DD HH:mm:ss`로 보이고, 받은 RFC 3339 원문(밀리초·시간대 포함)은 툴팁에 둔다.
 */
import { useContext } from 'react';
import { StatusBadge, sanitizeCell } from '@web/design-system';
import { DeviceNamesContext, isDeviceColumn } from '../content/device-names.ts';
import { formatDateTime, type FieldDescriptor } from '@web/api-client';
import { actionTone, labelOf, severityTone, type DictionaryMap } from './catalog.ts';

/** 값의 표시 글자. 라벨이 있으면 라벨, 없으면 다듬은 원래 값. `null`이면 값 없음. */
export function displayText(
  field: Pick<FieldDescriptor, 'label_dictionary' | 'type'> | undefined,
  value: unknown,
  dictionaries: DictionaryMap,
): { readonly text: string | null; readonly code: string | null } {
  const raw = sanitizeCell(value);
  if (raw === null) return { text: null, code: null };
  const dictionaryName = field?.label_dictionary;
  if (dictionaryName != null) {
    const label = labelOf(dictionaries.get(dictionaryName), value);
    if (label !== null) return { text: sanitizeCell(label), code: raw };
  }
  if (field?.type === 'timestamp') return { text: formatDateTime(raw) ?? raw, code: null };
  return { text: raw, code: null };
}

export interface FieldValueProps {
  readonly name: string;
  readonly field: FieldDescriptor | undefined;
  readonly value: unknown;
  readonly dictionaries: DictionaryMap;
}

export function FieldValue({ name, field, value, dictionaries }: FieldValueProps) {
  const devices = useContext(DeviceNamesContext);
  const { text, code } = displayText(field, value, dictionaries);
  // 장비는 번호 대신 대장 이름(R3-11) — 알람·Monitor Devices와 같은 글자. 번호는 툴팁에 둔다.
  const deviceName = isDeviceColumn(name) && text !== null ? devices.get(text) : undefined;
  if (deviceName !== undefined) {
    const shown = sanitizeCell(deviceName) ?? text;
    return <span title={`${shown} (장비 ID ${text})`}>{shown}</span>;
  }
  if (text === null) {
    return (
      <span className="ds-nodata" title="값이 없다 (0이나 빈 문자열과 다르다)">
        —
      </span>
    );
  }
  const original = field?.type === 'timestamp' ? sanitizeCell(value) : null;
  const title = code !== null ? `${text} (코드 ${code})` : original !== null && original !== text ? `${text} (원문 ${original})` : text;
  if (name === 'severity') return <StatusBadge tone={severityTone(value)} label={text} title={title} />;
  if (name === 'action') return <StatusBadge tone={actionTone(value)} label={text} title={title} />;
  return <span title={title}>{text}</span>;
}
