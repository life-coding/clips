/**
 * 개발 서버 설정.
 *
 * **목 ↔ 실제 전환 지점이 여기 한 곳이다** (J1 "목 서버 우선"): `VITE_PROXY_TARGET`만 바꾸면
 * 같은 번들이 목 서버와 실제 clips-server 둘 다에 붙는다. 코드는 고치지 않는다.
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
      port: 5173,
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
