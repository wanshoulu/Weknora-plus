/**
 * 易混淆 ID 对（库内质检的主入口）：按「必须处理 / 建议处理 / 酌情处理」分级，可按级别筛选；
 * 展开一行看冲突文本。被 3 个及以上 ID 共用的文本单独列在「多 ID 共用文本」。
 * 分级规则见 tools/vector-qa/checks.js buildPairs；表格走 /items?format=raw，导出与当前筛选一致。
 */
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { DownloadOutlined } from '@ant-design/icons';
import { Alert, Button, Card, Input, Segmented, Space, Table, Tag, Tooltip, Typography } from 'antd';
import { message } from '@/utils/antdStatic';
import { exportItems, getRawItems, type PairDirection, type PairEvidence, type PairRow, type PairsSummary, type PairTier } from '@/api/vectorQa';
import DetailTable from './DetailTable';
import { num } from './lib';

const TIER_TAGS: Record<PairTier, { label: string; color: string }> = {
  must: { label: '必须处理', color: 'red' },
  suggest: { label: '建议处理', color: 'orange' },
  optional: { label: '酌情处理', color: 'blue' },
};

const EVIDENCE_COLORS: Record<PairEvidence['type'], string> = {
  identical: 'red',
  indistinguishable: 'volcano',
  wrong: 'orange',
  lowMargin: 'blue',
};

interface Props {
  taskId: string;
  runId: string;
  summary: PairsSummary;
  useEquivalence: boolean;
}

function Wrap({ children, width = 280 }: { children: ReactNode; width?: number }) {
  return <div style={{ maxWidth: width, whiteSpace: 'normal', wordBreak: 'break-all' }}>{children}</div>;
}

function IdCell({ id, name, pairs }: { id: string; name: string; pairs: number }) {
  return (
    <Space direction="vertical" size={0}>
      <Typography.Text strong>{id}</Typography.Text>
      {name && <Wrap width={200}><Typography.Text type="secondary">{name}</Typography.Text></Wrap>}
      {pairs > 1 && <Typography.Text type="warning">共涉及 {pairs} 对</Typography.Text>}
    </Space>
  );
}

/** 一个方向的查询结果：误判 / 无法区分 / 领先幅度偏低的条数，以及该 ID 参与评测的查询总数 */
function DirectionCell({ d }: { d: PairDirection }) {
  const parts = [
    d.wrong ? <Typography.Text key="w" type="danger">误判 {d.wrong}</Typography.Text> : null,
    d.indistinguishable ? <Typography.Text key="i" type="danger">无法区分 {d.indistinguishable}</Typography.Text> : null,
    d.lowMargin ? <Typography.Text key="l">领先偏低 {d.lowMargin}</Typography.Text> : null,
  ].filter(Boolean);
  return (
    <Space direction="vertical" size={0}>
      {parts.length ? <Space size={6}>{parts}</Space> : <Typography.Text type="secondary">无</Typography.Text>}
      <Typography.Text type="secondary">共 {d.evaluated} 条查询</Typography.Text>
    </Space>
  );
}

function TextCell({ text, kinds }: { text: string | null; kinds: string[] }) {
  if (!text) return <Typography.Text type="secondary">—</Typography.Text>;
  return (
    <Wrap>
      {text}
      {kinds.length > 0 && <Typography.Text type="secondary">（{kinds.join('、')}）</Typography.Text>}
    </Wrap>
  );
}

function EvidenceTable({ row }: { row: PairRow }) {
  const side = (e: PairEvidence) => (e.from === 'A' ? row.aId : row.bId);
  const otherSide = (e: PairEvidence) => (e.from === 'A' ? row.bId : row.aId);
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Table
        size="small"
        rowKey={(_, i) => String(i)}
        pagination={false}
        dataSource={row.evidence}
        columns={[
          {
            title: '结果',
            key: 'type',
            width: 100,
            render: (_: unknown, e: PairEvidence) => <Tag color={EVIDENCE_COLORS[e.type]}>{e.typeLabel}</Tag>,
          },
          {
            title: '查询文本',
            key: 'text',
            render: (_: unknown, e: PairEvidence) => (
              <Space direction="vertical" size={0}>
                <Typography.Text type="secondary">
                  {e.type === 'identical' ? `${row.aId} 与 ${row.bId} 都有` : `来自 ${side(e)}${e.column ? ` · 查询列「${e.column}」` : ''}`}
                </Typography.Text>
                <TextCell text={e.text} kinds={e.kinds} />
              </Space>
            ),
          },
          {
            title: <Tooltip title="查询所属 ID 的得分（列内留一法：只比本查询列的文本，不含查询自身）；悬停看是哪条文本">本 ID 得分</Tooltip>,
            key: 'ownScore',
            width: 100,
            render: (_: unknown, e: PairEvidence) => (
              e.ownScore === null ? '—' : <Tooltip title={e.ownText ? `最相近的本 ID 文本：${e.ownText}` : ''}>{num(e.ownScore)}</Tooltip>
            ),
          },
          {
            title: '对方最相近的文本',
            key: 'otherText',
            render: (_: unknown, e: PairEvidence) => (
              <Space direction="vertical" size={0}>
                {e.type !== 'identical' && <Typography.Text type="secondary">{otherSide(e)}</Typography.Text>}
                <TextCell text={e.otherText} kinds={e.otherKinds} />
              </Space>
            ),
          },
          { title: '对方得分', key: 'otherScore', width: 90, render: (_: unknown, e: PairEvidence) => num(e.otherScore) },
          {
            title: <Tooltip title="本 ID 得分 − 对方得分；负数即误判">领先幅度</Tooltip>,
            key: 'margin',
            width: 90,
            render: (_: unknown, e: PairEvidence) => num(e.margin),
          },
        ]}
      />
      {row.evidenceTotal > row.evidence.length && (
        <Typography.Text type="secondary">共 {row.evidenceTotal} 组冲突文本，这里列出最典型的 {row.evidence.length} 组</Typography.Text>
      )}
    </Space>
  );
}

function rulesText(s: PairsSummary, useEquivalence: boolean): string {
  const optional = s.lowMarginPct <= 0
    ? '酌情处理未启用（领先幅度分位为 0）。'
    : s.lowMarginMax === null
      ? '没有判对的查询，酌情处理为空。'
      : `酌情处理：没有误判，但有判对的查询第二名是对方，且领先幅度 ≤ ${num(s.lowMarginMax)}（全部判对查询中最低的 ${s.lowMarginPct}%）。`;
  return [
    `必须处理：两个 ID 有完全相同的文本、有查询无法区分（得分相同）、双向都有误判，或一方 ≥ ${s.wrongRatePct}% 的查询被认成对方。`,
    '建议处理：其余有误判的。',
    optional,
    'A 为问题较重的一方。',
    useEquivalence ? '等价 ID 之间不成对。' : '',
  ].join('');
}

export default function PairsView({ taskId, runId, summary: s, useEquivalence }: Props) {
  const [tier, setTier] = useState<PairTier | 'all'>('all');
  const [q, setQ] = useState('');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [data, setData] = useState<{ total: number; rows: PairRow[] } | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [exporting, setExporting] = useState(false);

  useEffect(() => { setTier('all'); setQ(''); setPage(1); }, [taskId, runId]);

  const load = useCallback(() => {
    setLoading(true);
    getRawItems<PairRow>(taskId, runId, 'pairs', page, pageSize, q, tier === 'all' ? undefined : { tier })
      .then((d) => { setData({ total: d.total, rows: d.rows }); setError(''); })
      .catch((e) => setError((e as Error).message))
      .finally(() => setLoading(false));
  }, [taskId, runId, page, pageSize, q, tier]);

  useEffect(() => { load(); }, [load]);

  const doExport = () => {
    setExporting(true);
    exportItems(taskId, runId, 'pairs', q, tier === 'all' ? undefined : { tier })
      .catch((e) => message.error(`导出失败：${(e as Error).message}`))
      .finally(() => setExporting(false));
  };

  const pickTier = (v: PairTier | 'all') => { setTier(v); setPage(1); };

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Space wrap>
        <Typography.Text strong>
          {s.ids} 个 ID 中有 {s.involvedIds} 个涉及混淆：
        </Typography.Text>
        <Segmented<PairTier | 'all'>
          value={tier}
          onChange={pickTier}
          options={[
            { value: 'all', label: `全部 ${s.total} 对` },
            ...(['must', 'suggest', 'optional'] as PairTier[]).map((t) => ({ value: t, label: `${TIER_TAGS[t].label} ${s[t]} 对` })),
          ]}
        />
        {s.sharedTexts > 0 && (
          <Typography.Text type="danger">另有 {s.sharedTexts} 条文本被 3 个及以上 ID 共用（涉及 {s.sharedTextIds} 个 ID，见下方）</Typography.Text>
        )}
      </Space>
      <Typography.Text type="secondary">{rulesText(s, useEquivalence)}</Typography.Text>

      <Space wrap style={{ width: '100%', justifyContent: 'flex-end' }}>
        <Input.Search
          key={runId}
          allowClear
          placeholder="关键词筛选（ID、名称、建议动作等任一列包含）"
          style={{ width: 320 }}
          onSearch={(v) => { setPage(1); setQ(v.trim()); }}
        />
        <Button icon={<DownloadOutlined />} loading={exporting} onClick={doExport}>
          导出 CSV{q || tier !== 'all' ? '（当前筛选）' : ''}
        </Button>
      </Space>
      {error && <Alert type="error" showIcon message={error} />}
      <Table
        size="small"
        rowKey={(r: PairRow) => JSON.stringify([r.aId, r.bId])}
        loading={loading}
        dataSource={data?.rows || []}
        scroll={{ x: 'max-content' }}
        locale={{ emptyText: s.total ? '没有符合筛选条件的 ID 对' : '没有易混淆的 ID 对' }}
        expandable={{ expandedRowRender: (r: PairRow) => <EvidenceTable row={r} />, rowExpandable: (r: PairRow) => r.evidence.length > 0 }}
        pagination={{
          current: page,
          pageSize,
          total: data?.total || 0,
          showSizeChanger: true,
          pageSizeOptions: [20, 50, 100, 200],
          showTotal: (t) => `共 ${t} 对`,
          onChange: (p, ps) => { setPage(ps !== pageSize ? 1 : p); setPageSize(ps); },
        }}
        columns={[
          {
            title: '级别',
            key: 'tier',
            width: 90,
            render: (_: unknown, r: PairRow) => <Tag color={TIER_TAGS[r.tier].color}>{r.tierLabel}</Tag>,
          },
          {
            title: '诊断',
            key: 'diagnosis',
            render: (_: unknown, r: PairRow) => (
              <Space direction="vertical" size={0}>
                <Typography.Text>{r.diagnosisLabel}</Typography.Text>
                {r.identical > 0 && <Typography.Text type="secondary">相同文本 {r.identical} 条</Typography.Text>}
              </Space>
            ),
          },
          { title: 'ID A', key: 'a', render: (_: unknown, r: PairRow) => <IdCell id={r.aId} name={r.aName} pairs={r.aPairs} /> },
          { title: 'ID B', key: 'b', render: (_: unknown, r: PairRow) => <IdCell id={r.bId} name={r.bName} pairs={r.bPairs} /> },
          {
            title: <Tooltip title="A 的查询（列内留一法，各查询列合计）被判给 B 的情况">A 的查询 → B</Tooltip>,
            key: 'ab',
            render: (_: unknown, r: PairRow) => <DirectionCell d={r.ab} />,
          },
          {
            title: <Tooltip title="B 的查询（列内留一法，各查询列合计）被判给 A 的情况">B 的查询 → A</Tooltip>,
            key: 'ba',
            render: (_: unknown, r: PairRow) => <DirectionCell d={r.ba} />,
          },
          {
            title: <Tooltip title="冲突文本在 A、B 两侧分别属于哪一列">冲突列</Tooltip>,
            key: 'conflict',
            render: (_: unknown, r: PairRow) => (
              <Space direction="vertical" size={0}>
                {r.conflict.map((c) => (
                  <Typography.Text key={`${c.a}|${c.b}`}>{c.a} ↔ {c.b}{r.conflict.length > 1 ? <Typography.Text type="secondary">（{c.count}）</Typography.Text> : null}</Typography.Text>
                ))}
              </Space>
            ),
          },
          { title: '建议动作', key: 'action', render: (_: unknown, r: PairRow) => <Wrap width={240}>{r.action}</Wrap> },
        ]}
      />

      {s.sharedTexts > 0 && (
        <Card size="small" title={`多 ID 共用文本：${s.sharedTexts} 条（涉及 ${s.sharedTextIds} 个 ID）`}>
          <DetailTable
            taskId={taskId}
            runId={runId}
            check="sharedTexts"
            description="同一条文本挂在 3 个及以上 ID 下，靠向量无法区分：确认应归属哪个 ID，其余改写成各自专属的说法。以它为查询的留一法结果不计入上面的 ID 对。"
          />
        </Card>
      )}
    </Space>
  );
}
