/**
 * 留一法（列内）页签：先给结论——第一名准确率、前 k 名召回、判错条数、问法全错的 ID 数，加一条「结果构成」条；
 * 再分两种看法：按 ID 看（默认；按体检分级筛选，展开看该 ID 每条问法的结果）、按问法看（按结果筛选，展开看前 k 名）。
 * 多个查询列时按列名切换，每列单独统计。表格走 /items?format=raw，导出与当前筛选一致。
 * 早于按 ID 体检的运行没有 idTiers / wrongByRank / confusedWith：构成条不拆误判名次，按 ID 看不分级。
 */
import { useState, type ReactNode } from 'react';
import { Alert, Collapse, Input, Progress, Segmented, Space, Statistic, Table, Tag, Tooltip, Typography } from 'antd';
import type { IdTier, LooByIdRow, LooColumn, LooRow, LooStatus } from '@/api/vectorQa';
import JudgedDescriptions from './JudgedDescriptions';
import { ExportButton, IdName, useRawItems, Wrap } from './rawItems';
import { num, pct } from './lib';

const STATUS_TAGS: Record<LooStatus, { label: string; color: string }> = {
  wrong: { label: '误判', color: 'red' },
  indistinguishable: { label: '无法区分', color: 'volcano' },
  not_evaluable: { label: '无法评测', color: 'default' },
  correct: { label: '正确', color: 'green' },
};

const ID_TIERS: IdTier[] = ['zero', 'low', 'partial', 'full', 'none'];
const ID_TIER_COLORS: Record<IdTier, string> = { zero: 'red', low: 'volcano', partial: 'orange', full: 'green', none: 'default' };

function idTierLabel(tier: IdTier, lowPct: number): string {
  return { zero: '全错', low: `准确率 < ${lowPct}%`, partial: '部分错', full: '全对', none: '无法评测' }[tier];
}

function MarginText({ v }: { v: number | null }) {
  if (v === null) return <Typography.Text type="secondary">—</Typography.Text>;
  return <Typography.Text type={v < 0 ? 'danger' : undefined}>{num(v)}</Typography.Text>;
}

// ── 结果构成条 ──

interface Segment { key: string; label: string; count: number; color: string; help: string }

function segmentsOf(l: LooColumn): Segment[] {
  const r = l.wrongByRank;
  const beyond = Math.max(2, l.topK);
  const wrong: Segment[] = r
    ? [
        { key: 'second', label: '误判·正确 ID 排第 2', count: r.second, color: '#ffa940', help: '差一点就对：自己的 ID 紧随其后' },
        ...(l.topK >= 3
          ? [{ key: 'withinTopK', label: `误判·排第 3～${l.topK}`, count: r.withinTopK, color: '#fa541c', help: `自己的 ID 仍在前 ${l.topK} 名，计入前 k 名召回` }]
          : []),
        { key: 'beyondTopK', label: `误判·${beyond} 名以外`, count: r.beyondTopK, color: '#a8071a', help: '自己的 ID 排得很靠后：这条问法更像别的 ID' },
      ]
    : [{ key: 'wrong', label: '误判', count: l.wrong, color: '#f5222d', help: '排第一的是其他 ID' }];
  return [
    { key: 'correct', label: '正确', count: l.correct, color: '#52c41a', help: '排第一的是自己的 ID' },
    ...wrong,
    { key: 'indistinguishable', label: '无法区分', count: l.indistinguishable, color: '#9254de', help: '自己的 ID 与其他 ID 得分相同' },
    { key: 'notEvaluable', label: '无法评测', count: l.notEvaluable, color: '#d9d9d9', help: '本 ID 在本列只有这 1 条，留出后没有同 ID 的候选，不计入准确率' },
  ];
}

function CompositionBar({ l }: { l: LooColumn }) {
  const segs = segmentsOf(l);
  const total = l.queries || 1;
  return (
    <Space direction="vertical" size={4} style={{ width: '100%' }}>
      <div style={{ display: 'flex', height: 18, borderRadius: 4, overflow: 'hidden', background: '#f5f5f5' }}>
        {segs.filter((s) => s.count > 0).map((s) => (
          <Tooltip key={s.key} title={`${s.label}：${s.count} 条（占全部查询的 ${pct(s.count / total)}）。${s.help}`}>
            <div style={{ width: `${(s.count / total) * 100}%`, minWidth: 2, background: s.color }} />
          </Tooltip>
        ))}
      </div>
      <Space wrap size={[16, 4]}>
        {segs.map((s) => (
          <Tooltip key={s.key} title={s.help}>
            <span style={{ fontSize: 12, cursor: 'help' }}>
              <span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 2, background: s.color, marginRight: 4 }} />
              {s.label} {s.count}
            </span>
          </Tooltip>
        ))}
      </Space>
    </Space>
  );
}

/** 一句话结论：判对多少、误判离对有多远、先看哪些 ID */
function Verdict({ l }: { l: LooColumn }) {
  const r = l.wrongByRank;
  const t = l.idTiers;
  const lines: ReactNode[] = [`${l.evaluated} 条问法参与评测，${l.correct} 条判对（${pct(l.accuracy)}）。`];
  if (r && l.wrong) {
    lines.push(
      `误判的 ${l.wrong} 条里，${r.second} 条自己的 ID 排第 2（差一点就对，补充有区分度的说法即可），`
      + `${r.beyondTopK} 条排在 ${Math.max(2, l.topK)} 名以外（这条问法更像别的 ID，可能写偏或挂错）。`,
    );
  }
  if (t && t.zero + t.low > 0) {
    lines.push(
      <Typography.Text key="ids" strong>
        {t.zero} 个 ID 的问法全部判错{t.low ? `、${t.low} 个准确率低于 ${t.lowAccuracyPct}%` : ''}：建议先从这些 ID 看起，对照「主要被认成」的 ID 看说法是否重叠。
      </Typography.Text>,
    );
  }
  return <Typography.Paragraph style={{ marginBottom: 0 }}>{lines}</Typography.Paragraph>;
}

// ── 逐条问法 ──

function ResultCell({ r }: { r: LooRow }) {
  const hint = r.status === 'wrong' && r.rank !== null
    ? `自己的 ID 排第 ${r.rank}`
    : r.status === 'indistinguishable'
      ? '与其他 ID 同分'
      : r.status === 'not_evaluable'
        ? '本列没有同 ID 候选'
        : '';
  return (
    <Space direction="vertical" size={0}>
      <Tag color={STATUS_TAGS[r.status].color}>{STATUS_TAGS[r.status].label}</Tag>
      {hint && <Typography.Text type="secondary" style={{ fontSize: 12 }}>{hint}</Typography.Text>}
    </Space>
  );
}

/** 前 k 名（按 ID 汇总后的得分），自己的 ID 高亮 */
function TopK({ r }: { r: LooRow }) {
  return (
    <Space direction="vertical" size={2}>
      <Typography.Text type="secondary">前 {r.topk.length} 名（按 ID 汇总后的得分；文本为该 ID 最相近的一条）</Typography.Text>
      {r.topk.map((t, i) => {
        const own = t.id === r.correctId;
        return (
          <span key={t.id}>
            {i + 1}. <Typography.Text strong={own} type={own ? 'success' : undefined}>{t.id}</Typography.Text>{' '}
            <Typography.Text type="secondary">{t.name}</Typography.Text> · {num(t.score)} · {t.text}
            {own && <Tag color="green" style={{ marginLeft: 6 }}>本 ID</Tag>}
          </span>
        );
      })}
      {r.rank !== null && r.rank > r.topk.length && <Typography.Text type="danger">自己的 ID 排第 {r.rank}，不在前 {r.topk.length} 名</Typography.Text>}
    </Space>
  );
}

function queryTableColumns(showId: boolean) {
  return [
    { title: '结果', key: 'status', width: 120, render: (_: unknown, r: LooRow) => <ResultCell r={r} /> },
    ...(showId ? [{ title: '所属 ID', key: 'id', render: (_: unknown, r: LooRow) => <IdName id={r.id} name={r.name} /> }] : []),
    { title: '问法', key: 'text', render: (_: unknown, r: LooRow) => <Wrap width={260}>{r.text}</Wrap> },
    {
      title: <Tooltip title="排第一的其他 ID（误判时就是被认成的 ID）、得分，及其中与这条问法最相近的文本">最像的其他 ID</Tooltip>,
      key: 'other',
      render: (_: unknown, r: LooRow) => (r.bestOtherId ? (
        <Space direction="vertical" size={0}>
          <span><Typography.Text strong>{r.bestOtherId}</Typography.Text> <Typography.Text type="secondary">{r.bestOtherName}</Typography.Text> · {num(r.bestOtherScore)}</span>
          <Wrap><Typography.Text type="secondary">{r.bestOtherText}</Typography.Text></Wrap>
        </Space>
      ) : <Typography.Text type="secondary">—</Typography.Text>),
    },
    {
      title: <Tooltip title="自己的 ID 的得分，及本列中同 ID 与这条问法最相近的文本（不含问法自身）">本 ID 最像</Tooltip>,
      key: 'own',
      render: (_: unknown, r: LooRow) => (r.correctText ? (
        <Space direction="vertical" size={0}>
          <span>{num(r.correctScore)}</span>
          <Wrap><Typography.Text type="secondary">{r.correctText}</Typography.Text></Wrap>
        </Space>
      ) : <Typography.Text type="secondary">本列没有同 ID 的其他文本</Typography.Text>),
    },
    {
      title: <Tooltip title="本 ID 得分 − 最像的其他 ID 得分；负数即误判">领先幅度</Tooltip>,
      key: 'margin',
      width: 90,
      render: (_: unknown, r: LooRow) => <MarginText v={r.margin} />,
    },
  ];
}

const queryRowKey = (r: LooRow) => JSON.stringify([r.id, r.text]);

/** 按 ID 看的展开行：该 ID 在本列的每条问法 */
function IdQueries({ taskId, runId, column, id }: { taskId: string; runId: string; column: string; id: string }) {
  const { data, loading, error } = useRawItems<LooRow>(taskId, runId, 'loo', 1, 500, '', { column, id });
  if (error) return <Alert type="error" showIcon message={error} />;
  return (
    <Table
      size="small"
      rowKey={queryRowKey}
      loading={loading}
      pagination={false}
      dataSource={data?.rows || []}
      columns={queryTableColumns(false)}
      expandable={{ expandedRowRender: (r: LooRow) => <TopK r={r} />, rowExpandable: (r: LooRow) => r.topk.length > 0 }}
    />
  );
}

type StatusFilter = LooStatus | 'all';

function ByQueryTable({ taskId, runId, l }: { taskId: string; runId: string; l: LooColumn }) {
  const [status, setStatus] = useState<StatusFilter>(l.wrong ? 'wrong' : l.indistinguishable ? 'indistinguishable' : 'all');
  const [q, setQ] = useState('');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const filters = { column: l.column, ...(status === 'all' ? {} : { status }) };
  const { data, loading, error } = useRawItems<LooRow>(taskId, runId, 'loo', page, pageSize, q, filters);
  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Space wrap style={{ width: '100%', justifyContent: 'space-between' }}>
        <Segmented<StatusFilter>
          value={status}
          onChange={(v) => { setStatus(v); setPage(1); }}
          options={[
            { value: 'wrong', label: `误判 ${l.wrong}` },
            { value: 'indistinguishable', label: `无法区分 ${l.indistinguishable}` },
            { value: 'not_evaluable', label: `无法评测 ${l.notEvaluable}` },
            { value: 'correct', label: `正确 ${l.correct}` },
            { value: 'all', label: `全部 ${l.queries}` },
          ]}
        />
        <Space>
          <Input.Search allowClear placeholder="关键词筛选（问法、ID、名称等）" style={{ width: 280 }} onSearch={(v) => { setPage(1); setQ(v.trim()); }} />
          <ExportButton taskId={taskId} runId={runId} check="loo" q={q} filters={filters} filtered={!!q || status !== 'all'} />
        </Space>
      </Space>
      {error && <Alert type="error" showIcon message={error} />}
      <Table
        size="small"
        rowKey={queryRowKey}
        loading={loading}
        dataSource={data?.rows || []}
        scroll={{ x: 'max-content' }}
        columns={queryTableColumns(true)}
        expandable={{ expandedRowRender: (r: LooRow) => <TopK r={r} />, rowExpandable: (r: LooRow) => r.topk.length > 0 }}
        locale={{ emptyText: '没有符合筛选条件的问法' }}
        pagination={{
          current: page,
          pageSize,
          total: data?.total || 0,
          showSizeChanger: true,
          pageSizeOptions: [20, 50, 100, 200],
          showTotal: (t) => `共 ${t} 条`,
          onChange: (p, ps) => { setPage(ps !== pageSize ? 1 : p); setPageSize(ps); },
        }}
      />
    </Space>
  );
}

// ── 按 ID ──

type TierFilter = IdTier | 'all';

function defaultTier(l: LooColumn): TierFilter {
  const t = l.idTiers;
  if (!t) return 'all';
  return (['zero', 'low', 'partial'] as IdTier[]).find((k) => t[k] > 0) || 'all';
}

function ByIdTable({ taskId, runId, l }: { taskId: string; runId: string; l: LooColumn }) {
  const [tier, setTier] = useState<TierFilter>(() => defaultTier(l));
  const [q, setQ] = useState('');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const filters = { column: l.column, ...(tier === 'all' ? {} : { tier }) };
  const { data, loading, error } = useRawItems<LooByIdRow>(taskId, runId, 'looById', page, pageSize, q, filters);
  const t = l.idTiers;
  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Space wrap style={{ width: '100%', justifyContent: 'space-between' }}>
        {t ? (
          <Segmented<TierFilter>
            value={tier}
            onChange={(v) => { setTier(v); setPage(1); }}
            options={[
              ...ID_TIERS.map((k) => ({ value: k, label: `${idTierLabel(k, t.lowAccuracyPct)} ${t[k]}` })),
              { value: 'all' as const, label: `全部 ${ID_TIERS.reduce((n, k) => n + t[k], 0)}` },
            ]}
          />
        ) : (
          <Typography.Text type="secondary">按准确率从低到高排列</Typography.Text>
        )}
        <Space>
          <Input.Search allowClear placeholder="关键词筛选（ID、名称、被认成的 ID 等）" style={{ width: 280 }} onSearch={(v) => { setPage(1); setQ(v.trim()); }} />
          <ExportButton taskId={taskId} runId={runId} check="looById" q={q} filters={filters} filtered={!!q || tier !== 'all'} />
        </Space>
      </Space>
      {t && (
        <Typography.Text type="secondary">
          全错：本列问法全部判给了别的 ID；准确率 &lt; {t.lowAccuracyPct}%：有判对的，但不到这个比例；部分错：其余有判错的。
          同级内按平均领先幅度从低到高排列。展开一行看该 ID 每条问法的结果。
        </Typography.Text>
      )}
      {error && <Alert type="error" showIcon message={error} />}
      <Table
        size="small"
        rowKey="id"
        loading={loading}
        dataSource={data?.rows || []}
        scroll={{ x: 'max-content' }}
        locale={{ emptyText: '没有符合筛选条件的 ID' }}
        expandable={{
          expandedRowRender: (r: LooByIdRow) => <IdQueries taskId={taskId} runId={runId} column={l.column} id={r.id} />,
          rowExpandable: (r: LooByIdRow) => r.queries > 0,
        }}
        pagination={{
          current: page,
          pageSize,
          total: data?.total || 0,
          showSizeChanger: true,
          pageSizeOptions: [20, 50, 100, 200],
          showTotal: (n) => `共 ${n} 个 ID`,
          onChange: (p, ps) => { setPage(ps !== pageSize ? 1 : p); setPageSize(ps); },
        }}
        columns={[
          { title: '功能 ID', key: 'id', render: (_: unknown, r: LooByIdRow) => <IdName id={r.id} name={r.name} /> },
          ...(t
            ? [{
                title: '体检',
                key: 'tier',
                width: 120,
                render: (_: unknown, r: LooByIdRow) => (r.tier ? <Tag color={ID_TIER_COLORS[r.tier]}>{idTierLabel(r.tier, t.lowAccuracyPct)}</Tag> : null),
              }]
            : []),
          {
            title: <Tooltip title="本列问法中判对的条数 / 参与评测的条数">判对</Tooltip>,
            key: 'correct',
            width: 170,
            render: (_: unknown, r: LooByIdRow) => {
              if (!r.evaluated) return <Typography.Text type="secondary">无法评测 {r.notEvaluable} 条</Typography.Text>;
              const a = r.accuracy ?? 0;
              return (
                <Space direction="vertical" size={0} style={{ width: 140 }}>
                  <span>{r.correct} / {r.evaluated}</span>
                  <Progress
                    percent={Math.round(a * 100)}
                    size="small"
                    showInfo={false}
                    strokeColor={a >= 1 ? '#52c41a' : a > 0 ? '#fa8c16' : '#f5222d'}
                    trailColor={a > 0 ? undefined : '#ffccc7'}
                    style={{ margin: 0 }}
                  />
                  {(r.indistinguishable > 0 || r.notEvaluable > 0) && (
                    <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                      {[r.indistinguishable ? `无法区分 ${r.indistinguishable}` : '', r.notEvaluable ? `无法评测 ${r.notEvaluable}` : ''].filter(Boolean).join('，')}
                    </Typography.Text>
                  )}
                </Space>
              );
            },
          },
          {
            title: <Tooltip title="判错（误判或无法区分）时排第一的其他 ID，按次数取前 3 个">主要被认成</Tooltip>,
            key: 'confusedWith',
            render: (_: unknown, r: LooByIdRow) => (r.confusedWith && r.confusedWith.length ? (
              <Space direction="vertical" size={0}>
                {r.confusedWith.map((c) => (
                  <Wrap key={c.id} width={260}>
                    <Typography.Text strong>{c.id}</Typography.Text> <Typography.Text type="secondary">{c.name}</Typography.Text> × {c.count}
                  </Wrap>
                ))}
              </Space>
            ) : <Typography.Text type="secondary">—</Typography.Text>),
          },
          {
            title: <Tooltip title="本 ID 得分 − 其他 ID 最高得分，按参与评测的问法平均；负数表示整体被别的 ID 压过">平均领先幅度</Tooltip>,
            key: 'meanMargin',
            width: 110,
            render: (_: unknown, r: LooByIdRow) => <MarginText v={r.meanMargin} />,
          },
        ]}
      />
    </Space>
  );
}

// ── 页签 ──

export default function LooView({ taskId, runId, columns, useEquivalence }: { taskId: string; runId: string; columns: LooColumn[]; useEquivalence: boolean }) {
  const [picked, setPicked] = useState(columns[0]?.column);
  const [view, setView] = useState<'byId' | 'byQuery'>('byId');
  const l = columns.find((x) => x.column === picked) || columns[0];
  if (!l) return <Alert type="info" showIcon message="这次运行没有查询字段" />;
  const c = l.coverage;
  const t = l.idTiers;
  const evaluatedIds = t ? t.zero + t.low + t.partial + t.full : null;
  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      {columns.length > 1 && (
        <Segmented
          value={l.column}
          options={columns.map((x) => ({ value: x.column, label: `${x.column} · ${pct(x.accuracy)}` }))}
          onChange={(v) => setPicked(v as string)}
        />
      )}
      <Typography.Text type="secondary">
        查询列「{l.column}」：本列每条问法依次拿出来当查询，在本列其余文本里找最像的 ID，看排第一的是不是它自己的 ID。
        {columns.length > 1 ? '每个查询列单独统计。' : ''}
      </Typography.Text>
      {/* 等价 ID 中与查询完全相同的文本一并留出；早于这一口径的运行没有计数，命中自己的副本也算对 */}
      {useEquivalence && l.equivalentCopies === undefined && (
        <Alert
          type="warning"
          showIcon
          message="这次运行早于「等价 ID 副本一并留出」的口径，准确率可能偏高"
          description="当时查询会命中自己在等价 ID 中的完全相同文本（余弦 1）而被判对。在运行记录中对这次运行点「套用参数」，再点「发起库内质检」重新运行，即可得到修正后的结果。"
        />
      )}
      {useEquivalence && !!l.equivalentCopies && (
        <Typography.Text type="secondary">
          使用等价 ID 清单：{l.equivalentCopies} 条问法在等价 ID 中有完全相同的文本，作查询时已一并留出（不能靠命中自己的副本判对）。
        </Typography.Text>
      )}
      <Space size={48} wrap>
        <Statistic title="第一名准确率" value={pct(l.accuracy)} />
        <Statistic title={`前 ${l.topK} 名召回`} value={pct(l.topkRecall)} />
        <Statistic
          title="判错（误判 + 无法区分）"
          value={l.wrong + l.indistinguishable}
          suffix={<Typography.Text type="secondary" style={{ fontSize: 14 }}>/ {l.evaluated} 条</Typography.Text>}
          valueStyle={{ color: l.wrong + l.indistinguishable ? '#cf1322' : undefined }}
        />
        {t && (
          <Statistic
            title="问法全部判错的 ID"
            value={t.zero}
            suffix={<Typography.Text type="secondary" style={{ fontSize: 14 }}>/ {evaluatedIds} 个</Typography.Text>}
            valueStyle={{ color: t.zero ? '#cf1322' : undefined }}
          />
        )}
      </Space>
      <CompositionBar l={l} />
      <Verdict l={l} />
      <Typography.Text type="secondary">
        统计范围：{c.ids} 个 ID 中，{c.noQuery} 个在本列没有文本，不参与；{c.singleQuery} 个在本列只有 1 条，留出后没有同 ID 的候选，计入无法评测
        {c.belowMin !== null ? `；${c.belowMin} 个少于 ${c.minQueries} 条` : ''}。准确率只统计参与评测的问法。
      </Typography.Text>
      <Collapse size="small" items={[{ key: 'more', label: '更多统计（领先幅度分布等）', children: <JudgedDescriptions s={l} /> }]} />
      <Segmented
        value={view}
        onChange={(v) => setView(v as 'byId' | 'byQuery')}
        options={[{ value: 'byId', label: '按 ID 看' }, { value: 'byQuery', label: '按问法看' }]}
      />
      {view === 'byId'
        ? <ByIdTable key={`${runId}|${l.column}`} taskId={taskId} runId={runId} l={l} />
        : <ByQueryTable key={`${runId}|${l.column}`} taskId={taskId} runId={runId} l={l} />}
    </Space>
  );
}
