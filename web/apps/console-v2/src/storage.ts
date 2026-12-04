/**
 * v2가 선호(콘셉트)를 기억하는 저장소. shell의 `storage.ts`와 같은 규칙이다 — 쓸 수 없으면 `null`이고
 * 기억 없이 기본값으로 동작한다. shell 내부 파일이라 가져다 쓰지 않고 같은 몇 줄을 둔다.
 */
export function preferenceStorage(): Storage | null {
  try {
    const candidate = globalThis.localStorage;
    return typeof candidate?.getItem === 'function' ? candidate : null;
  } catch {
    return null;
  }
}
