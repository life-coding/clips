/**
 * 화면에 뿌릴 값을 안전하게 만든다.
 *
 * **로그 내용은 적대적 입력이다** (docs/coding-rules.md §3.2 "웹 출력"). 보안 장비 로그의
 * URL·사용자명·공격명·파일명은 공격자가 넣은 문자열일 수 있다. React의 기본 이스케이프가
 * HTML 주입은 막지만, 그것만으로 부족한 두 가지를 여기서 처리한다:
 *
 * 1. **제어문자와 ANSI 이스케이프.** 표에 그대로 넣으면 줄이 깨지거나 터미널로 복사할 때
 *    이스케이프가 해석된다. 눈에 보이는 기호로 바꾼다.
 * 2. **스킴.** 로그에 있는 URL을 링크로 만들면 `javascript:`가 들어올 수 있다.
 *    허용 목록(`http`, `https`)을 통과한 것만 링크가 된다.
 *
 * `dangerouslySetInnerHTML`은 이 저장소에서 쓰지 않는다.
 */

/** 한 칸에 넣을 문자열 길이 상한. 긴 값이 표를 무너뜨리는 것을 막는다. */
export const MAX_CELL_LENGTH = 2048;

/** 제어문자를 보여줄 때 쓰는 기호. 실제 문자를 지웠다는 사실이 드러나야 한다. */
const CONTROL_PLACEHOLDER = '\u2420';

/**
 * C0·C1 제어문자와 ANSI 이스케이프 시퀀스. 탭·줄바꿈도 표 안에서는 제어문자로 다룬다
 * (한 칸 안에서 줄을 바꾸면 행이 어긋난다).
 */
// 제어문자를 찾는 것이 이 정규식의 목적이다. 소스에는 이스케이프 표기로만 적는다.
// eslint-disable-next-line no-control-regex
const CONTROL_CHARS = /[\u0000-\u001f\u007f-\u009f]/g;
/**
 * 있나 없나만 본다. `g` 정규식을 `.test()`에 쓰면 `lastIndex`가 남아 다음 검사가 중간부터 시작해 제어문자를 놓친다 —
 * 그래서 바꾸기(`replace`)용과 따로 둔다.
 */
// eslint-disable-next-line no-control-regex
const HAS_CONTROL_CHAR = /[\u0000-\u001f\u007f-\u009f]/;

/**
 * 값을 표의 한 칸에 넣을 문자열로 바꾼다.
 *
 * `null`·`undefined`는 호출자가 "데이터 없음"으로 구분해야 하므로 여기서 빈 문자열로 바꾸지
 * 않고 `null`을 그대로 돌려준다.
 */
export function sanitizeCell(value: unknown): string | null {
  if (value === null || value === undefined) return null;
  const text =
    typeof value === 'object' ? JSON.stringify(value) ?? '' : String(value);
  const stripped = text.replace(CONTROL_CHARS, CONTROL_PLACEHOLDER);
  return stripped.length > MAX_CELL_LENGTH
    ? `${stripped.slice(0, MAX_CELL_LENGTH)}…(${stripped.length}자)`
    : stripped;
}

/** 링크로 만들어도 되는 스킴. 이 목록 밖은 링크가 되지 않는다. */
const ALLOWED_SCHEMES = new Set(['http:', 'https:']);

/**
 * 로그 값에서 안전한 링크 주소를 얻는다.
 *
 * @returns 허용 스킴의 절대 주소. 그 밖(상대 경로, `javascript:`, `data:`, 깨진 값)은 `null`.
 *          `null`이면 호출자는 링크를 만들지 말고 글자로만 보여준다.
 */
export function safeHttpUrl(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  // 제어문자가 섞인 주소는 쓰지 않는다. URL 파서가 일부를 무시할 수 있다.
  if (HAS_CONTROL_CHAR.test(value)) return null;
  let parsed: URL;
  try {
    parsed = new URL(value);
  } catch {
    return null;
  }
  return ALLOWED_SCHEMES.has(parsed.protocol) ? parsed.toString() : null;
}
