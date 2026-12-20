/**
 * 라이트·다크 토글.
 *
 * 다크 값은 라이트를 뒤집은 것이 아니라 다크 표면에 맞춰 고른 단계다 (tokens.css).
 * 토글이 OS 설정을 **양방향으로** 이긴다 — `data-theme`를 `<html>`에 찍는다.
 * 저장된 선택이 없으면 다크로 시작한다(J4: 벽 모니터에 켜 두는 화면이라 다크가 기본. J8에서 잠시 라이트 기본으로 바꿨다가
 * 사용자 결정(2026-12-06)으로 되돌렸다). 첫 그림이 번쩍이지 않게 poc-console의 index.html도 `data-theme="dark"`로 시작한다.
 */
import { useEffect, useState } from 'react';
import { Icon, type IconName } from '@web/design-system';
import { preferenceStorage as storage } from './storage.ts';

type Theme = 'system' | 'light' | 'dark';

const STORAGE_KEY = 'console.theme';

/** 저장된 선택이 없을 때 쓰는 값. */
const DEFAULT_THEME: Theme = 'dark';

function readStored(): Theme {
  const raw = storage()?.getItem(STORAGE_KEY);
  return raw === 'light' || raw === 'dark' || raw === 'system' ? raw : DEFAULT_THEME;
}

const LABELS: Record<Theme, string> = {
  system: 'OS 설정',
  light: '라이트',
  dark: '다크',
};

const ICONS: Record<Theme, IconName> = {
  system: 'monitor',
  light: 'sun',
  dark: 'moon',
};

const NEXT: Record<Theme, Theme> = {
  system: 'light',
  light: 'dark',
  dark: 'system',
};

export function ThemeToggle() {
  const [theme, setTheme] = useState<Theme>(readStored);

  useEffect(() => {
    const root = document.documentElement;
    if (theme === 'system') delete root.dataset['theme'];
    else root.dataset['theme'] = theme;
    storage()?.setItem(STORAGE_KEY, theme);
  }, [theme]);

  return (
    <button
      type="button"
      className="shell__iconbutton"
      onClick={() => setTheme(NEXT[theme])}
      aria-label={`테마: ${LABELS[theme]}`}
      title={`테마: ${LABELS[theme]} (누르면 ${LABELS[NEXT[theme]]})`}
    >
      <Icon name={ICONS[theme]} />
    </button>
  );
}
