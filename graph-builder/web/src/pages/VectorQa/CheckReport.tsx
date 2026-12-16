/**
 * 库内质检报告的页签（§6.2、§6.3、§9）：相似度分布（总览，默认页签）、易混淆 ID 对、留一法、离群文本。
 * 留一法（LooView）在列内比较：每个查询字段一份结果，按列名切换，按 ID 体检 / 按问法两种看法；
 * 早于列内留一法的运行（跨列）照原样展示两张明细表并提示重新运行。
 * 易混淆 ID 对由留一法结果（各查询列合并）和跨 ID 相同文本汇总、分级而来，是发现问题的主入口；旧运行没有这项，提示重新运行。
 * 离群文本（OutliersView，疑似写偏或放错 ID 的文本）来自最近邻检查（全部文本、单条最高分），不是留一法的结果，所以单独成页签。
 * 重复文本、覆盖不足、文本检查、最近邻误判率暂不展示：后端照常计算，明细接口和 CSV 导出不变。
 * 汇总数字取 run.summary，明细表走 /items 分页接口。
 */
import { useState, type ReactNode } from 'react';
import { DownloadOutlined } from '@ant-design/icons';
import { Alert, Button, Descriptions, Space, Table, Tabs, Tooltip, Typography } from 'antd';
import type { TabsProps } from 'antd';
import { message } from '@/utils/antdStatic';
import { downloadMatrix, type CheckSummary, type Dist, type RunDetail } from '@/api/vectorQa';
import DetailTable from './DetailTable';
import JudgedDescriptions from './JudgedDescriptions';
import LooView from './LooView';
import OutliersView from './OutliersView';
import PairsView from './PairsView';
import { equivalenceText, num, paramsText, pct } from './lib';

const DIST_COLUMNS = [
  { title: '', dataIndex: 'label', key: 'label' },
  { title: '对数', dataIndex: 'count', key: 'count' },
  ...(['min', 'p5', 'p10', 'median', 'p95', 'max', 'mean'] as const).map((k) => ({
    title: { min: '最小值', p5: '5% 分位', p10: '10% 分位', median: '中位数', p95: '95% 分位', max: '最大值', mean: '平均值' }[k],
    dataIndex: k,
    key: k,
    render: (v: number | null) => num(v),
  })),
];

function DistTable({ rows }: { rows: { label: string; dist: Dist | null }[] }) {
  return (
    <Table
      size="small"
      rowKey="label"
      pagination={false}
      columns={DIST_COLUMNS}
      dataSource={rows.filter((r) => r.dist).map((r) => ({ label: r.label, ...(r.dist as Dist) }))}
    />
  );
}

/** 同 ID 内 / 不同 ID 间相似度直方图：两组对数相差很大，各自按占比画 */
function Histogram({ h }: { h: CheckSummary['distribution']['histogram'] }) {
  const n = Math.min(h.intra.length, h.inter.length);
  let lo = n, hi = -1;
  for (let i = 0; i < n; i++) if (h.intra[i] || h.inter[i]) { lo = Math.min(lo, i); hi = Math.max(hi, i); }
  if (hi < 0) return null;
  const sumIntra = h.intra.reduce((a, b) => a + b, 0) || 1;
  const sumInter = h.inter.reduce((a, b) => a + b, 0) || 1;
  const bins = hi - lo + 1;
  const W = 760, H = 200, PAD = 28;
  const bw = (W - PAD * 2) / bins;
  let maxShare = 0;
  for (let i = lo; i <= hi; i++) maxShare = Math.max(maxShare, h.intra[i] / sumIntra, h.inter[i] / sumInter);
  const y = (share: number) => (H - PAD) - (share / (maxShare || 1)) * (H - PAD * 2);
  const ticks: number[] = [];
  for (let i = lo; i <= hi + 1; i += Math.max(1, Math.round(bins / 8))) ticks.push(i);
  return (
    <div>
      <svg viewBox={`0 0 ${W} ${H}`} style={{ width: '100%', maxWidth: W }}>
        {Array.from({ length: bins }, (_, k) => {
          const i = lo + k;
          const x = PAD + k * bw;
          return (
            <g key={i}>
              <rect x={x} y={y(h.inter[i] / sumInter)} width={bw * 0.9} height={(H - PAD) - y(h.inter[i] / sumInter)} fill="#bfbfbf" opacity={0.8}>
                <title>{`不同 ID 间 [${(h.from + i * h.binWidth).toFixed(2)}, ${(h.from + (i + 1) * h.binWidth).toFixed(2)})：${h.inter[i]} 对（${pct(h.inter[i] / sumInter)}）`}</title>
              </rect>
              <rect x={x + bw * 0.25} y={y(h.intra[i] / sumIntra)} width={bw * 0.5} height={(H - PAD) - y(h.intra[i] / sumIntra)} fill="#2878b5" opacity={0.85}>
                <title>{`同 ID 内 [${(h.from + i * h.binWidth).toFixed(2)}, ${(h.from + (i + 1) * h.binWidth).toFixed(2)})：${h.intra[i]} 对（${pct(h.intra[i] / sumIntra)}）`}</title>
              </rect>
            </g>
          );
        })}
        <line x1={PAD} y1={H - PAD} x2={W - PAD} y2={H - PAD} stroke="#8c8c8c" />
        {ticks.map((i) => (
          <text key={i} x={PAD + (i - lo) * bw} y={H - PAD + 14} fontSize={10} textAnchor="middle" fill="#595959">
            {(h.from + i * h.binWidth).toFixed(2)}
          </text>
        ))}
      </svg>
      <Space size="large">
        <span><span style={{ display: 'inline-block', width: 10, height: 10, background: '#2878b5', marginRight: 6 }} />同 ID 内（占同 ID 内对数的比例）</span>
        <span><span style={{ display: 'inline-block', width: 10, height: 10, background: '#bfbfbf', marginRight: 6 }} />不同 ID 间（占不同 ID 间对数的比例）</span>
      </Space>
    </div>
  );
}

/** 早于列内留一法的运行：逐条查询 / 按 ID 汇总两张明细表（不分列） */
function LooDetailTabs({ taskId, runId, description }: { taskId: string; runId: string; description: string }) {
  return (
    <Tabs
      size="small"
      items={[
        {
          key: 'rows',
          label: '逐条查询',
          children: <DetailTable taskId={taskId} runId={runId} check="loo" description={description} />,
        },
        {
          key: 'byId',
          label: '按 ID 汇总',
          children: <DetailTable taskId={taskId} runId={runId} check="looById" description="按准确率从低到高排列" />,
        },
      ]}
    />
  );
}

/** 早于列内留一法的运行：查询在全部候选库文本里比较（跨列），照原样展示并提示重新运行 */
function LegacyLooView({ taskId, runId, s }: { taskId: string; runId: string; s: CheckSummary }) {
  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Alert
        type="warning"
        showIcon
        message="这次运行早于列内留一法：查询在全部候选库文本里比较（跨列），与新运行的结果不可直接对比"
        description="在运行记录中对这次运行点「套用参数」，再点「发起库内质检」即可按列内留一法重新运行。"
      />
      {s.loo && <JudgedDescriptions s={s.loo} />}
      {s.coverage && (
        <Typography.Text type="secondary">
          统计范围：含无法评测查询的 ID {s.coverage.looNotEvaluableIds} 个；另有 {s.coverage.noQuery} 个 ID 没有任何查询，不在准确率统计内。
        </Typography.Text>
      )}
      <LooDetailTabs taskId={taskId} runId={runId} description="候选为除查询自身以外的全部候选文本；领先幅度 = 正确 ID 得分 − 其他 ID 最高得分" />
    </Space>
  );
}

function MatrixButton({ taskId }: { taskId: string }) {
  const [loading, setLoading] = useState(false);
  return (
    <Button
      icon={<DownloadOutlined />}
      loading={loading}
      onClick={() => {
        setLoading(true);
        downloadMatrix(taskId)
          .catch((e) => message.error(`下载失败：${(e as Error).message}`))
          .finally(() => setLoading(false));
      }}
    >
      下载相似度矩阵 CSV
    </Button>
  );
}

/** 返回库内质检的页签；run 为空或未完成时各页签给出提示 */
export function checkTabItems(taskId: string, run: RunDetail | null): NonNullable<TabsProps['items']> {
  const labels = ['相似度分布（总览）', '易混淆 ID 对', '留一法', '离群文本'];
  const keys = ['distribution', 'pairs', 'loo', 'outliers'];
  if (!run || run.status !== 'done' || !run.summary || run.type !== 'check') {
    const hint = (
      <Alert
        type="info"
        showIcon
        message={run && run.type === 'check' && run.status !== 'done' ? '这次运行还没有完成' : '请在上方发起一次库内质检，或在运行记录中选择一次已完成的库内质检'}
      />
    );
    return keys.map((key, i) => ({ key, label: labels[i], children: hint }));
  }
  const s = run.summary as CheckSummary;
  const runId = run.runId;
  const d = s.distribution;
  const interShare = d.inter.count ? d.interAboveIntraMedian / d.inter.count : null;
  const children: Record<string, ReactNode> = {
    pairs: s.pairs ? (
      <PairsView taskId={taskId} runId={runId} summary={s.pairs} useEquivalence={run.params.useEquivalence} />
    ) : (
      <Alert
        type="info"
        showIcon
        message="这次运行早于「易混淆 ID 对」分级功能，没有这项结果"
        description="在运行记录中对这次运行点「套用参数」，再点「发起库内质检」重新运行即可。"
      />
    ),
    distribution: (
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        <Typography.Text type="secondary">参数：{paramsText(run.params, 'check', run.intent)}{equivalenceText(run.equivalence)}</Typography.Text>
        {run.intent && (
          <Alert
            type="info"
            showIcon
            message={`这次运行排除了非意图节点 ${run.intent.nonIntentIds} 个 ID / ${run.intent.nonIntentTexts} 条文本（意图标记列「${run.intent.column}」取值不是 ${run.intent.values.join('、')}），各页签只统计意图节点`}
          />
        )}
        <Descriptions
          bordered
          size="small"
          column={3}
          title="规模"
          items={[
            { key: 'ids', label: '功能ID总数', children: s.scale.ids },
            { key: 'idsWithContent', label: '有内容的ID数', children: s.scale.idsWithContent },
            { key: 'items', label: '文本条数', children: s.scale.items },
            { key: 'uniqueTexts', label: '去重后的文本数', children: s.scale.uniqueTexts },
            { key: 'libraryItems', label: '候选库文本（库外评测）', children: s.scale.libraryItems },
            { key: 'queryItems', label: '查询列文本（留一法）', children: s.scale.queryItems },
            { key: 'dim', label: '向量维度', children: s.scale.dim },
          ]}
        />
        <Space wrap style={{ width: '100%', justifyContent: 'space-between' }}>
          <Typography.Text type="secondary">
            原始余弦，不做换算。{d.method === 'exact' ? '分位数为精确值。' : '不同 ID 间的分位数按 1e-4 宽度的直方图估计。'}
          </Typography.Text>
          <Tooltip title={run.intent ? '相似度矩阵是任务级文件，含全部节点（不随本次的排除设置）' : ''}>
            <span><MatrixButton taskId={taskId} /></span>
          </Tooltip>
        </Space>
        <DistTable rows={[{ label: '同一 ID 内两两', dist: d.intra }, { label: '不同 ID 之间两两', dist: d.inter }]} />
        <Typography.Text>
          不同 ID 之间相似度高于同 ID 内中位数（{num(d.intra.median)}）的对数：<b>{d.interAboveIntraMedian}</b>（占不同 ID 间对数的 {pct(interShare, 2)}）
        </Typography.Text>
        <Histogram h={d.histogram} />
      </Space>
    ),
    loo: s.looColumns
      ? <LooView taskId={taskId} runId={runId} columns={s.looColumns} useEquivalence={run.params.useEquivalence} />
      : <LegacyLooView taskId={taskId} runId={runId} s={s} />,
    outliers: <OutliersView taskId={taskId} runId={runId} summary={s.outliers} />,
  };
  return keys.map((key, i) => ({ key, label: labels[i], children: children[key] }));
}
