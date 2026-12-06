/**
 * 대상 화면: 저장한 대상과 허용 여부, 연결 점검. 허용 목록은 도구 시작 옵션이라 읽기만 한다.
 */
import { useState } from 'react';
import { Button, Card, EmptyState, Field, HelpTip } from '@web/design-system';
import { api, type SavedTarget, type Target, type TargetCheck } from '../api.ts';
import { useApp } from '../App.tsx';
import { Badge, ErrorBanner, Flyout, NumberInput, Page, Select, TextInput, useLoad } from '../ui.tsx';

const PROTOCOLS = [
  { value: 'tcp', label: 'TCP (RFC 6587)' },
  { value: 'udp', label: 'UDP (RFC 5426)' },
  { value: 'tls', label: 'TLS (RFC 5425)' },
  { value: 'http', label: 'HTTP 수집 API' },
  { value: 'https', label: 'HTTPS 수집 API' },
] as const;

type Proto = (typeof PROTOCOLS)[number]['value'];

export function emptyTarget(): Target {
  return { name: '', protocol: 'tcp', host: '127.0.0.1', port: 5515, workers: 1, tcp_framing: 'octet' };
}

export function TargetsScreen() {
  const { info } = useApp();
  const list = useLoad(() => api.targets(), []);
  const [editing, setEditing] = useState<{ id: string | null; t: Target } | null>(null);
  const [checks, setChecks] = useState<Record<string, TargetCheck | 'checking'>>({});
  const [error, setError] = useState<unknown>(null);

  const check = async (id: string) => {
    setChecks((c) => ({ ...c, [id]: 'checking' }));
    try {
      const r = await api.checkTarget(id);
      setChecks((c) => ({ ...c, [id]: r }));
    } catch (e) {
      setError(e);
      setChecks((c) => {
        const n = { ...c };
        delete n[id];
        return n;
      });
    }
  };
  const remove = async (id: string) => {
    if (!window.confirm(`대상 ${id}를 지운다. 이 대상을 쓰는 시나리오는 점검에서 실패한다.`)) return;
    try {
      await api.deleteTarget(id);
      list.reload();
    } catch (e) {
      setError(e);
    }
  };

  const items = list.data?.items ?? [];
  return (
    <Page
      title="대상"
      actions={<Button onClick={() => setEditing({ id: null, t: emptyTarget() })}>대상 추가</Button>}
      toolbar={
        <>
          <span>허용 대상</span>
          {info.allow_targets.length === 0 ? (
            <span className="lg-chip">루프백만</span>
          ) : (
            <span className="lg-chips">
              {info.allow_targets.map((r) => (
                <span key={r.value} className="lg-chip lg-mono">
                  {r.value}
                </span>
              ))}
            </span>
          )}
          <HelpTip label="허용 대상 도움말">
            보낼 수 있는 곳은 도구를 시작할 때 --allow-target으로 정한다(예: 10.0.0.0/24,ingest.lab:6514). 목록이 없으면 루프백만 된다.
            허용 밖의 대상도 저장은 되지만 실행·점검은 거절된다. 이름은 실행 시작 때 한 번 풀고 그 주소로 연결한다.
          </HelpTip>
          <span className="lg-toolbar__end">
            <Button variant="secondary" onClick={list.reload}>
              새로 고침
            </Button>
          </span>
        </>
      }
      status={(error !== null || list.error !== null) && <><ErrorBanner error={error} onClose={() => setError(null)} /><ErrorBanner error={list.error} /></>}
    >
      <Card title="저장한 대상" meta={`${items.length}개`}>
        {items.length === 0 ? (
          <EmptyState title="저장한 대상이 없다" detail="시나리오에서 대상을 직접 적어도 된다. 자주 쓰는 수신기는 여기 저장해 두면 시나리오가 ID로 가리킨다." />
        ) : (
          <table className="lg-table">
            <thead>
              <tr>
                <th>이름</th>
                <th>ID</th>
                <th>프로토콜</th>
                <th>주소</th>
                <th>송신 주소</th>
                <th className="num">워커</th>
                <th>허용</th>
                <th>점검</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {items.map((s: SavedTarget) => {
                const id = s.target.id ?? '';
                const c = checks[id];
                return (
                  <tr key={id}>
                    <td>{s.target.name}</td>
                    <td className="lg-mono lg-muted">{id}</td>
                    <td>{s.target.protocol}</td>
                    <td className="lg-mono">
                      {s.target.host}:{s.target.port}
                    </td>
                    <td className="lg-mono">{s.target.source_ip ?? '—'}</td>
                    <td className="num">{s.target.workers ?? 1}</td>
                    <td title={s.denied_reason ?? undefined}>
                      <Badge tone={s.allowed ? 'good' : 'critical'} label={s.allowed ? '허용' : '허용 밖'} />
                    </td>
                    <td title={c !== undefined && c !== 'checking' ? (c.detail ?? '') : undefined}>
                      {c === undefined ? '—' : c === 'checking' ? '점검 중…' : <Badge tone={c.result === 'ok' ? 'good' : c.result === 'unknown' ? 'neutral' : 'critical'} label={`${c.result}${c.took_ms != null ? ` ${c.took_ms.toFixed(1)}ms` : ''}`} />}
                    </td>
                    <td>
                      <span className="lg-row">
                        <button type="button" className="lg-iconbtn" onClick={() => void check(id)}>
                          점검
                        </button>
                        <button type="button" className="lg-iconbtn" onClick={() => setEditing({ id, t: s.target })}>
                          고치기
                        </button>
                        <button type="button" className="lg-iconbtn" onClick={() => void remove(id)}>
                          지우기
                        </button>
                      </span>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </Card>
      {editing !== null && (
        <TargetFlyout
          id={editing.id}
          initial={editing.t}
          onClose={() => setEditing(null)}
          onSaved={() => {
            setEditing(null);
            list.reload();
          }}
        />
      )}
    </Page>
  );
}

function TargetFlyout({ id, initial, onClose, onSaved }: { readonly id: string | null; readonly initial: Target; readonly onClose: () => void; readonly onSaved: () => void }) {
  const [t, setT] = useState<Target>(initial);
  const [error, setError] = useState<unknown>(null);
  const save = async () => {
    try {
      if (id === null) await api.createTarget(t);
      else await api.replaceTarget(id, t);
      onSaved();
    } catch (e) {
      setError(e);
    }
  };
  return (
    <Flyout
      title={id === null ? '대상 추가' : `대상 고치기 — ${id}`}
      onClose={onClose}
      narrow
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button onClick={() => void save()} disabled={t.name === '' || t.host === ''}>
            저장
          </Button>
        </>
      }
    >
      <ErrorBanner error={error} onClose={() => setError(null)} />
      <TargetForm value={t} onChange={setT} />
    </Flyout>
  );
}

/** 대상 입력 칸. 시나리오 화면의 직접 정의 대상도 같은 칸을 쓴다. */
export function TargetForm({ value: t, onChange }: { readonly value: Target; readonly onChange: (t: Target) => void }) {
  const set = (patch: Partial<Target>) => onChange({ ...t, ...patch });
  const stream = t.protocol === 'tcp' || t.protocol === 'tls';
  const http = t.protocol === 'http' || t.protocol === 'https';
  return (
    <div className="lg-form lg-form--wide">
      <Field label="이름">
        <TextInput value={t.name} onChange={(v) => set({ name: v })} />
      </Field>
      <Field label="프로토콜">
        <Select<Proto> value={t.protocol as Proto} options={PROTOCOLS} onChange={(v) => set({ protocol: v })} />
      </Field>
      <Field label="호스트">
        <TextInput value={t.host} onChange={(v) => set({ host: v })} mono />
      </Field>
      <Field label="포트">
        <NumberInput value={t.port} onChange={(v) => set({ port: v ?? 0 })} min={1} max={65535} />
      </Field>
      <Field label="워커" hint="이 대상으로 보내는 워커 수. UDP는 1을 권한다(B1: 워커 1개 약 40만 EPS 위에서는 커널이 버리고 송신 쪽에 안 보인다).">
        <NumberInput value={t.workers ?? 1} onChange={(v) => set({ workers: v ?? 1 })} min={1} max={64} />
      </Field>
      <Field label="비율" hint="대상이 여럿일 때 전체 EPS를 나누는 상대 비율.">
        <NumberInput value={t.weight ?? 1} onChange={(v) => set({ weight: v ?? 1 })} min={0.01} step={0.1} />
      </Field>
      <Field label="송신 주소(source_ip)" hint="ingest는 장비를 송신 주소로 알아본다. 이 주소를 ingest 장비 대장에 등록해 두면 이 실행만의 device_id가 생겨 저장 건수 대조가 된다. 같은 기계면 127.0.0.2 같은 루프백 주소를 쓴다.">
        <TextInput value={t.source_ip ?? ''} onChange={(v) => set({ source_ip: v === '' ? null : v })} placeholder="운영체제가 고름" mono />
      </Field>
      {stream && (
        <Field label="프레이밍">
          <Select<'octet' | 'newline'>
            value={(t.tcp_framing ?? 'octet') as 'octet' | 'newline'}
            options={[
              { value: 'octet', label: 'octet-counting (권장)' },
              { value: 'newline', label: '줄바꿈' },
            ]}
            onChange={(v) => set({ tcp_framing: v })}
          />
        </Field>
      )}
      {(t.protocol === 'tls' || t.protocol === 'https') && (
        <>
          <Field label="CA 파일" hint="데이터 디렉터리 certs/ 안의 파일 이름. 검증을 끄는 옵션은 없다.">
            <TextInput value={t.tls?.ca_file ?? ''} onChange={(v) => set({ tls: { ...(t.tls ?? {}), ca_file: v } })} mono />
          </Field>
          <Field label="서버 이름(SNI)">
            <TextInput value={t.tls?.server_name ?? ''} onChange={(v) => set({ tls: { ...(t.tls ?? {}), server_name: v } })} mono />
          </Field>
        </>
      )}
      {http && (
        <>
          <Field label="경로">
            <TextInput value={t.http?.path ?? '/api/v1/ingest/raw'} onChange={(v) => set({ http: { ...(t.http ?? {}), path: v } })} mono />
          </Field>
          <Field label="gzip">
            <input type="checkbox" checked={t.http?.gzip ?? false} onChange={(e) => set({ http: { ...(t.http ?? {}), gzip: e.target.checked } })} />
          </Field>
        </>
      )}
    </div>
  );
}
