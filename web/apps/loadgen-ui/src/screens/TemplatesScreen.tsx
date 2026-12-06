/**
 * 템플릿 화면: 내장(log-schema.json에서 만든 것, 읽기 전용)과 사용자 템플릿 목록 → 편집기 플라이아웃.
 *
 * 내장은 고칠 수 없고 "복제해서 고치기"로 user: 템플릿을 만든다(log-schema.json은 바뀌지 않는다).
 * 오른쪽 미리보기는 서버의 실제 생성 경로로 만든 표본이고 seed를 보여 준다.
 */
import { useEffect, useMemo, useState } from 'react';
import { Button, Card, EmptyState, Field, HelpTip } from '@web/design-system';
import { api, download, type PreviewResult, type Template, type TemplateField } from '../api.ts';
import { useApp } from '../App.tsx';
import { ErrorBanner, Flyout, NumberInput, Page, Select, TextInput, pickJSONFile, useLoad } from '../ui.tsx';
import { GeneratorEditor, defaultGenerator, summarize } from './GeneratorEditor.tsx';

type FormatKind = Template['format']['kind'];
type HeaderKind = NonNullable<Template['header']>['kind'];

function newTemplate(): Template {
  return {
    id: 'user:new-log',
    name: '새 로그 유형',
    format: { kind: 'kv' },
    header: { kind: 'rfc5424', app_name: 'app', msgid: '-' },
    fields: [
      { name: 'time', generator: { kind: 'timestamp', layout: 'rfc3339' } },
      { name: 'src', generator: { kind: 'ip', cardinality: 1000, distribution: 'zipf', group: 'src' } },
      { name: 'dst', generator: { kind: 'ip', cardinality: 200 } },
      { name: 'dport', value_type: 'number', generator: { kind: 'port', values: [{ port: 443, weight: 3 }, { port: 80, weight: 1 }], random_ratio: 0.2 } },
      { name: 'action', generator: { kind: 'enum', values: [{ value: 'allow', weight: 9 }, { value: 'deny', weight: 1 }] } },
    ],
  };
}

export function TemplatesScreen() {
  const list = useLoad(() => api.templates(), []);
  const [filter, setFilter] = useState('');
  const [open, setOpen] = useState<{ id: string | null; t?: Template } | null>(null);
  const [error, setError] = useState<unknown>(null);
  const items = useMemo(() => {
    const q = filter.trim().toLowerCase();
    return (list.data?.items ?? []).filter((t) => q === '' || t.id.toLowerCase().includes(q) || t.name.toLowerCase().includes(q) || (t.device_type ?? '').toLowerCase().includes(q));
  }, [list.data, filter]);
  const users = items.filter((t) => t.source === 'user');
  const builtins = items.filter((t) => t.source === 'builtin');

  const importFile = async () => {
    try {
      const bundle = await pickJSONFile();
      const r = await api.importTemplates(bundle, 'rename');
      list.reload();
      setError(r.imported.length === 0 ? new Error('가져온 사용자 템플릿이 없다(내장은 건너뛴다)') : null);
    } catch (e) {
      setError(e);
    }
  };

  const row = (t: (typeof items)[number]) => (
    <tr key={t.id} data-clickable="true" onClick={() => setOpen({ id: t.id })}>
      <td>{t.name}</td>
      <td className="lg-mono lg-muted">{t.id}</td>
      <td>{t.device_type ?? '—'}</td>
      <td>{t.format}</td>
      <td>{t.header}</td>
      <td className="num">{t.field_count}</td>
      <td className="num">{t.module_id ?? '—'}</td>
    </tr>
  );
  const head = (
    <thead>
      <tr>
        <th>이름</th>
        <th>ID</th>
        <th>장비 유형</th>
        <th>형식</th>
        <th>헤더</th>
        <th className="num">필드</th>
        <th className="num">module_id</th>
      </tr>
    </thead>
  );

  return (
    <Page
      title="템플릿"
      actions={
        <>
          <Button variant="secondary" onClick={() => void importFile()}>
            가져오기
          </Button>
          <Button variant="secondary" onClick={() => void download('/templates/export', 'loggen-templates.json').catch(setError)}>
            사용자 템플릿 내보내기
          </Button>
          <Button onClick={() => setOpen({ id: null, t: newTemplate() })}>새 템플릿</Button>
        </>
      }
      toolbar={
        <>
          <input className="ds-input" placeholder="이름·ID·장비 유형으로 찾기" value={filter} onChange={(e) => setFilter(e.target.value)} style={{ width: 280 }} aria-label="템플릿 찾기" />
          <span className="lg-muted">
            사용자 {users.length} · 내장 {builtins.length}
          </span>
          <HelpTip label="템플릿 도움말">내장 템플릿은 schema/log-schema.json에서 만든다(A8 이후 장비 유형만). 고치려면 열어서 "복제해서 고치기"를 누른다. 사용자 템플릿은 데이터 디렉터리 templates/에 파일로 남는다.</HelpTip>
        </>
      }
      status={(error !== null || list.error !== null) && <><ErrorBanner error={error} onClose={() => setError(null)} /><ErrorBanner error={list.error} /></>}
    >
      <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
        <Card title="사용자 템플릿" meta={`${users.length}개`}>
          {users.length === 0 ? (
            <EmptyState title="아직 없다" detail="새 로그 유형을 만들거나 내장 템플릿을 복제한다." />
          ) : (
            <table className="lg-table">
              {head}
              <tbody>{users.map(row)}</tbody>
            </table>
          )}
        </Card>
        <Card title="내장 템플릿" meta={`${builtins.length}개`}>
          <table className="lg-table">
            {head}
            <tbody>{builtins.map(row)}</tbody>
          </table>
        </Card>
      </div>
      {open !== null && (
        <TemplateFlyout
          id={open.id}
          initial={open.t}
          onClose={() => setOpen(null)}
          onSaved={(id) => {
            list.reload();
            setOpen({ id });
          }}
          onDuplicated={(t) => setOpen({ id: null, t })}
          onDeleted={() => {
            list.reload();
            setOpen(null);
          }}
        />
      )}
    </Page>
  );
}

interface FlyoutProps {
  readonly id: string | null;
  readonly initial?: Template;
  readonly onClose: () => void;
  readonly onSaved: (id: string) => void;
  readonly onDuplicated: (t: Template) => void;
  readonly onDeleted: () => void;
}

function TemplateFlyout({ id, initial, onClose, onSaved, onDuplicated, onDeleted }: FlyoutProps) {
  const { catalog } = useApp();
  const [t, setT] = useState<Template | null>(initial ?? null);
  const [sel, setSel] = useState(0);
  const [error, setError] = useState<unknown>(null);
  const [preview, setPreview] = useState<PreviewResult | null>(null);
  const [seed, setSeed] = useState<number | null>(null);
  const readOnly = id !== null && id.startsWith('builtin:');

  useEffect(() => {
    if (id === null) return;
    let alive = true;
    api.template(id).then((x) => alive && setT(x), (e: unknown) => alive && setError(e));
    return () => {
      alive = false;
    };
  }, [id]);

  const runPreview = async (s: number | null) => {
    if (t === null) return;
    try {
      const r = await api.preview(t, s, 10);
      setPreview(r);
      setSeed(r.seed);
      setError(null);
    } catch (e) {
      setError(e);
    }
  };
  // 처음 열었을 때 한 번 표본을 만든다.
  useEffect(() => {
    if (t !== null && preview === null) void runPreview(null);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [t]);

  if (t === null) {
    return (
      <Flyout title={id ?? '템플릿'} onClose={onClose}>
        <ErrorBanner error={error} />
        <EmptyState title="불러오는 중" />
      </Flyout>
    );
  }

  const update = (patch: Partial<Template>) => setT({ ...t, ...patch });
  const setField = (i: number, f: TemplateField) => update({ fields: t.fields.map((x, k) => (k === i ? f : x)) });
  const field = t.fields[sel];

  const save = async () => {
    try {
      const out = id === null ? await api.createTemplate(t) : await api.replaceTemplate(id, t);
      setError(null);
      onSaved(out.id);
    } catch (e) {
      setError(e);
    }
  };
  const duplicate = () => {
    const base = t.id.replace(/^builtin:/, '').toLowerCase().replace(/[^a-z0-9_-]/g, '-').replace(/^-+/, '').slice(0, 50) || 'copy';
    onDuplicated({ ...t, id: `user:${base}-copy`, name: `${t.name} (복제)`, based_on: t.id, updated_at: undefined });
  };
  const remove = async () => {
    if (id === null || !window.confirm(`템플릿 ${id}를 지운다. 이 템플릿을 쓰는 시나리오는 점검에서 실패한다.`)) return;
    try {
      await api.deleteTemplate(id);
      onDeleted();
    } catch (e) {
      setError(e);
    }
  };

  return (
    <Flyout
      title={readOnly ? `${t.name} (내장, 읽기 전용)` : id === null ? '새 템플릿' : t.name}
      onClose={onClose}
      footer={
        readOnly ? (
          <Button onClick={duplicate}>복제해서 고치기</Button>
        ) : (
          <>
            {id !== null && (
              <Button variant="danger" onClick={() => void remove()}>
                지우기
              </Button>
            )}
            <Button variant="secondary" onClick={() => void runPreview(seed)}>
              미리보기
            </Button>
            <Button onClick={() => void save()}>저장</Button>
          </>
        )
      }
    >
      <ErrorBanner error={error} onClose={() => setError(null)} />
      <fieldset disabled={readOnly} style={{ border: 0, padding: 0, margin: 0 }}>
        <div className="lg-form lg-form--wide">
          <Field label="ID" hint="user:로 시작한다. 파일 이름이 되므로 영소문자·숫자·_-만.">
            <TextInput value={t.id} mono onChange={(v) => update({ id: v })} />
          </Field>
          <Field label="이름">
            <TextInput value={t.name} onChange={(v) => update({ name: v })} />
          </Field>
          <Field label="장비 유형">
            <Select value={t.device_type ?? ''} options={[{ value: '', label: '없음' }, ...catalog.device_types.map((d) => ({ value: d.name, label: d.name }))]} onChange={(v) => update({ device_type: v === '' ? null : v })} />
          </Field>
          <Field label="module_id" hint="흉내 내는 모듈 코드. 저장 건수 대조에서 모듈별로 맞출 때 쓴다. 새 유형이면 비운다.">
            <NumberInput value={t.module_id ?? null} min={0} onChange={(v) => update({ module_id: v })} />
          </Field>
          <Field label="형식">
            <Select<FormatKind>
              value={t.format.kind}
              options={catalog.formats.map((f) => ({ value: f, label: { csv: 'CSV', leef: 'LEEF', kv: 'key=value', json: 'JSON' }[f] }))}
              onChange={(v) => update({ format: { ...t.format, kind: v, delimiter: undefined } })}
            />
          </Field>
          {t.format.kind !== 'json' && (
            <Field label="구분자" hint="한 글자 또는 \t. 비우면 형식 기본(CSV ,  LEEF Tab  kv 공백). 영숫자는 쓸 수 없다.">
              <TextInput value={t.format.delimiter ?? ''} mono onChange={(v) => update({ format: { ...t.format, delimiter: v === '' ? undefined : v } })} />
            </Field>
          )}
          {(t.format.kind === 'csv' || t.format.kind === 'kv') && (
            <Field label="따옴표" hint="값에 구분자가 있으면 이 글자로 감싼다. 비우면 그런 글자를 _로 바꾼다.">
              <TextInput value={t.format.quote ?? ''} mono onChange={(v) => update({ format: { ...t.format, quote: v } })} />
            </Field>
          )}
          {t.format.kind === 'leef' && (
            <>
              <Field label="LEEF vendor">
                <TextInput value={t.format.leef?.vendor ?? ''} onChange={(v) => update({ format: { ...t.format, leef: { ...(t.format.leef ?? {}), vendor: v } } })} />
              </Field>
              <Field label="LEEF product">
                <TextInput value={t.format.leef?.product ?? ''} onChange={(v) => update({ format: { ...t.format, leef: { ...(t.format.leef ?? {}), product: v } } })} />
              </Field>
              <Field label="LEEF event_id">
                <TextInput value={t.format.leef?.event_id ?? ''} onChange={(v) => update({ format: { ...t.format, leef: { ...(t.format.leef ?? {}), event_id: v } } })} />
              </Field>
            </>
          )}
          <Field label="Syslog 헤더">
            <Select<HeaderKind>
              value={(t.header?.kind ?? 'none') as HeaderKind}
              options={[
                { value: 'none', label: '없음' },
                { value: 'rfc5424', label: 'RFC 5424' },
                { value: 'rfc3164', label: 'RFC 3164' },
              ]}
              onChange={(v) => update({ header: { ...(t.header ?? {}), kind: v } })}
            />
          </Field>
          {t.header != null && t.header.kind !== 'none' && (
            <>
              <Field label="APP-NAME/TAG">
                <TextInput value={t.header.app_name ?? ''} onChange={(v) => update({ header: { ...t.header!, app_name: v } })} />
              </Field>
              <Field label="HOSTNAME 필드" hint="이 필드 값을 HOSTNAME으로 쓴다(장비 이름과 맞추려고). 비우면 고정 HOSTNAME.">
                <Select value={t.header.hostname_field ?? ''} options={[{ value: '', label: '고정값 쓰기' }, ...t.fields.map((f) => ({ value: f.name, label: f.name }))]} onChange={(v) => update({ header: { ...t.header!, hostname_field: v === '' ? null : v } })} />
              </Field>
              {t.header.kind === 'rfc5424' && (
                <Field label="MSGID">
                  <TextInput value={t.header.msgid ?? ''} onChange={(v) => update({ header: { ...t.header!, msgid: v } })} />
                </Field>
              )}
            </>
          )}
        </div>
      </fieldset>

      <div className="lg-split" style={{ gridTemplateColumns: 'minmax(0, 1.1fr) minmax(0, 1fr)' }}>
        <Card
          title="필드"
          meta={`${t.fields.length}개`}
          actions={
            !readOnly && (
              <Button
                variant="secondary"
                onClick={() => {
                  update({ fields: [...t.fields, { name: `field${t.fields.length + 1}`, generator: defaultGenerator('fixed') }] });
                  setSel(t.fields.length);
                }}
              >
                필드 추가
              </Button>
            )
          }
        >
          <div style={{ maxHeight: 420, overflow: 'auto' }}>
            <table className="lg-table">
              <thead>
                <tr>
                  <th>#</th>
                  <th>이름</th>
                  <th>생성기</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {t.fields.map((f, i) => (
                  <tr key={i} data-clickable="true" onClick={() => setSel(i)} style={i === sel ? { background: 'var(--accent-soft)' } : undefined}>
                    <td className="lg-muted">{i + 1}</td>
                    <td>{f.name}</td>
                    <td className="lg-muted" title={summarize(f.generator)}>
                      <span className="lg-chip">{f.generator.kind}</span> {summarize(f.generator)}
                    </td>
                    <td>
                      {!readOnly && (
                        <span className="lg-row" style={{ flexWrap: 'nowrap' }}>
                          <button type="button" className="lg-iconbtn" aria-label="위로" disabled={i === 0} onClick={(e) => { e.stopPropagation(); const next = [...t.fields]; [next[i - 1], next[i]] = [next[i]!, next[i - 1]!]; update({ fields: next }); setSel(i - 1); }}>
                            ↑
                          </button>
                          <button type="button" className="lg-iconbtn" aria-label="빼기" disabled={t.fields.length <= 1} onClick={(e) => { e.stopPropagation(); update({ fields: t.fields.filter((_, k) => k !== i) }); setSel(Math.max(0, Math.min(sel, t.fields.length - 2))); }}>
                            ✕
                          </button>
                        </span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </Card>
        <Card title={field === undefined ? '필드' : `필드 ${sel + 1}: ${field.name}`}>
          {field === undefined ? (
            <EmptyState title="필드를 고른다" />
          ) : (
            <fieldset disabled={readOnly} style={{ border: 0, padding: 0, margin: 0, display: 'flex', flexDirection: 'column', gap: 8 }}>
              <div className="lg-form">
                <Field label="이름">
                  <TextInput value={field.name} mono onChange={(v) => setField(sel, { ...field, name: v })} />
                </Field>
                {t.format.kind === 'json' && (
                  <Field label="JSON 값">
                    <Select<'string' | 'number' | 'boolean'>
                      value={(field.value_type ?? 'string') as 'string'}
                      options={[
                        { value: 'string', label: '문자열' },
                        { value: 'number', label: '숫자' },
                        { value: 'boolean', label: '참/거짓' },
                      ]}
                      onChange={(v) => setField(sel, { ...field, value_type: v })}
                    />
                  </Field>
                )}
              </div>
              <GeneratorEditor value={field.generator} catalog={catalog} fieldNames={t.fields.slice(0, sel).map((f) => f.name)} readOnly={readOnly} onChange={(g) => setField(sel, { ...field, generator: g })} />
            </fieldset>
          )}
        </Card>
      </div>

      <Card
        title="미리보기"
        meta={preview === null ? undefined : `평균 ${Math.round(preview.avg_bytes ?? 0)}바이트`}
        hint="서버의 실제 생성 경로(같은 컴파일 계획)로 만든 표본이다. 같은 seed면 같은 줄이 나온다(이벤트 시각은 지금)."
        actions={
          <span className="lg-row">
            <span className="lg-muted">seed</span>
            <NumberInput value={seed} min={0} onChange={setSeed} width={150} ariaLabel="seed" />
            <Button variant="secondary" onClick={() => void runPreview(seed)}>
              같은 seed로
            </Button>
            <Button variant="secondary" onClick={() => void runPreview(null)}>
              새 seed로
            </Button>
          </span>
        }
      >
        {preview === null ? <EmptyState title="표본 없음" /> : <pre className="lg-lines">{preview.lines.join('\n')}</pre>}
      </Card>
    </Flyout>
  );
}
