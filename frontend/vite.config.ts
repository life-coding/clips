import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      // 개발 중 /api, /health 를 백엔드(8000)로 프록시
      "/api": "http://localhost:8000",
      "/health": "http://localhost:8000",
    },
  },
});
