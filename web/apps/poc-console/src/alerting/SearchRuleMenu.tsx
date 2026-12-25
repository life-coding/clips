/**
 * 검색 결과 막대의 "이 검색으로" 메뉴(SS-R6, AL-G2 "검색 조건에서 바로"). MVP 항목은 "알람 룰 만들기" 하나다(저장 검색은 다음).
 *
 * 누르면 **검색 화면을 떠나지 않고** 그 자리에서 룰 패널(RuleEditor)이 지금 조건(DSL + 범위 + 칩을 하나로 묶은 글)으로 열린다.
 * 범위의 장비 유형은 룰의 장비 유형(`applies_to`)으로도 옮긴다. 기간·정렬은 룰과 상관없어 옮기지 않는다(룰은 조건만 받는다).
 * 만든 뒤에는 막대에 "만들었다 → System › 알람 룰에서 보기"가 남는다.
 */
import { useRef, useState } from 'react';
import type { AlertRule } from '@web/api-client';
import { PATHS } from '@web/shell';
import { MenuList, PopoverButton } from '@web/design-system';
import { useAuth } from '../access/AuthGate.tsx';
import { has } from '../access/model.ts';
import { confirmDiscard } from '../pages/ListPanel.tsx';
import { RuleEditor } from './RuleEditor.tsx';
import { emptyRuleDraft, kindText } from './model.ts';

export interface SearchRuleMenuProps {
  /** 지금 검색 조건(범위·칩을 묶은 DSL). 빈 글이면 조건 없음. */
  readonly dsl: string;
  /** 범위에서 고른 장비 유형 이름(사전 `device_type`의 label — 예: `NGFW`). */
  readonly deviceTypes: readonly string[];
  /** 메뉴를 쓸 수 없는 이유(예제 질의를 보는 중). */
  readonly disabledReason?: string;
}

/** 글 전체가 괄호 한 쌍에 싸였나(따옴표 안 괄호는 세지 않는다). */
function wrapped(text: string): boolean {
  if (!text.startsWith('(') || !text.endsWith(')')) return false;
  let depth = 0;
  let quote: string | null = null;
  for (let at = 0; at < text.length; at += 1) {
    const ch = text[at] as string;
    if (quote !== null) {
      if (ch === '\\') at += 1;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'") quote = ch;
    else if (ch === '(') depth += 1;
    else if (ch === ')') {
      depth -= 1;
      if (depth === 0 && at < text.length - 1) return false;
    }
  }
  return depth === 0;
}

/** 조건 글로 룰 이름 제안(64자 안). 사람이 바로 고친다. */
function suggestTitle(dsl: string): string {
  let text = dsl.replace(/\s+/g, ' ').trim();
  // 검색이 사용자 조건을 괄호로 감싸 붙인다(combineDsl) — 조건이 그것 하나면 바깥 괄호는 이름에 뜻이 없다.
  if (wrapped(text)) text = text.slice(1, -1).trim();
  return text.length === 0 ? '' : text.length <= 60 ? text : `${text.slice(0, 59)}…`;
}

export function SearchRuleMenu({ dsl, deviceTypes, disabledReason }: SearchRuleMenuProps) {
  const auth = useAuth();
  const canChange = auth === null || has(auth.session, 'change');
  const [open, setOpen] = useState<{ readonly dsl: string; readonly types: readonly string[] } | null>(null);
  const [saved, setSaved] = useState<AlertRule | null>(null);
  const dirty = useRef(false);
  const blocked = disabledReason ?? (dsl.trim().length === 0 ? '조건이 없다 — 모든 로그에 울리는 룰은 만들지 않는다. 조건을 넣고 검색한다' : !canChange ? '알람 룰은 일반 관리자 이상이 만든다' : null);

  const close = (): void => {
    if (!confirmDiscard(dirty.current)) return;
    dirty.current = false;
    setOpen(null);
  };

  return (
    <>
      <PopoverButton label="이 검색으로" icon="bell" panelLabel="이 검색으로" align="end" width={260}>
        {(closeMenu) => (
          <MenuList
            items={[
              {
                key: 'alert-rule',
                label: '알람 룰 만들기',
                icon: 'bell',
                disabled: blocked !== null,
                ariaLabel: blocked === null ? '이 검색 조건으로 알람 룰 만들기' : `알람 룰 만들기 — ${blocked}`,
                onSelect: () => {
                  closeMenu();
                  setSaved(null);
                  setOpen({ dsl, types: deviceTypes });
                },
              },
            ]}
          />
        )}
      </PopoverButton>
      {saved !== null && (
        <span className="als-note" role="status">
          룰을 만들었다({kindText(saved.kind, saved.evaluate_every)}) — <a href={`#${PATHS.alertRules}?rule=${encodeURIComponent(saved.id)}`}>알람 룰에서 보기</a>
        </span>
      )}
      {open !== null && (
        <RuleEditor
          initial={emptyRuleDraft({ dsl: open.dsl, appliesTo: open.types, title: suggestTitle(open.dsl) })}
          origin="검색 조건으로 — 기간은 옮기지 않는다(룰은 지금부터 센다)"
          onDirty={(value) => {
            dirty.current = value;
          }}
          onClose={close}
          onSaved={(rule) => {
            dirty.current = false;
            setOpen(null);
            setSaved(rule);
          }}
        />
      )}
    </>
  );
}
