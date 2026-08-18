import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// In dev, everything goes through the Nginx edge on :8080, exactly as in production.
const edge = process.env.QUEUEX_EDGE || 'http://localhost:8080';

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: { '/api': edge, '/admin': edge, '/gateway': edge },
  },
});
