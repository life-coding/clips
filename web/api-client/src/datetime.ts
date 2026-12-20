/**
 * 화면의 날짜·시각 표기를 한 곳에서 정한다 (J13).
 *
 * 왜 `toLocaleString('ko-KR')`을 쓰지 않는가: ko-KR 표기("2026. 12. 7. 0시 47분 57초", "오전 12:47")는 길어 넓은 표의 폭을 많이
 * 먹고, 브라우저·런타임마다 모양이 달라 화면끼리 어긋난다. 그래서 자리수가 고정된 `YYYY-MM-DD HH:mm:ss`(24시간, 0 채움)로 직접
 * 만든다. 시각은 RFC 3339 UTC로 오고 표시는 브라우저 지역 시각으로 한다(common.yaml §3).
 *
 * 숫자 표기와 상대 시각("3분 전")은 여기서 다루지 않는다.
 */

/** 해석할 수 있는 시각 입력. 문자열은 RFC 3339, 숫자는 epoch 밀리초. */
export type DateTimeInput = string | number | Date;

function toDate(value: DateTimeInput): Date | null {
  if (typeof value === 'string' && value.trim().length === 0) return null;
  const date = value instanceof Date ? value : new Date(value);
  return Number.isNaN(date.getTime()) ? null : date;
}

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

/**
 * 지역 시각 `YYYY-MM-DD HH:mm:ss`(예: `2026-12-07 00:47:57`). 자정은 `00`시다.
 * 해석할 수 없는 값(빈 문자열, 잘못된 형식, NaN)이면 `null` — 어떻게 보일지는 부르는 쪽이 정한다.
 */
export function formatDateTime(value: DateTimeInput): string | null {
  const date = toDate(value);
  if (date === null) return null;
  return (
    `${String(date.getFullYear()).padStart(4, '0')}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ` +
    `${pad2(date.getHours())}:${pad2(date.getMinutes())}:${pad2(date.getSeconds())}`
  );
}

/**
 * 좁은 자리에 쓰는 짧은 지역 시각 `MM-DD HH:mm`(예: `12-07 00:47`). 연도·초를 뺀 것 말고는 {@link formatDateTime}과 같다.
 * 해석할 수 없으면 `null`.
 */
export function formatDateTimeShort(value: DateTimeInput): string | null {
  const date = toDate(value);
  if (date === null) return null;
  return `${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ${pad2(date.getHours())}:${pad2(date.getMinutes())}`;
}
