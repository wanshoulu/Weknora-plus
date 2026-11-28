/**
 * 质检与增强抽屉（质检 → 增强提议 → 审核决策）
 *
 * 受控组件：不复制 document，直接读取页面内存真源；落盘仍由页面统一保存。
 * 三个页签：质检、增强提议、审核决策（应用与复检结果并入审核决策）。
 */
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import {
  Alert, Button, Drawer, Dropdown, Space, Tag, Tooltip,
} from 'antd';
import { AuditOutlined, DownloadOutlined, ReloadOutlined, SaveOutlined, RocketOutlined, RedoOutlined, UndoOutlined } from '@ant-design/icons';
import { message } from '@/utils/antdStatic';
import type { GraphDocument, QualityScanReport, ReviewState } from '@/api/orgGraph';
import {
  fetchQualityIgnores, fetchReviewSession, getReviewState, listReviewSessions,
} from '@/api/orgGraph';
import {
  buildAuditReport, downloadAuditCsv, downloadAuditJson,
  type AuditQualityInput, type AuditQualitySession,
} from './lib/auditExport';
import { QualityPipelinePanel } from './panels/QualityPipelinePanel';
import './reviewWorkbench.css';

export interface ReviewWorkbenchDrawerProps {
  open: boolean;
  asset: string;
  document: GraphDocument | null;
  /** 深链聚焦：只展示该节点的质检问题与增强提议 */
  focusNodeId?: string;
  readOnly?: boolean;
  onClose: () => void;
  onChange: (next: GraphDocument) => void;
  onSave?: () => Promise<void> | void;
  onPublish?: () => void;
  onLocate?: (target: { nodeId: string; sceneIndex: number }) => void;
  /** 全屏模式（审核页深链）：占满视口宽度 */
  fullScreen?: boolean;
  /** 页头附加区（版本选择器/返回按钮等） */
  headerExtra?: ReactNode;
  /** 只读审核的版本号（用于 review-state 与审计导出标注） */
  version?: string;
  /** 生成图谱后已跑过的质检报告（打开即展示，避免重复扫描） */
  initialScan?: QualityScanReport | null;
  /** 版本只读视图：把该版本回滚为草稿（覆盖草稿），之后可对草稿做质检与增强 */
  onRollbackToDraft?: () => Promise<void> | void;
}

export function ReviewWorkbenchDrawer({
  open, asset, document, focusNodeId, readOnly,
  onClose, onChange, onSave, onPublish, onLocate, fullScreen, headerExtra, version, initialScan, onRollbackToDraft,
}: ReviewWorkbenchDrawerProps) {
  const [reviewState, setReviewState] = useState<ReviewState | null>(null);
  const [stateLoading, setStateLoading] = useState(false);
  const [, setStateError] = useState<string | undefined>(undefined);
  const [refreshToken, setRefreshToken] = useState(0);
  const [rollingBack, setRollingBack] = useState(false);

  /** 审核操作撤销/重做栈（仅本地文档快照，发布后清空语义由页面负责） */
  const [undoStack, setUndoStack] = useState<Array<{ doc: GraphDocument; label: string }>>([]);
  const [redoStack, setRedoStack] = useState<Array<{ doc: GraphDocument; label: string }>>([]);

  useEffect(() => {
    if (!open) return;
    setUndoStack([]);
    setRedoStack([]);
  }, [open, asset]);

  useEffect(() => {
    if (!open || !asset) return;
    let cancelled = false;
    setStateLoading(true);
    setStateError(undefined);
    getReviewState(asset, document, { scope: readOnly ? 'version' : 'draft', version })
      .then((state) => { if (!cancelled) setReviewState(state); })
      .catch((error) => { if (!cancelled) setStateError(error instanceof Error ? error.message : '质检状态加载失败'); })
      .finally(() => { if (!cancelled) setStateLoading(false); });
    return () => { cancelled = true; };
    // document 引用变化不自动重拉（避免每次编辑都传整图）；由刷新按钮/结算/增强后触发
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, asset, refreshToken, readOnly, version]);

  /** 记录一次可撤销的审核变更（仅保留最近 20 步） */
  const remember = useCallback((snapshot: GraphDocument, label: string) => {
    setUndoStack((prev) => [...prev.slice(-19), { doc: snapshot, label }]);
    setRedoStack([]);
  }, []);

  const handleUndo = useCallback(() => {
    if (!undoStack.length || !document) return;
    const entry = undoStack[undoStack.length - 1];
    setUndoStack(undoStack.slice(0, -1));
    setRedoStack((prev) => [...prev.slice(-19), { doc: document, label: entry.label }]);
    onChange(entry.doc);
    message.info(`已撤销：${entry.label}`);
  }, [undoStack, document, onChange]);

  const handleRedo = useCallback(() => {
    if (!redoStack.length || !document) return;
    const entry = redoStack[redoStack.length - 1];
    setRedoStack(redoStack.slice(0, -1));
    setUndoStack((prev) => [...prev.slice(-19), { doc: document, label: entry.label }]);
    onChange(entry.doc);
    message.info(`已重做：${entry.label}`);
  }, [redoStack, document, onChange]);

  /** 流水线应用结果 → 先入撤销栈再更新文档 */
  const handleReviewChange = useCallback((next: GraphDocument) => {
    if (document) remember(document, '审核变更');
    onChange(next);
  }, [document, onChange, remember]);

  // 审核工作台快捷键：Ctrl+Z / Ctrl+Y 撤销重做。
  // 捕获阶段拦截，避免与画布窗口级快捷键重复触发；输入框内不拦截。
  useEffect(() => {
    if (!open) return;
    const handler = (event: KeyboardEvent) => {
      const target = event.target as HTMLElement | null;
      const tag = (target && target.tagName ? target.tagName : '').toLowerCase();
      if (tag === 'input' || tag === 'textarea' || tag === 'select' || (target && target.isContentEditable)) return;
      const ctrl = event.ctrlKey || event.metaKey;
      const key = event.key.toLowerCase();
      if (ctrl && key === 'z' && !event.shiftKey) {
        if (!undoStack.length) return; // 栈空时交给画布撤销
        event.preventDefault();
        event.stopPropagation();
        handleUndo();
        return;
      }
      if (ctrl && (key === 'y' || (key === 'z' && event.shiftKey))) {
        if (!redoStack.length) return;
        event.preventDefault();
        event.stopPropagation();
        handleRedo();
      }
    };
    window.addEventListener('keydown', handler, true);
    return () => window.removeEventListener('keydown', handler, true);
  }, [open, handleUndo, handleRedo, undoStack.length, redoStack.length]);

  const handleExport = useCallback(async (format: 'json' | 'csv') => {
    // N06：并入质量流水线审计（豁免审计 + 最近一次审核会话决策）
    // 版本只读视图不导出质量数据：质检与增强只针对草稿，版本审计只包含版本快照与操作记录
    let quality: AuditQualityInput | undefined;
    if (!readOnly) {
      try {
        const [ignores, sessions] = await Promise.all([fetchQualityIgnores(asset), listReviewSessions(asset)]);
        const latestSession = sessions.reviews.length
          ? await fetchReviewSession(asset, sessions.reviews[0].reviewId) as unknown as AuditQualitySession
          : null;
        quality = { ignores: ignores.store, sessions: sessions.reviews, latestSession };
      } catch (error) {
        // 质量流水线数据读取失败不阻断审核记录导出
        quality = undefined;
      }
    }
    const report = buildAuditReport({
      asset,
      scope: readOnly ? 'version' : 'draft',
      version: version || reviewState?.version || null,
      reviewState,
      quality,
    });
    if (format === 'json') downloadAuditJson(report);
    else downloadAuditCsv(report);
    message.success(
      `已导出审核记录（${report.reviewLog.length} 条操作 / ${report.summary.qualityIgnoreAuditCount} 条豁免审计）`,
    );
  }, [asset, reviewState, readOnly, version]);

  return (
    <Drawer
      title={(
        <Space size={8} wrap>
          <AuditOutlined />
          <span>质检与增强</span>
          <Tag color="blue">质检 · 增强提议 · 审核决策</Tag>
        </Space>
      )}
      placement="right"
      width={fullScreen ? '100vw' : '85vw'}
      open={open}
      onClose={onClose}
      styles={{ body: { display: 'flex', flexDirection: 'column', height: '100%', minHeight: 0, padding: '10px 14px', overflow: 'hidden' } }}
      extra={(
        <Space size={6}>
          <Tooltip title="撤销审核操作 Ctrl+Z">
            <Button size="small" icon={<UndoOutlined />} disabled={!undoStack.length} onClick={handleUndo} />
          </Tooltip>
          <Tooltip title="重做 Ctrl+Y">
            <Button size="small" icon={<RedoOutlined />} disabled={!redoStack.length} onClick={handleRedo} />
          </Tooltip>
          <Dropdown
            menu={{
              items: [
                { key: 'json', label: '导出 JSON', onClick: () => handleExport('json') },
                { key: 'csv', label: '导出 CSV', onClick: () => handleExport('csv') },
              ],
            }}
          >
            <Button size="small" icon={<DownloadOutlined />} disabled={!reviewState}>导出审计</Button>
          </Dropdown>
          <Button size="small" icon={<ReloadOutlined />} loading={stateLoading} onClick={() => setRefreshToken((token) => token + 1)}>
            刷新
          </Button>
          {onSave && <Button size="small" icon={<SaveOutlined />} onClick={() => { void onSave(); }}>保存草稿</Button>}
          {onPublish && <Button size="small" type="primary" icon={<RocketOutlined />} onClick={onPublish}>去发布</Button>}
        </Space>
      )}
    >
      {headerExtra}
      {readOnly ? (
        <Alert
          type="info"
          showIcon
          message="版本只读：质检与增强只针对草稿"
          description="已发布版本是不可变快照，不参与质检与增强。如需处理该版本，请先回滚为草稿（覆盖当前草稿），再对草稿做质检与增强。"
          action={onRollbackToDraft ? (
            <Button
              type="primary"
              size="small"
              loading={rollingBack}
              onClick={async () => {
                setRollingBack(true);
                try { await onRollbackToDraft(); } finally { setRollingBack(false); }
              }}
            >
              回滚为草稿
            </Button>
          ) : undefined}
        />
      ) : (
        <QualityPipelinePanel
          asset={asset}
          document={document}
          readOnly={readOnly}
          focusNodeId={focusNodeId}
          onLocate={onLocate}
          onChange={handleReviewChange}
          initialScan={initialScan}
        />
      )}
    </Drawer>
  );
}
