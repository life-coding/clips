/**
 * 라이트·다크 토글.
 *
 * 다크 값은 라이트를 뒤집은 것이 아니라 다크 표면에 맞춰 고른 단계다 (tokens.css).
 * 토글이 OS 설정을 **양방향으로** 이긴다 — `data-theme`를 `<html>`에 찍는다.
 * 저장된 선택이 없으면 다크로 시작한다(J4: 벽 모니터에 켜 두는 화면이라 다크가 기본).
 * 첫 그림이 번쩍이지 않게 poc-console의 index.html도 `data-theme="dark"`로 시작한다.
 */
import { useEffect, useState } from 'react';

type Theme = 'system' | 'light' | 'dark';

const STORAGE_KEY = 'console.theme';

/** 저장된 선택이 없을 때 쓰는 값. */
const DEFAULT_THEME: Theme = 'dark';

/**
 * 쓸 수 있는 저장소. 막힌 브라우저나 메서드 없는 전역(`localStorage`가 있어도 쓸 수 없는 Node 25 등)에서는
 * `null`이다 — 테마 기억 없이 기본값으로 동작한다.
 */
function storage(): Storage | null {
  try {
    const candidate = globalThis.localStorage;
    return typeof candidate?.getItem === 'function' ? candidate : null;
  } catch {
    return null;
  }
}

function readStored(): Theme {
  const raw = storage()?.getItem(STORAGE_KEY);
  return raw === 'light' || raw === 'dark' || raw === 'system' ? raw : DEFAULT_THEME;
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
    storage()?.setItem(STORAGE_KEY, theme);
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
