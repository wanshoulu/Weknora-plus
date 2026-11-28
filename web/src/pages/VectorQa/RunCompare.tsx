/** 两次运行的对比（§6.6、§10 P2）：参数与核心指标并排，指标给出差值（B − A）；库内质检的留一法指标按查询列逐列对比 */
import { Alert, Modal, Table, Typography } from 'antd';
import type { RunHeadline, RunHeadlineLoo, RunListItem } from '@/api/vectorQa';
import { AGGREGATE_LABELS, fmtTime, pct } from './lib';

interface Props {
  runs: [RunListItem, RunListItem] | null;
  testsetName: (tsId: string | null) => string;
  onClose: () => void;
}

type Metric = { key: keyof RunHeadline; label: string; rate: boolean };
type LooMetric = { key: keyof Omit<RunHeadlineLoo, 'column'>; label: string; rate: boolean };

const LOO_METRICS: LooMetric[] = [
  { key: 'accuracy', label: '第一名准确率', rate: true },
  { key: 'topkRecall', label: '前 k 名召回率', rate: true },
  { key: 'indistinguishableRate', label: '无法区分率', rate: true },
  { key: 'wrong', label: '误判条数', rate: false },
  { key: 'zeroIds', label: '全错 ID 数', rate: false },
];

const CHECK_METRICS: Metric[] = [
  { key: 'pairsMust', label: '易混淆 ID 对：必须处理', rate: false },
  { key: 'pairsSuggest', label: '易混淆 ID 对：建议处理', rate: false },
  { key: 'pairsOptional', label: '易混淆 ID 对：酌情处理', rate: false },
  { key: 'sharedTexts', label: '多 ID 共用文本', rate: false },
  { key: 'outliers', label: '离群文本', rate: false },
  { key: 'outliersStrong', label: '离群文本：明显', rate: false },
];

const EVAL_METRICS: Metric[] = [
  { key: 'rows', label: '测试集条数', rate: false },
  { key: 'positives', label: '正样本', rate: false },
  { key: 'negatives', label: '负样本', rate: false },
  { key: 'accuracy', label: '第一名准确率', rate: true },
  { key: 'topkRecall', label: '前 k 名召回率', rate: true },
  { key: 'indistinguishableRate', label: '无法区分率', rate: true },
];

function diff(a: number | null | undefined, b: number | null | undefined, rate: boolean): string {
  if (a === null || a === undefined || b === null || b === undefined) return '—';
  const d = b - a;
  if (rate) return `${d >= 0 ? '+' : ''}${(d * 100).toFixed(1)} 个百分点`;
  return `${d >= 0 ? '+' : ''}${d}`;
}

function fmtValue(v: number | null | undefined, rate: boolean): string {
  if (rate) return pct(v);
  return v === null || v === undefined ? '—' : String(v);
}

/** 早于列内留一法的库内质检：headline 只有跨列的一份留一法指标 */
const LEGACY = '';

function looColumnsOf(r: RunListItem): string[] {
  const h = r.headline;
  if (!h) return [];
  return h.loo ? h.loo.map((l) => l.column) : [LEGACY];
}

/** 某次运行在某查询列的留一法指标；新旧口径不混比（旧运行在各列都取不到，新运行在 LEGACY 上取不到） */
function looValue(r: RunListItem, column: string, key: LooMetric['key']): number | null {
  const h = r.headline;
  if (!h) return null;
  if (column === LEGACY) return h.loo || key === 'zeroIds' ? null : h[key] ?? null;
  const l = h.loo?.find((x) => x.column === column);
  return l ? l[key] ?? null : null;
}

/** 库内质检的各项分级阈值；旧运行没有（或只有易混淆 ID 对的两个） */
/** 运行时排除的非意图节点；旧运行没有 intent（不排除） */
function intentLabel(r: RunListItem): string {
  const i = r.intent;
  return i ? `排除 ${i.nonIntentIds} 个 ID / ${i.nonIntentTexts} 条文本（${i.column} ≠ ${i.values.join('、')}）` : '不排除';
}

function thresholdsText(r: RunListItem): string {
  const { pairWrongRatePct: w, pairLowMarginPct: m, idLowAccuracyPct: low, outlierStrongGap: sg, outlierMediumGap: mg } = r.params;
  const parts = [
    w === undefined || m === undefined ? '' : `ID 对：一方出错 ≥ ${w}% 必须处理，领先幅度最低 ${m}% 酌情处理`,
    low === undefined ? '' : `ID 体检：准确率 < ${low}% 为偏低`,
    sg === undefined || mg === undefined ? '' : `离群：差值 ≥ ${sg} 明显，≥ ${mg} 较明显`,
  ].filter(Boolean);
  return parts.length ? parts.join('；') : '—';
}

export default function RunCompare({ runs, testsetName, onClose }: Props) {
  if (!runs) return null;
  const [a, b] = runs;
  const isCheck = a.type === 'check';
  const metrics = isCheck ? CHECK_METRICS : EVAL_METRICS;
  const headlineValue = (r: RunListItem, m: Metric) => (r.headline ? (r.headline[m.key] as number | null | undefined) : null);
  const paramRows = [
    { key: 'time', label: '发起时间', a: fmtTime(a.createdAt), b: fmtTime(b.createdAt), d: '' },
    ...(a.type === 'evaluate' ? [{ key: 'ts', label: '测试集', a: testsetName(a.testsetId), b: testsetName(b.testsetId), d: '' }] : []),
    { key: 'agg', label: '按 ID 汇总', a: `${AGGREGATE_LABELS[a.params.aggregate]}（k=${a.params.aggregateK}）`, b: `${AGGREGATE_LABELS[b.params.aggregate]}（k=${b.params.aggregateK}）`, d: '' },
    { key: 'topK', label: '前 k 名', a: String(a.params.topK), b: String(b.params.topK), d: '' },
    { key: 'lib', label: '候选库字段（库外评测）', a: a.params.libraryFields.join('、'), b: b.params.libraryFields.join('、'), d: '' },
    ...(isCheck ? [{ key: 'query', label: '查询字段（列内留一法）', a: a.params.queryFields.join('、'), b: b.params.queryFields.join('、'), d: '' }] : []),
    { key: 'eq', label: '等价 ID 清单', a: a.params.useEquivalence ? '使用' : '不使用', b: b.params.useEquivalence ? '使用' : '不使用', d: '' },
    { key: 'intent', label: '非意图节点', a: intentLabel(a), b: intentLabel(b), d: '' },
    ...(isCheck ? [{ key: 'pairTh', label: '分级阈值', a: thresholdsText(a), b: thresholdsText(b), d: '' }] : []),
  ];
  const looRows = isCheck
    ? [...new Set([...looColumnsOf(a), ...looColumnsOf(b)])].flatMap((col) =>
        LOO_METRICS.map((m) => {
          const va = looValue(a, col, m.key);
          const vb = looValue(b, col, m.key);
          return {
            key: `m:loo:${col}:${m.key}`,
            label: `${col === LEGACY ? '留一法（旧版跨列）' : `留一法 · ${col}`}：${m.label}`,
            a: fmtValue(va, m.rate),
            b: fmtValue(vb, m.rate),
            d: diff(va, vb, m.rate),
          };
        }),
      )
    : [];
  const metricRows = metrics.map((m) => ({
    key: `m:${m.key}`,
    label: m.label,
    a: fmtValue(headlineValue(a, m), m.rate),
    b: fmtValue(headlineValue(b, m), m.rate),
    d: diff(headlineValue(a, m), headlineValue(b, m), m.rate),
  }));
  return (
    <Modal open title="运行对比" width={880} footer={null} onCancel={onClose}>
      {intentLabel(a) !== intentLabel(b) && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 12 }}
          message="两次运行参与质检的节点不同（非意图节点的排除设置不一致），各项指标的统计范围不同，差值仅供参考"
        />
      )}
      <Table
        size="small"
        rowKey="key"
        pagination={false}
        dataSource={[...paramRows, ...looRows, ...metricRows]}
        rowClassName={(r) => (r.key.startsWith('m:') && r.a !== r.b ? 'ant-table-row-selected' : '')}
        columns={[
          { title: '', dataIndex: 'label', key: 'label', width: 240 },
          { title: 'A', dataIndex: 'a', key: 'a' },
          { title: 'B', dataIndex: 'b', key: 'b' },
          { title: '差值（B − A）', dataIndex: 'd', key: 'd', width: 150 },
        ]}
      />
      <Typography.Text type="secondary">
        A 为较早发起的一次。只对比同类型（库内质检 / 库外评测）的运行。
        {isCheck ? '留一法按查询列逐列对比；早于列内留一法的运行（旧版跨列）与新运行口径不同，不计算差值。' : ''}
      </Typography.Text>
    </Modal>
  );
}
