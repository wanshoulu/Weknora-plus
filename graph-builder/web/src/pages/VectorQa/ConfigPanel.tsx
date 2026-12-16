/**
 * ② 字段配置（§4、§9）：选择工作表 / ID 列 / 名称列、空值占位词、字段表格、意图节点，
 * 「套用 v0.1 默认配置」，并用 dryRun 实时显示 §4.4 的规模表（不保存、不调用模型）。
 * 向量化后字段配置不能再改，但意图设置不影响向量，仍可单独修改并保存（putIntent）
 */
import { useEffect, useMemo, useRef, useState } from 'react';
import { DeleteOutlined, PlusOutlined } from '@ant-design/icons';
import { Alert, Button, Card, Checkbox, Form, Input, Select, Space, Spin, Table, Tooltip, Typography } from 'antd';
import { message } from '@/utils/antdStatic';
import {
  previewConfig,
  previewIntent,
  putConfig,
  putIntent,
  VectorQaApiError,
  type FieldConfig,
  type IntentSetting,
  type IntentSummary,
  type Preview,
  type TaskConfig,
  type TaskDetail,
  type Validation,
} from '@/api/vectorQa';
import ScaleTable, { ValidationAlerts } from './ScaleTable';
import HelpLabel from './HelpLabel';
import IntentCard, { INTENT_COLUMNS } from './IntentCard';

const EDITABLE = ['uploaded', 'configured', 'failed'];
const PREVIEW_DEBOUNCE_MS = 500;

/** 配置中的意图设置；早于意图设置的配置没有这两项，表头有「是否为意图」时预选这一列（取值由预览结果自动填入，保存后生效） */
function intentOf(task: TaskDetail, config: TaskConfig): IntentSetting {
  if (config.intentColumn !== undefined) return { intentColumn: config.intentColumn, intentValues: config.intentValues || [] };
  const headers = task.sheets.find((s) => s.name === config.sheet)?.headers || [];
  return { intentColumn: INTENT_COLUMNS.find((c) => headers.includes(c)) || '', intentValues: [] };
}

function initialConfig(task: TaskDetail): TaskConfig {
  const sheet = task.sheets.find((s) => s.headers.length) || task.sheets[0];
  const base = task.config || task.suggestedConfig || { sheet: sheet ? sheet.name : '', idColumn: '', nameColumn: '', emptyValues: ['无'], fields: [] };
  return { ...base, ...intentOf(task, base) };
}

const sameIntent = (a: IntentSetting, b: IntentSetting) =>
  a.intentColumn === b.intentColumn && JSON.stringify(a.intentValues) === JSON.stringify(b.intentValues);

interface Props {
  task: TaskDetail;
  onSaved: (task: TaskDetail) => void;
  /** 向量化后单独保存了意图设置（不切换步骤） */
  onIntentSaved: (task: TaskDetail) => void;
}

export default function ConfigPanel({ task, onSaved, onIntentSaved }: Props) {
  const editable = EDITABLE.includes(task.status);
  const [config, setConfig] = useState<TaskConfig>(() => initialConfig(task));
  const [live, setLive] = useState<{ validation: Validation; preview: Preview | null; intent: IntentSummary | null } | null>(null);
  const [previewing, setPreviewing] = useState(false);
  const [previewError, setPreviewError] = useState('');
  const [saving, setSaving] = useState(false);
  const seq = useRef(0);
  // 不可改字段配置时（向量化中 / 已生成 / 已中断），意图设置单独编辑、预览与保存
  const hasConfig = !!task.config;
  // null = 未改动，跟随已保存的配置（向量化前保存了配置、或保存意图设置后，自动取最新值）
  const [intentEdit, setIntentEdit] = useState<IntentSetting | null>(null);
  const intent = intentEdit || (task.config ? intentOf(task, task.config) : { intentColumn: '', intentValues: [] });
  const intentKey = JSON.stringify(intent);
  const [intentLive, setIntentLive] = useState<{ validation: Validation; intent: IntentSummary | null } | null>(null);
  const [intentSaving, setIntentSaving] = useState(false);
  const intentSeq = useRef(0);

  // 切换任务时重置
  useEffect(() => {
    setConfig(initialConfig(task));
    setLive(null);
    setPreviewError('');
    setIntentEdit(null);
    setIntentLive(null);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [task.taskId]);

  const headers = useMemo(() => task.sheets.find((s) => s.name === config.sheet)?.headers || [], [task.sheets, config.sheet]);
  const headerOptions = useMemo(() => headers.map((h) => ({ label: h, value: h })), [headers]);

  // 实时预览：配置变化 500ms 后发一次 dryRun；只采纳最后一次请求的结果
  useEffect(() => {
    if (!editable) return;
    const mine = ++seq.current;
    const timer = setTimeout(() => {
      setPreviewing(true);
      previewConfig(task.taskId, config)
        .then((r) => { if (mine === seq.current) { setLive({ validation: r.validation, preview: r.preview, intent: r.intent }); setPreviewError(''); } })
        .catch((e) => { if (mine === seq.current) setPreviewError((e as Error).message); })
        .finally(() => { if (mine === seq.current) setPreviewing(false); });
    }, PREVIEW_DEBOUNCE_MS);
    return () => clearTimeout(timer);
  }, [config, editable, task.taskId]);

  useEffect(() => {
    if (editable || !hasConfig) return;
    const mine = ++intentSeq.current;
    const timer = setTimeout(() => {
      previewIntent(task.taskId, intent)
        .then((r) => { if (mine === intentSeq.current) setIntentLive({ validation: r.validation, intent: r.intent }); })
        .catch((e) => {
          if (mine === intentSeq.current) setIntentLive({ validation: { ok: false, errors: [`预览失败：${(e as Error).message}`], warnings: [] }, intent: null });
        });
    }, PREVIEW_DEBOUNCE_MS);
    return () => clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [intentKey, editable, hasConfig, task.taskId]);

  const savedIntent: IntentSetting = { intentColumn: task.config?.intentColumn || '', intentValues: task.config?.intentValues || [] };
  const intentDirty = !sameIntent(intent, savedIntent);
  const saveIntent = () => {
    setIntentSaving(true);
    putIntent(task.taskId, intent)
      .then((r) => {
        message.success('意图设置已保存，之后发起的运行按新设置排除非意图节点');
        setIntentEdit(null);
        onIntentSaved(r.task);
      })
      .catch((e) => {
        const validation = e instanceof VectorQaApiError ? (e.details?.validation as Validation | undefined) : undefined;
        if (validation) setIntentLive((l) => ({ validation, intent: l ? l.intent : null }));
        message.error(`保存失败：${(e as Error).message}`);
      })
      .finally(() => setIntentSaving(false));
  };

  const patch = (p: Partial<TaskConfig>) => setConfig((c) => ({ ...c, ...p }));
  const patchField = (i: number, p: Partial<FieldConfig>) =>
    setConfig((c) => ({ ...c, fields: c.fields.map((f, j) => (j === i ? { ...f, ...p } : f)) }));

  const save = () => {
    setSaving(true);
    putConfig(task.taskId, config)
      .then((r) => {
        message.success('字段配置已保存');
        onSaved(r.task);
      })
      .catch((e) => {
        const validation = e instanceof VectorQaApiError ? (e.details?.validation as Validation | undefined) : undefined;
        if (validation) setLive((l) => ({ validation, preview: l ? l.preview : null, intent: l ? l.intent : null }));
        message.error(`保存失败：${(e as Error).message}`);
      })
      .finally(() => setSaving(false));
  };

  const columns = [
    {
      title: <HelpLabel label="列名" help="要向量化的表头列；每格按分隔符拆成一条或多条文本，同一 ID 内相同的文本只算一条" />,
      key: 'column',
      width: 220,
      render: (_: unknown, f: FieldConfig, i: number) => (
        <Select
          style={{ width: '100%' }}
          value={f.column || undefined}
          options={headerOptions}
          disabled={!editable}
          showSearch
          placeholder="选择列"
          onChange={(v: string) => patchField(i, { column: v, kind: f.kind && f.kind !== f.column ? f.kind : v })}
        />
      ),
    },
    {
      title: <HelpLabel label="类型名" help="这列文本在报告中的简称（如「关联问题」），用于最近邻组合、冲突列、文本来源等展示；默认同列名" />,
      key: 'kind',
      width: 160,
      render: (_: unknown, f: FieldConfig, i: number) => (
        <Input value={f.kind} disabled={!editable} placeholder="默认同列名" onChange={(e) => patchField(i, { kind: e.target.value })} />
      ),
    },
    {
      title: (
        <HelpLabel
          label="分隔符"
          help="按这些分隔符把一格拆成多条文本；留空表示整格算一条。输入后回车。要勾选「作查询」必须配置分隔符：留一法在列内比较，同一 ID 在这列要能拆出多条文本"
        />
      ),
      key: 'separators',
      width: 200,
      render: (_: unknown, f: FieldConfig, i: number) => (
        <Select
          mode="tags"
          style={{ width: '100%' }}
          value={f.separators}
          disabled={!editable}
          placeholder="整格算一条"
          open={false}
          // 清空分隔符时一并取消「作查询」
          onChange={(v: string[]) => patchField(i, { separators: v, ...(v.length ? {} : { asQuery: false }) })}
        />
      ),
    },
    {
      title: (
        <HelpLabel
          label="入库"
          help="这列文本是否进入候选库。候选库用于库外评测（测试集查询与候选库比对）和完全相同文本检查；不影响库内质检的留一法"
        />
      ),
      key: 'inLibrary',
      width: 80,
      align: 'center' as const,
      render: (_: unknown, f: FieldConfig, i: number) => (
        <Checkbox checked={f.inLibrary} disabled={!editable} onChange={(e) => patchField(i, { inLibrary: e.target.checked })} />
      ),
    },
    {
      title: (
        <HelpLabel
          label="作查询"
          help="列内留一法：这列的每条文本轮流作查询，只与同一列的其他文本比对，看能否找回自己的 ID；多个作查询的列分别计算。须先配置分隔符；同一 ID 在这列只有 1 条文本时，该查询记为无法评测"
        />
      ),
      key: 'asQuery',
      width: 90,
      align: 'center' as const,
      render: (_: unknown, f: FieldConfig, i: number) => (
        <Tooltip title={f.separators.length ? '' : '先配置分隔符：整格只算一条文本的列无法做列内留一法'}>
          <span>
            <Checkbox
              checked={f.asQuery}
              disabled={!editable || !f.separators.length}
              onChange={(e) => patchField(i, { asQuery: e.target.checked })}
            />
          </span>
        </Tooltip>
      ),
    },
    {
      title: '',
      key: 'op',
      width: 50,
      render: (_: unknown, _f: FieldConfig, i: number) => (
        <Button
          type="text"
          danger
          icon={<DeleteOutlined />}
          disabled={!editable}
          onClick={() => setConfig((c) => ({ ...c, fields: c.fields.filter((_x, j) => j !== i) }))}
        />
      ),
    },
  ];

  const shownValidation = editable ? live?.validation : task.validation;
  const shownPreview = editable ? live?.preview : task.preview;

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      {!editable && (
        <Alert
          type="info"
          showIcon
          message={
            task.status === 'ready'
              ? '向量已按这份配置生成，字段配置不能再改（想换字段，请用「复制为新任务」）；意图设置不影响向量，仍可在下方修改。'
              : `任务状态为「${task.status === 'embedding' ? '向量化中' : '已中断'}」，不能修改字段配置；意图设置仍可在下方修改。`
          }
        />
      )}
      <Card size="small" title="基本设置">
        <Form layout="inline" style={{ rowGap: 12 }}>
          <Form.Item label={<HelpLabel label="工作表" help="上传的 Excel 中要质检的工作表，第 1 行为表头" />}>
            <Select
              style={{ width: 200 }}
              value={config.sheet || undefined}
              disabled={!editable}
              options={task.sheets.map((s) => ({ label: `${s.name}（${s.rowCount} 行）`, value: s.name }))}
              // 换工作表时，新表没有原意图标记列则一并清除
              onChange={(v: string) => {
                const next = task.sheets.find((s) => s.name === v)?.headers || [];
                patch({ sheet: v, ...(config.intentColumn && !next.includes(config.intentColumn) ? { intentColumn: '', intentValues: [] } : {}) });
              }}
            />
          </Form.Item>
          <Form.Item label={<HelpLabel label="ID 列" help="每行的功能ID，文本按它归属；须唯一，ID 为空的行计为无效行，不能同时作为向量化字段" />} required>
            <Select
              style={{ width: 200 }}
              value={config.idColumn || undefined}
              disabled={!editable}
              options={headerOptions}
              showSearch
              placeholder="选择功能ID列"
              onChange={(v: string) => patch({ idColumn: v })}
            />
          </Form.Item>
          <Form.Item label={<HelpLabel label="名称列" help="只用于报告展示和「与功能名称相同」检查，不参与向量化" />}>
            <Select
              style={{ width: 200 }}
              value={config.nameColumn || undefined}
              disabled={!editable}
              options={headerOptions}
              allowClear
              showSearch
              placeholder="可选"
              onChange={(v: string | undefined) => patch({ nameColumn: v || '' })}
            />
          </Form.Item>
          <Form.Item label={<HelpLabel label="空值占位词" help="单元格（拆分后）等于这些值时视为空，不向量化，如「无」。输入后回车" />}>
            <Select
              mode="tags"
              style={{ width: 240 }}
              value={config.emptyValues}
              disabled={!editable}
              open={false}
              onChange={(v: string[]) => patch({ emptyValues: v })}
            />
          </Form.Item>
        </Form>
      </Card>

      <Card
        size="small"
        title="向量化字段"
        extra={
          <Space>
            <Tooltip title={task.suggestedConfig ? '' : '表头中没有同时包含「功能ID」「业务功能说明/描述」「业务功能关联问题」三列的工作表'}>
              <Button
                disabled={!editable || !task.suggestedConfig}
                onClick={() => task.suggestedConfig && setConfig({ ...task.suggestedConfig, ...intentOf(task, task.suggestedConfig) })}
              >
                套用 v0.1 默认配置
              </Button>
            </Tooltip>
            <Button
              icon={<PlusOutlined />}
              disabled={!editable}
              onClick={() =>
                setConfig((c) => ({ ...c, fields: [...c.fields, { column: '', kind: '', separators: [], inLibrary: true, asQuery: false }] }))
              }
            >
              添加字段
            </Button>
          </Space>
        }
      >
        <Table
          size="small"
          rowKey="_i"
          columns={columns}
          dataSource={config.fields.map((f, i) => ({ ...f, _i: i }))}
          pagination={false}
          locale={{ emptyText: '还没有字段，点「添加字段」或「套用 v0.1 默认配置」' }}
        />
      </Card>

      {editable ? (
        <IntentCard
          key="config"
          headers={headers}
          idColumn={config.idColumn}
          value={{ intentColumn: config.intentColumn || '', intentValues: config.intentValues || [] }}
          onChange={(v) => patch(v)}
          summary={live?.intent}
        />
      ) : (
        hasConfig && (
          <IntentCard
            key="saved"
            headers={headers}
            idColumn={config.idColumn}
            value={intent}
            onChange={setIntentEdit}
            summary={intentLive?.intent}
            extra={
              <Space>
                {intentDirty && <Typography.Text type="warning">未保存</Typography.Text>}
                <Button type="primary" size="small" loading={intentSaving} disabled={!intentDirty || !intentLive?.validation.ok} onClick={saveIntent}>
                  保存意图设置
                </Button>
              </Space>
            }
          >
            <ValidationAlerts validation={intentLive?.validation} />
          </IntentCard>
        )
      )}

      <Card
        size="small"
        title={
          <Space>
            <span>{editable ? '文本预览（实时，不保存、不调用模型）' : '文本预览（已保存的配置）'}</span>
            {previewing && <Spin size="small" />}
          </Space>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }}>
          {previewError && <Alert type="error" showIcon message={`预览失败：${previewError}`} />}
          <ValidationAlerts validation={shownValidation} />
          {shownPreview ? <ScaleTable preview={shownPreview} /> : <Typography.Text type="secondary">配置通过校验后显示规模表</Typography.Text>}
        </Space>
      </Card>

      {editable && (
        <div>
          <Button type="primary" loading={saving} disabled={!live || !live.validation.ok} onClick={save}>
            保存配置
          </Button>
          <Typography.Text type="secondary" style={{ marginLeft: 12 }}>
            保存后进入「③ 向量化」；向量化完成后配置不能再改
          </Typography.Text>
        </div>
      )}
    </Space>
  );
}
