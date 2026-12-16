/**
 * 审核审计导出（JSON / CSV）
 *
 * 数据来源：
 *   - review-state 返回的 document.metadata.review_log（审核应用写入的操作记录）
 *   - 质量流水线会话（N06）：质检豁免审计 + 审核会话决策
 * 形成一次审核快照。
 */
import type { QualityIgnoreStore, QualityTarget, ReviewState } from '@/api/orgGraph';

export interface AuditQualitySessionItem {
  proposalId: string;
  taskId: string;
  field: string;
  action: string;
  target?: QualityTarget;
  decision?: string;
  editedValue?: unknown;
  proposed?: unknown;
  current?: unknown;
  note?: string;
  operator?: string;
  decidedAt?: string;
  apply?: { status?: string };
}

export interface AuditQualitySessionSummary {
  reviewId: string;
  createdAt?: string;
  updatedAt?: string;
  stats?: unknown;
}

export interface AuditQualitySession extends AuditQualitySessionSummary {
  operator?: string;
  items?: AuditQualitySessionItem[];
}

/** 质量流水线审计数据（N06） */
export interface AuditQualityInput {
  ignores: QualityIgnoreStore | null;
  sessions: AuditQualitySessionSummary[];
  latestSession: AuditQualitySession | null;
}

export interface AuditExportInput {
  asset: string;
  scope: 'draft' | 'version' | 'edit';
  version: string | null;
  reviewState: ReviewState | null;
  quality?: AuditQualityInput;
}

export interface AuditReport {
  schema: 2;
  exportedAt: string;
  asset: string;
  scope: string;
  version: string | null;
  document: ReviewState['documentMeta'] | null;
  summary: {
    reviewLogCount: number;
    qualityReviewCount: number;
    qualityIgnoreAuditCount: number;
  };
  reviewLog: ReviewState['reviewLog'];
  quality: AuditQualityInput;
}

const EMPTY_QUALITY: AuditQualityInput = { ignores: null, sessions: [], latestSession: null };

export function buildAuditReport(input: AuditExportInput): AuditReport {
  const state = input.reviewState;
  const quality = input.quality || EMPTY_QUALITY;
  return {
    schema: 2,
    exportedAt: new Date().toISOString(),
    asset: input.asset,
    scope: input.scope,
    version: input.version,
    document: state ? state.documentMeta : null,
    summary: {
      reviewLogCount: state ? state.reviewLog.length : 0,
      qualityReviewCount: quality.latestSession && quality.latestSession.items ? quality.latestSession.items.length : 0,
      qualityIgnoreAuditCount: quality.ignores ? quality.ignores.audit.length : 0,
    },
    reviewLog: state ? state.reviewLog : [],
    quality,
  };
}

/** 数组/对象转成可读文本，避免 CSV 出现 [object Object] */
function cellText(value: unknown): string {
  if (value === undefined || value === null) return '';
  if (Array.isArray(value)) return value.map((item) => cellText(item)).join('；');
  if (typeof value === 'object') {
    try { return JSON.stringify(value); } catch { return String(value); }
  }
  return String(value);
}

function csvCell(value: unknown): string {
  const text = cellText(value);
  return /[",\n]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
}

function targetIdOf(target: QualityTarget | undefined): string {
  if (!target) return '';
  return cellText(target.nodeId || target.funcId || target.edgeId);
}

function sceneOf(target: QualityTarget | undefined): string {
  const index = target ? target.sceneIndex : undefined;
  return index === undefined || index === null ? '' : String(Number(index) + 1);
}

/** 审核记录 + 质量豁免审计 + 审核会话决策合并为 CSV 行 */
export function auditCsvRows(report: AuditReport): string[] {
  const header = ['类型', '时间', '动作', '节点ID', '节点名称', '场景序号', '字段', '值', '原值', '任务', '操作人/来源', '证据'];
  const rows: string[][] = [header];
  report.reviewLog.forEach((entry) => {
    const sceneIndex = entry.sceneIndex === undefined || entry.sceneIndex === null ? '' : String(Number(entry.sceneIndex) + 1);
    rows.push([
      '审核记录', entry.at, entry.action, entry.nodeId, '', sceneIndex,
      entry.field, cellText(entry.value), cellText(entry.previous), entry.task, entry.operator,
      entry.applyStatus ? `应用:${entry.applyStatus}` : '',
    ]);
  });
  // N06：质量豁免审计（规则级 + 单条 finding）
  (report.quality.ignores ? report.quality.ignores.audit : []).forEach((item) => {
    rows.push([
      '质量豁免审计', item.at, item.action,
      targetIdOf(item.target || undefined), '',
      sceneOf(item.target || undefined),
      item.ruleId, item.findingId || '', '',
      item.kind || (item.findingId ? 'finding' : 'rule'),
      item.operator, [item.reason, item.note].filter(Boolean).join('；'),
    ]);
  });
  // N06：审核会话决策（最近一次会话）
  const session = report.quality.latestSession;
  (session && session.items ? session.items : []).forEach((item) => {
    rows.push([
      '审核决策', item.decidedAt || '', item.decision || '',
      targetIdOf(item.target), '', sceneOf(item.target),
      item.field,
      cellText(item.editedValue === undefined ? item.proposed : item.editedValue),
      cellText(item.current), item.taskId, item.operator || session?.operator || '',
      [item.note, item.apply && item.apply.status ? `应用:${item.apply.status}` : ''].filter(Boolean).join('；'),
    ]);
  });
  return rows.map((row) => row.map(csvCell).join(','));
}

function triggerDownload(content: string, fileName: string, mime: string): void {
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const anchor = window.document.createElement('a');
  anchor.href = url;
  anchor.download = fileName;
  anchor.click();
  URL.revokeObjectURL(url);
}

function stamp(): string {
  return new Date().toISOString().replace(/[:.]/g, '-');
}

export function downloadAuditJson(report: AuditReport): void {
  triggerDownload(JSON.stringify(report, null, 2), `review-audit-${report.asset}-${stamp()}.json`, 'application/json;charset=utf-8');
}

export function downloadAuditCsv(report: AuditReport): void {
  // BOM：Excel 打开中文 CSV 不乱码
  triggerDownload('\ufeff' + auditCsvRows(report).join('\n'), `review-audit-${report.asset}-${stamp()}.csv`, 'text/csv;charset=utf-8');
}
