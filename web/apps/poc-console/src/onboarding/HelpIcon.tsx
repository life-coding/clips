/**
 * 도움말 아이콘(ⓘ). **임시**다 — 공용 HelpTip은 J6이 design-system에 만든다. 들어오면 이 컴포넌트만 바꾼다.
 *
 * 지금은 hover에 `title`, 키보드·스크린 리더에는 `aria-label`로 같은 문장을 준다(focus로도 닿게 버튼으로 둔다).
 */
import { HELP, type HelpKey } from './help.ts';

export function HelpIcon({ topic }: { readonly topic: HelpKey }) {
  const text = HELP[topic];
  return (
    <button type="button" className="ob-help" title={text} aria-label={`도움말: ${text}`}>
      ⓘ
    </button>
  );
}
