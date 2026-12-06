/**
 * 필드 생성기 편집 칸(spec Generator의 13종). 종류를 바꾸면 그 종류의 기본값으로 시작한다.
 */
import { Field } from '@web/design-system';
import type { Catalog, Generator, GeneratorKind } from '../api.ts';
import { NumberInput, Select, TextInput } from '../ui.tsx';

type G<K extends GeneratorKind> = Extract<Generator, { kind: K }>;

export function defaultGenerator(kind: GeneratorKind): Generator {
  switch (kind) {
    case 'fixed':
      return { kind, value: '' };
    case 'enum':
      return { kind, values: [{ value: 'a', weight: 1 }] };
    case 'int_range':
      return { kind, min: 0, max: 100 };
    case 'float_range':
      return { kind, min: 0, max: 1, decimals: 2 };
    case 'sequence':
      return { kind, start: 1, step: 1 };
    case 'ip':
      return { kind, cardinality: 1000, distribution: 'zipf', zipf_s: 1.2 };
    case 'port':
      return { kind, values: [{ port: 443, weight: 30 }, { port: 80, weight: 20 }], random_ratio: 0.3 };
    case 'timestamp':
      return { kind, source: 'event', layout: 'rfc3339' };
    case 'uuid':
      return { kind };
    case 'pattern':
      return { kind, pattern: 'user####', cardinality: 200 };
    case 'charset':
      return { kind, charset: 'alnum', min_length: 8, max_length: 8 };
    case 'dictionary':
      return { kind, name: '' };
    case 'ref':
      return { kind, field: '' };
  }
}

/** 표에 보일 한 줄 요약. */
export function summarize(g: Generator): string {
  switch (g.kind) {
    case 'fixed':
      return g.value === '' ? '(빈 값)' : `"${g.value}"`;
    case 'enum':
      return g.values.slice(0, 4).map((v) => `${v.value}×${v.weight}`).join(', ') + (g.values.length > 4 ? ` 외 ${g.values.length - 4}` : '') + (g.group != null ? ` [${g.group}]` : '');
    case 'int_range':
      return `${g.min}~${g.max}${g.distribution === 'zipf' ? ' zipf' : ''}`;
    case 'float_range':
      return `${g.min}~${g.max} (${g.decimals ?? 2}자리)`;
    case 'sequence':
      return `${g.start ?? 1}부터 +${g.step ?? 1}`;
    case 'ip':
      return `${(g.cidr ?? []).join(',') || '예약 대역'} · ${g.cardinality ?? 1000}개${g.distribution === 'zipf' ? ' zipf' : ''}${g.group != null ? ` [${g.group}]` : ''}`;
    case 'port':
      return `${(g.values ?? []).map((p) => p.port).slice(0, 5).join(',')} + 임의 ${Math.round((g.random_ratio ?? 0) * 100)}%`;
    case 'timestamp':
      return `${g.source === 'range' ? '구간' : '이벤트 시각'} · ${g.layout === 'custom' ? (g.pattern ?? '') : g.layout}`;
    case 'uuid':
      return 'UUID v4';
    case 'pattern':
      return `${g.pattern}${g.cardinality != null ? ` · ${g.cardinality}개` : ''}`;
    case 'charset':
      return `${g.charset ?? 'alnum'} ${g.min_length}~${g.max_length}자`;
    case 'dictionary':
      return `사전 ${g.name}`;
    case 'ref':
      return `= ${g.field}`;
  }
}

interface Props {
  readonly value: Generator;
  readonly onChange: (g: Generator) => void;
  readonly catalog: Catalog;
  readonly fieldNames: readonly string[];
  readonly readOnly?: boolean;
}

export function GeneratorEditor({ value, onChange, catalog, fieldNames, readOnly = false }: Props) {
  const kinds = catalog.generators.map((g) => ({ value: g.kind, label: `${g.label} (${g.kind})` }));
  return (
    <fieldset disabled={readOnly} style={{ border: 0, padding: 0, margin: 0, display: 'flex', flexDirection: 'column', gap: 8 }}>
      <Field label="생성기">
        <Select<GeneratorKind> value={value.kind} options={kinds} onChange={(k) => onChange(defaultGenerator(k))} />
      </Field>
      <KindFields value={value} onChange={onChange} catalog={catalog} fieldNames={fieldNames} />
    </fieldset>
  );
}

function GroupField({ value, onChange }: { readonly value: string | null | undefined; readonly onChange: (v: string | null) => void }) {
  return (
    <Field label="무리(group)" hint="같은 무리의 필드는 한 이벤트 안에서 같은 색인을 쓴다(예: 출발지 IP와 출발지 국가가 서로 맞게).">
      <TextInput value={value ?? ''} onChange={(v) => onChange(v === '' ? null : v)} placeholder="없음" />
    </Field>
  );
}

function DistField({ value, onChange }: { readonly value: string | undefined; readonly onChange: (v: 'uniform' | 'zipf') => void }) {
  return (
    <Field label="분포" hint="zipf는 앞쪽 소수 값에 몰린다(실제 로그의 '자주 보이는 주소').">
      <Select<'uniform' | 'zipf'>
        value={(value ?? 'uniform') as 'uniform' | 'zipf'}
        options={[
          { value: 'uniform', label: '고르게' },
          { value: 'zipf', label: 'Zipf' },
        ]}
        onChange={onChange}
      />
    </Field>
  );
}

function KindFields({ value: g, onChange, catalog, fieldNames }: Omit<Props, 'readOnly'>) {
  switch (g.kind) {
    case 'fixed':
      return (
        <Field label="값">
          <TextInput value={g.value} onChange={(v) => onChange({ ...g, value: v })} mono />
        </Field>
      );
    case 'enum':
      return <EnumFields g={g} onChange={onChange} />;
    case 'int_range':
      return (
        <div className="lg-form">
          <Field label="최소">
            <NumberInput value={g.min} onChange={(v) => onChange({ ...g, min: v ?? 0 })} />
          </Field>
          <Field label="최대(포함)">
            <NumberInput value={g.max} onChange={(v) => onChange({ ...g, max: v ?? 0 })} />
          </Field>
          <DistField value={g.distribution} onChange={(v) => onChange({ ...g, distribution: v })} />
        </div>
      );
    case 'float_range':
      return (
        <div className="lg-form">
          <Field label="최소">
            <NumberInput value={g.min} step={0.1} onChange={(v) => onChange({ ...g, min: v ?? 0 })} />
          </Field>
          <Field label="최대">
            <NumberInput value={g.max} step={0.1} onChange={(v) => onChange({ ...g, max: v ?? 0 })} />
          </Field>
          <Field label="소수 자릿수">
            <NumberInput value={g.decimals ?? 2} min={0} max={9} onChange={(v) => onChange({ ...g, decimals: v ?? 2 })} />
          </Field>
        </div>
      );
    case 'sequence':
      return (
        <div className="lg-form">
          <Field label="시작">
            <NumberInput value={g.start ?? 1} min={0} onChange={(v) => onChange({ ...g, start: v ?? 1 })} />
          </Field>
          <Field label="증가">
            <NumberInput value={g.step ?? 1} min={1} onChange={(v) => onChange({ ...g, step: v ?? 1 })} />
          </Field>
          <Field label="되돌아갈 값" hint="이 값을 넘으면 시작으로 돌아간다. 비우면 돌지 않는다.">
            <NumberInput value={g.wrap_at ?? null} min={1} onChange={(v) => onChange({ ...g, wrap_at: v })} />
          </Field>
          <Field label="0 채움 자릿수">
            <NumberInput value={g.pad ?? 0} min={0} max={20} onChange={(v) => onChange({ ...g, pad: v ?? 0 })} />
          </Field>
        </div>
      );
    case 'ip':
      return (
        <div className="lg-form lg-form--wide">
          <Field label="CIDR(쉼표)" hint="비우면 예약 대역(RFC 5737 TEST-NET → RFC 6598)만 쓴다. IPv6도 된다(예: 2001:db8::/64).">
            <TextInput value={(g.cidr ?? []).join(',')} mono placeholder="예약 대역" onChange={(v) => onChange({ ...g, cidr: v.split(',').map((x) => x.trim()).filter((x) => x !== '') })} />
          </Field>
          <Field label="고유 주소 수">
            <NumberInput value={g.cardinality ?? 1000} min={1} max={1000000} onChange={(v) => onChange({ ...g, cardinality: v ?? 1 })} />
          </Field>
          <DistField value={g.distribution} onChange={(v) => onChange({ ...g, distribution: v })} />
          {g.distribution === 'zipf' && (
            <Field label="Zipf 지수">
              <NumberInput value={g.zipf_s ?? 1.2} min={1.01} max={10} step={0.1} onChange={(v) => onChange({ ...g, zipf_s: v ?? 1.2 })} />
            </Field>
          )}
          <GroupField value={g.group} onChange={(v) => onChange({ ...g, group: v })} />
        </div>
      );
    case 'port':
      return (
        <div className="lg-form lg-form--wide">
          <Field label="포트=비율(쉼표)" hint="예: 443=30,80=20,53=10">
            <TextInput
              value={(g.values ?? []).map((p) => `${p.port}=${p.weight}`).join(',')}
              mono
              onChange={(v) =>
                onChange({
                  ...g,
                  values: v
                    .split(',')
                    .map((x) => x.split('='))
                    .filter((p) => p.length === 2 && p[0] !== '' && p[1] !== '')
                    .map(([port, w]) => ({ port: Number(port), weight: Number(w) }))
                    .filter((p) => Number.isInteger(p.port) && p.weight > 0),
                })
              }
            />
          </Field>
          <Field label="임의 포트 비율(0~1)">
            <NumberInput value={g.random_ratio ?? 0} min={0} max={1} step={0.05} onChange={(v) => onChange({ ...g, random_ratio: v ?? 0 })} />
          </Field>
          <Field label="임의 범위 시작">
            <NumberInput value={g.random_min ?? 1024} min={0} max={65535} onChange={(v) => onChange({ ...g, random_min: v ?? 1024 })} />
          </Field>
          <Field label="임의 범위 끝">
            <NumberInput value={g.random_max ?? 65535} min={0} max={65535} onChange={(v) => onChange({ ...g, random_max: v ?? 65535 })} />
          </Field>
        </div>
      );
    case 'timestamp':
      return <TimestampFields g={g} onChange={onChange} />;
    case 'uuid':
      return (
        <label className="lg-row">
          <input type="checkbox" checked={g.upper ?? false} onChange={(e) => onChange({ ...g, upper: e.target.checked })} /> 대문자
        </label>
      );
    case 'pattern':
      return (
        <div className="lg-form lg-form--wide">
          <Field label="패턴" hint="정규식이 아니다. # 숫자, ? 소문자, ^ 대문자, * 영숫자, \는 다음 글자를 그대로. 예: host-###.example.com">
            <TextInput value={g.pattern} mono onChange={(v) => onChange({ ...g, pattern: v })} />
          </Field>
          <Field label="고유값 수" hint="비우면 매번 새로 만든다(고유값이 아주 많다).">
            <NumberInput value={g.cardinality ?? null} min={1} max={1000000} onChange={(v) => onChange({ ...g, cardinality: v })} />
          </Field>
          <DistField value={g.distribution} onChange={(v) => onChange({ ...g, distribution: v })} />
          <GroupField value={g.group} onChange={(v) => onChange({ ...g, group: v })} />
        </div>
      );
    case 'charset':
      return (
        <div className="lg-form lg-form--wide">
          <Field label="문자 집합">
            <Select<'alnum' | 'alpha' | 'lower' | 'upper' | 'digits' | 'hex' | 'custom'>
              value={(g.charset ?? 'alnum') as 'alnum'}
              options={[
                { value: 'alnum', label: '영숫자' },
                { value: 'alpha', label: '영문' },
                { value: 'lower', label: '소문자' },
                { value: 'upper', label: '대문자' },
                { value: 'digits', label: '숫자' },
                { value: 'hex', label: '16진' },
                { value: 'custom', label: '직접' },
              ]}
              onChange={(v) => onChange({ ...g, charset: v })}
            />
          </Field>
          {g.charset === 'custom' && (
            <Field label="글자" hint="형식을 깨는 글자(구분자·따옴표·공백)는 자동으로 뺀다.">
              <TextInput value={g.chars ?? ''} mono onChange={(v) => onChange({ ...g, chars: v })} />
            </Field>
          )}
          <Field label="최소 길이">
            <NumberInput value={g.min_length} min={0} max={4096} onChange={(v) => onChange({ ...g, min_length: v ?? 0 })} />
          </Field>
          <Field label="최대 길이">
            <NumberInput value={g.max_length} min={0} max={4096} onChange={(v) => onChange({ ...g, max_length: v ?? 0 })} />
          </Field>
          <Field label="고유값 수">
            <NumberInput value={g.cardinality ?? null} min={1} max={1000000} onChange={(v) => onChange({ ...g, cardinality: v })} />
          </Field>
          <GroupField value={g.group} onChange={(v) => onChange({ ...g, group: v })} />
        </div>
      );
    case 'dictionary': {
      const dict = catalog.dictionaries.find((d) => d.name === g.name);
      return (
        <div className="lg-form lg-form--wide">
          <Field label="사전" hint="schema/dictionaries의 값. 이름에 표가 붙은 것(예: action.xtg_ips_action)은 장비가 보내는 원본 코드다.">
            <Select value={g.name} options={[{ value: '', label: '고르기' }, ...catalog.dictionaries.map((d) => ({ value: d.name, label: `${d.name} (${d.values.length})` }))]} onChange={(v) => onChange({ ...g, name: v })} />
          </Field>
          <Field label="쓸 값">
            <Select<'code' | 'label'>
              value={(g.emit ?? 'code') as 'code' | 'label'}
              options={[
                { value: 'code', label: '코드' },
                { value: 'label', label: '라벨' },
              ]}
              onChange={(v) => onChange({ ...g, emit: v })}
            />
          </Field>
          {dict !== undefined && (
            <Field label="코드=비율(쉼표, 비우면 고르게)">
              <TextInput
                value={(g.weights ?? []).map((w) => `${w.value}=${w.weight}`).join(',')}
                mono
                placeholder={dict.values.slice(0, 3).map((v) => `${v.code}=1`).join(',')}
                onChange={(v) =>
                  onChange({
                    ...g,
                    weights: v
                      .split(',')
                      .map((x) => x.split('='))
                      .filter((p) => p.length === 2 && p[0] !== '')
                      .map(([value, w]) => ({ value: value ?? '', weight: Number(w) }))
                      .filter((w) => w.weight > 0),
                  })
                }
              />
            </Field>
          )}
          {dict?.note != null && <span className="lg-muted">{dict.note}</span>}
        </div>
      );
    }
    case 'ref':
      return (
        <Field label="복사할 필드" hint="같은 이벤트의 앞에 있는 필드 값을 그대로 쓴다.">
          <Select value={g.field} options={[{ value: '', label: '고르기' }, ...fieldNames.map((n) => ({ value: n, label: n }))]} onChange={(v) => onChange({ ...g, field: v })} />
        </Field>
      );
  }
}

function EnumFields({ g, onChange }: { readonly g: G<'enum'>; readonly onChange: (g: Generator) => void }) {
  return (
    <>
      <table className="lg-table">
        <thead>
          <tr>
            <th>값</th>
            <th className="num">비율</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {g.values.map((v, i) => (
            <tr key={i}>
              <td>
                <TextInput value={v.value} mono ariaLabel={`값 ${i + 1}`} onChange={(x) => onChange({ ...g, values: g.values.map((y, k) => (k === i ? { ...y, value: x } : y)) })} />
              </td>
              <td className="num" style={{ width: 90 }}>
                <NumberInput value={v.weight} min={0.01} step={1} ariaLabel={`비율 ${i + 1}`} onChange={(x) => onChange({ ...g, values: g.values.map((y, k) => (k === i ? { ...y, weight: x ?? 1 } : y)) })} />
              </td>
              <td style={{ width: 50 }}>
                <button type="button" className="lg-iconbtn" disabled={g.values.length <= 1} onClick={() => onChange({ ...g, values: g.values.filter((_, k) => k !== i) })}>
                  빼기
                </button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <div className="lg-row">
        <button type="button" className="lg-iconbtn" onClick={() => onChange({ ...g, values: [...g.values, { value: '', weight: 1 }] })}>
          + 값 추가
        </button>
      </div>
      <GroupField value={g.group} onChange={(v) => onChange({ ...g, group: v })} />
    </>
  );
}

function TimestampFields({ g, onChange }: { readonly g: G<'timestamp'>; readonly onChange: (g: Generator) => void }) {
  return (
    <div className="lg-form lg-form--wide">
      <Field label="시각">
        <Select<'event' | 'range'>
          value={(g.source ?? 'event') as 'event' | 'range'}
          options={[
            { value: 'event', label: '이벤트 시각(지금 또는 과거 구간)' },
            { value: 'range', label: '이 필드만 구간에서' },
          ]}
          onChange={(v) => onChange({ ...g, source: v })}
        />
      </Field>
      {g.source === 'range' && (
        <>
          <Field label="시작">
            <TextInput value={g.start ?? ''} mono placeholder="2026-11-01T00:00:00Z" onChange={(v) => onChange({ ...g, start: v })} />
          </Field>
          <Field label="끝">
            <TextInput value={g.end ?? ''} mono placeholder="2026-12-01T00:00:00Z" onChange={(v) => onChange({ ...g, end: v })} />
          </Field>
        </>
      )}
      <Field label="레이아웃">
        <Select<'rfc3339' | 'rfc3339_ms' | 'epoch_s' | 'epoch_ms' | 'custom'>
          value={g.layout}
          options={[
            { value: 'rfc3339', label: 'RFC 3339' },
            { value: 'rfc3339_ms', label: 'RFC 3339 (밀리초)' },
            { value: 'epoch_s', label: 'epoch 초' },
            { value: 'epoch_ms', label: 'epoch 밀리초' },
            { value: 'custom', label: '직접(yyyy MM dd HH mm ss SSS)' },
          ]}
          onChange={(v) => onChange({ ...g, layout: v })}
        />
      </Field>
      {g.layout === 'custom' && (
        <Field label="패턴">
          <TextInput value={g.pattern ?? ''} mono placeholder="yyyy-MM-dd HH:mm:ss" onChange={(v) => onChange({ ...g, pattern: v })} />
        </Field>
      )}
      <Field label="흔들림(±ms)" hint="장비 시계 흔들림 흉내.">
        <NumberInput value={g.jitter_ms ?? 0} min={0} max={86400000} onChange={(v) => onChange({ ...g, jitter_ms: v ?? 0 })} />
      </Field>
      <Field label="고정 차이(ms)" hint="시작·끝 시각 쌍을 만들 때(예: 끝 = 이벤트 시각 + 1800000).">
        <NumberInput value={g.offset_ms ?? 0} onChange={(v) => onChange({ ...g, offset_ms: v ?? 0 })} />
      </Field>
      <Field label="시간대(분)">
        <NumberInput value={g.utc_offset_minutes ?? 0} min={-840} max={840} onChange={(v) => onChange({ ...g, utc_offset_minutes: v ?? 0 })} />
      </Field>
    </div>
  );
}
