/**
 * ④ 원본 + 같은 장비 앞뒤 로그(옆 패널 안, core-flow §2 ④, 시안 04, SS-R7).
 *
 * - 원본: 받은 줄 그대로(고정폭). 원본이 없으면(`raw = null`) 이유를 적는다(SS-R16 ④ — 저장소가 보관하지 않음). 복사 단추.
 * - 정규화된 칸: 2열 격자. 개체 값 = 옆 패널, 장비 = 범주(목록 거르기). 목록이 거를 수 없는 범주(처분·정책)는 글자로만 둔다 —
 *   알약은 뒤 화면(알람 목록)에 붙는데 알람 목록은 그 필드를 모른다(EntityDrawer "보던 화면이 못 쓰는 필드면 빠진다"와 같은 규칙).
 * - 앞뒤 로그: 기준 고르개 **같은 장비**(기본, CF-D10) · 같은 세션 · 같은 출발지. ±5건을 **바로** 보인다(CF-D9), 20건씩 더.
 *   행을 누르면 그 로그가 가운데로 온다(패널 안 — 쌓지 않고 바꾼다).
 */
import { useState } from 'react';
import type { LogRow } from '@web/api-client';
import { sanitizeCell } from '@web/design-system';
import { search, useAsync } from './data.ts';
import { Action, CellState, DeviceValue, EntityValue, deviceNameOf, useAlertScreen } from './parts.tsx';
import { LogLine } from './AlertPanel.tsx';
import { andNode, entityOfField, eqNode, fieldLabel, formatBytes, literalFor, type IrNode, type PanelLogRow } from './model.ts';
import { searchLink } from './links.ts';

type Basis = 'device' | 'session' | 'source';
const BASIS_LABEL: Readonly<Record<Basis, string>> = { device: '같은 장비', session: '같은 세션', source: '같은 출발지' };
/** 처음 보이는 앞뒤 건수(CF-D9 — 패널 높이에 맞춘 값)와 "더 보기" 한 번의 건수. */
const AROUND = 5;
const MORE = 20;
/** 앞뒤를 찾는 시간 폭. 이 안에 없으면 "앞(뒤) 로그 없음". */
const AROUND_WINDOW_MS = 60 * 60_000;

/** 정규화된 칸에서 앞에 둘 필드(시안 순서). 나머지는 이름순. */
const LEADING = ['src_ip', 'dst_ip', 'action', 'device_id', 'bytes', 'duration_s', 'policy', 'src_zone', 'dst_zone', 'signature', 'session_id'];
/** 머리·원본에 이미 보인 칸, 화면에 뜻이 없는 칸. */
const HIDDEN = new Set(['event_time', 'recv_time', 'tenant_id', 'site_id', 'module_id', 'device_type', 'category', 'src_port', 'dst_port']);

export function LogHead({ row }: { readonly row: PanelLogRow }) {
  const screen = useAlertScreen();
  const f = row.fields;
  const time = typeof f['event_time'] === 'string' ? new Date(f['event_time']) : null;
  const deviceId = Number(f['device_id']);
  const typeName = screen.devices.devices.get(deviceId)?.typeName;
  return (
    <>
      <div className="al-panel__title">
        <h2>
          {deviceNameOf(screen, f['device_id'])} · <Action value={f['action']} /> ·{' '}
          <span className="al-mono">
            {sanitizeCell(f['src_ip']) ?? '–'} → {sanitizeCell(f['dst_ip']) ?? '–'}
            {f['dst_port'] === null || f['dst_port'] === undefined ? '' : `:${String(f['dst_port'])}`}
          </span>
        </h2>
      </div>
      <div className="al-small al-sec">
        {time === null ? '–' : `${time.toLocaleDateString('sv-SE')} ${time.toTimeString().slice(0, 8)}.${String(time.getMilliseconds()).padStart(3, '0')}`}
        {typeName !== undefined && ` · ${typeName}`}
        {f['policy'] !== undefined && f['policy'] !== null && ` · 정책 ${sanitizeCell(f['policy']) ?? ''}`}
        {f['session_id'] !== undefined && f['session_id'] !== null && (
          <>
            {' · 세션 '}
            <span className="al-mono">{sanitizeCell(f['session_id'])}</span>
          </>
        )}
      </div>
    </>
  );
}

export function LogBody({ row }: { readonly row: PanelLogRow }) {
  const screen = useAlertScreen();
  const [basis, setBasis] = useState<Basis>('device');
  const [extra, setExtra] = useState({ before: 0, after: 0 });
  const f = row.fields;
  const raw = row.raw ?? null;
  const atMs = Date.parse(String(f['event_time'] ?? ''));

  const basisNode = (choice: Basis): IrNode | null => {
    if (choice === 'device') return f['device_id'] === undefined || f['device_id'] === null ? null : eqNode('device_id', { type: 'int64', value: Number(f['device_id']) });
    if (choice === 'session') return typeof f['session_id'] === 'string' ? eqNode('session_id', { type: 'string', value: f['session_id'] }) : null;
    return typeof f['src_ip'] === 'string' ? eqNode('src_ip', literalFor('src_ip', f['src_ip'], screen.entities)) : null;
  };
  const filter = andNode([basisNode(basis)]);
  const beforeN = AROUND + extra.before;
  const afterN = AROUND + extra.after;
  const key = filter === null || !Number.isFinite(atMs) ? null : `around|${basis}|${atMs}|${String(f['session_id'])}|${beforeN}|${afterN}`;
  const around = useAsync(key, async (signal) => {
    const [before, after] = await Promise.all([
      search(filter, { fromMs: atMs - AROUND_WINDOW_MS, toMs: atMs }, { limit: beforeN, order: 'desc' }, signal),
      // 같은 밀리초의 다른 줄을 놓치지 않게 지금 시각부터 읽고 지금 줄을 뺀다.
      search(filter, { fromMs: atMs, toMs: atMs + AROUND_WINDOW_MS }, { limit: afterN + 3, order: 'asc' }, signal),
    ]);
    const self = JSON.stringify(f);
    return { before: [...before].reverse(), after: after.filter((candidate) => JSON.stringify(candidate.fields) !== self).slice(0, afterN) };
  });

  const fieldNames = Object.keys(f).filter((name) => !HIDDEN.has(name) && f[name] !== null && f[name] !== undefined && f[name] !== '');
  fieldNames.sort((a, b) => {
    const ia = LEADING.indexOf(a);
    const ib = LEADING.indexOf(b);
    return (ia < 0 ? 99 : ia) - (ib < 0 ? 99 : ib) || a.localeCompare(b);
  });

  return (
    <>
      <div className="al-sect" style={{ marginTop: 4 }}>
        <h3>
          원본
          <span className="al-sect__r">
            {raw !== null && (
              <button
                type="button"
                className="al-btn al-btn--sm"
                onClick={() => {
                  void globalThis.navigator.clipboard?.writeText(raw).then(
                    () => screen.toast('원본을 복사했다'),
                    () => screen.toast('복사하지 못했다 — 브라우저가 클립보드를 막았다'),
                  );
                }}
              >
                복사
              </button>
            )}
          </span>
        </h3>
        {raw === null ? (
          <pre className="al-raw al-muted">저장소가 원본을 보관하지 않는다 (raw = null). 원본은 Journal·아카이브에 있다.</pre>
        ) : (
          <pre className="al-raw">{sanitizeCell(raw)}</pre>
        )}
        <div className="al-small al-muted" style={{ marginTop: 4 }}>
          이 원본은 <b>받은 줄 그대로</b>다. 내보내기는 검색 화면에서 한다(<a href={searchLink(null, { fromMs: atMs - 300_000, toMs: atMs + 300_000 })}>앞뒤 5분 검색 ↗</a>).
        </div>
      </div>

      <div className="al-sect">
        <h3>
          정규화된 칸 <span className="al-sect__r al-small al-muted">값 = 개체면 옆 패널, 장비는 목록 거르기</span>
        </h3>
        <dl className="al-fields">
          {fieldNames.map((name) => (
            <FieldCell key={name} name={name} value={f[name]} port={name === 'src_ip' ? f['src_port'] : name === 'dst_ip' ? f['dst_port'] : undefined} />
          ))}
        </dl>
      </div>

      <div className="al-sect">
        <h3>
          {BASIS_LABEL[basis]} 앞뒤 로그
          <span className="al-sect__r">
            <span className="al-seg" role="group" aria-label="앞뒤 기준">
              {(Object.keys(BASIS_LABEL) as Basis[]).map((choice) => (
                <button
                  key={choice}
                  type="button"
                  aria-pressed={basis === choice}
                  disabled={basisNode(choice) === null}
                  onClick={() => {
                    setBasis(choice);
                    setExtra({ before: 0, after: 0 });
                  }}
                >
                  {BASIS_LABEL[choice]}
                </button>
              ))}
            </span>
          </span>
        </h3>
        <CellState title="앞뒤 로그" loading={around.loading} error={around.error} hasData={around.data !== null} retry={around.retry} lines={5}>
          <table className="al-logs">
            <tbody>
              <tr>
                <td colSpan={5}>
                  <button type="button" className="al-btn al-btn--sm" onClick={() => setExtra((current) => ({ ...current, before: current.before + MORE }))}>
                    ▲ 앞 {MORE}건 더
                  </button>{' '}
                  <span className="al-small al-muted">
                    {basis === 'device' ? deviceNameOf(screen, f['device_id']) : BASIS_LABEL[basis]} · 시간순 · ±{AROUND}건
                  </span>
                </td>
              </tr>
              {(around.data?.before ?? []).map((other, index) => (
                <LogLine key={`b${index}`} row={other} millis onOpen={() => screen.openLog(other, true)} />
              ))}
              <LogLine row={{ fields: f, raw }} millis current />
              {(around.data?.after ?? []).map((other, index) => (
                <LogLine key={`a${index}`} row={other} millis onOpen={() => screen.openLog(other, true)} />
              ))}
              <tr>
                <td colSpan={5}>
                  <button type="button" className="al-btn al-btn--sm" onClick={() => setExtra((current) => ({ ...current, after: current.after + MORE }))}>
                    ▼ 뒤 {MORE}건 더
                  </button>{' '}
                  <span className="al-small al-muted">행을 누르면 그 로그가 가운데로 온다(패널 안)</span>
                </td>
              </tr>
            </tbody>
          </table>
        </CellState>
        {/* 시안의 "읽은 것" 상자는 사람이 읽고 쓴 메모의 예다 — 화면이 짐작해 적지 않는다. 메모는 아래 처리 줄에 남긴다. */}
      </div>
      <div className="al-small al-muted" style={{ marginTop: 'var(--space-2)' }}>
        <a href={searchLink(filter, { fromMs: atMs - 300_000, toMs: atMs + 300_000 })}>이 로그 앞뒤 5분을 검색에서 열기 ↗</a>
      </div>
    </>
  );
}

function FieldCell({ name, value, port }: { readonly name: string; readonly value: unknown; readonly port: unknown }) {
  const screen = useAlertScreen();
  const portText = port === undefined || port === null ? null : `:${String(port)}`;
  let content;
  if (name === 'device_id') content = <DeviceValue id={value} />;
  else if (name === 'action') content = <Action value={value} />;
  else if (name === 'bytes') content = formatBytes(value);
  else if (entityOfField(name, screen.entities) !== null) content = <EntityValue field={name} value={value} suffix={portText === null ? undefined : <span>{portText}</span>} />;
  else content = sanitizeCell(value) ?? '–';
  return (
    <>
      <dt title={name}>{fieldLabel(name)}</dt>
      <dd>{content}</dd>
    </>
  );
}

export function rowOf(row: LogRow): PanelLogRow {
  return { fields: row.fields, raw: row.raw ?? null };
}
