/** 진입점. 토큰 CSS와 배치 CSS를 한 번 불러오고 앱을 붙인다. */
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import '@web/design-system/tokens.css';
import './app.css';
import { App } from './App.tsx';

const root = document.getElementById('root');
if (root === null) {
  throw new Error('#root 요소가 없다. index.html을 확인한다.');
}
createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
