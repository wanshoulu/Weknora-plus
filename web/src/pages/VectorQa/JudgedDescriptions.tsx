/** 判定结果汇总（留一法与库外评测共用）：查询数、正确 / 误判 / 无法区分、准确率与领先幅度分布 */
import { Descriptions } from 'antd';
import type { Judged } from '@/api/vectorQa';
import { num, pct } from './lib';

export default function JudgedDescriptions({ s, topLabel = '第一名准确率' }: { s: Judged; topLabel?: string }) {
  return (
    <Descriptions
      bordered
      size="small"
      column={3}
      items={[
        { key: 'queries', label: '查询数', children: s.queries },
        { key: 'evaluated', label: '参与评测', children: s.evaluated },
        { key: 'notEvaluable', label: '无法评测（候选中没有正确 ID）', children: s.notEvaluable },
        { key: 'correct', label: '正确', children: s.correct },
        { key: 'wrong', label: '误判', children: s.wrong },
        { key: 'indistinguishable', label: '无法区分（得分相同）', children: s.indistinguishable },
        { key: 'accuracy', label: `${topLabel}（正确 / 参与评测）`, children: pct(s.accuracy) },
        { key: 'topk', label: `前 ${s.topK} 名召回率`, children: pct(s.topkRecall) },
        { key: 'indRate', label: '无法区分率', children: pct(s.indistinguishableRate) },
        { key: 'mMean', label: '领先幅度 平均值', children: num(s.margin.mean) },
        { key: 'mP5', label: '领先幅度 5% / 10% 分位', children: `${num(s.margin.p5)} / ${num(s.margin.p10)}` },
        { key: 'mMedian', label: '领先幅度 中位数', children: num(s.margin.median) },
      ]}
    />
  );
}
