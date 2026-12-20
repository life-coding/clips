/**
 * 도움말 아이콘. 설명 문구는 `help.ts` 한 곳에 두고, 화면에는 design-system의 `HelpTip`(J6)으로만 연다
 * (docs/ui/log-onboarding.md §3.0). 키가 없는 요소에는 두지 않는다.
 */
import { HelpTip } from '@web/design-system';
import { HELP, HELP_LABELS, type HelpKey } from './help.ts';

export function HelpIcon({ topic }: { readonly topic: HelpKey }) {
  return <HelpTip label={`${HELP_LABELS[topic]} 도움말`}>{HELP[topic]}</HelpTip>;
}
