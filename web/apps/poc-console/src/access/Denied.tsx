/**
 * 권한 없음 화면(access-forwarding.md §3 "권한 없음"). 메뉴에는 처음부터 없지만 주소로 열면 이것이 보인다.
 * 숨김·안내는 편의이고 막는 것은 server다(403) — 그래서 server가 403을 주어도 같은 화면이다.
 */
import { ApiError, type AccountKind } from '@web/api-client';
import { Icon } from '@web/design-system';
import { KIND_LABELS } from './model.ts';

export function isForbidden(error: unknown): boolean {
  return error instanceof ApiError && error.status === 403;
}

export function Denied({ what, need, kind }: { readonly what: string; readonly need: string; readonly kind: AccountKind | null }) {
  return (
    <section className="acc-denied" role="status" aria-label="권한 없음">
      <Icon name="shield" />
      <h2>이 화면을 볼 권한이 없다</h2>
      <p>
        {what}: {need}만 한다.
        {kind !== null && <> 지금 계정: {KIND_LABELS[kind]}.</>}
      </p>
      <p className="ds-text-muted">내 비밀번호는 오른쪽 위 내 계정 메뉴에서 바꾼다.</p>
    </section>
  );
}
