/**
 * 问题适配器（纯映射，无判定逻辑）
 *
 * 把两类后端结果统一成 AI 辅助抽屉可渲染的问题模型：
 *   - quality-scan 的 QualityFinding（发布口径，Phase 1）
 *   - graph-audit 的 AuditFinding（编辑期 AI 审核，Phase 2 SSE）
 *
 * 这里只做字段映射与严重度/分类归一，不再产生任何规则判定。
 */
import type { AuditFinding, QualityFinding, QualityTarget } from '@/api/orgGraph';

export type IssueSeverity = 'high' | 'medium' | 'low';
export type IssueCategory = 'format' | 'normative' | 'semantic';
export type IssueSource = 'quality' | 'det' | 'sem';

export interface AssistIssue {
  id: string;
  category: IssueCategory;
  severity: IssueSeverity;
  title: string;
  description: string;
  nodeIds: string[];
  edgeIds: string[];
  suggestion: string;
  source: IssueSource;
}

export const CATEGORY_LABELS: Record<IssueCategory, { label: string; color: string; icon: string }> = {
  format: { label: '格式问题', color: 'red', icon: '⚠' },
  normative: { label: '规范性问题', color: 'orange', icon: '📐' },
  semantic: { label: '语义充分性', color: 'blue', icon: '🧠' },
};

export const SEVERITY_LABELS: Record<IssueSeverity, { label: string; color: string }> = {
  high: { label: '严重', color: 'red' },
  medium: { label: '中等', color: 'orange' },
  low: { label: '提示', color: 'default' },
};

export const SOURCE_LABELS: Record<IssueSource, { label: string; color: string }> = {
  quality: { label: '质检', color: 'blue' },
  det: { label: '后端规则', color: 'cyan' },
  sem: { label: 'AI 语义', color: 'purple' },
};

/** 后端严重度 → 抽屉展示严重度（error 视为严重） */
const SEVERITY_MAP: Record<string, IssueSeverity> = {
  error: 'high', warning: 'medium', info: 'low',
  high: 'high', medium: 'medium', low: 'low',
};

/** quality-scan 分类 → 抽屉三维度（召回素材归入语义） */
const QUALITY_CATEGORY_MAP: Record<string, IssueCategory> = {
  structure: 'normative',
  recall: 'semantic',
  semantic: 'semantic',
};

/** graph-audit 18 类 category → 抽屉三维度 */
const AUDIT_CATEGORY_MAP: Record<string, IssueCategory> = {
  orphan_node: 'normative',
  duplicate_nodes: 'normative',
  placeholder_name: 'format',
  hub_node: 'normative',
  unused_type: 'normative',
  invalid_edge_endpoint: 'normative',
  undeclared_edge_type: 'normative',
  missing_required_field: 'normative',
  invalid_enum_value: 'normative',
  missing_relation: 'semantic',
  type_mismatch: 'normative',
  suspicious_edge: 'semantic',
  boundary_conflict: 'semantic',
  insufficient_utterances: 'semantic',
  coverage_gap: 'semantic',
  delivery_incomplete: 'semantic',
  semantic_overlap: 'semantic',
  other: 'format',
};

function severityOf(value: unknown): IssueSeverity {
  return SEVERITY_MAP[String(value || '')] || 'medium';
}

function text(value: unknown): string {
  return value === undefined || value === null ? '' : String(value).trim();
}

/** 目标 → 画布节点 ID（行级目标可用 funcId 反查） */
function nodeIdsOf(target: QualityTarget | undefined, resolveNodeId?: (funcId: string) => string | undefined): string[] {
  if (!target) return [];
  if (target.nodeId) return [String(target.nodeId)];
  if (target.funcId && resolveNodeId) {
    const resolved = resolveNodeId(String(target.funcId));
    if (resolved) return [resolved];
  }
  return [];
}

/** quality-scan finding → 抽屉问题模型（Phase 1） */
export function qualityFindingToIssue(
  finding: QualityFinding,
  resolveNodeId?: (funcId: string) => string | undefined,
): AssistIssue {
  return {
    id: 'qf-' + finding.id,
    category: QUALITY_CATEGORY_MAP[finding.category] || 'normative',
    severity: severityOf(finding.severity),
    title: finding.title || finding.code,
    description: finding.message || '',
    nodeIds: nodeIdsOf(finding.target, resolveNodeId),
    edgeIds: finding.target && finding.target.edgeId ? [String(finding.target.edgeId)] : [],
    suggestion: finding.suggestion || '',
    source: 'quality',
  };
}

/** graph-audit finding → 抽屉问题模型（Phase 2 SSE） */
export function auditFindingToIssue(
  finding: AuditFinding,
  index: number,
  source: 'det' | 'sem',
): AssistIssue {
  return {
    id: 'audit-' + source + '-' + index + '-' + text(finding.category),
    category: AUDIT_CATEGORY_MAP[finding.category] || 'format',
    severity: severityOf(finding.severity),
    title: text(finding.issue).slice(0, 80),
    description: text(finding.issue),
    nodeIds: Array.isArray(finding.node_ids) ? finding.node_ids : [],
    edgeIds: Array.isArray(finding.edge_ids) ? finding.edge_ids : [],
    suggestion: text(finding.suggestion),
    source: source,
  };
}
