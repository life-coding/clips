/**
 * 진입점. 토큰 CSS와 조각 CSS(J8)를 한 번 불러오고 앱을 붙인다.
 */
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import '@web/design-system/tokens.css';
import '@web/design-system/components.css';
import { App } from './App.tsx';

const root = document.getElementById('root');
if (root === null) {
  // 조용히 넘기지 않는다. index.html이 깨진 것이다.
  throw new Error('#root 요소가 없다. index.html을 확인한다.');
}

createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
