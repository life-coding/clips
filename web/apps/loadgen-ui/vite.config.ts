/**
 * 부하 생성 도구 화면의 개발 서버 설정.
 *
 * 화면은 loggen serve가 바이너리에 넣어 같은 출처에서 내준다(go:embed). 개발 중에는 vite가
 * `/api`를 실행 중인 `loggen serve`로 넘긴다(`VITE_PROXY_TARGET`, 기본 http://127.0.0.1:8090).
 * 자산 경로는 상대(`./`)로 둔다 — 어느 주소에서 내주든 그대로 동작하게.
 */
import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

const DEFAULT_PROXY_TARGET = 'http://127.0.0.1:8090';

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_');
  const target = env['VITE_PROXY_TARGET'] ?? DEFAULT_PROXY_TARGET;
  return {
    base: './',
    plugins: [react()],
    server: {
      port: 5177,
      proxy: { '/api': { target, changeOrigin: true, secure: false } },
    },
    build: {
      outDir: 'dist',
      // 바이너리에 넣는 파일이다. 소스맵은 크기만 키운다.
      sourcemap: false,
      chunkSizeWarningLimit: 800,
    },
  };
});
