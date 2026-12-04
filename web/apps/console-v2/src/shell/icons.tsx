/**
 * v2에만 쓰는 아이콘. design-system의 `Icon`과 같은 크기·두께 토큰을 쓴다.
 * 모양은 Lucide(ISC)에서 옮겼다 — 고지는 `web/design-system/src/LICENSE-lucide.txt`.
 * design-system의 세트에 더하지 않은 이유: v1에 쓰이지 않는 것을 공용 패키지에 넣지 않는다(J7 범위).
 */
export function LayersIcon() {
  return (
    <svg
      className="ds-icon ds-icon--md"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      focusable="false"
    >
      <path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z" />
      <path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65" />
      <path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65" />
    </svg>
  );
}
