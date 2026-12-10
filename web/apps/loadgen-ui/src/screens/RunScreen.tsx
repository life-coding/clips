/**
 * 실행 화면: 시나리오를 골라 시작·정지하고, 1초마다 상태를 받아 본다.
 *
 * 1초 폴링이다(SSE가 아님 — EventSource는 Authorization 머리를 못 싣는다, B3 lead 결정 4). 표본은
 * `since_seq`로 새 것만 받아 화면이 최근 300초를 쌓는다. 데이터 경로에는 이벤트 단위 일이 없다.
 */
import { useEffect, useRef, useState } from 'react';
import { Button, Card, LineChart, StatTile, EmptyState, HelpTip } from '@web/design-system';
import { api, type RunSample, type RunStatus } from '../api.ts';
import { useApp } from '../App.tsx';
import { bytes, duration, eps, num } from '../format.ts';
import { Badge, CONN_LABEL, ErrorBanner, NumberInput, Page, connTone, useLoad } from '../ui.tsx';

const POLL_MS = 1000;
const KEEP_SAMPLES = 300;

const STATE_LABEL: Record<string, string> = {
  idle: '멈춤',
  starting: '시작 중',
  running: '실행 중',
  stopping: '마무리 중',
  finished: '끝남',
  error: '실패',
};

function stateTone(s: string) {
  switch (s) {
    case 'running':
      return 'good' as const;
    case 'starting':
    case 'stopping':
      return 'warning' as const;
    case 'error':
      return 'critical' as const;
    default:
      return 'neutral' as const;
  }
}

/** 상태를 1초마다 받는다. 실행이 바뀌면 쌓은 표본을 비운다. */
export function useRunStatus() {
  const [status, setStatus] = useState<RunStatus | null>(null);
  const [samples, setSamples] = useState<RunSample[]>([]);
  const [error, setError] = useState<unknown>(null);
  const seq = useRef(0);
  const runId = useRef<string | null>(null);
  useEffect(() => {
    let alive = true;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const tick = async () => {
      try {
        const st = await api.current(seq.current);
        if (!alive) return;
        const id = st.run_id ?? null;
        if (id !== runId.current) {
          runId.current = id;
          seq.current = 0;
          setSamples(st.samples ?? []);
        } else if ((st.samples ?? []).length > 0) {
          setSamples((prev) => [...prev, ...(st.samples ?? [])].slice(-KEEP_SAMPLES));
        }
        seq.current = st.seq;
        setStatus(st);
        setError(null);
      } catch (e) {
        if (alive) setError(e);
      }
      if (alive) timer = setTimeout(() => void tick(), POLL_MS);
    };
    void tick();
    return () => {
      alive = false;
      if (timer !== undefined) clearTimeout(timer);
    };
  }, []);
  return { status, samples, error, setStatus };
}

export function RunScreen() {
  const { setRunning, navigate } = useApp();
  const { status, samples, error: pollError, setStatus } = useRunStatus();
  const scenarios = useLoad(() => api.scenarios(), []);
  const [picked, setPicked] = useState<string>('');
  const [actionError, setActionError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const [newEps, setNewEps] = useState<number | null>(null);

  const state = status?.state ?? 'idle';
  const active = state === 'running' || state === 'starting' || state === 'stopping';
  useEffect(() => setRunning(active), [active, setRunning]);
  useEffect(() => {
    if (picked === '' && scenarios.data !== null && scenarios.data.items.length > 0) {
      setPicked(scenarios.data.items[0]?.id ?? '');
    }
  }, [scenarios.data, picked]);

  const start = async () => {
    setBusy(true);
    setActionError(null);
    try {
      setStatus(await api.start({ scenario_id: picked }));
    } catch (e) {
      setActionError(e);
    } finally {
      setBusy(false);
    }
  };
  const stop = async () => {
    setBusy(true);
    try {
      setStatus(await api.stop());
    } catch (e) {
      setActionError(e);
    } finally {
      setBusy(false);
    }
  };
  const applyEps = async () => {
    if (newEps === null) return;
    try {
      setStatus(await api.setRate(newEps));
    } catch (e) {
      setActionError(e);
    }
  };

  const totals = status?.totals;
  const target = status?.target_eps ?? null;
  const actual = totals?.eps ?? null;
  // 실측은 직전 1초 값이라 단계가 막 바뀐 순간에는 새 목표와 비교하면 안 된다. 같은 표본의 목표와 비교한다.
  const sampleTarget = samples.at(-1)?.target_eps ?? target;
  const below = sampleTarget != null && actual !== null && state === 'running' && actual < sampleTarget * 0.95;
  const list = scenarios.data?.items ?? [];
  const stepPlan = useStepPlan(status);

  return (
    <Page
      title="실행"
      actions={
        <>
          <select className="ds-select" aria-label="시나리오" value={picked} disabled={active} onChange={(e) => setPicked(e.target.value)}>
            {list.length === 0 && <option value="">저장한 시나리오 없음</option>}
            {list.map((s) => (
              <option key={s.id} value={s.id}>
                {s.name}
              </option>
            ))}
          </select>
          <Button variant="secondary" onClick={() => navigate('scenarios')}>
            시나리오 편집
          </Button>
          {active ? (
            <Button variant="danger" onClick={() => void stop()} disabled={busy || state === 'stopping'}>
              정지
            </Button>
          ) : (
            <Button onClick={() => void start()} disabled={busy || picked === ''}>
              시작
            </Button>
          )}
        </>
      }
      toolbar={
        <>
          <Badge tone={stateTone(state)} label={STATE_LABEL[state] ?? state} />
          {status?.scenario_name != null && <span>{status.scenario_name}</span>}
          {status?.run_id != null && <span className="lg-mono lg-muted">{status.run_id}</span>}
          {status?.seed != null && (
            <span className="lg-muted">
              seed <span className="lg-mono">{status.seed}</span>
            </span>
          )}
          {status?.elapsed_seconds != null && (
            <span className="lg-muted">
              {duration(status.elapsed_seconds)}
              {status.planned_seconds != null && ` / ${duration(status.planned_seconds)}`}
            </span>
          )}
          {status?.step != null && <StepBand status={status} plan={stepPlan} />}
          {status?.step == null && state === 'running' && target !== null && (
            <span className="lg-toolbar__end">
              <NumberInput value={newEps} onChange={setNewEps} min={1} placeholder={`목표 ${num(target)}`} ariaLabel="새 목표 EPS" width={130} />
              <Button variant="secondary" onClick={() => void applyEps()} disabled={newEps === null}>
                EPS 바꾸기
              </Button>
            </span>
          )}
        </>
      }
      status={
        (actionError !== null || pollError !== null || status?.error != null) && (
          <>
            <ErrorBanner error={actionError} onClose={() => setActionError(null)} />
            <ErrorBanner error={pollError} />
            {status?.error != null && <ErrorBanner error={new Error(status.error)} />}
          </>
        )
      }
    >
      {status === null ? (
        <EmptyState title="상태를 받는 중" />
      ) : state === 'idle' && samples.length === 0 ? (
        <EmptyState
          title="실행 중인 부하가 없다"
          detail={status.run_id != null ? `마지막 실행: ${status.run_id} (이력 화면에서 결과·저장 건수 대조)` : '시나리오를 골라 시작한다.'}
        />
      ) : (
        <div className="lg-grid">
          <div className="lg-span-12 lg-tiles">
            <StatTile
              label="EPS (실측 / 목표)"
              value={`${eps(actual)} / ${target === null ? '제한 없음' : eps(target)}`}
              tone={below ? 'warning' : 'neutral'}
              toneLabel={below ? '목표 미달' : undefined}
              hint="직전 1초 동안 끝까지 나간 건수"
            />
            <StatTile label="보낸 수" value={num(totals?.sent_events)} hint={bytes(totals?.sent_bytes)} />
            <StatTile
              label="전송 실패"
              value={`${num(totals?.send_errors)} 배치`}
              tone={(totals?.send_errors ?? 0) > 0 ? 'critical' : 'neutral'}
              toneLabel={(totals?.send_errors ?? 0) > 0 ? '실패 있음' : undefined}
              hint={`보내지 못한 이벤트 ${num(totals?.failed_events)}`}
            />
            <StatTile
              label="밀림"
              value={totals?.behind_events == null ? '—' : num(totals.behind_events)}
              tone={(totals?.behind_events ?? 0) > (target ?? 0) ? 'warning' : 'neutral'}
              toneLabel={(totals?.behind_events ?? 0) > (target ?? 0) ? '1초 넘게 밀림' : undefined}
              hint="목표 일정보다 뒤처진 건수"
            />
          </div>
          <div className="lg-span-12">
            <Card title="EPS 추이" unit="events/s" meta={`최근 ${samples.length}초`} hint="실측(모든 대상 합)과 목표. 단계가 바뀌면 목표선이 계단으로 오른다.">
              <EpsChart samples={samples} />
            </Card>
          </div>
          <div className="lg-span-8">
            <Card title="대상" hint="연결 상태는 1초 표본의 카운터로 어림한다. UDP는 연결이 없다. 재시도 버퍼·밀림은 HTTP 대상만 의미가 있다.">
              <TargetsTable status={status} />
            </Card>
          </div>
          <div className="lg-span-4">
            <Card title="템플릿별" hint="워커가 배치마다 템플릿별 수를 더한다(이벤트마다 세지 않는다).">
              <table className="lg-table">
                <thead>
                  <tr>
                    <th>템플릿</th>
                    <th className="num">보낸 수</th>
                    <th className="num">EPS</th>
                  </tr>
                </thead>
                <tbody>
                  {(status.modules ?? []).map((m) => (
                    <tr key={m.template}>
                      <td title={m.template}>{m.template.replace(/^builtin:/, '')}</td>
                      <td className="num">{num(m.sent_events)}</td>
                      <td className="num">{eps(m.eps)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </Card>
          </div>
          {status.counters != null && (
            <div className="lg-span-12">
              <Card title="카운터·상태 로그" hint="시나리오의 카운터(B6). 이벤트와 따로 연결 하나로 보내므로 위 EPS·보낸 수에 들지 않는다.">
                <div className="lg-row" style={{ gap: 24, flexWrap: 'wrap' }}>
                  <span>구간 <strong>{num(status.counters.ticks)}</strong></span>
                  <span>보낸 줄 <strong>{num(status.counters.sent_lines)}</strong> ({bytes(status.counters.sent_bytes)})</span>
                  <span>공격 시작 <strong>{num(status.counters.attacks_started)}</strong></span>
                  <span>전송 실패 <strong>{num(status.counters.send_errors)}</strong> 구간</span>
                  <span className="lg-muted">대상 {status.counters.target ?? '—'} · 마지막 구간 <span className="lg-mono">{status.counters.last_tick_at ?? '—'}</span></span>
                </div>
              </Card>
            </div>
          )}
        </div>
      )}
    </Page>
  );
}

/**
 * 지나온 단계와 지금 단계의 목표 EPS. 상태(RunStatus.step)에는 지금 단계만 있어서 화면이 본 것을 모은다.
 * 앞으로 올 단계는 비워 둔다(지어내지 않는다). 실행이 바뀌면 처음부터 모은다.
 */
function useStepPlan(status: RunStatus | null): number[] {
  const [plan, setPlan] = useState<{ run: string | null; eps: number[] }>({ run: null, eps: [] });
  const runId = status?.run_id ?? null;
  const st = status?.step ?? null;
  useEffect(() => {
    setPlan((p) => {
      const base = p.run === runId ? p.eps : [];
      if (st == null || base[st.index] === st.eps) return p.run === runId ? p : { run: runId, eps: base };
      const next = [...base];
      next[st.index] = st.eps;
      return { run: runId, eps: next };
    });
  }, [runId, st?.index, st?.eps, st]);
  return plan.eps;
}

function StepBand({ status, plan }: { readonly status: RunStatus; readonly plan: readonly number[] }) {
  const step = status.step;
  if (step == null) return null;
  const segs = Array.from({ length: step.count }, (_, i) => i);
  return (
    <div className="lg-row" style={{ flex: 1 }}>
      <span className="lg-muted">{step.warmup ? '준비' : `단계 ${step.index + 1}/${step.count}`}</span>
      <div className="lg-steps" aria-label="단계 진행">
        {segs.map((i) => {
          const now = i === step.index && !step.warmup;
          const done = i < step.index;
          return (
            <div key={i} className={`lg-steps__seg${done ? ' lg-steps__seg--done' : ''}${now ? ' lg-steps__seg--now' : ''}`}>
              <span>{eps(i === step.index ? step.eps : (plan[i] ?? null))}</span>
            </div>
          );
        })}
      </div>
      {step.remaining_seconds != null && <span className="lg-muted">남은 {duration(step.remaining_seconds)}</span>}
      <HelpTip label="단계 도움말">단계는 계획한 시간이 지나면 자동으로 넘어간다. 단계별 평균·최저 EPS는 이력 화면에 남는다.</HelpTip>
    </div>
  );
}

function EpsChart({ samples }: { readonly samples: readonly RunSample[] }) {
  if (samples.length < 2) return <EmptyState title="표본을 모으는 중" />;
  const x = samples.map((s) => Math.floor(new Date(s.t).getTime() / 1000));
  const series = [
    { label: '실측', values: samples.map((s) => s.eps ?? null) },
    { label: '목표', values: samples.map((s) => s.target_eps ?? null) },
  ];
  return <LineChart x={x} series={series} height={180} formatValue={(v) => eps(v)} compact />;
}

function TargetsTable({ status }: { readonly status: RunStatus }) {
  const rows = status.targets ?? [];
  return (
    <div style={{ overflowX: 'auto' }}>
      <table className="lg-table">
        <thead>
          <tr>
            <th>대상</th>
            <th>주소</th>
            <th>상태</th>
            <th className="num">EPS</th>
            <th className="num">보낸 수</th>
            <th className="num">실패</th>
            <th className="num">재연결</th>
            <th className="num">재시도 버퍼</th>
            <th className="num">밀림</th>
            <th className="num">HTTP p50/p99</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((t) => (
            <tr key={t.name}>
              <td>{t.name}</td>
              <td className="lg-mono">
                {t.protocol}://{t.address}
              </td>
              <td>
                <Badge tone={connTone(t.conn_state)} label={CONN_LABEL[t.conn_state] ?? t.conn_state} />
              </td>
              <td className="num">{eps(t.eps)}</td>
              <td className="num">{num(t.sent_events)}</td>
              <td className="num">{num(t.send_errors)}</td>
              <td className="num">{num(t.reconnects)}</td>
              <td className="num">{t.retry_buffer_bytes == null ? '—' : bytes(t.retry_buffer_bytes)}</td>
              <td className="num">{num(t.backlog_events)}</td>
              <td className="num">
                {t.http == null ? '—' : `${num(t.http.latency_p50_ms)} / ${num(t.http.latency_p99_ms)} ms`}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
