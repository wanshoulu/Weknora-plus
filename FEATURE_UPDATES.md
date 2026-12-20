# WeKnora Plus 功能更新

> 在开源 WeKnora 基础上，我们围绕**图谱工作台、图谱查询分析、智能检索、网页归档入库、多模态配置、聊天体验与部署运维**完成了一批功能扩展和体验优化。  
> 更新日期：2026-12-20 · 最新提交：`6afc48f`

---

## 1. 图谱工作台：Native 与 Schema 统一

- **统一图谱工作台**：native 实体图与 schema 模板图共用 `GraphExplorer` 画布、属性面板与分析面板，移除旧 `EntityGraphTab`，降低两套界面维护成本。
- **视觉与交互对齐 graph-builder**：
  - 统一节点/边配色与静态样式，支持审核徽标、带框控件、竖向标签、AI 建议卡片；
  - 属性面板改为扁平分组，支持边端点跳转、空态与点击操作收束；
  - 工作台顶栏按“视图 / 状态 / 操作”分组，次要操作图标化，支持三栏栅格、侧栏开关、画布主题、回滚二次确认与无障碍优化；
  - 高级参数默认折叠，流水线步骤条与工作台状态可见化。
- **稳定性修复**：等资产模板配色就绪后再唯一一次下发 `loadGraph`，消除画布闪变/重排；修复草稿保存/回滚、版本与质量历史、部署状态透传、SSE 错误处理和跨 tab 定位竞态。
- **国际化**：补齐 zh-CN / zh-TW / en-US / ja-JP / ko-KR / ru-RU 六套图谱相关文案。

## 2. 图谱质量与治理

- **内容审核打分**：100 分起按问题严重度扣分，评分口径可见；审核历史按知识库本地持久化并自动回显。
- **未审核引导态**：内容审核/历史容器无条件渲染，未审核时给出明确引导，避免整块消失被误认为“没有问题”。
- **质量扫描历史**：新增质量扫描历史表与迁移 `000143_graph_quality_scan_history`，支持历史回看。
- **明细定位与一键修复**：
  - 质量明细支持定位节点/边；
  - 一键修复链路：生成提议 → 轮询任务 → 逐条确认/拒绝 → 应用落地，应用前二次确认；
  - 修复跨 tab 定位时文档/画布未就绪导致的误报“不在草稿”。
- **质检源表素材导入**：合并质检源表素材导入链路及对应 UI/i18n。
- **本体导出**：支持将模板图谱本体导出为 Turtle、JSON-LD、SHACL，便于与外部语义工具链对接。

## 3. 图谱查询与分析 API（新增）

- 新增有界快照图谱查询能力，默认最多加载 2000 个节点，并对关系去重、截断状态做显式标记。
- 新增接口：
  - `GET /api/v1/knowledge-bases/:id/graph-neighbors`：邻域查询（节点、关系、度数、截断/深度状态）；
  - `GET /api/v1/knowledge-bases/:id/graph-path`：最短路径查询（支持 `knowledge_id` 消歧，区分 `depth_exceeded`、`disconnected`、`snapshot_truncated`）；
  - `GET /api/v1/knowledge-bases/:id/graph-analytics`：中心性（PageRank）、社区发现（LPA）、度分布、关系类型/节点类型统计。
- **节点身份修复**：native 实体图不再按 `name` 合并同名节点，保留 `id`、`knowledge_id`、`source_chunk_count`；查询 API 与实体图浏览使用统一公开 ID。
- **Schema 图谱接入**：通过 graph-builder 画布加载器为 schema 图谱提供同一套查询/分析 API，前端分析面板统一优先调用服务端接口，异常或空图自动降级本地算法。
- **权限与错误语义**：Viewer 权限 + retrieve API key + `KBAccessRead`；参数校验返回 400，未鉴权 401，图谱未启用/冲突返回 409，graph-builder 不可用返回 503。

## 4. 智能检索与聊天体验

- **智能推理检索**：对话/推理链路自动检索图谱与 Wiki，新增 `query_knowledge_graph`、`wiki_search` 等工具能力，并在工具执行状态中展示耗时、摘要与子进度。
- **状态展示优化**：细化 RAG 流水线进度、工具执行过程与图谱意图进度；修复 `query_knowledge_graph` 成功事件展开原始输出、`wiki_search` 命中数不准确的问题。
- **引用与来源**：
  - 引用来源按文件/图谱/知识库去重，修复“引用了 N 篇文档”计数不准；
  - 合并 Wiki 引用内容并补齐引用 ID、知识库与正文；
  - 文档列表正确展示解析失败原因；
  - 修复聊天图片占位异常与 docreader 连接失败问题。
- **SSE 稳定性**：统一鉴权头与 401 刷新、按帧类型分派、错误帧读取真实错误信息、缺少 `done` 帧判定失败、卸载时收尾 SSE/轮询。
- **性能**：懒加载重型编辑器/预览组件、拆分 vendor-vue/dompurify、highlight 按需加载、精简 i18n，修复首屏加载与消息超时问题。

## 5. 网页归档入库（新增）

- **ZIP 归档解析**：docreader 支持 ZIP 归档自动识别单 HTML 归档、多文档归档与 MHTML，保留归档内图片并映射为 `resource://`。
- **文件夹自动打包上传**：前端支持选择网页保存文件夹（HTML + `_files` 图片目录）自动打包为 ZIP 上传，递归保留目录结构、跳过系统文件、大小写不敏感，并限制大小。
- **正文与图片增强**：
  - HTML 正文抽取默认开启，减少导航噪声；
  - 内联图片支持 RapidOCR 追加“图内文字（OCR）”；
  - Wiki prompt 支持内联 Markdown 图片，生成 Wiki 时保留图片引用。
- **健壮性修复**：收紧图片 magic 识别、ZIP 无 HTML 明确报错、补全 zip 文件类型白名单与测试。

## 6. 多模态与模型配置

- 支持配置 VLM 视觉模型（如 `doubao-seed-2.1-pro`）并验证图片识别能力。
- 支持 Embedding（如 `BAAI/bge-small-zh-v1.5`）与 Rerank（如 `bge-reranker-v2-m3`）模型配置和调试验证。
- 工作区默认模型槽位指向可用模型，支持关闭不适用模型的视觉能力、清理无密钥占位模型。
- 网页归档图片的 OCR / caption 生成与 Wiki 图片保留链路可配置、可验证。

## 7. 部署与运维

- 补全 `deploy/` 部署工件（compose、embedding、live-deploy-params、env 模板），并将 graph-builder Java 服务源码归入仓库子目录，GitHub 代码可直接构建。
- 新增 graph-builder 内部鉴权 `ServiceTokenFilter`，支持 `GRAPH_BUILDER_SERVICE_TOKEN`。
- 完善 `.gitignore`，新增 `*.env` 防密钥泄漏，修正 `web/` 忽略规则避免误忽略 graph-builder。
- 增加图谱工作台部署文档、前端构建堆内存说明与多阶段/预构建镜像说明。
- 新增 `docker-compose.plus.yml` 与 `scripts/start_plus.sh`，一键编排 `graph-builder`、`intent-engine`、Neo4j 和本地 embedding 服务；`init` 只补全空密钥，`up` 构建并启动，`verify` 检查健康接口。
- 新增通用部署指南 `deploy/PLUS_DEPLOY.md` / `deploy/PLUS_DEPLOY_EN.md`，并在 `deploy/README.md` 标明其内部预览机历史属性；embedding 服务支持容器化环境变量覆盖。

## 8. 测试与质量

- 前端：新增图谱分析契约测试、图谱/质检/引用/归档等定向测试，修复 CRLF 导致的源码测试脆弱性与样式 token 不一致问题；全量前端测试与生产构建通过。
- Go：补充图谱查询、schema 加载、路由与处理器测试；`service / handler / router` 相关测试通过。
- docreader：补充 ZIP 归档、MHTML、OCR、沙箱超时等测试，修复僵尸进程断言问题。
- 类型检查：`vue-tsc --noEmit` 通过。

## 9. 已知边界与后续方向

- 原生 `SearchGraph` 目前仍不支持 schema 图谱；schema 图谱通过 graph-builder 加载器支持查询/分析 API。
- schema 图谱服务端分析当前会加载完整画布快照，后续可进一步做缓存/增量加载优化。
- OWL/RDFS/SHACL/SPARQL 推理、社区摘要生成、时序事实与实体消解等属于后续更大的图谱能力建设。
- 升级时请关注新增迁移 `000143_graph_quality_scan_history` 与 `deploy/env.template` 中的新环境变量。
