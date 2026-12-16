/**
 * 发布前预览（两个建图入口共用）
 *
 * 发布前的第一道确认：质量评分摘要 + 与当前已发布版本的差异；
 * 确认后再进入发布门禁（ReleaseGateModal）。
 * 自动建图结果区与辅助建图页共用本组件，避免两个入口流程分叉（一个跳过评分预览）。
 */
import { useEffect, useState } from 'react';
import { Button, Modal, Spin, Tag } from 'antd';
import { getStatus, loadGraph, scanQuality, type GraphDocument, type GraphTemplate, type QualityScore } from '@/api/orgGraph';
import { diffGraphDocuments, type GraphDiffResult } from '../lib/graphDiff';

export interface PublishPreviewModalProps {
  open: boolean;
  asset: string;
  document: GraphDocument | null;
  template: GraphTemplate | null;
  publishing?: boolean;
  /** 点击改进建议时跳转质检面板（未提供则仅展示） */
  onOpenQuality?: () => void;
  onCancel: () => void;
  /** 确认预览后继续发布（打开门禁弹窗或直接发布） */
  onConfirm: () => void;
}

const GRADE_COLOR: Record<string, string> = {
  A: '#52c41a', B: '#1677ff', C: '#faad14', D: '#fa8c16', F: '#f5222d',
};
const GRADE_LABEL: Record<string, string> = {
  A: '优秀', B: '良好', C: '合格', D: '待改进', F: '不合格',
};
const MODEL_SOURCE_LABEL: Record<string, string> = {
  request: '发布快照', draft: '草稿源表', staged: '暂存源表', version: '版本快照', derived: '图反推', none: '无',
};

export function PublishPreviewModal({
  open, asset, document, publishing, onOpenQuality, onCancel, onConfirm,
}: PublishPreviewModalProps) {
  const [diff, setDiff] = useState<GraphDiffResult | null>(null);
  const [loading, setLoading] = useState(false);
  // 质量评分：与发布门禁同源，一律由后端 /quality/scan 计算（关闭 LLM，保证确定性）
  const [qualityScore, setQualityScore] = useState<QualityScore | null>(null);
  const [qualityLoading, setQualityLoading] = useState(false);
  const [qualityError, setQualityError] = useState<string | null>(null);
  const [qualityMeta, setQualityMeta] = useState<{ modelSource?: string; sourceDigest?: string } | null>(null);

  useEffect(() => {
    if (!open || !asset || !document) {
      setQualityScore(null);
      return;
    }
    let cancelled = false;
    setQualityLoading(true);
    setQualityError(null);
    scanQuality(asset, { document, llm: false, limit: 1 })
      .then((report) => {
        if (cancelled) return;
        setQualityScore(report.score ?? null);
        setQualityMeta({ modelSource: report.modelSource, sourceDigest: report.sourceDigest });
      })
      .catch((error) => {
        if (cancelled) return;
        setQualityScore(null);
        setQualityError(error instanceof Error ? error.message : '评分加载失败');
      })
      .finally(() => { if (!cancelled) setQualityLoading(false); });
    return () => { cancelled = true; };
  }, [open, asset, document]);

  // 与当前已发布版本对比；无已发布版本时按首次发布展示
  useEffect(() => {
    if (!open || !asset || !document) return;
    let cancelled = false;
    setLoading(true);
    setDiff(null);
    (async () => {
      const status = await getStatus(asset);
      const active = status.activeVersion;
      if (cancelled) return;
      if (!active) return;
      const published = await loadGraph(asset, active);
      if (cancelled) return;
      setDiff(diffGraphDocuments(published, document, `已发布 v${active}`, '当前草稿'));
    })()
      .catch(() => { if (!cancelled) setDiff(null); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [open, asset, document]);

  const grade = qualityScore?.grade || 'F';
  const gradeColor = GRADE_COLOR[grade];

  return (
    <Modal
      open={open}
      title="发布前预览"
      onCancel={onCancel}
      width={620}
      footer={(
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <span style={{ fontSize: 12, color: '#86909c' }}>
            {diff
              ? `变更：+${diff.stats.nodesAdded + diff.stats.edgesAdded} ~${diff.stats.nodesModified + diff.stats.edgesModified} -${diff.stats.nodesRemoved + diff.stats.edgesRemoved}`
              : '首次发布'}
          </span>
          <div style={{ display: 'flex', gap: 8 }}>
            <Button onClick={onCancel}>取消</Button>
            <Button type="primary" loading={publishing} onClick={onConfirm}>确认发布</Button>
          </div>
        </div>
      )}
    >
      {loading ? (
        <div style={{ textAlign: 'center', padding: 32 }}><Spin tip="加载版本对比..." /></div>
      ) : (
        <div>
          {qualityLoading && !qualityScore ? (
            <div style={{ textAlign: 'center', padding: 16, color: '#86909c', fontSize: 12 }}>
              <Spin size="small" /> 正在计算质量评分…
            </div>
          ) : qualityScore ? (
            <div style={{ marginBottom: 16, padding: 12, background: '#fafafa', borderRadius: 8, border: '1px solid #f0f0f0' }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginBottom: 8 }}>
                <div style={{
                  width: 48, height: 48, borderRadius: '50%', display: 'flex', alignItems: 'center', justifyContent: 'center',
                  fontWeight: 700, fontSize: 20,
                  background: `${gradeColor}14`,
                  color: gradeColor,
                  border: `2px solid ${gradeColor}`,
                }}>
                  {qualityScore.overall === null ? '—' : qualityScore.overall}
                </div>
                <div>
                  <div style={{ fontSize: 16, fontWeight: 600 }}>
                    质量等级 <span style={{ color: gradeColor }}>{grade}</span>
                    <span style={{ color: gradeColor, marginLeft: 6 }}>{GRADE_LABEL[grade]}</span>
                    {qualityScore.blocking ? <Tag color="red" style={{ marginLeft: 8 }}>存在阻断项</Tag> : null}
                  </div>
                  <div style={{ fontSize: 12, color: '#86909c' }}>
                    {qualityScore.dimensions.map((d) => `${d.name} ${d.skipped ? '未评估' : d.score}`).join(' · ')}
                  </div>
                  {qualityMeta && qualityMeta.modelSource ? (
                    <div style={{ fontSize: 11, color: '#86909c', marginTop: 2 }}>
                      源表：{MODEL_SOURCE_LABEL[qualityMeta.modelSource] || qualityMeta.modelSource}
                      {qualityMeta.sourceDigest ? ` · ${String(qualityMeta.sourceDigest).slice(0, 8)}` : ''}
                      {qualityScore.skipped.includes('source') ? '（源表层未参与评分）' : ''}
                    </div>
                  ) : null}
                </div>
              </div>
              {qualityScore.advice.length > 0 && (
                <div style={{ fontSize: 12, color: '#86909c' }}>
                  <span style={{ fontWeight: 600 }}>改进建议：</span>
                  {onOpenQuality ? <a style={{ marginLeft: 6, fontSize: 11 }} onClick={onOpenQuality}>查看质检明细</a> : null}
                  {qualityScore.advice.slice(0, 3).map((item, index) => (
                    <div
                      key={index}
                      onClick={() => onOpenQuality?.()}
                      style={{ paddingLeft: 8, marginTop: 2, cursor: onOpenQuality ? 'pointer' : 'default' }}
                    >
                      • {item.label}
                    </div>
                  ))}
                </div>
              )}
            </div>
          ) : (
            <div style={{ marginBottom: 16, padding: 12, background: '#fafafa', borderRadius: 8, border: '1px solid #f0f0f0', fontSize: 12, color: '#86909c' }}>
              {qualityError ? `质量评分暂不可用：${qualityError}` : '暂无可评分内容（空图谱或缺少文档）'}
            </div>
          )}

          {diff ? (
            <div>
              <div style={{ fontSize: 13, fontWeight: 600, marginBottom: 8 }}>
                与已发布版本对比（{diff.baselineLabel} → {diff.targetLabel}）
              </div>
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginBottom: 12 }}>
                <Tag color="green" style={{ margin: 0 }}>新增节点 {diff.stats.nodesAdded}</Tag>
                <Tag color="orange" style={{ margin: 0 }}>修改节点 {diff.stats.nodesModified}</Tag>
                <Tag color="red" style={{ margin: 0 }}>删除节点 {diff.stats.nodesRemoved}</Tag>
                <Tag color="green" style={{ margin: 0 }}>新增边 {diff.stats.edgesAdded}</Tag>
                <Tag color="orange" style={{ margin: 0 }}>修改边 {diff.stats.edgesModified}</Tag>
                <Tag color="red" style={{ margin: 0 }}>删除边 {diff.stats.edgesRemoved}</Tag>
              </div>
              {diff.nodes.length === 0 && diff.edges.length === 0 && (
                <div style={{ textAlign: 'center', color: '#86909c', padding: 16 }}>无变更内容</div>
              )}
              {diff.nodes.filter((n) => n.kind === 'added').length > 0 && (
                <details open style={{ marginBottom: 4 }}>
                  <summary style={{ fontSize: 12, color: '#52c41a', cursor: 'pointer', fontWeight: 600 }}>新增节点（{diff.stats.nodesAdded}）</summary>
                  {diff.nodes.filter((n) => n.kind === 'added').map((n) => (
                    <div key={n.id} style={{ fontSize: 12, color: '#1d2129', padding: '1px 0 1px 12px' }}>🟢 {n.label} <span style={{ color: '#86909c' }}>· {n.type}</span></div>
                  ))}
                </details>
              )}
              {diff.nodes.filter((n) => n.kind === 'removed').length > 0 && (
                <details style={{ marginBottom: 4 }}>
                  <summary style={{ fontSize: 12, color: '#f5222d', cursor: 'pointer', fontWeight: 600 }}>删除节点（{diff.stats.nodesRemoved}）</summary>
                  {diff.nodes.filter((n) => n.kind === 'removed').map((n) => (
                    <div key={n.id} style={{ fontSize: 12, color: '#86909c', padding: '1px 0 1px 12px' }}>🔴 {n.label} <span>· {n.type}</span></div>
                  ))}
                </details>
              )}
            </div>
          ) : (
            <div style={{ textAlign: 'center', color: '#86909c', padding: 16 }}>
              首次发布，无历史版本可对比
            </div>
          )}
        </div>
      )}
    </Modal>
  );
}
