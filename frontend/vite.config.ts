/// <reference types="vitest/config" />
import react from '@vitejs/plugin-react';
import { defineConfig, loadEnv } from 'vite';

// The development server (and `vite preview`) proxies /api to Spring Boot, so the browser talks to a
// single origin: the backend needs no CORS rule, and the bearer token is only ever sent to that origin.
// STUDYROOM_API_PROXY_TARGET has no VITE_ prefix on purpose: it's read here, never shipped to the browser.
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '');
  const apiTarget = env.STUDYROOM_API_PROXY_TARGET ?? 'http://localhost:8080';
  const proxy = { '/api': { target: apiTarget } };

  return {
    plugins: [react()],
    server: { port: 5173, strictPort: true, proxy },
    preview: { port: 4173, strictPort: true, proxy },
    test: {
      environment: 'jsdom',
      setupFiles: ['./src/test/setup.ts'],
      include: ['src/**/*.test.{ts,tsx}'],
      restoreMocks: true,
      // The library's time zone is America/Los_Angeles; the tests run the browser in another one, so
      // nothing can pass by accident because the machine happens to share it.
      env: { TZ: 'Asia/Tokyo' },
    },
  };
});
