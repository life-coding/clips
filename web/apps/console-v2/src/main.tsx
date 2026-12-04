/**
 * 진입점. 공용 토큰 → v2 틀 → 세 콘셉트 순서로 CSS를 불러온다(뒤가 앞을 덮는다). 콘셉트 속성을 첫 그림 전에 찍는다.
 */
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import '@web/design-system/tokens.css';
import './shell/v2-shell.css';
import './concepts/glass.css';
import './concepts/hud.css';
import './concepts/neo.css';
import { startConcept } from './concept.ts';
import { App } from './App.tsx';

const root = document.getElementById('root');
if (root === null) {
  throw new Error('#root 요소가 없다. index.html을 확인한다.');
}

startConcept();

createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
