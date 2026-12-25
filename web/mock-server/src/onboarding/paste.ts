/**
 * 목의 붙여넣은 샘플 나누기 (POST /api/v1/ingest/sample-suggestion, 작업 J44).
 *
 * server(PastedSamples.java)와 같은 규칙을 화면이 볼 모양으로만 재현한다: LF로 줄을 나누고 CR·BOM을 떼고 빈 줄을 세고,
 * 200줄·8192자 상한을 넘는 것은 세고 버리고 자른다. CSV 구분자는 줄마다 칸 수가 같은 것, 첫 줄이 이름 모양이고 둘째 줄과
 * 모양이 다르면 칸 이름 줄이다. 실제 분할은 server가 byte 단위로 한다 — 목은 읽기 쉬운 코드를 택했다.
 */
import type { LogFormat, LogSample, PasteSplit } from '@web/api-client';

type ListenerRef = LogSample['listener'];
import { MAX_RAW_CHARS, detectFormat, parseKv, splitCsv, syslogBody } from './parse.ts';

export const PASTE_MAX_LINES = 200;
const SNIFF_LINES = 50;
const CSV_DELIMITERS = [',', '\t', '|', ';'] as const;
const MIN_CSV_COLUMNS = 3;
const MAX_COLUMN_NAME = 128;
const AUTO_HEADER_NAME = 64;

export type HeaderMode = 'auto' | 'first_line' | 'none';

export interface PasteResult {
  readonly split: PasteSplit;
  readonly samples: LogSample[];
  readonly format: LogFormat;
  readonly formatConfidence: number;
  readonly csvDelimiter: string | null;
}

export function splitPasted(text: string, listener: ListenerRef, nowIso: string, formatHint: LogFormat | null, headerMode: HeaderMode): PasteResult {
  const body = text.startsWith('﻿') ? text.slice(1) : text;
  const pieces = body.split('\n');
  if (pieces.length > 1 && pieces.at(-1) === '') pieces.pop(); // 끝 LF 뒤의 빈 조각은 줄이 아니다.
  let empty = 0;
  let dropped = 0;
  let truncated = 0;
  const lines: { text: string; size: number; truncated: boolean }[] = [];
  const encoder = new TextEncoder();
  for (const piece of pieces) {
    const line = piece.endsWith('\r') ? piece.slice(0, -1) : piece;
    if (line.trim() === '') {
      empty += 1;
      continue;
    }
    if (lines.length > PASTE_MAX_LINES) {
      dropped += 1;
      continue;
    }
    const cut = line.length > MAX_RAW_CHARS;
    if (cut) truncated += 1;
    lines.push({ text: cut ? line.slice(0, MAX_RAW_CHARS) : line, size: encoder.encode(line).length, truncated: cut });
  }
  const bodies = lines.slice(0, SNIFF_LINES).map((line) => syslogBody(line.text).trimStart());
  const sniffed = formatHint === null ? sniff(bodies) : { format: formatHint, confidence: 1, delimiter: formatHint === 'csv' ? delimiterOf(bodies) : null };

  let headerLine: string | null = null;
  let columnNames: string[] = [];
  if (sniffed.format === 'csv' && lines.length > 0 && headerMode !== 'none') {
    const delimiter = sniffed.delimiter ?? ',';
    const first = splitCsv(bodies[0] ?? '', delimiter);
    const second = bodies[1] === undefined ? null : splitCsv(bodies[1], delimiter);
    if (headerMode === 'first_line' || (second !== null && looksLikeHeader(first, second))) {
      headerLine = lines[0]?.text ?? null;
      columnNames = first.map((name) => name.trim().slice(0, MAX_COLUMN_NAME));
      lines.shift();
    }
  }
  while (lines.length > PASTE_MAX_LINES) {
    lines.pop();
    dropped += 1;
  }
  const samples: LogSample[] = lines.map((line, index) => ({
    id: `paste-${index + 1}`,
    candidate_id: null,
    received_at: nowIso,
    sender_ip: '',
    listener: { protocol: listener.protocol, port: listener.port },
    raw: line.text,
    raw_truncated: line.truncated,
    size_bytes: line.size,
  }));
  return {
    split: {
      lines_total: pieces.length,
      lines_used: samples.length,
      lines_empty: empty,
      lines_dropped: dropped,
      lines_truncated: truncated,
      header_line: headerLine,
      column_names: columnNames,
      detected_envelope: envelopeOf(lines[0]?.text ?? ''),
      csv_delimiter: sniffed.format === 'csv' ? (sniffed.delimiter ?? ',') : null,
    },
    samples,
    format: sniffed.format,
    formatConfidence: sniffed.confidence,
    csvDelimiter: sniffed.format === 'csv' ? (sniffed.delimiter ?? ',') : null,
  };
}

function sniff(bodies: readonly string[]): { format: LogFormat; confidence: number; delimiter: string | null } {
  const first = bodies[0];
  if (first === undefined) return { format: 'unknown', confidence: 0.2, delimiter: null };
  const detection = detectFormat(first);
  if (detection.format === 'cef' || detection.format === 'leef' || detection.format === 'json') {
    return { format: detection.format, confidence: detection.confidence, delimiter: null };
  }
  const kvLines = bodies.filter((body) => parseKv(body, ' ', '=').size >= 3).length;
  if (kvLines * 2 > bodies.length) return { format: 'kv', confidence: kvLines === bodies.length ? 0.85 : 0.7, delimiter: null };
  const delimiter = delimiterOf(bodies);
  if (delimiter !== null) return { format: 'csv', confidence: bodies.length >= 2 ? 0.85 : 0.6, delimiter };
  return { format: detection.format, confidence: detection.confidence, delimiter: detection.format === 'csv' ? ',' : null };
}

function delimiterOf(bodies: readonly string[]): string | null {
  let best: string | null = null;
  let bestColumns = 0;
  for (const candidate of CSV_DELIMITERS) {
    const counts = bodies.map((body) => splitCsv(body, candidate).length);
    const columns = counts[0] ?? 0;
    if (counts.length > 0 && counts.every((count) => count === columns) && columns >= MIN_CSV_COLUMNS && columns > bestColumns) {
      best = candidate;
      bestColumns = columns;
    }
  }
  return best;
}

function nameLike(text: string): boolean {
  return text.length > 0 && text.length <= AUTO_HEADER_NAME && /^[\p{L}_][\p{L}\p{N}_.-]*$/u.test(text);
}

function looksLikeHeader(first: readonly string[], second: readonly string[]): boolean {
  if (first.length !== second.length || first.length < MIN_CSV_COLUMNS) return false;
  if (!first.every((column) => nameLike(column.trim()))) return false;
  return second.some((column) => !nameLike(column.trim()));
}

function envelopeOf(raw: string): PasteSplit['detected_envelope'] {
  const match = /^<(\d{1,3})>(\d )?/.exec(raw);
  if (match === null) return 'none';
  return match[2] !== undefined && match[2] !== '0 ' ? 'syslog_rfc5424' : 'syslog_rfc3164';
}
