/**
 * 字段配置中的「意图节点」：选意图标记列，填表示「是意图」的取值（输入后回车，同分隔符），其余取值（含空）都是非意图节点。
 * 运行参数「排除非意图节点」开启时，非意图节点既不作查询也不作候选。意图设置不影响文本与向量，向量化后仍可修改。
 */
import { useEffect, useRef, type ReactNode } from 'react';
import { Card, Form, Select, Space, Tag, Typography } from 'antd';
import type { IntentSetting, IntentSummary } from '@/api/vectorQa';
import HelpLabel from './HelpLabel';

// 选了意图标记列而取值为空时，从该列实际出现的取值中自动填入这些（与 tools/vector-qa/texts.js 一致）
const INTENT_YES_VALUES = ['是', 'Y', 'y', 'Yes', 'yes', 'YES', 'TRUE', 'true', '1'];
/** 早于意图设置的配置：表头有这些列时预选为意图标记列 */
export const INTENT_COLUMNS = ['是否为意图', '是否意图'];

interface Props {
  headers: string[];
  idColumn: string;
  value: IntentSetting;
  onChange: (v: IntentSetting) => void;
  /** 当前设置的汇总（dryRun 结果）；未选列时为 null */
  summary: IntentSummary | null | undefined;
  disabled?: boolean;
  /** 卡片右上角（向量化后单独保存意图设置的按钮） */
  extra?: ReactNode;
  children?: ReactNode;
}

export function intentSummaryText(s: IntentSummary): string {
  return `意图节点 ${s.intentIds} 个；非意图节点 ${s.nonIntentIds} 个 ID${s.nonIntentTexts !== null ? ` / ${s.nonIntentTexts} 条文本` : ''}`;
}

export default function IntentCard({ headers, idColumn, value, onChange, summary, disabled, extra, children }: Props) {
  // 待自动填取值的列：挂载时已选列但没有取值（旧配置预选），或刚换了列
  const pendingFill = useRef<string | null>(value.intentColumn && !value.intentValues.length ? value.intentColumn : null);

  useEffect(() => {
    if (!summary || !pendingFill.current || summary.column !== pendingFill.current) return;
    pendingFill.current = null;
    if (value.intentValues.length) return;
    const present = new Set(summary.valueCounts.map((v) => v.value));
    const fill = INTENT_YES_VALUES.filter((v) => present.has(v));
    if (fill.length) onChange({ ...value, intentValues: fill });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [summary]);

  const chosen = new Set(value.intentValues);
  const toggle = (v: string) =>
    onChange({ ...value, intentValues: chosen.has(v) ? value.intentValues.filter((x) => x !== v) : [...value.intentValues, v] });
  const shown = summary && summary.column === value.intentColumn ? summary : null;

  return (
    <Card size="small" title="意图节点" extra={extra}>
      <Space direction="vertical" style={{ width: '100%' }}>
        <Form layout="inline" style={{ rowGap: 12 }}>
          <Form.Item
            label={<HelpLabel label="意图标记列" help="标记每行是否为意图节点的列（如「是否为意图」）。不选则不区分，全部节点参与质检" />}
          >
            <Select
              style={{ width: 200 }}
              value={value.intentColumn || undefined}
              disabled={disabled}
              options={headers.filter((h) => h !== idColumn).map((h) => ({ label: h, value: h }))}
              allowClear
              showSearch
              placeholder="不区分（全部参与）"
              onChange={(v: string | undefined) => {
                pendingFill.current = v || null;
                onChange({ intentColumn: v || '', intentValues: [] });
              }}
            />
          </Form.Item>
          {value.intentColumn && (
            <Form.Item
              label={
                <HelpLabel
                  label="意图取值"
                  help="单元格（去掉首尾空格后）等于这些值的 ID 是意图节点，其余取值（含空、否、待确认等）都是非意图节点。输入后回车，可填多个；也可点下方的取值加入或移出"
                />
              }
              required
            >
              <Select
                mode="tags"
                style={{ width: 240 }}
                value={value.intentValues}
                disabled={disabled}
                open={false}
                placeholder="如 是、Y"
                onChange={(v: string[]) => onChange({ ...value, intentValues: v })}
              />
            </Form.Item>
          )}
        </Form>
        {shown && (
          <>
            <Space size={[4, 4]} wrap>
              <Typography.Text type="secondary">该列取值（ID 数）：</Typography.Text>
              {shown.valueCounts.map((v) =>
                v.value ? (
                  <Tag.CheckableTag
                    key={v.value}
                    checked={chosen.has(v.value)}
                    onChange={() => !disabled && toggle(v.value)}
                    style={{ border: '1px solid #d9d9d9' }}
                  >
                    {v.value} {v.count}
                  </Tag.CheckableTag>
                ) : (
                  <Tag key="">（空）{v.count}</Tag>
                ),
              )}
              {shown.distinctValues > shown.valueCounts.length && (
                <Typography.Text type="secondary">另有 {shown.distinctValues - shown.valueCounts.length} 种取值未列出</Typography.Text>
              )}
            </Space>
            <Typography.Text>
              {intentSummaryText(shown)}
              <Typography.Text type="secondary">（运行时开启「排除非意图节点」则不参与质检）</Typography.Text>
            </Typography.Text>
          </>
        )}
        {children}
      </Space>
    </Card>
  );
}
