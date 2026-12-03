import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

// Dev server is loopback-only and uses the origin the backend allow-lists (http://localhost:5173, http://127.0.0.1:5173).
export default defineConfig({
  plugins: [react()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
  },
  test: {
    environment: 'node',
    include: ['src/**/*.test.{ts,tsx}'],
  },
});
