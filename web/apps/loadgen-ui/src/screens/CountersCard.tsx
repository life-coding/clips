/**
 * 시나리오의 카운터·상태 로그(B6, spec `Scenario.counters`). `loggen counters`(B5)와 같은 생성기를 실행 안에서 돌린다.
 * 이벤트 부하와 따로 연결 하나로 보내므로 목표 EPS에 들지 않는다. 공격 일정은 "공격 넣기"를 켤 때만 생긴다.
 */
import { Card, Field } from '@web/design-system';
import type { Catalog, Scenario } from '../api.ts';
import { NumberInput, Select } from '../ui.tsx';

type Counters = NonNullable<Scenario['counters']>;
type Attacks = NonNullable<Counters['attacks']>;
type CounterModule = NonNullable<Catalog['counter_modules']>[number];

/** 기본값(spec CounterPlan default — `loggen counters`와 같다). 공격 기본: 15분마다 2~6분, 8배. */
const ATTACK_DEFAULT: Attacks = { every_seconds: 900, min_seconds: 120, max_seconds: 360, factor: 8 };

interface Props {
  readonly s: Scenario;
  readonly update: (p: Partial<Scenario>) => void;
  readonly modules: readonly CounterModule[];
  readonly targetNames: readonly string[];
}

export function CountersCard({ s, update, modules, targetNames }: Props) {
  const c = s.counters ?? null;
  const set = (patch: Partial<Counters>) => update({ counters: { ...(c ?? {}), ...patch } });
  // 모듈을 고르지 않으면(undefined) 전부다. 화면에서는 고른 목록을 그대로 보인다.
  const chosen = new Set(c?.modules ?? modules.map((m) => m.key));
  const toggle = (key: string, on: boolean) => {
    const next = modules.map((m) => m.key).filter((k) => (k === key ? on : chosen.has(k)));
    set({ modules: next.length === modules.length ? undefined : next });
  };
  const hasAttackModule = modules.some((m) => m.attack && chosen.has(m.key));
  const attacks = c?.attacks ?? null;
  const setAttacks = (patch: Partial<Attacks>) => set({ attacks: { ...(attacks ?? ATTACK_DEFAULT), ...patch } });
  const byType = new Map<string, CounterModule[]>();
  for (const m of modules) byType.set(m.device_type, [...(byType.get(m.device_type) ?? []), m]);

  return (
    <Card
      title="카운터·상태 로그"
      hint="장비·존(인터페이스)마다 주기적으로 오는 카운터·상태 줄(bps·pps·CPU 등)을 실제 장비처럼 만든다. 칸끼리 맞고(합계 = 합, 받음 = 통과 + 차단), 공격 구간에는 그 존의 인바운드·차단이 솟는다. 이벤트와 따로 연결 하나로 보내 목표 EPS에 들지 않는다. 과거 구간을 주면 그 구간의 카운터를 시작할 때 한 번에 보낸다."
      actions={
        <label className="lg-row">
          <input type="checkbox" aria-label="카운터 켜기" checked={c !== null} disabled={modules.length === 0} onChange={(e) => update({ counters: e.target.checked ? {} : null })} /> 켜기
        </label>
      }
    >
      {modules.length === 0 && <p className="lg-muted" style={{ margin: 0 }}>이 도구는 카운터 모듈 목록을 내지 않는다(내장 log-schema가 없다).</p>}
      {c !== null && modules.length > 0 && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
          <div className="lg-form">
            <Field label="보낼 대상" hint="이 대상의 송신 주소로 보낸다. ingest는 DDOS 장비를 송신 주소로 알아본다.">
              <Select<string>
                value={String(c.target_index ?? 0)}
                options={targetNames.map((n, i) => ({ value: String(i), label: `${i + 1}. ${n}` }))}
                onChange={(v) => set({ target_index: Number(v) })}
              />
            </Field>
            <Field label="장비 수(유형마다)">
              <NumberInput value={c.devices ?? 1} min={1} max={64} onChange={(v) => set({ devices: v ?? 1 })} />
            </Field>
            <Field label="존·인터페이스 수">
              <NumberInput value={c.zones ?? 4} min={1} max={32} onChange={(v) => set({ zones: v ?? 4 })} />
            </Field>
            <Field label="주기(초)" hint="카운터 한 줄이 덮는 구간이자 보내는 주기. 장비는 보통 10초.">
              <NumberInput value={c.interval_seconds ?? 10} min={1} max={3600} onChange={(v) => set({ interval_seconds: v ?? 10 })} />
            </Field>
            <Field label="평상시 존 트래픽(Mbps)">
              <NumberInput value={Math.round((c.base_bps ?? 200_000_000) / 1_000_000)} min={1} max={100_000} onChange={(v) => set({ base_bps: (v ?? 200) * 1_000_000 })} />
            </Field>
            <Field label="delta_time 단위" hint="로그 정의의 설명과 예시가 달라 어플라이언스에서 확인할 값.">
              <Select<'s' | 'ms'>
                value={(c.delta_unit ?? 's') as 's' | 'ms'}
                options={[
                  { value: 's', label: '초' },
                  { value: 'ms', label: '밀리초' },
                ]}
                onChange={(v) => set({ delta_unit: v })}
              />
            </Field>
          </div>
          <div role="group" aria-label="카운터 모듈" style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            {[...byType.entries()].map(([type, list]) => (
              <div key={type} className="lg-row" style={{ flexWrap: 'wrap', gap: 10 }}>
                <strong style={{ minWidth: 48 }}>{type}</strong>
                {list.map((m) => (
                  <label key={m.key} className="lg-row" title={m.label}>
                    <input type="checkbox" checked={chosen.has(m.key)} onChange={(e) => toggle(m.key, e.target.checked)} />
                    <span className="lg-mono">{m.key}</span>
                  </label>
                ))}
              </div>
            ))}
          </div>
          <label className="lg-row">
            <input type="checkbox" aria-label="공격 넣기" checked={attacks !== null} disabled={!hasAttackModule} onChange={(e) => set({ attacks: e.target.checked ? ATTACK_DEFAULT : null })} />
            공격 넣기{!hasAttackModule && <span className="lg-muted"> — Attack_Start·Attack_End 모듈을 고른다</span>}
          </label>
          {attacks !== null && hasAttackModule && (
            <div className="lg-form">
              <Field label="평균 간격(분)" hint="장비 하나에서 공격이 시작하는 평균 간격.">
                <NumberInput value={Math.round(attacks.every_seconds / 60)} min={1} max={10080} onChange={(v) => setAttacks({ every_seconds: (v ?? 15) * 60 })} />
              </Field>
              <Field label="최소 길이(초)">
                <NumberInput value={attacks.min_seconds ?? 120} min={1} max={86400} onChange={(v) => setAttacks({ min_seconds: v ?? 120 })} />
              </Field>
              <Field label="최대 길이(초)">
                <NumberInput value={attacks.max_seconds ?? 360} min={1} max={86400} onChange={(v) => setAttacks({ max_seconds: v ?? 360 })} />
              </Field>
              <Field label="배수" hint="공격 중 그 존 인바운드 트래픽이 평상시의 몇 배인지.">
                <NumberInput value={attacks.factor ?? 8} min={1} max={100} onChange={(v) => setAttacks({ factor: v ?? 8 })} />
              </Field>
            </div>
          )}
        </div>
      )}
    </Card>
  );
}
