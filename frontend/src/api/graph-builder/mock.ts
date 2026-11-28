/**
 * DEMO FALLBACK MOCK。
 *
 * graph-builder-java 已接入真实链路；本文件保留为兜底演示数据：GET /graph、
 * GET /versions、GET /templates 失败（404/503/网络错误）或尚未构建过图谱时，
 * GraphExplorer / GraphVersionsTab 用这里的数据渲染，并在画布右上角显示
 * “演示数据”标签。数据是金融基金域的知识图谱示例，结构与
 * api/graph-builder/index.ts 里的类型保持一致。
 */
import type {
  GraphBuildReport,
  GraphDocument,
  GraphTemplate,
  GraphVersion,
} from './index';

/** 实体类型 → 展示名（画布图例、构建结果分组用） */
export const demoNodeTypeLabels: Record<string, string> = {
  product: '产品',
  share_class: '份额类别',
  fee_rate: '费率',
  redeem_rule: '赎回规则',
  trade_rule: '交易规则',
  custodian: '托管行',
  sales_org: '销售机构',
  risk_level: '风险等级',
  benchmark: '业绩基准',
  manager: '基金经理',
  person: '人物',
  organization: '组织',
  concept: '概念',
  event: '事件',
};

/** 基础版演示图谱（v0.1.0）：30 节点 / 43 关系 */
const v1: GraphDocument = {
  meta: {
    version: 'v0.1.0',
    status: 'draft',
    generated_at: '2026-11-24T10:20:00Z',
    template_id: 'finance-product',
  },
  nodes: [
    { id: 'prod_hx', type: 'product', name: '华夏成长混合', description: '偏股混合型基金，重点投资成长性企业' },
    { id: 'prod_yf', type: 'product', name: '易方达蓝筹精选', description: '以蓝筹股为主的混合型基金' },
    { id: 'prod_th', type: 'product', name: '天弘余额宝货币', description: '货币市场基金，主要投资短期货币工具' },

    { id: 'sc_hx_a', type: 'share_class', name: '华夏成长混合 A 类', description: '前端收费份额，适合长期持有' },
    { id: 'sc_hx_c', type: 'share_class', name: '华夏成长混合 C 类', description: '免申购费，按日计提销售服务费' },
    { id: 'sc_yf_a', type: 'share_class', name: '易方达蓝筹精选 A 类', description: '前端收费份额' },
    { id: 'sc_yf_c', type: 'share_class', name: '易方达蓝筹精选 C 类', description: '免申购费份额' },
    { id: 'sc_th_a', type: 'share_class', name: '天弘余额宝 A 类', description: '货币基金份额' },

    { id: 'fee_sub_15', type: 'fee_rate', name: '申购费率 1.5%', description: 'A 类份额申购费，常按渠道打折' },
    { id: 'fee_sub_0', type: 'fee_rate', name: '申购费率 0', description: 'C 类份额不收申购费' },
    { id: 'fee_redeem_grad', type: 'fee_rate', name: '赎回费率（阶梯）', description: '持有 <7 天 1.5%；7~365 天 0.5%；>365 天 0' },
    { id: 'fee_mgmt_150', type: 'fee_rate', name: '管理费率 1.50%/年', description: '混合型基金管理费' },
    { id: 'fee_mgmt_50', type: 'fee_rate', name: '管理费率 0.50%/年', description: '货币基金管理费' },
    { id: 'fee_custody_25', type: 'fee_rate', name: '托管费率 0.25%/年', description: '基金资产托管费用' },
    { id: 'fee_sales_40', type: 'fee_rate', name: '销售服务费率 0.40%/年', description: 'C 类份额按日计提' },

    { id: 'rr_short', type: 'redeem_rule', name: '短期赎回惩罚规则', description: '持有不足 7 天赎回收取 1.5% 惩罚性赎回费' },
    { id: 'rr_huge', type: 'redeem_rule', name: '巨额赎回规则', description: '单日净赎回超过基金份额 10% 时可延期办理' },
    { id: 'rr_t1', type: 'redeem_rule', name: 'T+1 赎回到账规则', description: '赎回 T+1 日确认，货币基金支持 T+0 快速赎回' },

    { id: 'bank_icbc', type: 'custodian', name: '中国工商银行', description: '基金资产托管人' },
    { id: 'bank_ccb', type: 'custodian', name: '中国建设银行', description: '基金资产托管人' },

    { id: 'sales_ttjj', type: 'sales_org', name: '天天基金网', description: '第三方代销平台' },
    { id: 'sales_cmb', type: 'sales_org', name: '招商银行 App', description: '银行渠道代销' },
    { id: 'sales_ant', type: 'sales_org', name: '蚂蚁财富', description: '第三方代销平台' },

    { id: 'risk_r1', type: 'risk_level', name: 'R1 低风险', description: '货币市场基金等级' },
    { id: 'risk_r3', type: 'risk_level', name: 'R3 中风险', description: '偏股混合型基金等级' },
    { id: 'risk_r5', type: 'risk_level', name: 'R5 高风险', description: '行业主题类基金等级' },

    { id: 'bench_hs300', type: 'benchmark', name: '沪深 300 指数', description: '业绩比较基准' },
    { id: 'bench_csi500', type: 'benchmark', name: '中证 500 指数', description: '业绩比较基准' },

    { id: 'mgr_zhang', type: 'manager', name: '张伟', description: '华夏成长混合拟任基金经理' },
    { id: 'mgr_li', type: 'manager', name: '李娜', description: '易方达蓝筹精选拟任基金经理' },
  ],
  edges: [
    { id: 'e01', type: 'has_share_class', source: 'prod_hx', target: 'sc_hx_a' },
    { id: 'e02', type: 'has_share_class', source: 'prod_hx', target: 'sc_hx_c' },
    { id: 'e03', type: 'has_share_class', source: 'prod_yf', target: 'sc_yf_a' },
    { id: 'e04', type: 'has_share_class', source: 'prod_yf', target: 'sc_yf_c' },
    { id: 'e05', type: 'has_share_class', source: 'prod_th', target: 'sc_th_a' },

    { id: 'e06', type: 'charges_subscription_fee', source: 'sc_hx_a', target: 'fee_sub_15' },
    { id: 'e07', type: 'charges_subscription_fee', source: 'sc_yf_a', target: 'fee_sub_15' },
    { id: 'e08', type: 'charges_subscription_fee', source: 'sc_hx_c', target: 'fee_sub_0' },
    { id: 'e09', type: 'charges_subscription_fee', source: 'sc_yf_c', target: 'fee_sub_0' },

    { id: 'e10', type: 'charges_redemption_fee', source: 'sc_hx_a', target: 'fee_redeem_grad' },
    { id: 'e11', type: 'charges_redemption_fee', source: 'sc_hx_c', target: 'fee_redeem_grad' },
    { id: 'e12', type: 'charges_redemption_fee', source: 'sc_yf_a', target: 'fee_redeem_grad' },
    { id: 'e13', type: 'charges_redemption_fee', source: 'sc_yf_c', target: 'fee_redeem_grad' },
    { id: 'e14', type: 'charges_redemption_fee', source: 'sc_th_a', target: 'fee_redeem_grad' },

    { id: 'e15', type: 'charges_management_fee', source: 'prod_hx', target: 'fee_mgmt_150' },
    { id: 'e16', type: 'charges_management_fee', source: 'prod_yf', target: 'fee_mgmt_150' },
    { id: 'e17', type: 'charges_management_fee', source: 'prod_th', target: 'fee_mgmt_50' },

    { id: 'e18', type: 'charges_custody_fee', source: 'prod_hx', target: 'fee_custody_25' },
    { id: 'e19', type: 'charges_custody_fee', source: 'prod_yf', target: 'fee_custody_25' },

    { id: 'e20', type: 'charges_sales_service_fee', source: 'sc_hx_c', target: 'fee_sales_40' },
    { id: 'e21', type: 'charges_sales_service_fee', source: 'sc_yf_c', target: 'fee_sales_40' },

    { id: 'e22', type: 'subject_to', source: 'sc_hx_a', target: 'rr_short' },
    { id: 'e23', type: 'subject_to', source: 'sc_yf_a', target: 'rr_short' },
    { id: 'e24', type: 'subject_to', source: 'prod_hx', target: 'rr_huge' },
    { id: 'e25', type: 'subject_to', source: 'prod_yf', target: 'rr_huge' },
    { id: 'e26', type: 'subject_to', source: 'sc_th_a', target: 'rr_t1' },

    { id: 'e27', type: 'custodied_by', source: 'prod_hx', target: 'bank_icbc' },
    { id: 'e28', type: 'custodied_by', source: 'prod_yf', target: 'bank_ccb' },
    { id: 'e29', type: 'custodied_by', source: 'prod_th', target: 'bank_icbc' },

    { id: 'e30', type: 'sold_by', source: 'sc_hx_a', target: 'sales_ttjj' },
    { id: 'e31', type: 'sold_by', source: 'sc_hx_c', target: 'sales_ttjj' },
    { id: 'e32', type: 'sold_by', source: 'sc_yf_a', target: 'sales_cmb' },
    { id: 'e33', type: 'sold_by', source: 'sc_yf_c', target: 'sales_ant' },
    { id: 'e34', type: 'sold_by', source: 'sc_th_a', target: 'sales_ant' },
    { id: 'e35', type: 'sold_by', source: 'sc_th_a', target: 'sales_ttjj' },

    { id: 'e36', type: 'rated_as', source: 'prod_hx', target: 'risk_r3' },
    { id: 'e37', type: 'rated_as', source: 'prod_yf', target: 'risk_r3' },
    { id: 'e38', type: 'rated_as', source: 'prod_th', target: 'risk_r1' },

    { id: 'e39', type: 'benchmarks', source: 'prod_hx', target: 'bench_hs300' },
    { id: 'e40', type: 'benchmarks', source: 'prod_yf', target: 'bench_hs300' },
    { id: 'e41', type: 'benchmarks', source: 'prod_th', target: 'bench_csi500' },

    { id: 'e42', type: 'managed_by', source: 'prod_hx', target: 'mgr_zhang' },
    { id: 'e43', type: 'managed_by', source: 'prod_yf', target: 'mgr_li' },
  ],
};

/** 模拟“构建完成”后的新版本（v0.2.0）：在 v1 基础上补 2 个实体、4 条关系 */
const v2: GraphDocument = (() => {
  const extraNodes = [
    { id: 'trade_scheduled', type: 'trade_rule', name: '定期定额扣款规则', description: '每月固定日期自动扣款申购，支持 1 元起投' },
    { id: 'fee_discount', type: 'fee_rate', name: '申购费率折扣（1 折）', description: '第三方渠道申购费按 1 折收取' },
  ];
  const extraEdges = [
    { id: 'e44', type: 'subject_to', source: 'sc_th_a', target: 'trade_scheduled' },
    { id: 'e45', type: 'applies_discount', source: 'sc_hx_a', target: 'fee_discount' },
    { id: 'e46', type: 'applies_discount', source: 'sc_yf_a', target: 'fee_discount' },
    { id: 'e47', type: 'subject_to', source: 'sc_hx_a', target: 'trade_scheduled' },
  ];
  return {
    meta: { ...v1.meta, version: 'v0.2.0', status: 'published', generated_at: '2026-11-25T18:05:00Z' },
    nodes: [...v1.nodes, ...extraNodes],
    edges: [...v1.edges, ...extraEdges],
  };
})();

export const demoGraphDocuments: Record<string, GraphDocument> = {
  v1,
  v2,
};

/** 默认兜底图谱 */
export function demoGraphDocument(version: 'v1' | 'v2' = 'v1'): GraphDocument {
  return demoGraphDocuments[version];
}

/** 演示模板：2 个（key 与 id 一致，仅离线兜底展示用） */
export const demoGraphTemplates: GraphTemplate[] = [
  {
    key: 'finance-product',
    id: 'finance-product',
    name: '金融产品图谱',
    description: '面向基金 / 理财资料：按产品-份额-费率-规则-机构网络建图',
    node_types: ['product', 'share_class', 'fee_rate', 'redeem_rule', 'trade_rule', 'custodian', 'sales_org', 'risk_level', 'benchmark', 'manager'],
    edge_types: ['has_share_class', 'charges_subscription_fee', 'charges_management_fee', 'subject_to', 'custodied_by', 'sold_by', 'rated_as', 'managed_by'],
  },
  {
    key: 'general-entity',
    id: 'general-entity',
    name: '通用实体关系',
    description: '任意文档的通用实体-关系抽取，适合快速梳理人 / 组织 / 概念 / 事件',
    node_types: ['person', 'organization', 'concept', 'event'],
    edge_types: ['belongs_to', 'participates_in', 'relates_to', 'causes'],
  },
];

/** 版本历史兜底：v0.1.0 草稿 / v0.2.0 已发布 / v0.3.0 草稿 */
export const demoGraphVersions: GraphVersion[] = [
  {
    version: 'v0.1.0',
    status: 'draft',
    node_count: 30,
    edge_count: 43,
    created_at: '2026-11-24T10:20:00Z',
    remark: '首次抽取：接入 3 份产品资料',
  },
  {
    version: 'v0.2.0',
    status: 'published',
    node_count: 32,
    edge_count: 47,
    created_at: '2026-11-25T18:05:00Z',
    remark: '合并定期定额与费率折扣规则，已发布用于检索',
  },
  {
    version: 'v0.3.0',
    status: 'draft',
    node_count: 34,
    edge_count: 52,
    created_at: '2026-11-26T09:12:00Z',
    remark: '增量抽取：新增 2 个销售渠道实体',
  },
];

/** 模拟抽取结果摘要：实体 / 关系数随所选文档数量变化，分组按模板实体类型给数。
 *  数字必须与画布实际渲染的 demo v2 数据一致（32 实体 / 47 关系）：
 *  公式保留按文档数的递增，超过画布实际数时封顶。 */
export function demoBuildReport(docCount: number, templateId: string): GraphBuildReport {
  const doc = demoGraphDocument('v2');
  const counts = new Map<string, number>();
  doc.nodes.forEach((n) => counts.set(n.type, (counts.get(n.type) || 0) + 1));
  const groups = Object.entries(demoNodeTypeLabels)
    .filter(([key]) => counts.has(key) && (templateId === 'finance-product' || !['product', 'share_class', 'fee_rate', 'custodian'].includes(key)))
    .map(([key, name]) => ({ name, count: counts.get(key) || 0 }));
  return {
    entities: Math.min(doc.nodes.length, 26 + docCount * 2),
    relations: Math.min(doc.edges.length, 38 + docCount * 3),
    groups,
    version: 'v0.4.0',
  };
}

/* ---------- 会话内模拟构建状态（跨组件挂载持久） ----------
 * GraphExplorer（画布版本头）与 GraphVersionsTab（版本列表）挂载时都读这里，
 * 避免模拟构建后切换 tab 版本头回退到 v0.1.0。接入 graph-builder 后删除。 */

let sessionBuildVersion: GraphVersion | null = null;

/** 模拟构建完成时调用：注册新版本行（数字 = 画布 demo v2 实际渲染数 32/47） */
export function registerSessionBuild(docCount: number): GraphVersion {
  sessionBuildVersion = {
    version: 'v0.4.0',
    status: 'draft',
    node_count: 32,
    edge_count: 47,
    created_at: new Date().toISOString(),
    remark: `模拟构建：基于 ${docCount} 篇文档（预览）`,
  };
  return sessionBuildVersion;
}

/**
 * 真实构建完成时调用：用 graph-builder 返回的真实实体/关系数与 version_hint
 * 注册版本行（sessionBuildVersion 机制复用），供画布版本头与版本列表使用。
 */
export function registerRealBuild(versionHint: string, entities: number, relations: number): GraphVersion {
  sessionBuildVersion = {
    version: versionHint,
    status: 'draft',
    node_count: entities,
    edge_count: relations,
    created_at: new Date().toISOString(),
    remark: 'graph-builder 真实构建草稿',
  };
  return sessionBuildVersion;
}

/** 真实构建版本行与后端 /versions 草稿行按 version 去重合并。 */
export function mergeRealSessionVersions(rows: GraphVersion[]): GraphVersion[] {
  if (!sessionBuildVersion) {
    return rows;
  }
  const filtered = rows.filter(
    (r) => !(r.version === sessionBuildVersion!.version && r.status === sessionBuildVersion!.status),
  );
  return [...filtered, sessionBuildVersion];
}

export function getSessionBuildVersion(): GraphVersion | null {
  return sessionBuildVersion;
}

/** 版本列表兜底数据：静态演示版本 + 会话内模拟构建产生的版本 */
export function demoVersionsWithSession(): GraphVersion[] {
  return sessionBuildVersion ? [...demoGraphVersions, sessionBuildVersion] : [...demoGraphVersions];
}

/** 会话构建版本对应的画布数据：复用 demo v2 数据（32/47，与版本行数字一致），仅换版本头 */
export function demoSessionBuildDocument(): GraphDocument {
  const v = sessionBuildVersion;
  return {
    meta: {
      ...v2.meta,
      version: v?.version || 'v0.4.0',
      status: 'draft',
      generated_at: v?.created_at || new Date().toISOString(),
    },
    nodes: [...v2.nodes],
    edges: [...v2.edges],
  };
}
