/**
 * 목의 형식 감지와 필드 분리 (docs/ui/log-onboarding.md §8).
 *
 * **목 전용이다.** 실제 ingest는 byte 단위 분할로 정규식 없이 나눈다(AGENTS.md §5.6). 여기는 화면이 볼
 * 결과 모양을 만들 뿐이라 읽기 쉬운 코드를 택했다. 그래도 입력은 적대적이라고 보고 상한을 건다
 * (docs/coding-rules.md §3.1).
 */
import type { LogFormat } from '@web/api-client';

/** 필드 수 상한. 명세 `MappingDocument.fields`의 maxItems와 같다. */
export const MAX_FIELDS = 512;
/** JSON 중첩 깊이 상한. 역직렬화 폭탄을 막는다. */
const MAX_JSON_DEPTH = 8;
/** 원본 한 건 상한. 명세 `RawSample.raw`의 maxLength와 같다. */
export const MAX_RAW_CHARS = 8192;

export type ParsedFields = ReadonlyMap<string, string>;

export interface Detection {
  readonly format: LogFormat;
  readonly confidence: number;
}

/** syslog 머리(`<PRI>` + 시각 + 호스트) 뒤의 본문. 없으면 원본 그대로. */
export function syslogBody(raw: string): string {
  if (!raw.startsWith('<')) return raw;
  const close = raw.indexOf('>');
  if (close < 0 || close > 5) return raw;
  // 머리 모양이 장비마다 다르다. 본문 시작을 형식 표지로 찾는다.
  for (const marker of ['CEF:', 'LEEF:', '{']) {
    const at = raw.indexOf(marker, close);
    if (at >= 0) return raw.slice(at);
  }
  // kv: `<PRI>Mmm dd hh:mm:ss host ` 다음부터. 공백 세 덩어리 + 호스트를 건너뛴다.
  const parts = raw.slice(close + 1).split(' ').filter((part) => part.length > 0);
  return parts.slice(4).join(' ');
}

export function detectFormat(raw: string): Detection {
  const body = syslogBody(raw.slice(0, MAX_RAW_CHARS)).trimStart();
  if (body.startsWith('CEF:')) return { format: 'cef', confidence: 0.98 };
  if (body.startsWith('LEEF:')) return { format: 'leef', confidence: 0.98 };
  if (body.startsWith('{') && parseJson(body) !== null) return { format: 'json', confidence: 0.95 };
  const kv = parseKv(body, ' ', '=');
  if (kv.size >= 3) return { format: 'kv', confidence: 0.8 };
  const columns = splitCsv(body, ',');
  if (columns.length >= 3) return { format: 'csv', confidence: 0.6 };
  return { format: 'unknown', confidence: 0.2 };
}

export interface ParseOptions {
  readonly csvDelimiter?: string;
  readonly kvPairSeparator?: string;
  readonly kvValueSeparator?: string;
}

/** 형식대로 나눈다. 나눌 수 없으면 `null`(미리보기의 `failed`). */
export function parseByFormat(raw: string, format: LogFormat, options: ParseOptions = {}): ParsedFields | null {
  const body = syslogBody(raw.slice(0, MAX_RAW_CHARS)).trimStart();
  switch (format) {
    case 'cef':
      return body.startsWith('CEF:') ? parseCef(body) : null;
    case 'leef':
      return body.startsWith('LEEF:') ? parseLeef(body) : null;
    case 'json':
      return parseJson(body);
    case 'kv': {
      const fields = parseKv(body, options.kvPairSeparator ?? ' ', options.kvValueSeparator ?? '=');
      return fields.size > 0 ? fields : null;
    }
    case 'csv': {
      const columns = splitCsv(body, options.csvDelimiter ?? ',');
      if (columns.length < 2) return null;
      return new Map(columns.slice(0, MAX_FIELDS).map((value, at) => [`col_${at + 1}`, value]));
    }
    case 'unknown':
      return new Map([['raw', body]]);
    default: {
      const unreachable: never = format;
      throw new Error(`모르는 형식: ${String(unreachable)}`);
    }
  }
}

const CEF_HEADERS = ['version', 'device_vendor', 'device_product', 'device_version', 'signature_id', 'name', 'severity'];

/** `\|`·`\\`를 건너뛰며 `|`로 나눈다. 앞 7칸만 머리이고 나머지는 확장이다. */
function parseCef(body: string): ParsedFields | null {
  const headers: string[] = [];
  let current = '';
  let at = 4; // 'CEF:' 다음
  for (; at < body.length && headers.length < CEF_HEADERS.length; at += 1) {
    const ch = body[at];
    if (ch === '\\' && at + 1 < body.length) {
      current += body[at + 1];
      at += 1;
    } else if (ch === '|') {
      headers.push(current);
      current = '';
    } else {
      current += ch;
    }
  }
  if (headers.length < CEF_HEADERS.length) return null;
  const fields = new Map<string, string>();
  CEF_HEADERS.forEach((name, index) => fields.set(`cef.${name}`, headers[index] ?? ''));
  for (const [key, value] of parseCefExtension(body.slice(at))) {
    if (fields.size >= MAX_FIELDS) break;
    fields.set(key, value);
  }
  return fields;
}

/** CEF 확장: 값에 공백이 들어갈 수 있어 "다음 `key=`가 시작하는 곳"까지가 값이다. */
function parseCefExtension(text: string): Map<string, string> {
  const result = new Map<string, string>();
  const keyStart = /(?:^|\s)([A-Za-z0-9_.]{1,64})=/g;
  const marks: { key: string; valueStart: number; matchStart: number }[] = [];
  for (const match of text.matchAll(keyStart)) {
    const index = match.index ?? 0;
    // `\=`로 이스케이프된 등호는 키가 아니다.
    if (index > 0 && text[index + match[0].length - 2] === '\\') continue;
    marks.push({ key: match[1] ?? '', valueStart: index + match[0].length, matchStart: index });
    if (marks.length >= MAX_FIELDS) break;
  }
  marks.forEach((mark, index) => {
    const end = index + 1 < marks.length ? (marks[index + 1]?.matchStart ?? text.length) : text.length;
    result.set(mark.key, text.slice(mark.valueStart, end).trim().replaceAll('\\=', '=').replaceAll('\\\\', '\\'));
  });
  return result;
}

/** LEEF 1.0: `LEEF:1.0|vendor|product|version|eventID|` + 탭 구분 속성. 목의 기본 콘텐츠 설명용. */
function parseLeef(body: string): ParsedFields | null {
  const parts = body.split('|');
  if (parts.length < 6) return null;
  const fields = new Map<string, string>([
    ['leef.vendor', parts[1] ?? ''],
    ['leef.product', parts[2] ?? ''],
    ['leef.version', parts[3] ?? ''],
    ['leef.event_id', parts[4] ?? ''],
  ]);
  for (const [key, value] of parseKv(parts.slice(5).join('|'), '\t', '=')) fields.set(key, value);
  return fields;
}

function parseJson(body: string): ParsedFields | null {
  let value: unknown;
  try {
    value = JSON.parse(body);
  } catch {
    // 깨진 JSON은 일상이다(docs/coding-rules.md §3.1). 이 건만 "나눌 수 없음"으로 센다.
    return null;
  }
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return null;
  const fields = new Map<string, string>();
  flatten(value as Record<string, unknown>, '', 0, fields);
  return fields;
}

function flatten(node: Record<string, unknown>, prefix: string, depth: number, out: Map<string, string>): void {
  for (const [key, value] of Object.entries(node)) {
    if (out.size >= MAX_FIELDS) return;
    const name = prefix.length > 0 ? `${prefix}.${key}` : key;
    if (typeof value === 'object' && value !== null && !Array.isArray(value) && depth + 1 < MAX_JSON_DEPTH) {
      flatten(value as Record<string, unknown>, name, depth + 1, out);
    } else if (value === null) {
      out.set(name, '');
    } else {
      out.set(name, typeof value === 'string' ? value : JSON.stringify(value));
    }
  }
}

/** `key=value` 나열. 값은 `"..."`로 감쌀 수 있다. */
export function parseKv(body: string, pairSeparator: string, valueSeparator: string): Map<string, string> {
  const result = new Map<string, string>();
  let at = 0;
  while (at < body.length && result.size < MAX_FIELDS) {
    while (body.startsWith(pairSeparator, at)) at += pairSeparator.length;
    const eq = body.indexOf(valueSeparator, at);
    if (eq < 0) break;
    const key = body.slice(at, eq);
    if (key.length === 0 || key.length > 64 || key.includes(pairSeparator) || key.includes('"')) {
      // 키 자리가 키 모양이 아니다 — kv가 아니거나 깨졌다. 다음 구분자로 건너뛴다.
      const next = body.indexOf(pairSeparator, at);
      if (next < 0) break;
      at = next + pairSeparator.length;
      continue;
    }
    let valueStart = eq + valueSeparator.length;
    let value: string;
    if (body[valueStart] === '"') {
      valueStart += 1;
      const close = body.indexOf('"', valueStart);
      const end = close < 0 ? body.length : close;
      value = body.slice(valueStart, end);
      at = end + 1;
    } else {
      const next = body.indexOf(pairSeparator, valueStart);
      const end = next < 0 ? body.length : next;
      value = body.slice(valueStart, end);
      at = end;
    }
    result.set(key, value);
  }
  return result;
}

/** 큰따옴표를 지키는 CSV 한 줄 분할. */
export function splitCsv(line: string, delimiter: string): string[] {
  const columns: string[] = [];
  let current = '';
  let quoted = false;
  for (let at = 0; at < line.length && columns.length < MAX_FIELDS; at += 1) {
    const ch = line[at];
    if (quoted) {
      if (ch === '"' && line[at + 1] === '"') {
        current += '"';
        at += 1;
      } else if (ch === '"') {
        quoted = false;
      } else {
        current += ch;
      }
    } else if (ch === '"' && current.length === 0) {
      quoted = true;
    } else if (ch === delimiter) {
      columns.push(current);
      current = '';
    } else {
      current += ch;
    }
  }
  columns.push(current);
  return columns;
}
