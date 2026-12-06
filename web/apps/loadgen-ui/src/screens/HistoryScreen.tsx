/**
 * 이력 화면: 끝난 실행 목록 → 플라이아웃(단계별 결과·대상·템플릿·저장 건수 대조·내보내기·다시 실행).
 *
 * 저장 건수 대조가 셀 수 없으면(장비 미등록 등) **"유실"이 아니라 "셀 수 없음"**으로 보이고 등록 방법을
 * 펼쳐 보인다 (B3 lead 결정 3).
 */
import { useState } from 'react';
import { Button, Card, EmptyState, Field, HelpTip } from '@web/design-system';
import { api, download, type RunRecord, type StoredCountResult, type VerifySpec } from '../api.ts';
import { useApp } from '../App.tsx';
import { duration, eps, num, pct, time } from '../format.ts';
import { Badge, ErrorBanner, Flyout, Page, TextInput, VERDICT_LABEL, useLoad, verdictTone } from '../ui.tsx';

const END_LABEL: Record<string, string> = { finished: '끝남', stopped: '정지', error: '실패' };

export function HistoryScreen() {
  const list = useLoad(() => api.runs(), []);
  const [open, setOpen] = useState<string | null>(null);
  const items = list.data?.items ?? [];
  return (
    <Page
      title="이력"
      toolbar={
        <>
          <span className="lg-muted">최근 실행 {items.length}개 (데이터 디렉터리에 최대 500개)</span>
          <span className="lg-toolbar__end">
            <Button variant="secondary" onClick={list.reload}>
              새로 고침
            </Button>
          </span>
        </>
      }
      status={list.error !== null && <ErrorBanner error={list.error} />}
    >
      <Card title="실행">
        {items.length === 0 ? (
          <EmptyState title="아직 실행 기록이 없다" />
        ) : (
          <table className="lg-table">
            <thead>
              <tr>
                <th>시작</th>
                <th>시나리오</th>
                <th>상태</th>
                <th className="num">보낸 수</th>
                <th className="num">평균 EPS</th>
                <th className="num">전송 실패</th>
                <th>저장 건수 대조</th>
                <th>실행 ID</th>
              </tr>
            </thead>
            <tbody>
              {items.map((r) => (
                <tr key={r.run_id} data-clickable="true" onClick={() => setOpen(r.run_id)}>
                  <td>{time(r.started_at)}</td>
                  <td>{r.scenario_name}</td>
                  <td>
                    <Badge tone={r.state === 'error' ? 'critical' : 'neutral'} label={END_LABEL[r.state] ?? r.state} />
                  </td>
                  <td className="num">{num(r.sent_events)}</td>
                  <td className="num">{eps(r.avg_eps)}</td>
                  <td className="num">{num(r.send_errors)}</td>
                  <td>{r.verdict == null ? <span className="lg-muted">안 함</span> : <Badge tone={verdictTone(r.verdict)} label={VERDICT_LABEL[r.verdict] ?? r.verdict} />}</td>
                  <td className="lg-mono lg-muted">{r.run_id}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
      {open !== null && <RunFlyout id={open} onClose={() => setOpen(null)} onChanged={list.reload} />}
    </Page>
  );
}

function RunFlyout({ id, onClose, onChanged }: { readonly id: string; readonly onClose: () => void; readonly onChanged: () => void }) {
  const { navigate } = useApp();
  const rec = useLoad(() => api.run(id), [id]);
  const [error, setError] = useState<unknown>(null);
  const r = rec.data;

  const rerun = async () => {
    if (r === null) return;
    try {
      await api.start({ scenario: r.scenario });
      navigate('run');
    } catch (e) {
      setError(e);
    }
  };
  const remove = async () => {
    if (!window.confirm(`실행 기록 ${id}를 지운다.`)) return;
    try {
      await api.deleteRun(id);
      onChanged();
      onClose();
    } catch (e) {
      setError(e);
    }
  };

  return (
    <Flyout
      title={r === null ? id : `${r.summary.scenario_name} — ${time(r.summary.started_at)}`}
      onClose={onClose}
      footer={
        <>
          <Button variant="danger" onClick={() => void remove()}>
            지우기
          </Button>
          <Button variant="secondary" onClick={() => void download(`/runs/${encodeURIComponent(id)}/report?format=markdown`, `${id}.md`).catch(setError)}>
            Markdown
          </Button>
          <Button variant="secondary" onClick={() => void download(`/runs/${encodeURIComponent(id)}/report?format=json`, `${id}.json`).catch(setError)}>
            JSON
          </Button>
          <Button onClick={() => void rerun()} disabled={r === null}>
            같은 설정으로 다시 실행
          </Button>
        </>
      }
    >
      <ErrorBanner error={error ?? rec.error} onClose={() => setError(null)} />
      {r === null ? (
        <EmptyState title="불러오는 중" />
      ) : (
        <>
          <Summary r={r} />
          <VerifyPanel r={r} onDone={(res) => { rec.setData({ ...r, stored: res }); onChanged(); }} />
          {(r.steps ?? []).length > 0 && (
            <Card title="단계별 결과" hint="단계 첫 1초(전환 중)는 최저 EPS에서 뺀다. 준비 구간은 결과에 없다.">
              <table className="lg-table">
                <thead>
                  <tr>
                    <th>단계</th>
                    <th className="num">목표 EPS</th>
                    <th className="num">시간</th>
                    <th className="num">평균 EPS</th>
                    <th className="num">최저 EPS</th>
                    <th className="num">보낸 수</th>
                    <th className="num">실패</th>
                    <th className="num">재연결</th>
                  </tr>
                </thead>
                <tbody>
                  {(r.steps ?? []).map((s) => (
                    <tr key={s.index}>
                      <td>
                        {s.index + 1}
                        {s.label != null && ` ${s.label}`}
                      </td>
                      <td className="num">{num(s.eps)}</td>
                      <td className="num">{duration(s.duration_seconds)}</td>
                      <td className="num">{eps(s.avg_eps)}</td>
                      <td className="num">{eps(s.min_eps)}</td>
                      <td className="num">{num(s.sent_events)}</td>
                      <td className="num">{num(s.send_errors)}</td>
                      <td className="num">{num(s.reconnects)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </Card>
          )}
          <Card title="대상">
            <table className="lg-table">
              <thead>
                <tr>
                  <th>대상</th>
                  <th>주소</th>
                  <th className="num">보낸 수</th>
                  <th className="num">실패</th>
                  <th className="num">재연결</th>
                  <th className="num">잘린 프레임</th>
                </tr>
              </thead>
              <tbody>
                {r.targets.map((t) => (
                  <tr key={t.name}>
                    <td>{t.name}</td>
                    <td className="lg-mono">
                      {t.protocol}://{t.address}
                    </td>
                    <td className="num">{num(t.sent_events)}</td>
                    <td className="num">{num(t.send_errors)}</td>
                    <td className="num">{num(t.reconnects)}</td>
                    <td className="num">{num(t.truncated_frames)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </Card>
          <Card title="템플릿별 보낸 수">
            <table className="lg-table">
              <thead>
                <tr>
                  <th>템플릿</th>
                  <th className="num">module_id</th>
                  <th className="num">보낸 수</th>
                </tr>
              </thead>
              <tbody>
                {r.modules.map((m) => (
                  <tr key={m.template}>
                    <td>{m.template}</td>
                    <td className="num">{m.module_id ?? '—'}</td>
                    <td className="num">{num(m.sent_events)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </Card>
        </>
      )}
    </Flyout>
  );
}

function Summary({ r }: { readonly r: RunRecord }) {
  const s = r.summary;
  return (
    <div className="lg-tiles">
      <div className="ds-tile">
        <span className="ds-tile__label">상태</span>
        <span className="ds-tile__value">{END_LABEL[s.state] ?? s.state}</span>
        <span className="ds-tile__hint">{s.ended_at != null ? `${time(s.started_at)} ~ ${time(s.ended_at)}` : ''}</span>
      </div>
      <div className="ds-tile">
        <span className="ds-tile__label">보낸 수</span>
        <span className="ds-tile__value">{num(s.sent_events)}</span>
        <span className="ds-tile__hint">평균 {eps(s.avg_eps)} EPS</span>
      </div>
      <div className="ds-tile">
        <span className="ds-tile__label">전송 실패</span>
        <span className="ds-tile__value">{num(s.send_errors)}</span>
        <span className="ds-tile__hint">보내지 못한 이벤트 {num(r.totals.failed_events)}</span>
      </div>
      <div className="ds-tile">
        <span className="ds-tile__label">seed</span>
        <span className="ds-tile__value lg-mono" style={{ fontSize: 14 }}>{r.seed}</span>
        <span className="ds-tile__hint">같은 seed로 같은 데이터를 다시 만든다</span>
      </div>
      {r.error != null && (
        <div className="ds-problem" style={{ gridColumn: '1 / -1' }}>
          {r.error}
        </div>
      )}
    </div>
  );
}

/** 저장 건수 대조. 실행 시나리오의 대조 설정을 기본으로, 이번에만 바꿀 값을 받는다. */
export function VerifyPanel({ r, onDone }: { readonly r: RunRecord; readonly onDone: (res: StoredCountResult) => void }) {
  const base = r.scenario.verify ?? null;
  const [deviceIds, setDeviceIds] = useState((base?.device_ids ?? []).join(','));
  const [baseUrl, setBaseUrl] = useState(base?.query?.base_url ?? '');
  const [token, setToken] = useState('');
  const [error, setError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const res = r.stored ?? null;

  const run = async () => {
    setBusy(true);
    setError(null);
    const ids = deviceIds
      .split(',')
      .map((s) => Number(s.trim()))
      .filter((n) => Number.isInteger(n) && n > 0);
    const spec: VerifySpec = { device_ids: ids };
    const query: NonNullable<VerifySpec>['query'] = {};
    if (baseUrl !== '') query.base_url = baseUrl;
    if (token !== '') query.token = token; // 이번 요청에만 쓴다. 서버도 저장하지 않는다
    if (Object.keys(query).length > 0) spec.query = query;
    try {
      onDone(await api.verify(r.summary.run_id, spec));
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  };

  return (
    <Card
      title="저장 건수 대조"
      hint="제품 server의 통계 API로 이 실행의 device_id·수신 시각 구간에 저장된 건수를 세어 보낸 수와 맞춘다. 실행 전용 device_id는 대상의 송신 주소를 ingest 장비로 등록해야 생긴다."
      actions={
        <Button onClick={() => void run()} disabled={busy}>
          {busy ? '대조 중…' : res === null ? '대조하기' : '다시 대조'}
        </Button>
      }
    >
      <div className="lg-form lg-form--wide">
        <Field label="device_id(쉼표)" hint="ingest 장비 대장에 등록한 실행 전용 장비 번호. 0은 미등록 값이라 쓸 수 없다.">
          <TextInput value={deviceIds} onChange={setDeviceIds} placeholder="9001" mono />
        </Field>
        <Field label="질의 server" hint="비우면 도구 시작 옵션(--query-url). 허용 목록 안이어야 한다.">
          <TextInput value={baseUrl} onChange={setBaseUrl} placeholder="https://server:8443" mono />
        </Field>
        <Field label="질의 토큰(이번만)" hint="비우면 시작 옵션의 토큰. 여기 넣은 값은 저장·기록하지 않는다.">
          <input className="ds-input" type="password" autoComplete="off" value={token} onChange={(e) => setToken(e.target.value)} />
        </Field>
      </div>
      <ErrorBanner error={error} onClose={() => setError(null)} />
      {res !== null && <VerifyResult res={res} />}
    </Card>
  );
}

const REASON_TEXT: Record<string, string> = {
  no_device_ids: '대조 설정에 device_id가 없어 이 실행의 레코드를 가려낼 수 없다.',
  sender_unregistered: '실행 device_id로는 0건이고, 같은 구간에 미등록 장비(device_id 0) 레코드가 있다. 송신 주소가 ingest 장비 대장에 없을 가능성이 크다.',
  no_records: '실행 device_id로 0건이고 미등록 레코드도 없다. 전부 유실인지, 등록·주소 문제인지 구분할 수 없다.',
};

export function VerifyResult({ res }: { readonly res: StoredCountResult }) {
  const unverifiable = res.verdict === 'unverifiable';
  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 8, marginTop: 8 }}>
      <div className="lg-row">
        <Badge tone={verdictTone(res.verdict)} label={VERDICT_LABEL[res.verdict] ?? res.verdict} />
        <span>
          보낸 {num(res.sent)} · 저장 {res.stored == null ? '모름' : num(res.stored)}
          {res.loss_ratio != null && ` · 유실률 ${pct(res.loss_ratio, 3)}`}
        </span>
        <span className="lg-muted lg-mono">
          {res.time_range.field ?? 'recv_time'} {time(res.time_range.from)} ~ {time(res.time_range.to)}
        </span>
        {res.query_took_ms != null && <span className="lg-muted">질의 {res.query_took_ms.toFixed(0)}ms</span>}
      </div>
      {unverifiable && (
        <div className="lg-callout lg-callout--warn" role="status">
          <strong>이 실행의 레코드를 셀 수 없다 — 유실로 보지 않는다.</strong>
          <div>{REASON_TEXT[res.unverifiable_reason ?? ''] ?? ''}</div>
          {res.unregistered_in_window != null && <div className="lg-muted">같은 구간의 미등록 장비 레코드: {num(res.unregistered_in_window)}건</div>}
          {res.registration != null && (
            <>
              <div style={{ marginTop: 6 }}>
                등록할 송신 주소: <span className="lg-mono">{(res.registration.source_ips ?? []).join(', ') || '(대상의 source_ip가 없다 — 운영체제가 고른 주소)'}</span>
                <HelpTip label="등록 도움말">ingest 설정의 devices[]에 송신 주소와 device_id를 넣고 ingest를 다시 띄운 뒤, 같은 시나리오를 다시 실행한다.</HelpTip>
              </div>
              <ol>
                {(res.registration.steps ?? []).map((s, i) => (
                  <li key={i}>{s.replace(/^\d+\.\s*/, '')}</li>
                ))}
              </ol>
            </>
          )}
        </div>
      )}
      {(res.by_module ?? []).length > 0 && (
        <table className="lg-table">
          <thead>
            <tr>
              <th>템플릿</th>
              <th className="num">module_id</th>
              <th className="num">보낸 수</th>
              <th className="num">저장 수</th>
            </tr>
          </thead>
          <tbody>
            {(res.by_module ?? []).map((m) => (
              <tr key={m.template}>
                <td>{m.template}</td>
                <td className="num">{m.module_id ?? '—'}</td>
                <td className="num">{num(m.sent)}</td>
                <td className="num">{m.not_comparable === true ? <span className="lg-muted">셀 수 없음</span> : num(m.stored)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {!unverifiable && (res.notes ?? []).length > 0 && (
        <ul style={{ margin: 0, paddingLeft: 18 }}>
          {(res.notes ?? []).map((n, i) => (
            <li key={i} className="lg-muted">
              {n}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
