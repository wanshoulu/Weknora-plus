/**
 * 向量质检（方案 v0.3 §9）：独立菜单，不依赖图谱。
 * 左侧任务列表（只看到自己创建的任务，7 天后自动删除）；右侧步骤条 ① 上传 ② 字段配置（下方即文本预览与规模表）③ 向量化 ④ 质检报告 ⑤ 库外评测。
 * 有后台作业时每 3 秒轮询任务详情。
 */
import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { CopyOutlined, DeleteOutlined, ReloadOutlined, UploadOutlined } from '@ant-design/icons';
import {
  Alert,
  Button,
  Card,
  Col,
  Descriptions,
  Empty,
  List,
  Popconfirm,
  Row,
  Space,
  Spin,
  Steps,
  Table,
  Tag,
  Tooltip,
  Typography,
  Upload,
} from 'antd';
import { message } from '@/utils/antdStatic';
import {
  cloneTask,
  createTask,
  deleteTask,
  getEnv,
  getTask,
  listTasks,
  type SheetSummary,
  type TaskDetail,
  type TaskListItem,
  type TaskStatus,
  type VectorQaEnv,
} from '@/api/vectorQa';
import ConfigPanel from './ConfigPanel';
import EmbedPanel from './EmbedPanel';
import ReportPanel from './ReportPanel';
import { defaultStep, fmtSize, fmtTime, isTaskActive, remainingDays, STEPS, TASK_STATUS } from './lib';

const POLL_MS = 3000;
/** 后端请求体上限 20 MB（routes/vector-qa.js MAX_BODY_BYTES），文件以 base64 放在 JSON 里 */
const MAX_BODY_BYTES = 20 * 1024 * 1024;

function EnvBar({ env, error }: { env: VectorQaEnv | null; error: string }) {
  if (error) return <Tag color="red">读取 embedding 配置失败：{error}</Tag>;
  if (!env) return <Spin size="small" />;
  if (!env.enabled) {
    return (
      <Tooltip title="向量质检复用 graph-builder 的 embedding 配置；未启用时可上传和配置，但不能向量化">
        <Tag color="red">graph-builder 未启用 embedding</Tag>
      </Tooltip>
    );
  }
  return (
    <Space size={4} wrap>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>embedding（复用 graph-builder 配置）</Typography.Text>
      <Tag>{env.provider || '—'}</Tag>
      <Tag color="blue">{env.model || '—'}</Tag>
      <Tag>{env.dim ? `${env.dim} 维` : '维度未配置'}</Tag>
    </Space>
  );
}

function UploadInfo({ task, onNext }: { task: TaskDetail; onNext: () => void }) {
  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Descriptions
        bordered
        size="small"
        column={2}
        items={[
          { key: 'fileName', label: '文件', children: task.fileName },
          { key: 'fileSize', label: '大小', children: fmtSize(task.fileSize) },
          { key: 'createdAt', label: '上传时间', children: fmtTime(task.createdAt) },
          { key: 'expiresAt', label: '自动删除时间', children: `${fmtTime(task.expiresAt)}（剩余 ${remainingDays(task.expiresAt)} 天）` },
          { key: 'sha256', label: 'SHA-256', span: 2, children: <Typography.Text copyable style={{ fontFamily: 'monospace', fontSize: 12 }}>{task.sha256}</Typography.Text> },
        ]}
      />
      <Table
        size="small"
        rowKey="name"
        pagination={false}
        dataSource={task.sheets}
        columns={[
          { title: '工作表', dataIndex: 'name', key: 'name' },
          { title: '第 2 行起的行数', dataIndex: 'rowCount', key: 'rowCount' },
          { title: '表头（第 1 行）', key: 'headers', render: (_: unknown, s: SheetSummary) => s.headers.join('、') || '—' },
        ]}
      />
      <Button type="primary" onClick={onNext}>下一步：字段配置</Button>
    </Space>
  );
}

export default function VectorQa() {
  const [env, setEnv] = useState<VectorQaEnv | null>(null);
  const [envError, setEnvError] = useState('');
  const [tasks, setTasks] = useState<TaskListItem[]>([]);
  const [listLoading, setListLoading] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [task, setTask] = useState<TaskDetail | null>(null);
  const [taskLoading, setTaskLoading] = useState(false);
  const [taskError, setTaskError] = useState('');
  const [step, setStep] = useState(0);
  const [reportTab, setReportTab] = useState('distribution');
  const [cloning, setCloning] = useState(false);
  // 切换任务后丢弃旧任务的晚到响应；记录上次状态以便状态变化时刷新列表
  const selectedRef = useRef<string | null>(null);
  const statusRef = useRef<TaskStatus | null>(null);

  const refreshList = useCallback(() => {
    setListLoading(true);
    return listTasks()
      .then((list) => { setTasks(list); return list; })
      .catch((e) => { message.error(`读取任务列表失败：${(e as Error).message}`); return [] as TaskListItem[]; })
      .finally(() => setListLoading(false));
  }, []);

  const select = useCallback((id: string | null) => {
    selectedRef.current = id;
    statusRef.current = null;
    setSelectedId(id);
    setTask(null);
    setTaskError('');
    if (!id) return;
    setTaskLoading(true);
    getTask(id)
      .then((t) => {
        if (selectedRef.current !== id) return;
        statusRef.current = t.status;
        setTask(t);
        setStep(defaultStep(t));
        setReportTab('distribution');
      })
      .catch((e) => { if (selectedRef.current === id) setTaskError((e as Error).message); })
      .finally(() => { if (selectedRef.current === id) setTaskLoading(false); });
  }, []);

  const refreshTask = useCallback(() => {
    const id = selectedRef.current;
    if (!id) return;
    getTask(id)
      .then((t) => {
        if (selectedRef.current !== id) return;
        const prev = statusRef.current;
        statusRef.current = t.status;
        setTask(t);
        if (prev && prev !== t.status) {
          refreshList();
          if (prev === 'embedding' && t.status === 'ready') message.success('向量化完成，点击「下一步：库内质检」或步骤条上的「质检报告」发起质检');
        }
      })
      .catch((e) => { if (selectedRef.current === id) setTaskError((e as Error).message); });
  }, [refreshList]);

  useEffect(() => {
    getEnv().then(setEnv).catch((e) => setEnvError((e as Error).message));
    refreshList().then((list) => { if (list.length && !selectedRef.current) select(list[0].taskId); });
  }, [refreshList, select]);

  const active = isTaskActive(task);
  useEffect(() => {
    if (!active || !selectedId) return;
    const timer = setInterval(refreshTask, POLL_MS);
    return () => clearInterval(timer);
  }, [active, selectedId, refreshTask]);

  const upload = (file: File) => {
    if (Math.ceil(file.size / 3) * 4 > MAX_BODY_BYTES) {
      message.error(`文件过大：${fmtSize(file.size)}，base64 编码后超过 20 MB 的请求上限`);
      return false;
    }
    setUploading(true);
    createTask(file)
      .then((r) => {
        message.success(`已创建任务：${r.task.name}`);
        refreshList();
        select(r.taskId);
      })
      .catch((e) => message.error(`上传失败：${(e as Error).message}`))
      .finally(() => setUploading(false));
    return false;
  };

  const remove = (id: string) => {
    deleteTask(id)
      .then(() => {
        message.success('任务已删除');
        if (selectedRef.current === id) select(null);
        refreshList();
      })
      .catch((e) => message.error(`删除失败：${(e as Error).message}`));
  };

  const clone = () => {
    if (!task) return;
    setCloning(true);
    cloneTask(task.taskId)
      .then((r) => {
        message.success(`已复制为新任务：${r.task.name}`);
        refreshList();
        select(r.taskId);
      })
      .catch((e) => message.error(`复制失败：${(e as Error).message}`))
      .finally(() => setCloning(false));
  };

  const goStep = (n: number) => {
    setStep(n);
    if (n === 4) setReportTab('oos');
    else if (n === 3 && reportTab === 'oos') setReportTab('distribution');
  };

  const onTabChange = (key: string) => {
    setReportTab(key);
    setStep(key === 'oos' ? 4 : 3);
  };

  const ready = task?.status === 'ready';
  const stepItems = STEPS.map((title, i) => {
    let disabled = false;
    if (task) {
      if (i === 2) disabled = !task.config;
      if (i >= 3) disabled = !ready;
    }
    return { title, disabled };
  });

  let body: ReactNode = null;
  if (task) {
    if (step === 0) body = <UploadInfo task={task} onNext={() => goStep(1)} />;
    else if (step === 1) {
      body = (
        <ConfigPanel
          key={task.taskId}
          task={task}
          onSaved={(t) => {
            statusRef.current = t.status;
            setTask(t);
            refreshList();
            setStep(2);
          }}
          onIntentSaved={(t) => setTask(t)}
        />
      );
    } else if (step === 2) body = <EmbedPanel task={task} env={env} onChanged={refreshTask} onNext={() => goStep(3)} />;
    else body = <ReportPanel key={task.taskId} task={task} env={env} tab={reportTab} onTabChange={onTabChange} onChanged={refreshTask} />;
  }

  return (
    <div style={{ padding: 24 }}>
      <div style={{ display: 'flex', alignItems: 'flex-start', justifyContent: 'space-between', gap: 16, flexWrap: 'wrap', marginBottom: 16 }}>
        <div style={{ minWidth: 0 }}>
          <Typography.Title level={3} style={{ marginBottom: 4 }}>向量质检</Typography.Title>
          <Typography.Text type="secondary">上传 xlsx · 配置向量化字段 · 用 graph-builder 的 embedding 生成向量 · 库内质检与库外评测</Typography.Text>
        </div>
        <EnvBar env={env} error={envError} />
      </div>

      <Row gutter={16}>
        <Col xs={24} lg={7} xl={6}>
          <Card
            size="small"
            title="我的任务"
            extra={
              <Space size={4}>
                <Tooltip title="刷新"><Button size="small" type="text" icon={<ReloadOutlined />} onClick={() => refreshList()} /></Tooltip>
                <Upload accept=".xlsx" showUploadList={false} beforeUpload={upload} disabled={uploading}>
                  <Button size="small" type="primary" icon={<UploadOutlined />} loading={uploading}>上传 xlsx</Button>
                </Upload>
              </Space>
            }
          >
            <Typography.Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
              只显示自己创建的任务。上传文件、向量和结果按任务保存，创建 7 天后自动删除。
            </Typography.Paragraph>
            <List
              size="small"
              loading={listLoading && !tasks.length}
              dataSource={tasks}
              locale={{ emptyText: '还没有任务，先上传 xlsx' }}
              renderItem={(t) => (
                <List.Item
                  key={t.taskId}
                  onClick={() => select(t.taskId)}
                  style={{ cursor: 'pointer', paddingInline: 8, background: t.taskId === selectedId ? '#e6f4ff' : undefined }}
                  actions={[
                    // Popconfirm 浮层的点击会沿 React 树冒泡到 List.Item，这里截住
                    <span key="del" onClick={(e) => e.stopPropagation()}>
                      <Popconfirm
                        title="删除这个任务？"
                        description="上传文件、向量、测试集和全部质检结果都会删除，排队或进行中的作业会被取消"
                        onConfirm={() => remove(t.taskId)}
                      >
                        <Button size="small" type="text" danger icon={<DeleteOutlined />} />
                      </Popconfirm>
                    </span>,
                  ]}
                >
                  <List.Item.Meta
                    title={
                      <Space size={4} wrap>
                        <Typography.Text strong ellipsis={{ tooltip: t.name }} style={{ maxWidth: 180 }}>{t.name}</Typography.Text>
                        <Tag color={TASK_STATUS[t.status].color}>{TASK_STATUS[t.status].label}</Tag>
                      </Space>
                    }
                    description={
                      <Space direction="vertical" size={0} style={{ fontSize: 12 }}>
                        {t.name !== t.fileName && <span>{t.fileName}</span>}
                        <span>{fmtTime(t.createdAt)} · 剩余 {remainingDays(t.expiresAt)} 天</span>
                        {t.preview && <span>{t.preview.idCount} 个ID · {t.preview.textCount} 条文本 · 质检 {t.runs} 次</span>}
                      </Space>
                    }
                  />
                </List.Item>
              )}
            />
          </Card>
        </Col>

        <Col xs={24} lg={17} xl={18}>
          <Card size="small">
            {!selectedId && <Empty description="在左侧选择任务，或上传 xlsx 新建任务" />}
            {selectedId && taskLoading && !task && <Spin style={{ display: 'block', margin: '48px auto' }} />}
            {selectedId && taskError && <Alert type="error" showIcon message={taskError} style={{ marginBottom: 12 }} />}
            {task && (
              <Space direction="vertical" size="middle" style={{ width: '100%' }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', gap: 12, flexWrap: 'wrap' }}>
                  <Space direction="vertical" size={0}>
                    <Space size={8} wrap>
                      <Typography.Title level={5} style={{ margin: 0 }}>{task.name}</Typography.Title>
                      <Tag color={TASK_STATUS[task.status].color}>{TASK_STATUS[task.status].label}</Tag>
                      {active && <Tag color="processing">后台作业进行中，每 3 秒刷新</Tag>}
                    </Space>
                    <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                      {task.fileName} · {fmtSize(task.fileSize)} · 创建于 {fmtTime(task.createdAt)} · 剩余 {remainingDays(task.expiresAt)} 天
                    </Typography.Text>
                  </Space>
                  <Space>
                    <Tooltip title={ready ? '用同一份文件和字段配置新建任务（重新计 7 天，需重新向量化）' : '向量生成后才能复制'}>
                      <Button icon={<CopyOutlined />} disabled={!ready} loading={cloning} onClick={clone}>复制为新任务</Button>
                    </Tooltip>
                    <Button icon={<ReloadOutlined />} onClick={refreshTask}>刷新</Button>
                  </Space>
                </div>
                {task.error && task.status !== 'ready' && step !== 2 && (
                  <Alert type="error" showIcon message={`${task.error.code}：${task.error.message}`} action={<Button size="small" onClick={() => goStep(2)}>查看向量化</Button>} />
                )}
                <Steps size="small" current={step} onChange={goStep} items={stepItems} />
                <div>{body}</div>
              </Space>
            )}
          </Card>
        </Col>
      </Row>
    </div>
  );
}
