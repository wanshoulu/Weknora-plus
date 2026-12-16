/**
 * 离群文本页签：疑似写偏或放错 ID 的文本——它与本 ID 其他文本的最高相似度，低于与某个其他 ID 文本的最高相似度。
 * 按差值（更像的 ID 得分 − 本 ID 最高得分）分成明显 / 较明显 / 轻微，阈值是运行参数；并标出以它为查询时留一法是否也判错。
 * 来自最近邻检查（全部文本、单条最高分），不是留一法的结果。表格走 /items?format=raw，导出与当前筛选一致。
 * 早于离群文本分级的运行没有 severity：照原样展示明细表并提示重新运行。
 */
import { useState } from 'react';
import { Alert, Input, Segmented, Space, Table, Tag, Tooltip, Typography } from 'antd';
import type { CheckSummary, OutlierRow, OutlierSeverity } from '@/api/vectorQa';
import DetailTable from './DetailTable';
import { ExportButton, useRawItems, Wrap } from './rawItems';
import { num } from './lib';

const SEVERITY_TAGS: Record<OutlierSeverity, { label: string; color: string }> = {
  strong: { label: '明显', color: 'red' },
  medium: { label: '较明显', color: 'orange' },
  mild: { label: '轻微', color: 'blue' },
};

const SEVERITIES: OutlierSeverity[] = ['strong', 'medium', 'mild'];

type Summary = CheckSummary['outliers'];
type SeverityFilter = OutlierSeverity | 'all';

const DESCRIPTION = '与本 ID 其他文本的最高相似度，低于与其他 ID 文本的最高相似度（在全部文本中比较，排除其他 ID 中完全相同的文本）；按差值从大到小，最可疑的排在最前';

function rangeText(sev: OutlierSeverity, s: Summary): string {
  if (sev === 'strong') return `差值 ≥ ${s.strongGap}`;
  if (sev === 'medium') return `${s.mediumGap} ≤ 差值 < ${s.strongGap}`;
  return `差值 < ${s.mediumGap}`;
}

function OutliersTable({ taskId, runId, s }: { taskId: string; runId: string; s: Summary }) {
  const [severity, setSeverity] = useState<SeverityFilter>(() => SEVERITIES.find((k) => (s[k] ?? 0) > 0) || 'all');
  const [q, setQ] = useState('');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const filters = severity === 'all' ? undefined : { severity };
  const { data, loading, error } = useRawItems<OutlierRow>(taskId, runId, 'outliers', page, pageSize, q, filters);
  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Space wrap style={{ width: '100%', justifyContent: 'space-between' }}>
        <Segmented<SeverityFilter>
          value={severity}
          onChange={(v) => { setSeverity(v); setPage(1); }}
          options={[
            ...SEVERITIES.map((k) => ({
              value: k,
              label: <Tooltip title={rangeText(k, s)}>{`${SEVERITY_TAGS[k].label} ${s[k] ?? 0}`}</Tooltip>,
            })),
            { value: 'all' as const, label: `全部 ${s.count}` },
          ]}
        />
        <Space>
          <Input.Search allowClear placeholder="关键词筛选（文本、ID、名称等）" style={{ width: 280 }} onSearch={(v) => { setPage(1); setQ(v.trim()); }} />
          <ExportButton taskId={taskId} runId={runId} check="outliers" q={q} filters={filters} filtered={!!q || severity !== 'all'} />
        </Space>
      </Space>
      {error && <Alert type="error" showIcon message={error} />}
      <Table
        size="small"
        rowKey={(r: OutlierRow) => JSON.stringify([r.id, r.text])}
        loading={loading}
        dataSource={data?.rows || []}
        scroll={{ x: 'max-content' }}
        locale={{ emptyText: s.count ? '没有符合筛选条件的文本' : '没有离群文本' }}
        pagination={{
          current: page,
          pageSize,
          total: data?.total || 0,
          showSizeChanger: true,
          pageSizeOptions: [20, 50, 100, 200],
          showTotal: (t) => `共 ${t} 条`,
          onChange: (p, ps) => { setPage(ps !== pageSize ? 1 : p); setPageSize(ps); },
        }}
        columns={[
          {
            title: '程度',
            key: 'severity',
            width: 80,
            render: (_: unknown, r: OutlierRow) => (r.severity ? <Tag color={SEVERITY_TAGS[r.severity].color}>{SEVERITY_TAGS[r.severity].label}</Tag> : null),
          },
          {
            title: '可疑文本',
            key: 'text',
            render: (_: unknown, r: OutlierRow) => (
              <Space direction="vertical" size={2}>
                <Typography.Text type="secondary">
                  挂在 <Typography.Text strong>{r.id}</Typography.Text> {r.name}{r.kind ? `（${r.kind}）` : ''}
                </Typography.Text>
                <Wrap width={300}>{r.text}</Wrap>
                {r.looWrong === true && (
                  <Tooltip title="以这条文本为查询时，留一法排第一的不是本 ID：两项检查都指向它">
                    <Tag color="red" style={{ marginInlineEnd: 0 }}>留一法也判错</Tag>
                  </Tooltip>
                )}
              </Space>
            ),
          },
          {
            title: <Tooltip title="本 ID 其他文本中与它最相近的一条及相似度">本 ID 最像</Tooltip>,
            key: 'same',
            render: (_: unknown, r: OutlierRow) => (
              <Space direction="vertical" size={0}>
                <span>{num(r.bestSameScore)}</span>
                <Wrap><Typography.Text type="secondary">{r.bestSameText}</Typography.Text></Wrap>
              </Space>
            ),
          },
          {
            title: <Tooltip title="其他 ID 中与它最相近的文本（排除完全相同的文本）及相似度">更像的其他 ID</Tooltip>,
            key: 'other',
            render: (_: unknown, r: OutlierRow) => (
              <Space direction="vertical" size={0}>
                <span><Typography.Text strong>{r.bestOtherId}</Typography.Text> <Typography.Text type="secondary">{r.bestOtherName}</Typography.Text> · {num(r.bestOtherScore)}</span>
                <Wrap><Typography.Text type="secondary">{r.bestOtherText}</Typography.Text></Wrap>
              </Space>
            ),
          },
          {
            title: <Tooltip title="更像的其他 ID 得分 − 本 ID 最高得分；越大越可疑">差值</Tooltip>,
            key: 'gap',
            width: 80,
            render: (_: unknown, r: OutlierRow) => <Typography.Text type={r.severity === 'strong' ? 'danger' : undefined}>{num(r.gap)}</Typography.Text>,
          },
          {
            title: '建议',
            key: 'action',
            render: (_: unknown, r: OutlierRow) => (
              <Wrap width={220}>
                若这条说的其实是「{r.bestOtherName || r.bestOtherId}」，移到 {r.bestOtherId}；否则改写成 {r.id} 专属的说法
              </Wrap>
            ),
          },
        ]}
      />
    </Space>
  );
}

export default function OutliersView({ taskId, runId, summary: s }: { taskId: string; runId: string; summary: Summary }) {
  if (s.strong === undefined) {
    return (
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        <Alert
          type="info"
          showIcon
          message="这次运行早于离群文本分级，下面是原始明细"
          description="在运行记录中对这次运行点「套用参数」，再点「发起库内质检」重新运行，即可按明显 / 较明显 / 轻微分级查看。"
        />
        <DetailTable
          taskId={taskId}
          runId={runId}
          check="outliers"
          title={`离群文本：${s.count} 条（参与统计 ${s.evaluated} 条）`}
          description={DESCRIPTION}
        />
      </Space>
    );
  }
  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Typography.Text strong>
        疑似写偏或放错 ID 的文本：{s.count} 条（共检查 {s.evaluated} 条）
        {s.inLooWrong ? <Typography.Text type="danger">，其中 {s.inLooWrong} 条在留一法中也被判错</Typography.Text> : null}
      </Typography.Text>
      <Typography.Text type="secondary">
        这些文本跟别的 ID 的某条文本，比跟本 ID 的任何一条都更像。差值 = 更像的那个 ID 的得分 − 本 ID 最高得分：
        ≥ {s.strongGap} 为明显，≥ {s.mediumGap} 为较明显，其余为轻微。在全部文本中比较（不分列，排除其他 ID 中完全相同的文本），
        本 ID 只有这 1 条文本的不参与。先看「明显」和标了「留一法也判错」的。
      </Typography.Text>
      <OutliersTable key={runId} taskId={taskId} runId={runId} s={s} />
    </Space>
  );
}
