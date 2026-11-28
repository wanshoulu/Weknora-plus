import {
  ApartmentOutlined,
  AuditOutlined,
  ClusterOutlined,
  PropertySafetyOutlined,
  SafetyCertificateOutlined,
} from '@ant-design/icons';
import { App as AntdApp, ConfigProvider, Layout, Menu } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import React from 'react';
import ReactDOM from 'react-dom/client';
import { BrowserRouter, Navigate, Route, Routes, useLocation, useNavigate } from 'react-router-dom';
import AutoBuilderPage from './pages/GraphBuilder/AutoBuilderPage';
import GraphBuilder from './pages/GraphBuilder';
import ReviewWorkbenchPage from './pages/GraphBuilder/review/ReviewWorkbenchPage';
import GraphManagement from './pages/GraphManagement/index';
import VectorQa from './pages/VectorQa/index';
import { AntdStaticBridge } from './utils/antdStatic';
import { createLogger } from './utils/logger';
import './main.css';

const globalLog = createLogger('global');

// 全局兜底：组件外异常/未处理的 Promise 拒绝此前只丢在控制台，排查时无法区分来源
window.addEventListener('error', (event) => {
  globalLog.error('未捕获的前端异常', {
    message: event.message,
    source: event.filename,
    line: event.lineno,
    column: event.colno,
    error: event.error,
  });
});
window.addEventListener('unhandledrejection', (event) => {
  globalLog.error('未处理的 Promise 拒绝', { reason: event.reason });
});

const { Header, Content } = Layout;

const MENU_ITEMS = [
  { key: '/auto-build', icon: <ClusterOutlined />, label: '自动建图' },
  { key: '/builder', icon: <ApartmentOutlined />, label: '辅助建图' },
  { key: '/vector-qa', icon: <SafetyCertificateOutlined />, label: '向量质检' },
  { key: '/management', icon: <AuditOutlined />, label: '图谱管理' },
];

function Shell({ children }: { children: React.ReactNode }) {
  const navigate = useNavigate();
  const location = useLocation();
  const active =
    MENU_ITEMS.find((item) => !('children' in item) && location.pathname.startsWith(item.key))?.key ?? '';
  return (
    <Layout style={{ minHeight: '100vh' }}>
      <Header
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: 24,
          background: '#fff',
          borderBottom: '1px solid #f0f0f0',
          paddingInline: 24,
        }}
      >
        <PropertySafetyOutlined style={{ fontSize: 24, color: '#2878b5' }} />
        <span style={{ fontSize: 16, fontWeight: 600, whiteSpace: 'nowrap' }}>graph-builder 图谱构建工具</span>
        <Menu
          mode="horizontal"
          selectedKeys={active ? [active] : []}
          items={MENU_ITEMS}
          onClick={({ key }) => navigate(key)}
          style={{ flex: 1, minWidth: 0, borderBottom: 'none' }}
        />
      </Header>
      <Content style={{ padding: 0 }}>{children}</Content>
    </Layout>
  );
}

/** 旧路径别名重定向：保留 ?asset=/ ?version= 等 query（Navigate 绝对路径不继承当前 search，需显式透传） */
function LegacyRedirect({ to }: { to: string }) {
  const location = useLocation();
  return <Navigate to={`${to}${location.search}`} replace />;
}

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <ConfigProvider locale={zhCN} theme={{ token: { colorPrimary: '#2878b5' } }}>
      <AntdApp>
        <AntdStaticBridge />
        <BrowserRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
          <Shell>
            <Routes>
              <Route path="/" element={<Navigate to="/auto-build" replace />} />
              <Route path="/auto-build" element={<AutoBuilderPage />} />
              <Route path="/builder" element={<GraphBuilder />} />
              <Route path="/review" element={<ReviewWorkbenchPage />} />
              <Route path="/vector-qa" element={<VectorQa />} />
              <Route path="/management" element={<GraphManagement />} />
              {/* 旧路径别名（原 Knowledge_builder SPA 深链）：跳新路由并保留 query */}
              <Route path="/knowledge/graph/builder" element={<LegacyRedirect to="/builder" />} />
              <Route path="/knowledge/graph/review" element={<LegacyRedirect to="/review" />} />
              <Route path="/knowledge/graph/auto-build" element={<LegacyRedirect to="/auto-build" />} />
              <Route path="*" element={<Navigate to="/auto-build" replace />} />
            </Routes>
          </Shell>
        </BrowserRouter>
      </AntdApp>
    </ConfigProvider>
  </React.StrictMode>,
);
