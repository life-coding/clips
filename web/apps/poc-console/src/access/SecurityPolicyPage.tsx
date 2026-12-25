/**
 * System › Access › 보안 정책 (`/system/access/security`, J34, access-forwarding.md ④). 최상위 관리자만 메뉴에 있다.
 *
 * 네 묶음(비밀번호·잠금·세션·감사 보관) 한 화면 폼 + 바닥 저장 줄. 칸마다 범위·기본값을 옆에 적고, 바꾼 칸은 파란 테두리,
 * 저장 줄에 "바뀐 칸 n · 전 → 후 · 저장하면 감사에 전후"를 보인다. 범위를 벗어나면 저장이 막힌다(막는 것은 server의 400이다).
 * 바꿀 수 없는 값은 회색 고정 값으로 보인다. 잠금 시간 "무기한"은 최상위 관리자 자신도 root 복구로만 풀린다는 점을 바로 알린다(access.md §4.3.2).
 * 감사를 남기지 못하면 server가 `503`으로 저장하지 않는다 — 입력은 그대로 두고 다시 저장한다(AC-N10).
 */
import { useCallback, useEffect, useState } from 'react';
import { formatTimestamp, getSecuritySettings, updateSecuritySettings, type SecuritySettings } from '@web/api-client';
import { Button, Card, Page, ProblemView } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { useAuth } from './AuthGate.tsx';
import { Denied, isForbidden } from './Denied.tsx';
import { POLICY_FIELDS, POLICY_FIXED, has, policyChanges, policyValueOk, policyValueText, type PolicyField } from './model.ts';

const GROUPS: readonly { readonly id: PolicyField['group']; readonly title: string; readonly hint: string }[] = [
  { id: 'password', title: '비밀번호', hint: '새 비밀번호를 정할 때 본다. 바꿔도 지금 비밀번호는 다음 변경 때까지 그대로다.' },
  { id: 'lockout', title: '잠금', hint: '연속 실패에 계정을 잠근다. 최상위 관리자도 잠긴다 — 풀리기를 기다리거나 root 복구 명령을 쓴다.' },
  { id: 'session', title: '세션', hint: '유휴 만료는 화면을 켜 둔 채 쓰지 않은 시간이다. 자동 갱신 요청은 세지 않는다.' },
  { id: 'audit', title: '감사 보관', hint: '설정 변경 기록을 지우기 전까지 둔다. 줄이면 지난 기록이 다음 정리 때 지워진다.' },
];

export function SecurityPolicyPage() {
  const auth = useAuth();
  const allowed = auth === null || has(auth.session, 'account');
  const settings = useRequest(useCallback((signal: AbortSignal) => getSecuritySettings({ signal }), []));
  const { run } = settings;
  const [draft, setDraft] = useState<SecuritySettings | null>(null);
  const [texts, setTexts] = useState<Readonly<Record<string, string>>>({});
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [saved, setSaved] = useState<string | null>(null);

  useEffect(() => {
    if (allowed) void run();
  }, [run, allowed]);
  useEffect(() => {
    if (settings.data !== null) setDraft(settings.data);
  }, [settings.data]);

  if (!allowed || isForbidden(settings.error)) {
    return <Denied what="보안 정책" need="최상위 관리자" kind={auth?.session.user.kind ?? null} />;
  }
  const base = settings.data;
  if (base === null || draft === null) {
    return <Page status={settings.error === null ? undefined : <ProblemView error={settings.error} />}>{settings.error === null && <p className="ds-text-muted">읽는 중…</p>}</Page>;
  }

  const changes = policyChanges(base, draft);
  const bad = POLICY_FIELDS.filter((field) => {
    const text = texts[field.key];
    return text !== undefined && text !== '' && !policyValueOk(field, Number(text));
  }).concat(POLICY_FIELDS.filter((field) => texts[field.key] === '' && field.get(draft) !== null));
  const blocked = bad.length > 0;

  const setValue = (field: PolicyField, raw: string): void => {
    setTexts((current) => ({ ...current, [field.key]: raw }));
    setSaved(null);
    const value = Number(raw);
    if (raw.trim() !== '' && policyValueOk(field, value)) setDraft((current) => (current === null ? current : field.set(current, value)));
  };
  const setNull = (field: PolicyField, on: boolean): void => {
    setSaved(null);
    setTexts((current) => {
      const next = { ...current };
      delete next[field.key];
      return next;
    });
    setDraft((current) => (current === null ? current : field.set(current, on ? null : (field.get(base) ?? field.def))));
  };

  const save = (): void => {
    if (blocked || changes.length === 0 || busy) return;
    setBusy(true);
    setError(null);
    updateSecuritySettings({ password: draft.password, lockout: draft.lockout, session: draft.session, audit: draft.audit }).then(
      () => {
        setBusy(false);
        setTexts({});
        setSaved(`저장했다 — 바뀐 칸 ${changes.length}개, 감사에 전후가 남았다.`);
        void run();
      },
      (cause: unknown) => {
        // 입력은 그대로 둔다 — 다시 저장할 수 있게(AC-N10).
        setBusy(false);
        setError(cause);
      },
    );
  };

  return (
    <Page>
      {saved !== null && (
        <p className="acc-banner acc-banner--good" role="status">
          {saved}
        </p>
      )}
      <div className="acc-policy">
        {GROUPS.map((group) => (
          <Card key={group.id} title={group.title} hint={group.hint}>
            <div className="acc-policy__rows">
              {POLICY_FIELDS.filter((field) => field.group === group.id).map((field) => {
                const value = field.get(draft);
                const changed = value !== field.get(base);
                const text = texts[field.key] ?? (value === null ? '' : String(value));
                const invalid = bad.includes(field);
                return (
                  <div key={field.key} className={['acc-policy__row', changed ? 'acc-policy__row--changed' : '', invalid ? 'acc-policy__row--bad' : ''].join(' ')}>
                    <label htmlFor={`policy-${field.key}`}>{field.label}</label>
                    <span className="lp-actions">
                      <input
                        id={`policy-${field.key}`}
                        className="ds-input"
                        inputMode="numeric"
                        value={value === null && texts[field.key] === undefined ? '' : text}
                        disabled={value === null}
                        aria-invalid={invalid}
                        onChange={(event) => setValue(field, event.target.value)}
                      />
                      {field.nullLabel !== undefined && (
                        <label className="devices-toggle">
                          <input type="checkbox" checked={value === null} onChange={(event) => setNull(field, event.target.checked)} />
                          {field.nullLabel}
                        </label>
                      )}
                    </span>
                    <span className="acc-policy__range">
                      {field.unit} · {field.min.toLocaleString('ko-KR')}~{field.max.toLocaleString('ko-KR')} · 기본 {field.def.toLocaleString('ko-KR')}
                      {invalid && <span className="ds-text-critical"> — 범위 밖</span>}
                    </span>
                  </div>
                );
              })}
              {group.id === 'lockout' && draft.lockout.duration_minutes === null && (
                <p className="acc-banner acc-banner--warn" role="alert">
                  무기한 잠금: 최상위 관리자 자신이 잠기면 root 복구 명령으로만 풀린다. 일부러 잠가 둘 수 있다.
                </p>
              )}
            </div>
            {POLICY_FIXED[group.id].length > 0 && (
              <ul className="acc-policy__fixed" aria-label={`${group.title} 고정 값`}>
                {POLICY_FIXED[group.id].map((item) => (
                  <li key={item}>{item} (고정)</li>
                ))}
              </ul>
            )}
          </Card>
        ))}
      </div>
      <div className="acc-savebar" aria-label="저장 줄">
        <span className="acc-savebar__summary">
          {changes.length === 0
            ? `바뀐 칸 없음${base.updated_at == null ? '' : ` · 마지막 저장 ${formatTimestamp(base.updated_at)}`}`
            : `바뀐 칸 ${changes.length} · ${changes.map((change) => `${change.field.label} ${policyValueText(change.field, change.before)} → ${policyValueText(change.field, change.after)}`).join(' · ')} · 저장하면 감사에 전후가 남는다`}
          {blocked && <span className="ds-text-critical"> · 범위를 벗어난 칸이 있어 저장할 수 없다</span>}
        </span>
        {error !== null && <ProblemView error={error} />}
        <Button
          variant="secondary"
          disabled={changes.length === 0 && Object.keys(texts).length === 0}
          onClick={() => {
            setDraft(base);
            setTexts({});
            setError(null);
          }}
        >
          되돌리기
        </Button>
        <Button disabled={blocked || changes.length === 0 || busy} onClick={save}>
          {busy ? '저장하는 중…' : '저장'}
        </Button>
      </div>
    </Page>
  );
}
