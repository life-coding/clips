/**
 * 시나리오 화면: 대상·구성(템플릿 비율)·속도(고정/단계/제한 없음)·끝 조건·옵션·대조 설정을 편집한다.
 *
 * 여기서 저장한 파일이 `loggen run --scenario x.json`이 읽는 것과 **같은 형식**이다(내보내기는 쓰는 사용자
 * 템플릿까지 넣은 파일 하나). 점검은 서버의 `scenarios/validate`(= CLI `--dry-run`)다.
 */
import { useEffect, useState } from 'react';
import { Button, Card, EmptyState, Field, HelpTip, SegmentedControl } from '@web/design-system';
import { api, download, type Scenario, type ScenarioValidation, type Target } from '../api.ts';
import { useApp } from '../App.tsx';
import { bytes, duration, num } from '../format.ts';
import { ErrorBanner, Flyout, NumberInput, Page, Select, TextInput, pickJSONFile, useLoad } from '../ui.tsx';
import { TargetForm, emptyTarget } from './TargetsScreen.tsx';
import { CountersCard } from './CountersCard.tsx';

type TargetEntry = Scenario['targets'][number];
type RateMode = 'constant' | 'steps' | 'unlimited';
type Step = { eps: number; duration_seconds: number; label?: string };

export function newScenario(): Scenario {
  return {
    format_version: 1,
    name: '새 시나리오',
    targets: [{ name: '로컬 수신', protocol: 'tcp', host: '127.0.0.1', port: 5515 }],
    mix: [{ template: 'builtin:traffic_allow', weight: 1 }],
    rate: {
      mode: 'steps',
      steps: [
        { eps: 5000, duration_seconds: 300 },
        { eps: 10000, duration_seconds: 300 },
        { eps: 20000, duration_seconds: 300 },
      ],
    },
  };
}

function isRef(t: TargetEntry): t is { target_id: string; weight?: number } {
  return 'target_id' in t;
}

export function ScenarioScreen() {
  const { navigate } = useApp();
  const list = useLoad(() => api.scenarios(), []);
  const templates = useLoad(() => api.templates(), []);
  const targets = useLoad(() => api.targets(), []);
  const [selected, setSelected] = useState<string | null>(null);
  const [draft, setDraft] = useState<Scenario | null>(null);
  const [validation, setValidation] = useState<ScenarioValidation | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [saved, setSaved] = useState(false);

  useEffect(() => {
    if (selected === null) return;
    let alive = true;
    api.scenario(selected).then(
      (s) => {
        if (alive) {
          setDraft(s);
          setValidation(null);
          setSaved(true);
        }
      },
      (e: unknown) => alive && setError(e),
    );
    return () => {
      alive = false;
    };
  }, [selected]);

  const update = (patch: Partial<Scenario>) => {
    if (draft === null) return;
    setDraft({ ...draft, ...patch });
    setSaved(false);
    setValidation(null);
  };

  const validate = async () => {
    if (draft === null) return;
    try {
      setValidation(await api.validate(draft));
      setError(null);
    } catch (e) {
      setError(e);
    }
  };
  const save = async () => {
    if (draft === null) return;
    try {
      const out = draft.id !== undefined && selected === draft.id ? await api.replaceScenario(draft.id, draft) : await api.createScenario(draft);
      setDraft(out);
      setSelected(out.id ?? null);
      setSaved(true);
      setError(null);
      list.reload();
    } catch (e) {
      setError(e);
    }
  };
  const run = async () => {
    if (draft === null) return;
    try {
      await api.start({ scenario: draft });
      navigate('run');
    } catch (e) {
      setError(e);
    }
  };
  const remove = async () => {
    if (draft?.id === undefined || !window.confirm(`시나리오 ${draft.name}를 지운다.`)) return;
    try {
      await api.deleteScenario(draft.id);
      setDraft(null);
      setSelected(null);
      list.reload();
    } catch (e) {
      setError(e);
    }
  };
  const importFile = async () => {
    try {
      const raw = await pickJSONFile();
      const s = raw as Scenario;
      delete s.id;
      const out = await api.createScenario(s);
      list.reload();
      setSelected(out.id ?? null);
    } catch (e) {
      setError(e);
    }
  };

  const items = list.data?.items ?? [];
  return (
    <Page
      title="시나리오"
      actions={
        <>
          <Button variant="secondary" onClick={() => void importFile()}>
            가져오기
          </Button>
          <Button
            variant="secondary"
            disabled={draft?.id === undefined || !saved}
            onClick={() => draft?.id !== undefined && void download(`/scenarios/${encodeURIComponent(draft.id)}?inline_templates=true`, `${draft.id}.json`).catch(setError)}
            title="쓰는 사용자 템플릿까지 넣은 파일 하나. loggen run --scenario로 그대로 돈다"
          >
            내보내기
          </Button>
          <Button variant="secondary" disabled={draft === null} onClick={() => void validate()}>
            점검
          </Button>
          <Button variant="secondary" disabled={draft === null} onClick={() => void run()}>
            실행
          </Button>
          <Button disabled={draft === null || saved} onClick={() => void save()}>
            저장
          </Button>
        </>
      }
      status={
        (error !== null || validation !== null) && (
          <>
            <ErrorBanner error={error} onClose={() => setError(null)} />
            {validation !== null && <ValidationView v={validation} />}
          </>
        )
      }
    >
      <div className="lg-split">
        <Card title="저장한 시나리오" actions={<Button variant="secondary" onClick={() => { setSelected(null); setDraft(newScenario()); setSaved(false); setValidation(null); }}>새로</Button>}>
          {items.length === 0 ? (
            <EmptyState title="없다" detail="새로 만들거나 파일을 가져온다." />
          ) : (
            <div className="lg-list" role="listbox" aria-label="시나리오">
              {items.map((s) => (
                <button key={s.id} type="button" className="lg-list__item" role="option" aria-selected={s.id === selected} onClick={() => setSelected(s.id)}>
                  <span>{s.name}</span>
                  <span className="lg-list__sub">
                    {s.rate_mode} · 대상 {s.targets} · 템플릿 {s.mix}
                    {s.planned_seconds != null && ` · ${duration(s.planned_seconds)}`}
                  </span>
                </button>
              ))}
            </div>
          )}
        </Card>
        {draft === null ? (
          <EmptyState title="시나리오를 고르거나 새로 만든다" detail="단계 부하(예: 5천 → 1만 → 2만 EPS, 단계마다 5분)도 여기서 정한다." />
        ) : (
          <Editor
            s={draft}
            update={update}
            templateIds={(templates.data?.items ?? []).map((t) => ({ value: t.id, label: `${t.id.replace(/^builtin:/, '')}${t.device_type != null ? ` (${t.device_type})` : ''}` }))}
            savedTargets={(targets.data?.items ?? []).map((t) => ({ value: t.target.id ?? '', label: `${t.target.name} (${t.target.protocol}://${t.target.host}:${t.target.port})${t.allowed ? '' : ' — 허용 밖'}` }))}
            onDelete={draft.id !== undefined ? () => void remove() : undefined}
          />
        )}
      </div>
    </Page>
  );
}

function ValidationView({ v }: { readonly v: ScenarioValidation }) {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
      {!v.ok && (
        <div className="ds-problem" role="alert">
          <span className="ds-problem__title">실행할 수 없다 — 문제 {v.errors.length}건</span>
          <ul className="ds-problem__items">
            {v.errors.map((e, i) => (
              <li key={i} className="ds-problem__item">
                {e.field !== undefined && <code>{e.field}</code>} {e.reason}
              </li>
            ))}
          </ul>
        </div>
      )}
      {v.ok && (
        <div className="lg-callout" role="status">
          점검 통과 · 예상 {num(v.planned_events)}건 · 약 {bytes(v.planned_bytes)} · seed <span className="lg-mono">{v.seed}</span>
          {v.timeline !== undefined && v.timeline.length > 1 && ` · 단계 ${v.timeline.length}개`}
          {v.counter_lines_per_tick != null && ` · 카운터 구간당 최대 ${num(v.counter_lines_per_tick)}줄(이벤트 수와 따로)`}
        </div>
      )}
      {v.warnings.length > 0 && (
        <div className="lg-callout lg-callout--warn">
          <strong>주의</strong>
          <ul>
            {v.warnings.map((w, i) => (
              <li key={i}>{w}</li>
            ))}
          </ul>
        </div>
      )}
    </div>
  );
}

interface EditorProps {
  readonly s: Scenario;
  readonly update: (p: Partial<Scenario>) => void;
  readonly templateIds: readonly { value: string; label: string }[];
  readonly savedTargets: readonly { value: string; label: string }[];
  readonly onDelete?: () => void;
}

function Editor({ s, update, templateIds, savedTargets, onDelete }: EditorProps) {
  const { catalog } = useApp();
  const [editTarget, setEditTarget] = useState<{ index: number; t: Target } | null>(null);
  const mode = s.rate.mode as RateMode;
  const totalWeight = s.mix.reduce((a, m) => a + m.weight, 0);

  const setTargets = (targets: TargetEntry[]) => update({ targets });
  const setMix = (mix: Scenario['mix']) => update({ mix });
  const setMode = (m: RateMode) => {
    if (m === 'constant') update({ rate: { mode: 'constant', eps: 10000 } });
    else if (m === 'steps') update({ rate: newScenario().rate });
    else update({ rate: { mode: 'unlimited' } });
  };
  const steps: Step[] = s.rate.mode === 'steps' ? (s.rate.steps as Step[]) : [];
  const setSteps = (next: Step[]) => {
    if (s.rate.mode === 'steps') update({ rate: { ...s.rate, steps: next } });
  };
  const verify = s.verify ?? null;
  const setVerify = (patch: Partial<NonNullable<Scenario['verify']>>) => update({ verify: { ...(verify ?? {}), ...patch } });

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 8, minWidth: 0 }}>
      <Card title="기본" actions={onDelete !== undefined ? <Button variant="danger" onClick={onDelete}>지우기</Button> : undefined}>
        <div className="lg-form lg-form--wide">
          <Field label="이름">
            <TextInput value={s.name} onChange={(v) => update({ name: v })} />
          </Field>
          <Field label="seed" hint="비우면 실행할 때 정하고 실행 기록에 남긴다. 같은 seed·같은 워커 수면 같은 데이터가 나온다.">
            <NumberInput value={s.seed ?? null} onChange={(v) => update({ seed: v })} min={0} placeholder="실행 때 정함" />
          </Field>
          <Field label="설명">
            <TextInput value={s.description ?? ''} onChange={(v) => update({ description: v })} />
          </Field>
        </div>
      </Card>

      <Card
        title="대상"
        hint="여럿이면 전체 EPS를 비율로 나눠 보낸다. 저장한 대상은 ID로 가리키고, 직접 적은 대상은 시나리오 파일에 들어간다."
        actions={
          <>
            <Button variant="secondary" onClick={() => setEditTarget({ index: -1, t: emptyTarget() })}>
              직접 추가
            </Button>
            <Button variant="secondary" disabled={savedTargets.length === 0} onClick={() => setTargets([...s.targets, { target_id: savedTargets[0]?.value ?? '' }])}>
              저장한 대상 추가
            </Button>
          </>
        }
      >
        <table className="lg-table">
          <thead>
            <tr>
              <th>대상</th>
              <th className="num">비율</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {s.targets.map((t, i) => (
              <tr key={i}>
                <td>
                  {isRef(t) ? (
                    <Select value={t.target_id} options={savedTargets.length > 0 ? savedTargets : [{ value: t.target_id, label: t.target_id }]} onChange={(v) => setTargets(s.targets.map((x, k) => (k === i ? { ...t, target_id: v } : x)))} ariaLabel="저장한 대상" />
                  ) : (
                    <span className="lg-mono">
                      {t.name} — {t.protocol}://{t.host}:{t.port}
                      {t.source_ip != null && t.source_ip !== '' && ` (송신 ${t.source_ip})`}
                    </span>
                  )}
                </td>
                <td className="num" style={{ width: 90 }}>
                  <NumberInput value={t.weight ?? 1} min={0.01} step={0.1} ariaLabel="비율" onChange={(v) => setTargets(s.targets.map((x, k) => (k === i ? { ...t, weight: v ?? 1 } : x)))} />
                </td>
                <td style={{ width: 110 }}>
                  {!isRef(t) && (
                    <button type="button" className="lg-iconbtn" onClick={() => setEditTarget({ index: i, t })}>
                      고치기
                    </button>
                  )}
                  <button type="button" className="lg-iconbtn" disabled={s.targets.length <= 1} onClick={() => setTargets(s.targets.filter((_, k) => k !== i))}>
                    빼기
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </Card>

      <Card title="구성" hint="템플릿마다 상대 비율. 템플릿을 고치지 않고 분포만 바꾸려면 템플릿 화면에서 복제한다." actions={<Button variant="secondary" onClick={() => setMix([...s.mix, { template: templateIds[0]?.value ?? 'builtin:traffic_allow', weight: 1 }])}>템플릿 추가</Button>}>
        <div className="lg-mixbar" aria-hidden="true">
          {s.mix.map((m, i) => (
            <span key={i} style={{ width: `${(m.weight / (totalWeight || 1)) * 100}%`, background: `var(--series-${(i % 4) + 1})` }} />
          ))}
        </div>
        <table className="lg-table">
          <thead>
            <tr>
              <th>템플릿</th>
              <th className="num">비율</th>
              <th className="num">몫</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {s.mix.map((m, i) => (
              <tr key={i}>
                <td>
                  <Select value={m.template} options={templateIds.some((o) => o.value === m.template) ? templateIds : [{ value: m.template, label: m.template }, ...templateIds]} ariaLabel="템플릿" onChange={(v) => setMix(s.mix.map((x, k) => (k === i ? { ...x, template: v } : x)))} />
                </td>
                <td className="num" style={{ width: 90 }}>
                  <NumberInput value={m.weight} min={0.01} step={0.5} ariaLabel="비율" onChange={(v) => setMix(s.mix.map((x, k) => (k === i ? { ...x, weight: v ?? 1 } : x)))} />
                </td>
                <td className="num">{((m.weight / (totalWeight || 1)) * 100).toFixed(1)}%</td>
                <td style={{ width: 60 }}>
                  <button type="button" className="lg-iconbtn" disabled={s.mix.length <= 1} onClick={() => setMix(s.mix.filter((_, k) => k !== i))}>
                    빼기
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </Card>

      <Card
        title="속도"
        actions={
          <SegmentedControl<RateMode>
            value={mode}
            ariaLabel="속도 모드"
            options={[
              { value: 'constant', label: '고정' },
              { value: 'steps', label: '단계' },
              { value: 'unlimited', label: '제한 없음' },
            ]}
            onChange={setMode}
          />
        }
      >
        {s.rate.mode === 'constant' && (
          <div className="lg-form">
            <Field label="목표 EPS">
              <NumberInput value={s.rate.eps} min={1} onChange={(v) => s.rate.mode === 'constant' && update({ rate: { ...s.rate, eps: v ?? 1 } })} />
            </Field>
            <Field label="버스트" hint="밀린 전송을 한 번에 몰아 보낼 수 있는 최대 건수. 비우면 배치 크기.">
              <NumberInput value={s.rate.burst ?? null} min={1} onChange={(v) => s.rate.mode === 'constant' && update({ rate: { ...s.rate, burst: v } })} />
            </Field>
          </div>
        )}
        {s.rate.mode === 'steps' && (
          <>
            <Stair steps={steps} warmup={s.rate.warmup_seconds ?? 0} />
            <table className="lg-table">
              <thead>
                <tr>
                  <th>단계</th>
                  <th className="num">EPS</th>
                  <th className="num">시간(초)</th>
                  <th>이름</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {steps.map((st, i) => (
                  <tr key={i}>
                    <td>{i + 1}</td>
                    <td className="num" style={{ width: 130 }}>
                      <NumberInput value={st.eps} min={1} ariaLabel={`단계 ${i + 1} EPS`} onChange={(v) => setSteps(steps.map((x, k) => (k === i ? { ...x, eps: v ?? 1 } : x)))} />
                    </td>
                    <td className="num" style={{ width: 120 }}>
                      <NumberInput value={st.duration_seconds} min={1} ariaLabel={`단계 ${i + 1} 시간`} onChange={(v) => setSteps(steps.map((x, k) => (k === i ? { ...x, duration_seconds: v ?? 1 } : x)))} />
                    </td>
                    <td>
                      <TextInput value={st.label ?? ''} onChange={(v) => setSteps(steps.map((x, k) => (k === i ? { ...x, label: v === '' ? undefined : v } : x)))} />
                    </td>
                    <td style={{ width: 60 }}>
                      <button type="button" className="lg-iconbtn" disabled={steps.length <= 1} onClick={() => setSteps(steps.filter((_, k) => k !== i))}>
                        빼기
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
            <div className="lg-row" style={{ marginTop: 6 }}>
              <Button variant="secondary" onClick={() => { const last = steps[steps.length - 1]; setSteps([...steps, { eps: (last?.eps ?? 5000) * 2, duration_seconds: last?.duration_seconds ?? 300 }]); }}>
                단계 추가(2배)
              </Button>
              <Field label="준비 시간(초)" hint="첫 단계 앞에 첫 단계 EPS로 보내고 결과에서 뺀다(연결·캐시 데우기).">
                <NumberInput value={s.rate.warmup_seconds ?? 0} min={0} max={3600} onChange={(v) => s.rate.mode === 'steps' && update({ rate: { ...s.rate, warmup_seconds: v ?? 0 } })} width={100} />
              </Field>
              <span className="lg-muted">합계 {duration(steps.reduce((a, x) => a + x.duration_seconds, 0) + (s.rate.warmup_seconds ?? 0))}</span>
            </div>
          </>
        )}
        {s.rate.mode === 'unlimited' && <p className="lg-muted" style={{ margin: 0 }}>속도 제한 없이 보낸다(상한 측정). CPU를 전부 쓰므로 다른 측정과 같은 시간에 돌리지 않는다.</p>}
      </Card>

      <Card title="끝 조건 · 과거 구간" hint="먼저 닿는 쪽에서 멈춘다. 단계 부하는 마지막 단계가 끝나면 멈춘다. 과거 구간을 주면 이벤트 시각을 그 구간에 고르게 편다(건수 필요).">
        <div className="lg-form">
          <Field label="시간(초)">
            <NumberInput value={s.stop?.duration_seconds ?? null} min={1} onChange={(v) => update({ stop: { ...(s.stop ?? {}), duration_seconds: v } })} />
          </Field>
          <Field label="건수">
            <NumberInput value={s.stop?.count ?? null} min={1} onChange={(v) => update({ stop: { ...(s.stop ?? {}), count: v } })} />
          </Field>
          <Field label="과거 구간 시작">
            <TextInput value={s.time_range?.start ?? ''} placeholder="2026-11-01T00:00:00Z" mono onChange={(v) => update({ time_range: v === '' ? null : { start: v, end: s.time_range?.end ?? '' } })} />
          </Field>
          <Field label="과거 구간 끝">
            <TextInput value={s.time_range?.end ?? ''} placeholder="2026-12-01T00:00:00Z" mono onChange={(v) => update({ time_range: s.time_range == null && v === '' ? null : { start: s.time_range?.start ?? '', end: v } })} />
          </Field>
        </div>
      </Card>

      <Card title="옵션">
        <div className="lg-form">
          <Field label="배치 크기">
            <NumberInput value={s.options?.batch_size ?? 256} min={1} max={10000} onChange={(v) => update({ options: { ...(s.options ?? {}), batch_size: v ?? 256 } })} />
          </Field>
          <Field label="헤더 덮어쓰기" hint="모든 템플릿의 syslog 헤더를 이것으로(대상 리스너에 맞출 때).">
            <Select<'' | 'none' | 'rfc5424' | 'rfc3164'>
              value={(s.options?.header_override ?? '') as '' | 'none' | 'rfc5424' | 'rfc3164'}
              options={[
                { value: '', label: '템플릿대로' },
                { value: 'none', label: '헤더 없음' },
                { value: 'rfc5424', label: 'RFC 5424' },
                { value: 'rfc3164', label: 'RFC 3164' },
              ]}
              onChange={(v) => update({ options: { ...(s.options ?? {}), header_override: v === '' ? null : v } })}
            />
          </Field>
          <Field label="시험 꼬리표" hint="줄 끝에 순번·시각을 붙여 logsink가 유실·지연을 잰다. 파서를 시험할 때는 끈다(마지막 필드 값에 섞인다).">
            <input type="checkbox" checked={s.options?.probe_trailer ?? false} onChange={(e) => update({ options: { ...(s.options ?? {}), probe_trailer: e.target.checked } })} />
          </Field>
        </div>
      </Card>

      <CountersCard
        s={s}
        update={update}
        modules={catalog.counter_modules ?? []}
        targetNames={s.targets.map((t) => (isRef(t) ? t.target_id : t.name))}
      />

      <Card
        title="저장 건수 대조"
        hint="실행이 끝난 뒤 제품 server에 저장된 건수를 보낸 수와 맞춘다. 실행 전용 device_id가 필요하다: 대상의 송신 주소(source_ip)를 ingest 장비 대장에 등록한 번호. 등록이 안 되어 있으면 결과는 '셀 수 없음'이다(유실로 보지 않는다)."
        actions={
          <label className="lg-row">
            <input type="checkbox" checked={verify?.enabled ?? false} onChange={(e) => setVerify({ enabled: e.target.checked })} /> 켜기
          </label>
        }
      >
        <div className="lg-form lg-form--wide">
          <Field label="device_id(쉼표)">
            <TextInput
              value={(verify?.device_ids ?? []).join(',')}
              mono
              placeholder="9001"
              onChange={(v) =>
                setVerify({
                  device_ids: v
                    .split(',')
                    .map((x) => Number(x.trim()))
                    .filter((n) => Number.isInteger(n) && n > 0),
                })
              }
            />
          </Field>
          <Field label="질의 server(비우면 시작 옵션)">
            <TextInput value={verify?.query?.base_url ?? ''} mono placeholder="https://server:8443" onChange={(v) => setVerify({ query: { ...(verify?.query ?? {}), base_url: v === '' ? null : v } })} />
          </Field>
          <Field label="시간 축">
            <Select<'recv_time' | 'event_time'>
              value={(verify?.time_field ?? 'recv_time') as 'recv_time' | 'event_time'}
              options={[
                { value: 'recv_time', label: '수신 시각(권장)' },
                { value: 'event_time', label: '이벤트 시각' },
              ]}
              onChange={(v) => setVerify({ time_field: v })}
            />
          </Field>
          <Field label="저장 대기(초)">
            <NumberInput value={verify?.grace_seconds ?? 30} min={0} max={3600} onChange={(v) => setVerify({ grace_seconds: v ?? 30 })} />
          </Field>
        </div>
        <p className="lg-muted" style={{ margin: '6px 0 0' }}>
          질의 토큰은 시나리오에 저장하지 않는다. 시작 옵션(--query-token-file)이나 이력 화면의 대조 칸에서 이번만 넣는다.
          <HelpTip label="등록 방법">ingest 설정 예: "devices": [{'{'}"addr": "127.0.0.2", "device_id": 9001, "site_id": 1{'}'}] — 대상의 송신 주소에 127.0.0.2를 적는다.</HelpTip>
        </p>
      </Card>

      {editTarget !== null && (
        <InlineTargetFlyout
          initial={editTarget.t}
          onClose={() => setEditTarget(null)}
          onSave={(t) => {
            if (editTarget.index < 0) setTargets([...s.targets, t]);
            else setTargets(s.targets.map((x, k) => (k === editTarget.index ? t : x)));
            setEditTarget(null);
          }}
        />
      )}
    </div>
  );
}

function InlineTargetFlyout({ initial, onClose, onSave }: { readonly initial: Target; readonly onClose: () => void; readonly onSave: (t: Target) => void }) {
  const [t, setT] = useState<Target>(initial);
  return (
    <Flyout
      title="시나리오 대상"
      onClose={onClose}
      narrow
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            취소
          </Button>
          <Button onClick={() => onSave(t)} disabled={t.name === '' || t.host === ''}>
            적용
          </Button>
        </>
      }
    >
      <TargetForm value={t} onChange={setT} />
    </Flyout>
  );
}

/** 단계 계단 미리보기. 막대 폭 = 시간, 높이 = EPS. */
function Stair({ steps, warmup }: { readonly steps: readonly Step[]; readonly warmup: number }) {
  const max = Math.max(1, ...steps.map((s) => s.eps));
  const total = warmup + steps.reduce((a, s) => a + s.duration_seconds, 0) || 1;
  const bars = warmup > 0 && steps[0] !== undefined ? [{ eps: steps[0].eps, duration_seconds: warmup, label: '준비' }, ...steps] : steps;
  return (
    <div className="lg-stair" aria-label="단계 계획">
      {bars.map((s, i) => (
        <div
          key={i}
          className="lg-stair__bar"
          title={`${s.label ?? `단계 ${i + 1}`}: ${num(s.eps)} EPS × ${duration(s.duration_seconds)}`}
          style={{ width: `${(s.duration_seconds / total) * 100}%`, height: `${(s.eps / max) * 100}%`, opacity: s.label === '준비' ? 0.5 : 1 }}
        />
      ))}
    </div>
  );
}
