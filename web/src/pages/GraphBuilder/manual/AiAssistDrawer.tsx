import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Drawer, Empty, Space, Spin, Tag, Typography } from 'antd';
import { AuditOutlined, BulbOutlined } from '@ant-design/icons';
import { message } from '@/utils/antdStatic';
import type { GraphDocument, GraphTemplate, AuditResult } from '@/api/orgGraph';
import { streamAuditGraph, scanQuality } from '@/api/orgGraph';
import {
  CATEGORY_LABELS, SEVERITY_LABELS, SOURCE_LABELS,
  qualityFindingToIssue, auditFindingToIssue, type AssistIssue,
} from './issueAdapter';

const { Text } = Typography;

interface Props {
  open: boolean;
  onClose: () => void;
  asset: string;
  template: GraphTemplate;
  currentDocument: GraphDocument;
  /** 保留给调用方：语义审核不再产生可写入的补全建议 */
  onMerged?: (document: GraphDocument) => void;
  onLocateNode?: (id: string) => void;
  /** 选中的意图分组节点 ID（AGGREGATE_INTENT），用于按组作用域 */
  groupNodeId?: string;
  /** 打开后自动执行审核 */
  autoStart?: boolean;
  /** 保留给调用方：材料库取证文本仅供已移除的 Agent 补全使用 */
  fillSourceText?: string;
}

const SEV_PRIORITY: Record<string, number> = { high: 3, medium: 2, low: 1 };

function nodeName(node: { id: string; properties: Record<string, unknown> }): string {
  return String(node.properties.name || node.properties.title || node.id);
}

/** 创建子文档：只包含指定节点及其之间的边 */
function createSubDocument(doc: GraphDocument, nodeIds: Set<string>): GraphDocument {
  const nodes = doc.nodes.filter((n) => nodeIds.has(n.id));
  const edges = doc.edges.filter((e) => nodeIds.has(e.source) && nodeIds.has(e.target));
  return { nodes, edges };
}

/**
 * 按意图分组提取子图：以 AGGREGATE_INTENT 为根，
 * 包含其所有子意图（has_leaf_intent）及子意图关联的要素、答案、对象、动作节点。
 */
function extractGroupSubDocument(doc: GraphDocument, groupNodeId: string): GraphDocument {
  const groupNode = doc.nodes.find((n) => n.id === groupNodeId);
  if (!groupNode) return doc;

  const nodeIds = new Set<string>([groupNodeId]);

  // 1. 找到 has_leaf_intent 边连接的子意图
  doc.edges
    .filter((e) => e.type === 'has_leaf_intent' && (e.source === groupNodeId || e.target === groupNodeId))
    .forEach((e) => {
      const childId = e.source === groupNodeId ? e.target : e.source;
      nodeIds.add(childId);
    });

  // 也通过 parent_intent_id 属性找子意图（兼容无边的情况）
  doc.nodes
    .filter((n) => n.type === 'INTENT' && n.properties.parent_intent_id === groupNodeId)
    .forEach((n) => nodeIds.add(n.id));

  // 2. 找子意图关联的其他节点（要素、答案、对象、动作）
  const childEdges = doc.edges.filter((e) =>
    nodeIds.has(e.source) || nodeIds.has(e.target)
  );
  childEdges.forEach((e) => {
    // 只加入子意图的下游节点，不把其他 AGGREGATE_INTENT 拉进来
    if (nodeIds.has(e.source) && !nodeIds.has(e.target)) {
      const targetNode = doc.nodes.find((n) => n.id === e.target);
      if (targetNode && targetNode.type !== 'AGGREGATE_INTENT') {
        nodeIds.add(e.target);
      }
    } else if (nodeIds.has(e.target) && !nodeIds.has(e.source)) {
      const sourceNode = doc.nodes.find((n) => n.id === e.source);
      if (sourceNode && sourceNode.type !== 'AGGREGATE_INTENT') {
        nodeIds.add(e.source);
      }
    }
  });

  return createSubDocument(doc, nodeIds);
}

/**
 * AI 辅助抽屉 —— 只保留「语义审核」一个页签（台账 #297）。
 *
 * <p>对话建图整体移除后，这里不再创建 builder-agent 会话：
 * Phase 1 走本地确定性质检 {@code scanQuality}，Phase 2 走
 * {@code POST /api/org-graph/audit-stream}，会话 id 这个概念已经不存在。
 */
export function AiAssistDrawer({ open, onClose, asset, currentDocument, onLocateNode, groupNodeId, autoStart }: Props) {
  // ── 按组作用域：选中 AGGREGATE_INTENT 时只处理本组子图 ──
  const groupNode = groupNodeId ? currentDocument.nodes.find((n) => n.id === groupNodeId && n.type === 'AGGREGATE_INTENT') : null;
  const groupName = groupNode ? nodeName(groupNode) : '';
  /** 实际交给 AI 处理的文档：有分组时只含本组子图，否则全量 */
  const scopeDoc = useMemo(() => {
    if (!groupNodeId) return currentDocument;
    return extractGroupSubDocument(currentDocument, groupNodeId);
  }, [currentDocument, groupNodeId]);

  // ── 诊断相关状态 ──
  const [diagnosisIssues, setDiagnosisIssues] = useState<AssistIssue[] | null>(null);
  const [diagnosing, setDiagnosing] = useState(false);
  const [auditing, setAuditing] = useState(false);
  const [auditProgress, setAuditProgress] = useState<{ current: number; total: number; step: string } | null>(null);
  const [auditResult, setAuditResult] = useState<AuditResult | null>(null);
  const [expandedCategory, setExpandedCategory] = useState<string | null>(null);
  const [issueApplied, setIssueApplied] = useState<Set<string>>(new Set());
  const [validationError, setValidationError] = useState('');

  const diagnosisStats = useMemo(() => {
    if (!diagnosisIssues) return null;
    const active = diagnosisIssues.filter((i) => !issueApplied.has(i.id));
    const cats = { format: 0, normative: 0, semantic: 0 };
    let high = 0;
    active.forEach((i) => {
      cats[i.category]++;
      if (i.severity === 'high') high++;
    });
    return { ...cats, total: active.length, high, fixed: issueApplied.size };
  }, [diagnosisIssues, issueApplied]);

  // ── 画布选中联动：诊断问题时定位画布节点（每次诊断只自动定位一次，SSE 批次不重复触发） ──
  const autoLocatedRef = useRef(false);
  useEffect(() => {
    if (!diagnosisIssues || diagnosisIssues.length === 0) return;
    if (autoLocatedRef.current) return;
    const highIssue = diagnosisIssues.find((i) => i.severity === 'high' && i.nodeIds.length > 0);
    if (highIssue && onLocateNode) {
      autoLocatedRef.current = true;
      onLocateNode(highIssue.nodeIds[0]);
    }
  }, [diagnosisIssues]); // eslint-disable-line react-hooks/exhaustive-deps

  // ── 诊断操作：Phase 1 规则秒出 + Phase 2 SSE 流式后端审核 ──
  async function runDiagnosis() {
    setDiagnosing(true);
    setAuditing(false);
    setAuditProgress(null);
    setAuditResult(null);
    setIssueApplied(new Set());
    setValidationError('');
    autoLocatedRef.current = false;

    // Phase 1: 后端确定性质检（与发布门禁同源，关闭 LLM 保证确定性）
    let issues: AssistIssue[] = [];
    try {
      const report = await scanQuality(asset, { document: scopeDoc, llm: false, limit: 1000 });
      const nodeIds = new Set(scopeDoc.nodes.map((node) => node.id));
      const funcIds = new Set(scopeDoc.nodes.map((node) => String(node.properties?.func_id || '')).filter(Boolean));
      const resolveNodeId = (funcId: string) => scopeDoc.nodes.find(
        (node) => String(node.properties?.func_id || '') === funcId,
      )?.id;
      // 按当前分组作用域过滤（源表行级问题用 func_id 归属判断）
      issues = (report.findings || [])
        .filter((finding) => {
          const target = finding.target || {};
          if (target.nodeId) return nodeIds.has(String(target.nodeId));
          if (target.funcId) return funcIds.has(String(target.funcId));
          return true;
        })
        .map((finding) => qualityFindingToIssue(finding, resolveNodeId));
    } catch (error) {
      message.warning('质检扫描失败：' + (error instanceof Error ? error.message : '未知错误'));
    }
    setDiagnosisIssues(issues);
    const firstCat = issues.find((i) => i.severity === 'high')?.category || issues[0]?.category || null;
    setExpandedCategory(firstCat);
    setDiagnosing(false);

    if (issues.length === 0) {
      message.info(groupName ? `「${groupName}」质检未发现问题，正在启动 AI 深度语义分析…` : '质检未发现问题，正在启动 AI 深度语义分析…');
    } else {
      message.info(groupName ? `「${groupName}」质检发现 ${issues.length} 个问题，AI 语义分析并行运行…` : `质检发现 ${issues.length} 个问题，AI 语义分析并行运行…`);
    }

    // Phase 2: SSE 流式后端审核（渐进式推送发现）
    setAuditing(true);
    setAuditProgress({ current: 0, total: 0, step: '正在连接审核服务…' });
    let streamHadError = false;
    try {
      await streamAuditGraph(asset, scopeDoc, {
        onProgress: (current, total, step) => setAuditProgress({ current, total, step }),
        onFindings: (det, sem, batch) => {
          const newIssues = [
            ...det.map((f, i) => auditFindingToIssue(f, i + batch * 1000, 'det')),
            ...sem.map((f, i) => auditFindingToIssue(f, i + batch * 1000 + 500, 'sem')),
          ];
          setDiagnosisIssues((prev) => [...(prev || []), ...newIssues]);
          if (det.length + sem.length > 0) {
            message.success(`批次 ${batch} 完成：+${det.length + sem.length} 条发现`);
          }
        },
        onMerged: (det, sem) => {
          const mergedIssues = [
            ...det.map((f, i) => auditFindingToIssue(f, i, 'det')),
            ...sem.map((f, i) => auditFindingToIssue(f, i + 10000, 'sem')),
          ];
          setDiagnosisIssues((prev) => {
            // 保留 Phase 1 的质检结果，替换 Phase 2 的规则/语义审核结果
            const qualityIssues = (prev || []).filter((i) => i.source === 'quality');
            return [...qualityIssues, ...mergedIssues];
          });
          // 保留 merged findings 引用，供 onDone 构建 auditResult 使用（SSE done 事件只有计数）
          setAuditResult({ deterministic: det, semantic: sem, stats: { nodes: 0, edges: 0, deterministic: det.length, coverage: 'full' }, llm: 'ok' });
        },
        onDone: (summary) => {
          if (summary) {
            // onMerged 已将完整 findings 写入 diagnosisIssues；这里用 stats 计数 + 保留 merged findings 引用
            setAuditResult((prev) => ({
              deterministic: prev?.deterministic || [],
              semantic: prev?.semantic || [],
              stats: {
                nodes: summary.nodes,
                edges: summary.edges,
                deterministic: summary.deterministic,
                coverage: summary.coverage as 'full' | 'partial' | 'batched',
                batches: summary.batches,
              },
              llm: streamHadError ? 'llm_unavailable' : 'ok',
            }));
            const batchInfo = summary.coverage === 'batched' ? `（分批 ${summary.batches} 批并行）` : '';
            message.success(`AI 语义分析完成：规则 ${summary.deterministic} 条 + 语义 ${summary.semantic} 条${batchInfo}`);
          }
        },
        onWarning: (msg) => message.warning(msg),
        onError: (msg) => { streamHadError = true; message.error('审核出错：' + msg); },
      });
    } catch {
      message.warning('AI 语义分析服务不可用，仅显示规则诊断结果');
    } finally {
      setAuditing(false);
      setAuditProgress(null);
    }
  }

  function locateIssue(issue: AssistIssue) {
    if (issue.nodeIds.length > 0 && onLocateNode) {
      onLocateNode(issue.nodeIds[0]);
    }
  }

  // autoStart: 从画布右键「AI 语义审核」打开时自动执行
  const autoStartedRef = useRef(false);
  useEffect(() => {
    if (open && autoStart && !autoStartedRef.current) {
      autoStartedRef.current = true;
      runDiagnosis();
    }
    if (!open) {
      autoStartedRef.current = false;
    }
  }, [open, autoStart]); // eslint-disable-line react-hooks/exhaustive-deps

  // ── 渲染：Drawer 弹出 ──
  return (
    <Drawer
      title={<span><BulbOutlined style={{ marginRight: 6, color: '#1677ff' }} /> {groupName ? `AI 语义审核 · ${groupName}` : 'AI 语义审核 · 全图'}</span>}
      width={560}
      open={open}
      onClose={onClose}
      styles={{ body: { padding: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
    >
      <div style={{ flex: 1, minHeight: 0, position: 'relative' }}>
        <div style={{ position: 'absolute', inset: 0, overflowY: 'auto', padding: 12 }}>
        <div style={{ border: '1px solid #e0e7ff', background: '#f5f7ff', borderRadius: 10, padding: '10px 12px', marginBottom: 12 }}>
          <Text strong style={{ fontSize: 13 }}><AuditOutlined /> {groupName ? `审核「${groupName}」` : '全图审核'}</Text>
          <Text type="secondary" style={{ display: 'block', fontSize: 11, lineHeight: 1.5, marginTop: 4 }}>
            ① 规则诊断（即时）· ② AI 深度语义审查（30~60 秒）
          </Text>
        </div>

        <Button type="primary" block icon={<AuditOutlined />} loading={auditing} onClick={runDiagnosis} style={{ marginBottom: 10 }}>
          一键诊断（规则 + AI 语义）
        </Button>

        {/* SSE 流式进度指示器 */}
        {auditing && auditProgress && (
          <div style={{ marginBottom: 10, padding: '8px 10px', borderRadius: 8, background: '#f0f5ff', border: '1px solid #adc6ff' }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 4 }}>
              <Spin size="small" />
              <Text strong style={{ fontSize: 12 }}>
                {auditProgress.total > 0 ? `${auditProgress.current}/${auditProgress.total} 批` : '连接中…'}
              </Text>
              {auditProgress.total > 0 && auditProgress.current > 0 && (
                <Tag color="blue" style={{ margin: 0 }}>{Math.round((auditProgress.current / auditProgress.total) * 100)}%</Tag>
              )}
            </div>
            <Text type="secondary" style={{ fontSize: 11 }}>{auditProgress.step}</Text>
            {auditProgress.total > 0 && (
              <div style={{ marginTop: 4, height: 3, background: '#e7eaf0', borderRadius: 2, overflow: 'hidden' }}>
                <div style={{ width: `${(auditProgress.current / auditProgress.total) * 100}%`, height: '100%', background: '#1677ff', transition: 'width 0.3s ease' }} />
              </div>
            )}
          </div>
        )}

        {/* AI 审计结果摘要 */}
        {auditResult && !auditing && <div style={{ marginBottom: 10, padding: '6px 8px', borderRadius: 8, background: auditResult.llm === 'ok' ? '#f6ffed' : '#fffbe6', border: `1px solid ${auditResult.llm === 'ok' ? '#b7eb8f' : '#ffe58f'}` }}>
          <Space size={4} wrap>
            <Tag color={auditResult.llm === 'ok' ? 'green' : 'orange'} style={{ margin: 0 }}>
              {auditResult.llm === 'ok' ? 'AI 语义分析完成' : auditResult.llm === 'parse_error' ? 'AI 语义解析失败' : 'LLM 不可用'}
            </Tag>
            <Text style={{ fontSize: 11 }}>规则 {auditResult.deterministic.length} 条</Text>
            <Text style={{ fontSize: 11 }}>语义 {auditResult.semantic.length} 条</Text>
            {auditResult.stats.coverage === 'batched' && auditResult.stats.batches && <Tag color="blue" style={{ margin: 0 }}>分批 {auditResult.stats.batches} 批</Tag>}
          </Space>
        </div>}

        {validationError && <Alert type="error" showIcon message={validationError} style={{ marginBottom: 10 }} />}

        {diagnosing && <div style={{ textAlign: 'center', padding: 30 }}><Spin tip="正在扫描图谱结构…"><div style={{ padding: 8 }} /></Spin></div>}

        {diagnosisIssues && !diagnosing && (<>
          {/* 统计面板 */}
          {diagnosisStats!.total === 0 && !auditing ? <Alert type="success" showIcon
            message="图谱状态良好"
            description="规则诊断和 AI 语义审查均未发现问题。"
            style={{ marginBottom: 10 }} />
          : <div style={{ display: 'flex', gap: 6, marginBottom: 10 }}>
            {(['format', 'normative', 'semantic'] as const).map((cat) => {
              const count = diagnosisStats![cat];
              if (count === 0) return null;
              const meta = CATEGORY_LABELS[cat];
              return <div key={cat} onClick={() => setExpandedCategory(expandedCategory === cat ? null : cat)}
                style={{ flex: 1, border: `1px solid ${expandedCategory === cat ? meta.color === 'red' ? '#ffa39e' : meta.color === 'orange' ? '#ffd591' : '#91d5ff' : '#e7eaf0'}`,
                  borderRadius: 8, padding: '6px 8px', cursor: 'pointer', background: expandedCategory === cat ? '#fff' : '#fafbfc' }}>
                <Text strong style={{ fontSize: 12 }}>{meta.icon} {meta.label}</Text>
                <div style={{ marginTop: 2 }}><Tag color={meta.color} style={{ margin: 0 }}>{count}</Tag></div>
              </div>;
            })}
          </div>}

          {/* 问题列表 */}
          {diagnosisIssues
            .filter((i) => !expandedCategory || i.category === expandedCategory)
            .sort((a, b) => {
              const aApplied = issueApplied.has(a.id) ? 1 : 0;
              const bApplied = issueApplied.has(b.id) ? 1 : 0;
              if (aApplied !== bApplied) return aApplied - bApplied;
              return SEV_PRIORITY[b.severity] - SEV_PRIORITY[a.severity];
            })
            .map((issue) => {
            const sev = SEVERITY_LABELS[issue.severity];
            const applied = issueApplied.has(issue.id);
            const nodeNamesById = issue.nodeIds.map((id) => {
              const n = scopeDoc.nodes.find((x) => x.id === id);
              return n ? nodeName(n) : id;
            });
            return <div key={issue.id} style={{
              border: `1px solid ${applied ? '#b7eb8f' : issue.source === 'sem' ? '#d3adf7' : issue.severity === 'high' ? '#ffccc7' : '#ffe7ba'}`,
              background: applied ? '#f6ffed' : issue.source === 'sem' ? '#faf5ff' : '#fff',
              borderRadius: 8, padding: '8px 10px', marginBottom: 8,
            }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 6 }}>
                <div style={{ minWidth: 0, flex: 1 }}>
                  <Space size={3} wrap>
                    <Tag color={sev.color} style={{ margin: 0 }}>{sev.label}</Tag>
                    <Tag color={SOURCE_LABELS[issue.source].color} style={{ margin: 0 }}>{SOURCE_LABELS[issue.source].label}</Tag>
                    <Text strong style={{ fontSize: 12 }}>{issue.title}</Text>
                  </Space>
                  <Text type="secondary" style={{ display: 'block', fontSize: 11, marginTop: 4, lineHeight: 1.4 }}>
                    {issue.description}
                  </Text>
                  {nodeNamesById.length > 0 && <div style={{ marginTop: 3 }}>
                    <Space size={3} wrap>
                      {nodeNamesById.slice(0, 4).map((name, i) => <Tag key={i} style={{ margin: 0, fontSize: 10 }}>{name}</Tag>)}
                      {nodeNamesById.length > 4 && <Text type="secondary" style={{ fontSize: 10 }}>等 {nodeNamesById.length} 个</Text>}
                    </Space>
                  </div>}
                  <div style={{ marginTop: 4, padding: '4px 6px', background: '#f0f5ff', borderRadius: 4, fontSize: 11 }}>
                    <Text type="secondary" style={{ fontSize: 10 }}>建议：</Text>
                    <Text style={{ fontSize: 11 }}>{issue.suggestion}</Text>
                  </div>
                </div>
                {applied ? <Tag color="green" style={{ margin: 0, flexShrink: 0 }}>已修复</Tag>
                  : <Space size={4} direction="vertical" style={{ flexShrink: 0, alignItems: 'flex-end' }}>
                  {issue.nodeIds.length > 0 && onLocateNode
                    && <Button size="small" type="default" style={{ fontSize: 11 }} onClick={() => locateIssue(issue)}>定位到画布</Button>}
                  {(!issue.nodeIds || issue.nodeIds.length === 0)
                    && <Text type="secondary" style={{ fontSize: 10, fontStyle: 'italic' }}>需在画布上手动处理</Text>}
                </Space>}
              </div>
            </div>;
          })}

        </>)}

        {!diagnosisIssues && !diagnosing && <Empty
          image={Empty.PRESENTED_IMAGE_SIMPLE}
          description="点击上方按钮运行诊断"
          style={{ padding: '24px 0' }}
        />}
        </div>
      </div>
    </Drawer>
  );
}
