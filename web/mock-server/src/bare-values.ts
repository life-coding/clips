/**
 * 맨 값(필드 없이 값만 넣기)의 모양 판정과 후보 필드 표 — spec/dsl/README.md §11 (J42).
 *
 * 표의 원본은 spec/dsl/bare-values.json이고, server `BareValueRules`(Java)·spec/verify(Go)와 **같은 골든**
 * (spec/dsl/examples/bare-values.golden.json)으로 검사한다(`__tests__/j42.test.ts`). 정규식 없이 글자 단위로 본다 —
 * 서버 구현과 판정이 갈라지지 않게 같은 순서·같은 규칙으로 옮겼다.
 */

export type BareShape = 'cidr' | 'ipv4' | 'ipv6' | 'md5' | 'sha256' | 'email' | 'domain' | 'number' | 'word';
export type BareMatch = 'eq' | 'contains' | 'cidr_range';

export interface BareRule {
  readonly shape: BareShape;
  readonly label: string;
  readonly fields: readonly { readonly field: string; readonly match: BareMatch }[];
  /** 후보가 없는 모양의 거절 문구. */
  readonly reason?: string;
}

/** IR 문자열 리터럴 상한(bare-values.json `max_value_length`). */
export const MAX_BARE_VALUE_LENGTH = 1024;

const IP_FIELDS = ['src_ip', 'dst_ip', 'nat_src_ip', 'nat_dst_ip', 'virtual_ip'] as const;
const USER_FIELDS = ['user', 'user_name', 'user_uid', 'dst_user_uid'] as const;

/** 판정 순서 = 배열 순서(§11.2). */
export const BARE_RULES: readonly BareRule[] = [
  { shape: 'cidr', label: 'IP 대역', fields: IP_FIELDS.map((field) => ({ field, match: 'cidr_range' as const })) },
  { shape: 'ipv4', label: 'IP', fields: IP_FIELDS.map((field) => ({ field, match: 'eq' as const })) },
  { shape: 'ipv6', label: 'IP', fields: IP_FIELDS.map((field) => ({ field, match: 'eq' as const })) },
  { shape: 'md5', label: 'MD5 해시', fields: [{ field: 'target_file_md5', match: 'eq' }] },
  { shape: 'sha256', label: 'SHA-256 해시', fields: [{ field: 'target_file_sha256', match: 'eq' }] },
  { shape: 'email', label: '메일 주소', fields: USER_FIELDS.map((field) => ({ field, match: 'eq' as const })) },
  {
    shape: 'domain',
    label: '도메인',
    fields: [
      { field: 'src_hostname', match: 'eq' },
      { field: 'dst_hostname', match: 'eq' },
      { field: 'query_hostname', match: 'eq' },
      { field: 'url', match: 'contains' },
    ],
  },
  { shape: 'number', label: '숫자', fields: [], reason: "숫자만으로는 필드를 고를 수 없다 — 'dst_port = 445'처럼 필드를 적는다" },
  { shape: 'word', label: '사용자', fields: USER_FIELDS.map((field) => ({ field, match: 'eq' as const })) },
];

const isDigit = (c: string): boolean => c >= '0' && c <= '9';
const isLetter = (c: string): boolean => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
const isHex = (text: string): boolean => [...text].every((c) => isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'));

/** 앞 0 없는 10진수(`0`은 허용). */
function isDecimal(text: string, maxDigits: number, maxValue: number): boolean {
  if (text.length < 1 || text.length > maxDigits || (text.length > 1 && text[0] === '0')) return false;
  if (![...text].every(isDigit)) return false;
  return Number(text) <= maxValue;
}

export function isIpv4(text: string): boolean {
  const parts = text.split('.');
  return parts.length === 4 && parts.every((part) => isDecimal(part, 3, 255));
}

/** `:`로 나눈 16진 묶음 수(빈 글은 0, 틀리면 -1). `ipv4Last`면 마지막 자리 점 표기를 2로 센다. */
function countGroups(groups: string, ipv4Last: boolean): number {
  if (groups === '') return 0;
  const parts = groups.split(':');
  let count = 0;
  for (let i = 0; i < parts.length; i++) {
    const part = parts[i] as string;
    if (i === parts.length - 1 && ipv4Last && part.includes('.')) return isIpv4(part) ? count + 2 : -1;
    if (part.length < 1 || part.length > 4 || !isHex(part)) return -1;
    count++;
  }
  return count;
}

export function isIpv6(text: string): boolean {
  if (!text.includes(':') || text.includes('%')) return false;
  const doubleColon = text.indexOf('::');
  if (doubleColon < 0) return countGroups(text, true) === 8;
  if (text.indexOf('::', doubleColon + 1) >= 0) return false;
  const head = countGroups(text.slice(0, doubleColon), false);
  const tail = countGroups(text.slice(doubleColon + 2), true);
  return head >= 0 && tail >= 0 && head + tail <= 7;
}

export function isCidr(text: string): boolean {
  const parts = text.split('/');
  if (parts.length !== 2) return false;
  const [address, bits] = parts as [string, string];
  if (isIpv4(address)) return isDecimal(bits, 2, 32);
  if (isIpv6(address)) return isDecimal(bits, 3, 128);
  return false;
}

function isLabel(label: string): boolean {
  if (label.length < 1 || label.length > 63 || label.startsWith('-') || label.endsWith('-')) return false;
  return [...label].every((c) => isLetter(c) || isDigit(c) || c === '-');
}

export function isDomain(text: string): boolean {
  if (text.length > 253) return false;
  const labels = text.split('.');
  if (labels.length < 2 || !labels.every(isLabel)) return false;
  const top = labels.at(-1) as string;
  return top.length >= 2 && [...top].every(isLetter);
}

export function isEmail(text: string): boolean {
  const at = text.indexOf('@');
  if (at < 1 || at > 64 || text.indexOf('@', at + 1) >= 0) return false;
  if (![...text.slice(0, at)].every((c) => isLetter(c) || isDigit(c) || '._%+-'.includes(c))) return false;
  return isDomain(text.slice(at + 1));
}

export function isNumber(text: string): boolean {
  const body = text.startsWith('-') ? text.slice(1) : text;
  return body.split('.').every((part) => part.length > 0 && [...part].every(isDigit));
}

/** 값 글 → 모양. 표 순서대로 처음 맞는 것(§11.2). */
export function classifyBareValue(value: string): BareShape {
  if (isCidr(value)) return 'cidr';
  if (isIpv4(value)) return 'ipv4';
  if (isIpv6(value)) return 'ipv6';
  if (value.length === 32 && isHex(value)) return 'md5';
  if (value.length === 64 && isHex(value)) return 'sha256';
  if (isEmail(value)) return 'email';
  if (isDomain(value)) return 'domain';
  if (isNumber(value)) return 'number';
  return 'word';
}

export function bareRule(shape: BareShape): BareRule {
  return BARE_RULES.find((rule) => rule.shape === shape) as BareRule;
}

/** 주소 글 → 바이트(4 또는 16). 모양은 호출자가 먼저 봤다. */
function addressBytes(text: string): number[] {
  if (isIpv4(text)) return text.split('.').map(Number);
  const [headText, tailText] = text.includes('::') ? (text.split('::') as [string, string]) : [text, null];
  const groups = (part: string): number[] => {
    if (part === '') return [];
    const out: number[] = [];
    for (const group of part.split(':')) {
      if (group.includes('.')) {
        const v4 = group.split('.').map(Number) as [number, number, number, number];
        out.push((v4[0] << 8) | v4[1], (v4[2] << 8) | v4[3]);
      } else {
        out.push(parseInt(group, 16));
      }
    }
    return out;
  };
  const head = groups(headText);
  const tail = tailText === null ? [] : groups(tailText);
  const all = [...head, ...new Array<number>(8 - head.length - tail.length).fill(0), ...tail];
  return all.flatMap((g) => [g >> 8, g & 0xff]);
}

/** 바이트 → 글. IPv6는 RFC 5952 §4(IPv4-mapped도 16진 묶음 — §11.3). */
export function formatAddress(bytes: readonly number[]): string {
  if (bytes.length === 4) return bytes.join('.');
  const groups: number[] = [];
  for (let i = 0; i < 8; i++) groups.push(((bytes[2 * i] as number) << 8) | (bytes[2 * i + 1] as number));
  let bestStart = -1;
  let bestLength = 0;
  for (let i = 0; i < 8; ) {
    if (groups[i] !== 0) {
      i++;
      continue;
    }
    let j = i;
    while (j < 8 && groups[j] === 0) j++;
    if (j - i >= 2 && j - i > bestLength) {
      bestStart = i;
      bestLength = j - i;
    }
    i = j;
  }
  let out = '';
  for (let i = 0; i < 8; i++) {
    if (i === bestStart) {
      out += '::';
      i += bestLength - 1;
      continue;
    }
    if (i > 0 && i !== bestStart + bestLength) out += ':';
    out += (groups[i] as number).toString(16);
  }
  return out;
}

/** 대역의 첫 주소(호스트 비트 0)·끝 주소(호스트 비트 1). */
export function cidrBounds(cidr: string): [string, string] {
  const [address, bitsText] = cidr.split('/') as [string, string];
  const bits = Number(bitsText);
  const first = addressBytes(address);
  const last = [...first];
  for (let i = bits; i < first.length * 8; i++) {
    const mask = 1 << (7 - (i % 8));
    const index = Math.floor(i / 8);
    first[index] = (first[index] as number) & ~mask & 0xff;
    last[index] = (last[index] as number) | mask;
  }
  return [formatAddress(first), formatAddress(last)];
}
