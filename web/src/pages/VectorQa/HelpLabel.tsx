/**
 * 带问号图标的标签：悬停显示说明。参数配置处统一用它，让用户看得出哪些标签有说明
 */
import type { ReactNode } from 'react';
import { QuestionCircleOutlined } from '@ant-design/icons';
import { Tooltip } from 'antd';

export default function HelpLabel({ label, help }: { label: ReactNode; help: ReactNode }) {
  return (
    <Tooltip title={help}>
      <span style={{ cursor: 'help' }}>
        {label} <QuestionCircleOutlined style={{ color: 'rgba(0, 0, 0, 0.45)' }} />
      </span>
    </Tooltip>
  );
}
