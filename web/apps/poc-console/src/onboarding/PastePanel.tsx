/**
 * 새 형식: 샘플 붙여넣기 (작업 J44, MG IN-K4·IN-K5). 장비 로그 몇 줄을 붙여넣으면 server가 줄·칸으로 나누고(byte 단위)
 * A7 엔진으로 매핑을 제안한다. 이 패널은 글과 몇 가지 단서(리스너·로그 이름·형식·칸 이름 줄)를 모아 보내고, 나눈 결과를 보인다.
 * 제안·편집·미리보기·저장은 작업대(Workbench)의 나머지 카드가 그대로 맡는다.
 *
 * 붙여넣은 글은 적대적 입력이다 — 화면은 글자로만 다루고(HTML로 해석하지 않는다), 크기 상한(256 KiB)을 보내기 전에 알린다.
 */
import { useState } from 'react';
import {
  PASTE_BYTES_LIMIT,
  PASTE_LINE_LIMIT,
  formatBytes,
  formatNumber,
  type LogFormat,
  type PastedSampleRequest,
  type PasteSplit,
} from '@web/api-client';
import { Button, Card, StatusBadge } from '@web/design-system';
import { HelpIcon } from './HelpIcon.tsx';

type Protocol = PastedSampleRequest['listener']['protocol'];
type HeaderMode = NonNullable<PastedSampleRequest['csv_header']>;

const PROTOCOLS: readonly Protocol[] = ['udp', 'tcp', 'tls', 'http'];
const FORMATS: readonly (LogFormat | 'auto')[] = ['auto', 'csv', 'kv', 'json', 'cef', 'leef'];
const FORMAT_LABELS: Record<LogFormat | 'auto', string> = { auto: '자동 판별', csv: 'CSV', kv: 'key=value', json: 'JSON', cef: 'CEF', leef: 'LEEF', unknown: '모름' };
const HEADER_LABELS: Record<HeaderMode, string> = { auto: '칸 이름 줄: 자동', first_line: '첫 줄은 칸 이름', none: '칸 이름 줄 없음' };
const ENVELOPE_LABELS: Record<PasteSplit['detected_envelope'], string> = { none: '없음', syslog_rfc3164: 'syslog (RFC 3164)', syslog_rfc5424: 'syslog (RFC 5424)' };

const encoder = new TextEncoder();

/** 보낼 본문. 포트는 1~65535 정수가 아니면 `null`(보내기 단추를 끈다). */
export function pasteRequest(text: string, protocol: Protocol, port: string, logName: string, format: LogFormat | 'auto', header: HeaderMode): PastedSampleRequest | null {
  const portNumber = Number(port);
  if (text.trim() === '' || !Number.isInteger(portNumber) || portNumber < 1 || portNumber > 65_535) return null;
  if (encoder.encode(text).length > PASTE_BYTES_LIMIT) return null;
  return {
    text,
    listener: { protocol, port: portNumber },
    log_name: logName.trim() === '' ? null : logName.trim(),
    format: format === 'auto' ? null : format,
    csv_header: header,
  };
}

export function PastePanel({
  canChange = true,
  busy,
  split,
  detectedFormat,
  onSubmit,
}: {
  /** 읽기 관리자면 제안 단추를 끈다(server가 403). */
  readonly canChange?: boolean;
  readonly busy: boolean;
  readonly split: PasteSplit | null;
  readonly detectedFormat: LogFormat | null;
  readonly onSubmit: (request: PastedSampleRequest) => void;
}) {
  const [text, setText] = useState('');
  const [protocol, setProtocol] = useState<Protocol>('udp');
  const [port, setPort] = useState('514');
  const [logName, setLogName] = useState('');
  const [format, setFormat] = useState<LogFormat | 'auto'>('auto');
  const [header, setHeader] = useState<HeaderMode>('auto');
  const bytes = encoder.encode(text).length;
  const request = pasteRequest(text, protocol, port, logName, format, header);
  const over = bytes > PASTE_BYTES_LIMIT;

  return (
    <Card
      title="샘플 붙여넣기"
      span={12}
      meta={
        <span className="ob-inline">
          {formatBytes(bytes)}/{formatBytes(PASTE_BYTES_LIMIT)} · 샘플은 앞 {PASTE_LINE_LIMIT}줄 <HelpIcon topic="paste" />
        </span>
      }
      actions={
        <Button onClick={() => request !== null && onSubmit(request)} disabled={!canChange || busy || request === null} title={canChange ? undefined : '읽기 관리자는 바꿀 수 없다(일반 관리자 이상)'}>
          {busy ? '나누는 중' : split === null ? '칸 나누고 제안 받기' : '다시 나누기'}
        </Button>
      }
    >
      <div className="ob-paste">
        <textarea
          className="ds-input"
          aria-label="붙여넣을 샘플 로그"
          placeholder={'장비 로그 몇 줄을 그대로 붙여넣는다. 한 줄이 로그 한 건이다.\nCSV는 첫 줄에 칸 이름 줄을 두면 제안이 더 정확하다.'}
          value={text}
          spellCheck={false}
          onChange={(event) => setText(event.target.value)}
        />
        {over && (
          <p className="ds-text-critical" role="alert">
            붙여넣은 글이 {formatBytes(PASTE_BYTES_LIMIT)}를 넘는다. 줄을 줄인다.
          </p>
        )}
        <div className="ob-save">
          <label className="ob-inline">
            로그 이름
            <input className="ds-input ob-input--md" value={logName} maxLength={128} placeholder="예: 방화벽 허용 로그" onChange={(event) => setLogName(event.target.value)} />
          </label>
          <label className="ob-inline">
            리스너
            <select className="ds-select" aria-label="리스너 프로토콜" value={protocol} onChange={(event) => setProtocol(event.target.value as Protocol)}>
              {PROTOCOLS.map((entry) => (
                <option key={entry} value={entry}>
                  {entry}
                </option>
              ))}
            </select>
            <input className="ds-input" aria-label="리스너 포트" inputMode="numeric" size={6} value={port} onChange={(event) => setPort(event.target.value)} />
          </label>
          <select className="ds-select" aria-label="형식" value={format} onChange={(event) => setFormat(event.target.value as LogFormat | 'auto')}>
            {FORMATS.map((entry) => (
              <option key={entry} value={entry}>
                {FORMAT_LABELS[entry]}
              </option>
            ))}
          </select>
          <select className="ds-select" aria-label="칸 이름 줄" value={header} onChange={(event) => setHeader(event.target.value as HeaderMode)}>
            {(Object.keys(HEADER_LABELS) as HeaderMode[]).map((entry) => (
              <option key={entry} value={entry}>
                {HEADER_LABELS[entry]}
              </option>
            ))}
          </select>
        </div>
        {split !== null && <SplitSummary split={split} format={detectedFormat} />}
      </div>
    </Card>
  );
}

function SplitSummary({ split, format }: { readonly split: PasteSplit; readonly format: LogFormat | null }) {
  const delimiter = split.csv_delimiter === '\t' ? '탭' : split.csv_delimiter;
  return (
    <div className="ob-paste__split" aria-label="나눈 결과">
      <span>
        형식 <strong>{format === null ? '—' : FORMAT_LABELS[format]}</strong>
        {delimiter !== null && ` (구분자 ${delimiter})`}
      </span>
      <span>syslog 머리 {ENVELOPE_LABELS[split.detected_envelope]}</span>
      <span>
        샘플 {formatNumber(split.lines_used)} / 줄 {formatNumber(split.lines_total)}
      </span>
      {split.lines_empty > 0 && <span className="ds-text-muted">빈 줄 {formatNumber(split.lines_empty)}</span>}
      {split.lines_dropped > 0 && <StatusBadge tone="warning" label={`상한으로 버린 줄 ${formatNumber(split.lines_dropped)}`} />}
      {split.lines_truncated > 0 && <StatusBadge tone="warning" label={`잘린 줄 ${formatNumber(split.lines_truncated)}`} />}
      {split.column_names.length > 0 && (
        <span className="ob-mono ob-ellipsis" title={split.column_names.join(', ')}>
          칸 이름 줄: {split.column_names.slice(0, 12).join(', ')}
          {split.column_names.length > 12 ? ` 외 ${split.column_names.length - 12}` : ''}
        </span>
      )}
    </div>
  );
}
