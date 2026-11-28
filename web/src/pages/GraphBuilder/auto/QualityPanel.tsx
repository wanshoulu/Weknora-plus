/**
 * 质量评分卡（结果区常驻，跟随内容一起滚动）
 *
 * 数据源：POST /quality/scan 的 score（与发布门禁同源）。
 * 卡片始终渲染：加载中 / 无评分 / 失败都保留骨架与入口，不隐藏。
 */
import { Alert, Button, Progress, Space, Tag, Typography } from 'antd';
import { ReloadOutlined, SafetyCertificateOutlined } from '@ant-design/icons';
import type { QualityScanReport } from '@/api/orgGraph';

const { Text } = Typography;

const GRADE_COLOR: Record<string, string> = { A: '#52c41a', B: '#1677ff', C: '#faad14', D: '#fa8c16', F: '#f5222d' };
const GRADE_LABEL: Record<string, string> = { A: '优秀', B: '良好', C: '合格', D: '待改进', F: '不合格' };
const ADVICE_KIND_LABEL: Record<string, string> = { blocker: '阻断项', autofix: '可自动修复', manual: '需人工', dimension: '维度短板' };

interface QualityCardProps {
  scan: QualityScanReport | null;
  loading: boolean;
  /** 质检失败错误文案（scan 为空时展示） */
  error?: string;
  /** 进入「质检与增强」页 */
  onOpen: () => void;
  onRetry?: () => void;
}

export function QualityCard({ scan, loading, error, onOpen, onRetry }: QualityCardProps) {
  const score = scan?.score ?? null;
  const grade = score?.grade || 'F';
  const gradeColor = GRADE_COLOR[grade] || '#f5222d';

  return (
    <div
      data-testid="quality-card"
      style={{
        marginBottom: 12,
        padding: '16px 20px', borderRadius: 10,
        border: '1px solid #e6ebf5',
        background: 'linear-gradient(120deg, #f5f7ff 0%, #f2fbf7 100%)',
        boxShadow: '0 2px 8px rgba(0,0,0,0.04)',
        display: 'flex', alignItems: 'center', gap: 24, flexWrap: 'wrap',
      }}
    >
      <div style={{ flex: 1, minWidth: 300, display: 'flex', flexDirection: 'column', gap: 10 }}>
        <Space size={8} wrap>
          <Text strong style={{ fontSize: 13 }}>质量评分</Text>
          {loading ? <Tag color="processing">评估中…</Tag> : null}
          {!loading && !score ? <Tag>{error ? '扫描失败' : '暂无可评分内容'}</Tag> : null}
          {score?.blocking ? <Tag color="red">存在阻断项</Tag> : null}
          {scan?.ignores && scan.ignores.ignoredCount > 0 ? (
            <Tag color="purple">已豁免 {scan.ignores.ignoredCount}</Tag>
          ) : null}
          {scan?.modelSource ? (
            <Tag color={scan.modelDerived ? 'gold' : 'default'}>
              源表 {scan.modelDerived ? '图反推（不计分）' : scan.modelSource === 'staged' ? '暂存源表' : '草稿源表'}
            </Tag>
          ) : null}
        </Space>

        {error && !scan ? (
          <Alert
            type="error"
            showIcon
            message="质检失败"
            description={error}
            action={onRetry ? <Button size="small" icon={<ReloadOutlined />} onClick={onRetry}>重试</Button> : undefined}
          />
        ) : null}

        {score ? (
          <>
            <div style={{ display: 'flex', alignItems: 'center', gap: 16, flexWrap: 'wrap' }}>
              <div style={{
                width: 56, height: 56, borderRadius: '50%', display: 'flex', alignItems: 'center', justifyContent: 'center',
                fontSize: 22, fontWeight: 700, color: gradeColor, border: `2px solid ${gradeColor}`, background: `${gradeColor}14`,
                flexShrink: 0,
              }}>
                {score.overall === null ? '—' : score.overall}
              </div>
              <div style={{ flex: 1, minWidth: 260 }}>
                <div style={{ fontSize: 13, marginBottom: 6 }}>
                  <Text strong>等级 </Text>
                  <span style={{ color: gradeColor, fontWeight: 700 }}>{grade} {GRADE_LABEL[grade]}</span>
                  <Text type="secondary" style={{ fontSize: 11, marginLeft: 8 }}>评分口径 {score.rulesVersion}</Text>
                </div>
                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(4, minmax(0, 1fr))', gap: 10 }}>
                  {score.dimensions.map((dim) => {
                    const dimScore = dim.skipped || dim.score === null ? 0 : dim.score;
                    const dimColor = dimScore >= 75 ? '#52c41a' : dimScore >= 50 ? '#faad14' : '#f5222d';
                    return (
                      <div key={dim.key}>
                        <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 11 }}>
                          <span>{dim.name}</span>
                          <span style={{ color: dimColor, fontWeight: 600 }}>{dim.skipped ? '未评估' : dim.score}</span>
                        </div>
                        <Progress percent={dimScore} showInfo={false} size="small" strokeColor={dimColor} />
                      </div>
                    );
                  })}
                </div>
              </div>
            </div>
            {score.advice.length > 0 ? (
              <div style={{ fontSize: 12, color: '#4e5969' }}>
                <Text strong style={{ fontSize: 12 }}>改进建议：</Text>
                {score.advice.slice(0, 3).map((item, index) => (
                  <span key={index} style={{ marginRight: 10 }}>
                    <Tag style={{ marginRight: 4 }}>{ADVICE_KIND_LABEL[item.kind] || item.kind}</Tag>
                    {item.label}
                  </span>
                ))}
              </div>
            ) : null}
          </>
        ) : (
          <Text type="secondary" style={{ fontSize: 12 }}>
            {loading ? '正在计算质量评分…' : '空图谱或缺少文档时不计算质量评分；可进入「质检与增强」查看明细。'}
          </Text>
        )}

        <Text type="secondary" style={{ fontSize: 11 }}>
          质检、增强提议与逐条审核统一在「质检与增强」页完成。
        </Text>
      </div>

      <Space direction="vertical" size={8} style={{ width: 150, flexShrink: 0 }}>
        <Button block size="small" type="primary" ghost icon={<SafetyCertificateOutlined />} onClick={onOpen}>质检与增强</Button>
        {onRetry ? (
          <Button block size="small" icon={<ReloadOutlined />} loading={loading} onClick={onRetry}>
            {scan ? '重新评估' : '运行质检'}
          </Button>
        ) : null}
      </Space>
    </div>
  );
}
