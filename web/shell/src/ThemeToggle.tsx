/**
 * 라이트·다크 토글.
 *
 * 다크 값은 라이트를 뒤집은 것이 아니라 다크 표면에 맞춰 고른 단계다 (tokens.css).
 * 토글이 OS 설정을 **양방향으로** 이긴다 — `data-theme`를 `<html>`에 찍는다.
 */
import { useEffect, useState } from 'react';

type Theme = 'system' | 'light' | 'dark';

const STORAGE_KEY = 'console.theme';

function readStored(): Theme {
  const raw = globalThis.localStorage?.getItem(STORAGE_KEY);
  return raw === 'light' || raw === 'dark' ? raw : 'system';
}

const LABELS: Record<Theme, string> = {
  system: 'OS 설정',
  light: '라이트',
  dark: '다크',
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
    globalThis.localStorage?.setItem(STORAGE_KEY, theme);
  }, [theme]);

  return (
    <button
      type="button"
      className="ds-button ds-button--secondary"
      onClick={() => setTheme(NEXT[theme])}
      title="라이트 → 다크 → OS 설정 순서로 돈다"
    >
      테마: {LABELS[theme]}
    </button>
  );
}
