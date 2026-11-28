import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

// 独立部署开发/预览的代理拓扑（后端是 Java 版 fat jar，默认 PORT=3000）：
//   /api   → 图谱服务（Java 侧 org-graph / graph-builder-tools 等路由）
//   /tools → **不代理**：唯一源就是本目录 public/tools/，dev 由 Vite 从 public/ 静态出、
//            preview 由 dist/tools/ 出，两种模式都天然同源。
//            曾经代理给后端是 Node 版 server.js 托管静态时的遗留；Vite 的 proxy 中间件
//            注册在 servePublicMiddleware **之前**，一旦代理就会把 public/tools/ 整个盖掉，
//            builder 页的 graph-intent-visual.html iframe 直接白屏。
const proxyTarget = process.env.GRAPH_SERVICE_URL || 'http://localhost:3000';

export default defineConfig({
  // 部署在子路径（如 ontomind-nginx /ontomind/）时设置 VITE_BASE=/ontomind/
  // 默认 / 适配 graph-builder-web 直接根路径部署
  base: process.env.VITE_BASE || '/',
  plugins: [react()],
  resolve: {
    alias: {
      '@': '/src',
    },
  },
  server: {
    port: 5273,
    proxy: {
      '/api': { target: proxyTarget, changeOrigin: true },
    },
  },
  preview: {
    port: 5273,
    proxy: {
      '/api': { target: proxyTarget, changeOrigin: true },
    },
  },
});
