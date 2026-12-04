/**
 * v2 콘솔 개발 서버 설정 (J7).
 *
 * v1(poc-console, 5173)과 나란히 띄워 비교하려고 포트만 다르다(5176). `/api` 프록시와 목 ↔ 실제 전환
 * 방식(`VITE_PROXY_TARGET`)은 v1과 같다 — 같은 API·같은 데이터로 디자인만 비교하기 위해서다.
 */
import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

/** 목 서버 기본 주소. mock-server의 기본 포트와 같아야 한다. */
const DEFAULT_PROXY_TARGET = 'http://127.0.0.1:8787';

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_');
  const target = env['VITE_PROXY_TARGET'] ?? DEFAULT_PROXY_TARGET;

  return {
    plugins: [react()],
    server: {
      port: 5176,
      strictPort: true,
      proxy: {
        // SSE를 프록시하려면 버퍼링을 끄고 그대로 흘려보내야 한다.
        '/api': { target, changeOrigin: true, ws: false },
      },
    },
    build: {
      outDir: 'dist',
      sourcemap: true,
    },
  };
});
