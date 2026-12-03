/**
 * shell이 화면 선호(테마, 좌측 메뉴 접힘)를 기억하는 저장소.
 *
 * 막힌 브라우저나 메서드 없는 전역(`localStorage`가 있어도 쓸 수 없는 Node 25 등)에서는 `null`이다 —
 * 그때는 기억 없이 기본값으로 동작한다. 선호를 잃는 것이 화면이 죽는 것보다 낫다.
 */
export function preferenceStorage(): Storage | null {
  try {
    const candidate = globalThis.localStorage;
    return typeof candidate?.getItem === 'function' ? candidate : null;
  } catch {
    return null;
  }
}
