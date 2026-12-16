/**
 * 全屏审核页（可深链）
 *
 * 路由：/review?asset=<assetId>&scope=draft|version&version=<org-graph-vN>&node=<nodeId>
 *   - 单一「质量流水线」页签：质检 → 增强提议 → 审核 → 应用
 *   - scope=version：加载不可变版本快照，只读审计导出（质检与增强只对草稿；要处理该版本先「回滚为草稿」）
 *   - scope=draft：加载草稿（无草稿时回退 active），可保存草稿
 *
 * 复用 ReviewWorkbenchDrawer 的全屏模式，避免审核内核出现第二套实现。
 */
import { useCallback, useEffect, useMemo, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { Alert, Button, Select, Space, Spin, Tag, Typography } from 'antd';
import { ArrowLeftOutlined } from '@ant-design/icons';
import type { GraphDocument, GraphStatus } from '@/api/orgGraph';
import { getStatus, loadGraph, rollbackVersionToDraft, saveGraph } from '@/api/orgGraph';
import { message } from '@/utils/antdStatic';
import { ReviewWorkbenchDrawer } from './ReviewWorkbenchDrawer';

const { Text } = Typography;

export default function ReviewWorkbenchPage() {
  const [params, setParams] = useSearchParams();
  const navigate = useNavigate();

  const asset = params.get('asset') || '';
  const scope = params.get('scope') === 'version' ? 'version' : 'draft';
  const versionParam = params.get('version') || '';
  const focusNodeId = params.get('node') || undefined;

  const [status, setStatus] = useState<GraphStatus | null>(null);
  const [document, setDocument] = useState<GraphDocument | null>(null);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | undefined>(undefined);

  const load = useCallback(async () => {
    if (!asset) {
      setError('缺少 asset 参数，请从图谱管理页进入质检与增强');
      return;
    }
    setLoading(true);
    setError(undefined);
    try {
      const st = await getStatus(asset);
      setStatus(st);
      if (scope === 'version') {
        const target = versionParam || st.activeVersion || '';
        if (!target) throw new Error('该资产还没有已发布版本');
        setDocument(await loadGraph(asset, target));
      } else {
        // 不传 version：draft 优先 → active 版本兜底
        setDocument(await loadGraph(asset));
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : '加载审核数据失败');
      setDocument(null);
    } finally {
      setLoading(false);
    }
  }, [asset, scope, versionParam]);

  useEffect(() => { void load(); }, [load]);

  const updateParam = useCallback((key: string, value: string | null) => {
    setParams((prev) => {
      const next = new URLSearchParams(prev);
      if (!value) next.delete(key);
      else next.set(key, value);
      return next;
    }, { replace: true });
  }, [setParams]);

  const effectiveVersion = scope === 'version' ? (versionParam || status?.activeVersion || '') : '';

  const handleSave = useCallback(async () => {
    if (!document || !asset) return;
    setSaving(true);
    try {
      const saved = await saveGraph(asset, document, { force: true });
      // 写回落盘后的最终摘要：后端保存可能重建源模型并改写 metadata.sourceDigest，
      // 内存文档不同步会让后续质检/发布带着旧摘要比对，误报 G02 摘要漂移
      if (saved?.sourceDigest && document) {
        document.metadata = {
          ...(document.metadata || {}),
          sourceDigest: saved.sourceDigest,
          ...(saved.updatedAt ? { updated_at: saved.updatedAt } : {}),
        };
      }
      message.success('草稿已保存');
      setStatus(await getStatus(asset));
    } catch (e) {
      message.error(e instanceof Error ? e.message : '保存失败');
    } finally {
      setSaving(false);
    }
  }, [asset, document]);

  /** 版本只读视图：把该版本回滚为草稿（覆盖草稿），随后切到草稿视图做质检与增强 */
  const handleRollbackToDraft = useCallback(async () => {
    if (!asset) return;
    const target = versionParam || status?.activeVersion || '';
    if (!target) {
      message.error('没有可回滚的版本');
      return;
    }
    try {
      const result = await rollbackVersionToDraft(asset, target);
      message.success(`已把 ${target} 回滚为草稿（${result.stats.nodes} 节点 / ${result.stats.edges} 边），可继续质检与增强`);
      setParams((prev) => {
        const next = new URLSearchParams(prev);
        next.set('scope', 'draft');
        next.delete('version');
        return next;
      }, { replace: true });
    } catch (e) {
      message.error(e instanceof Error ? e.message : '回滚为草稿失败');
    }
  }, [asset, versionParam, status, setParams]);

  const headerExtra = useMemo(() => (
    <Space wrap size={8} style={{ marginBottom: 10 }}>
      <Button size="small" icon={<ArrowLeftOutlined />} onClick={() => navigate('/management')}>返回图谱管理</Button>
      <Text strong style={{ fontSize: 13 }}>{asset || '未指定资产'}</Text>
      <Tag color={scope === 'version' ? 'green' : 'blue'}>{scope === 'version' ? '版本只读' : '草稿审核'}</Tag>
      {scope === 'version' && status && (
        <Select
          size="small"
          style={{ width: 260 }}
          value={effectiveVersion || undefined}
          placeholder="选择版本"
          options={status.versions.map((item) => ({
            value: item.version,
            label: `${item.version}${item.name ? ` · ${item.name}` : ''}${item.version === status.activeVersion ? '（active）' : ''}`,
          }))}
          onChange={(value) => updateParam('version', value)}
        />
      )}
      {scope === 'draft' && status?.draft && (
        <Tag>{status.draft.nodes} 节点 / {status.draft.edges} 边</Tag>
      )}
      {scope === 'draft' && !status?.draft && status?.activeVersion && (
        <Tag color="orange">当前无草稿，已回退到 {status.activeVersion}</Tag>
      )}
      {saving && <Tag color="processing">保存中…</Tag>}
    </Space>
  ), [asset, scope, status, effectiveVersion, updateParam, navigate, saving]);

  if (!asset || error) {
    return (
      <div style={{ padding: 24 }}>
        <Alert
          type="error"
          showIcon
          message="审核页加载失败"
          description={error || '缺少 asset 参数'}
          action={<Button size="small" onClick={() => navigate('/management')}>返回图谱管理</Button>}
        />
      </div>
    );
  }

  if (loading && !document) {
    return <div style={{ padding: 64, textAlign: 'center' }}><Spin size="large" /></div>;
  }

  return (
    <div style={{ height: 'calc(100vh - 64px)' }}>
      <ReviewWorkbenchDrawer
        open
        fullScreen
        asset={asset}
        document={document}
        focusNodeId={focusNodeId}
        readOnly={scope === 'version'}
        version={effectiveVersion || undefined}
        headerExtra={headerExtra}
        onRollbackToDraft={scope === 'version' ? handleRollbackToDraft : undefined}
        onClose={() => navigate('/management')}
        onChange={(next) => setDocument(next)}
        onSave={scope === 'draft' ? handleSave : undefined}
        onPublish={scope === 'draft' ? () => navigate(`/builder?asset=${encodeURIComponent(asset)}`) : undefined}
      />
    </div>
  );
}
