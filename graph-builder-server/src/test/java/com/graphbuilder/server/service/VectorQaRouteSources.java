package com.graphbuilder.server.service;

import com.graphbuilder.server.parity.VectorQaRoutesGolden;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L 段的 <b>93 条机械抽取串</b>（{@code golden.routeSources}）在 Java 侧的逐字副本，
 * 以及把它们对回去的 {@link #assertSources()}（批次 V7）。
 *
 * <p><b>为什么要这么笨地把 Node 的源码行抄成 Java 常量</b>：L 段的语义有一大半是
 * <b>字面量</b>——中文文案、错误码、状态码、头名字、20 MB / 5 s / 1 h 这些设计参数、
 * 甚至 {@code 'application/json;charset=utf-8'} 里那个「分号后有没有空格」。
 * 这些东西在 Java 侧重写一遍之后，两边<b>没有任何编译期联系</b>：Node 改一句文案，
 * Java 侧照旧编译通过、照旧返回旧文案，只有对拍能发现。把 Node 的原文抠进 golden、
 * 再在这里抄一份逐字比对，就等于给这 93 处字面量各上了一道<b>独立的</b>锁：
 * <ul>
 *   <li>Node 改了源文件 ⇒ 重算 golden ⇒ 这里的常量对不上 ⇒ 红；</li>
 *   <li>生成器少抠一条 ⇒ {@link VectorQaRoutesGolden#SOURCE_COUNT} 与
 *       {@code assertSources()} 末尾的条数守卫一起红。</li>
 * </ul>
 *
 * <p>⚠ 抠的时候<b>连缩进一起抠</b>（与 B 段 {@code VectorQaWorkbookGolden} 同纪律，台账 #225）：
 * 漏了缩进就等于把「Node 改了缩进」也判成漂移，噪音太大；反过来，带上缩进才能钉住
 * 「Node 把这个函数搬进了另一层嵌套」这种真实改动。
 *
 * <p>常量名 = {@code routeSources} 的键名去掉 {@code route.} 前缀后转大写下划线
 * （{@code route.tooLarge} → {@code TOO_LARGE_SOURCE}），于是一条串在
 * 「生成器的键」「golden 的字段」「这里的常量」三处是同一个名字，谁改了三处一起动。
 */
public final class VectorQaRouteSources {

    private VectorQaRouteSources() {
    }

    /** {@code routeSources.route.prefix}。 */
    public static final String PREFIX_SOURCE =
            "const PREFIX = '/api/vector-qa';";

    /** {@code routeSources.route.maxBodyBytes}。 */
    public static final String MAXBODYBYTES_SOURCE =
            "const MAX_BODY_BYTES = 20 * 1024 * 1024;";

    /** {@code routeSources.route.pageSize}。 */
    public static final String PAGESIZE_SOURCE =
            "const PAGE_SIZE = 50;";

    /** {@code routeSources.route.maxPageSize}。 */
    public static final String MAXPAGESIZE_SOURCE =
            "const MAX_PAGE_SIZE = 500;";

    /** {@code routeSources.route.pruneIntervalMs}。 */
    public static final String PRUNEINTERVALMS_SOURCE =
            "const PRUNE_INTERVAL_MS = 60 * 60 * 1000;";

    /** {@code routeSources.route.killWaitMs}。 */
    public static final String KILLWAITMS_SOURCE =
            "const KILL_WAIT_MS = 5000;";

    /** {@code routeSources.route.statusLabels}。 */
    public static final String STATUSLABELS_SOURCE =
            "const STATUS_LABELS = { uploaded: '已上传', configured: '已配置', embedding: '向量化中', ready: '向量已生成', failed: '向量化失败', interrupted: '已中断' };";

    /** {@code routeSources.route.xlsxMagic}。 */
    public static final String XLSXMAGIC_SOURCE =
            "const XLSX_MAGIC = Buffer.from([0x50, 0x4b, 0x03, 0x04]);";

    /** {@code routeSources.route.sendJson}。 */
    public static final String SENDJSON_SOURCE =
            "res.writeHead(statusCode, { 'Content-Type': 'application/json;charset=utf-8', 'Cache-Control': 'no-store' });";

    /** {@code routeSources.route.failDefault}。 */
    public static final String FAILDEFAULT_SOURCE =
            "function fail(code, message, statusCode = 400, details) {";

    /** {@code routeSources.route.sendErrorBody}。 */
    public static final String SENDERRORBODY_SOURCE =
            "const body = { code: known ? error.code : 'VECTOR_QA_INTERNAL_ERROR', message: (error && error.message) || '内部错误' };";

    /** {@code routeSources.route.detailsOnlyWhenPresent}。 */
    public static final String DETAILSONLYWHENPRESENT_SOURCE =
            "if (known && error.details) body.details = error.details;";

    /** {@code routeSources.route.tooLarge}。 */
    public static final String TOOLARGE_SOURCE =
            "reject(fail('REQUEST_TOO_LARGE', `请求体超过 ${MAX_BODY_BYTES / 1024 / 1024} MB`, 413));";

    /** {@code routeSources.route.emptyBodyIsObject}。 */
    public static final String EMPTYBODYISOBJECT_SOURCE =
            "resolve(body ? JSON.parse(body) : {});";

    /** {@code routeSources.route.jsonInvalid}。 */
    public static final String JSONINVALID_SOURCE =
            "reject(fail('REQUEST_JSON_INVALID', 'JSON 请求体无效'));";

    /** {@code routeSources.route.uploadFileName}。 */
    public static final String UPLOADFILENAME_SOURCE =
            "const fileName = path.basename(String((body && body.fileName) || '').trim()).slice(0, 200);";

    /** {@code routeSources.route.uploadMissingFileName}。 */
    public static final String UPLOADMISSINGFILENAME_SOURCE =
            "if (!fileName) throw fail('VECTOR_QA_BAD_REQUEST', '缺少 fileName');";

    /** {@code routeSources.route.uploadExt}。 */
    public static final String UPLOADEXT_SOURCE =
            "if (!allowed.includes(ext)) throw fail('VECTOR_QA_PARSE_FAILED', `只接受 ${allowed.join(' / ')} 文件`);";

    /** {@code routeSources.route.uploadMissingBase64}。 */
    public static final String UPLOADMISSINGBASE64_SOURCE =
            "if (typeof body.base64 !== 'string' || !body.base64) throw fail('VECTOR_QA_BAD_REQUEST', '缺少 base64');";

    /** {@code routeSources.route.uploadEmpty}。 */
    public static final String UPLOADEMPTY_SOURCE =
            "if (!buffer.length) throw fail('VECTOR_QA_PARSE_FAILED', '文件为空');";

    /** {@code routeSources.route.xlsxMagicGuard}。 */
    public static final String XLSXMAGICGUARD_SOURCE =
            "if (ext === '.xlsx' && !buffer.subarray(0, 4).equals(XLSX_MAGIC)) throw fail('VECTOR_QA_PARSE_FAILED', '不是有效的 xlsx 文件');";

    /** {@code routeSources.route.parseFailed}。 */
    public static final String PARSEFAILED_SOURCE =
            "throw fail('VECTOR_QA_PARSE_FAILED', `文件解析失败：${e.message}`);";

    /** {@code routeSources.route.intParamDefault}。 */
    public static final String INTPARAMDEFAULT_SOURCE =
            "if (value === null || value === undefined || value === '') return dflt;";

    /** {@code routeSources.route.intParamRange}。 */
    public static final String INTPARAMRANGE_SOURCE =
            "return Number.isInteger(n) && n >= lo && n <= hi ? n : dflt;";

    /** {@code routeSources.route.contentDispositionAscii}。 */
    public static final String CONTENTDISPOSITIONASCII_SOURCE =
            "const ascii = fileName.replace(/[^\\x20-\\x7e]/g, '_').replace(/[\"\\\\]/g, '_');";

    /** {@code routeSources.route.contentDisposition}。 */
    public static final String CONTENTDISPOSITION_SOURCE =
            "return `attachment; filename=\"${ascii}\"; filename*=UTF-8''${encodeURIComponent(fileName)}`;";

    /** {@code routeSources.route.embedPosition}。 */
    public static final String EMBEDPOSITION_SOURCE =
            "const embedPosition = (job) => (job === embedActive ? 0 : embedQueue.indexOf(job) + 1);";

    /** {@code routeSources.route.runPosition}。 */
    public static final String RUNPOSITION_SOURCE =
            "const runPosition = (job) => (job === runActive ? 0 : runQueue.indexOf(job) + 1);";

    /** {@code routeSources.route.activityDescribe}。 */
    public static final String ACTIVITYDESCRIBE_SOURCE =
            "const describe = (j) => ({ queued: j !== embedActive, position: embedPosition(j), cancelling: j.cancelled, ...(j.progress || {}) });";

    /** {@code routeSources.route.updateTaskGuard}。 */
    public static final String UPDATETASKGUARD_SOURCE =
            "if (!task) return null; // 任务已删除：不重建目录";

    /** {@code routeSources.route.taskNotFound}。 */
    public static final String TASKNOTFOUND_SOURCE =
            "throw fail('VECTOR_QA_TASK_NOT_FOUND', '任务不存在', 404);";

    /** {@code routeSources.route.taskBusy}。 */
    public static final String TASKBUSY_SOURCE =
            "if (task.status === 'embedding') throw fail('VECTOR_QA_TASK_BUSY', `任务正在向量化，不能${action}`, 409);";

    /** {@code routeSources.route.statusInvalid}。 */
    public static final String STATUSINVALID_SOURCE =
            "throw fail('VECTOR_QA_STATUS_INVALID', `任务状态为「${STATUS_LABELS[task.status] || task.status}」，不能${action}`, 409);";

    /** {@code routeSources.route.knownIdsMissing}。 */
    public static final String KNOWNIDSMISSING_SOURCE =
            "if (!extracted) throw fail('VECTOR_QA_STATUS_INVALID', '缺少文本抽取结果，请重新确认字段配置', 409);";

    /** {@code routeSources.route.publicIntent}。 */
    public static final String PUBLICINTENT_SOURCE =
            "const { excludedIds, ...rest } = s;";

    /** {@code routeSources.route.intentScopeGuard}。 */
    public static final String INTENTSCOPEGUARD_SOURCE =
            "if (!params.excludeNonIntent) return null;";

    /** {@code routeSources.route.intentScopeEmpty}。 */
    public static final String INTENTSCOPEEMPTY_SOURCE =
            "throw fail('VECTOR_QA_BAD_REQUEST', '排除非意图节点后没有可质检的 ID，请检查意图取值或关闭「排除非意图节点」');";

    /** {@code routeSources.route.effectiveGroups}。 */
    public static final String EFFECTIVEGROUPS_SOURCE =
            "return groups.filter((g) => g.filter((id) => keep.has(id)).length >= 2).length;";

    /** {@code routeSources.route.equivalenceSnapshot}。 */
    public static final String EQUIVALENCESNAPSHOT_SOURCE =
            "delete eq.intent; // 任务上按意图设置缓存的组数，运行记录按本次实际排除的 ID 另算";

    /** {@code routeSources.route.reconcileEmbedding}。 */
    public static final String RECONCILEEMBEDDING_SOURCE =
            "task.error = { code: 'VECTOR_QA_INTERRUPTED', message: '向量化过程中服务重启了，可以从断点重试' };";

    /** {@code routeSources.route.reconcileTestset}。 */
    public static final String RECONCILETESTSET_SOURCE =
            "s.error = '查询向量化过程中服务重启了，请重新上传测试集';";

    /** {@code routeSources.route.reconcileRun}。 */
    public static final String RECONCILERUN_SOURCE =
            "run.error = '质检过程中服务重启了，请重新发起';";

    /** {@code routeSources.route.noHeaderSheet}。 */
    public static final String NOHEADERSHEET_SOURCE =
            "if (!sheets.some((s) => s.headers.length)) throw fail('VECTOR_QA_PARSE_FAILED', '文件中没有带表头的工作表（表头须在第 1 行）');";

    /** {@code routeSources.route.createTaskName}。 */
    public static final String CREATETASKNAME_SOURCE =
            "const name = typeof body.name === 'string' && body.name.trim() ? body.name.trim().slice(0, 100) : undefined;";

    /** {@code routeSources.route.autoSheet}。 */
    public static final String AUTOSHEET_SOURCE =
            "if (!config.sheet && workbook.sheets.length === 1) config.sheet = workbook.sheets[0].name;";

    /** {@code routeSources.route.noUniqueTexts}。 */
    public static final String NOUNIQUETEXTS_SOURCE =
            "if (!preview.uniqueTexts) throw fail('VECTOR_QA_CONFIG_INVALID', '所选字段中没有可向量化的文本', 400, { validation, preview });";

    /** {@code routeSources.route.intentNeedsTexts}。 */
    public static final String INTENTNEEDSTEXTS_SOURCE =
            "if (!extracted) throw fail('VECTOR_QA_STATUS_INVALID', '请先确认字段配置', 409);";

    /** {@code routeSources.route.embeddingDisabled}。 */
    public static final String EMBEDDINGDISABLED_SOURCE =
            "if (!status.enabled) throw fail('VECTOR_QA_EMBEDDING_DISABLED', 'graph-builder 的 embedding 未启用，请按 graph-builder 的方式配置向量模型 Key');";

    /** {@code routeSources.route.equivalenceMissing}。 */
    public static final String EQUIVALENCEMISSING_SOURCE =
            "if (params.useEquivalence && !(task.equivalence && task.equivalence.groups)) throw fail('VECTOR_QA_BAD_REQUEST', '尚未上传等价 ID 清单');";

    /** {@code routeSources.route.loadRun}。 */
    public static final String LOADRUN_SOURCE =
            "const run = store.validSubId(runId) && !runId.startsWith('ts-') ? store.readJsonSafe(store.files.run(store.taskDir(task.taskId), runId)) : null;";

    /** {@code routeSources.route.runNotFound}。 */
    public static final String RUNNOTFOUND_SOURCE =
            "if (!run) throw fail('VECTOR_QA_NOT_FOUND', '运行记录不存在', 404);";

    /** {@code routeSources.route.runNotDone}。 */
    public static final String RUNNOTDONE_SOURCE =
            "if (run.status !== 'done') throw fail('VECTOR_QA_STATUS_INVALID', '运行尚未完成', 409);";

    /** {@code routeSources.route.checkUnknown}。 */
    public static final String CHECKUNKNOWN_SOURCE =
            "if (!check || !Object.prototype.hasOwnProperty.call(all, check)) throw fail('VECTOR_QA_BAD_REQUEST', `check 须为 ${Object.keys(all).join(' / ')} 之一`);";

    /** {@code routeSources.route.formatRaw}。 */
    public static final String FORMATRAW_SOURCE =
            "const rows = url.searchParams.get('format') === 'raw' ? raw : display;";

    /** {@code routeSources.route.pageSlice}。 */
    public static final String PAGESLICE_SOURCE =
            "rows: rows.slice((page - 1) * pageSize, page * pageSize),";

    /** {@code routeSources.route.exportFileName}。 */
    public static final String EXPORTFILENAME_SOURCE =
            "const fileName = `${path.parse(task.fileName).name}-${run.type === 'evaluate' ? '库外评测' : '质检'}-${check}-${run.runId}.csv`;";

    /** {@code routeSources.route.matrixMissing}。 */
    public static final String MATRIXMISSING_SOURCE =
            "try { stat = fs.statSync(file); } catch { throw fail('VECTOR_QA_NOT_FOUND', '相似度矩阵尚未生成（完成一次未排除非意图节点的库内质检后生成）', 404); }";

    /** {@code routeSources.route.finalizeError}。 */
    public static final String FINALIZEERROR_SOURCE =
            "run.error = job.cancelled ? '已取消' : `计算子进程异常退出（${signal || `退出码 ${code}`}）${lastLine ? '：' + lastLine : ''}`;";

    /** {@code routeSources.route.testsetNotFound}。 */
    public static final String TESTSETNOTFOUND_SOURCE =
            "if (!ts) throw fail('VECTOR_QA_NOT_FOUND', '测试集不存在', 404);";

    /** {@code routeSources.route.testsetBusy}。 */
    public static final String TESTSETBUSY_SOURCE =
            "if (ts.status === 'embedding') throw fail('VECTOR_QA_TASK_BUSY', '测试集正在向量化', 409);";

    /** {@code routeSources.route.testsetNotReady}。 */
    public static final String TESTSETNOTREADY_SOURCE =
            "if (ts.status !== 'ready') throw fail('VECTOR_QA_STATUS_INVALID', `测试集没有可用的查询向量（${ts.error || ts.status}），请重新上传`, 409);";

    /** {@code routeSources.route.dimMismatch}。 */
    public static final String DIMMISMATCH_SOURCE =
            "if (index && status.dim !== index.dim) throw fail('VECTOR_QA_DIM_MISMATCH', `当前配置维度 ${status.dim} 与任务向量维度 ${index.dim} 不一致`);";

    /** {@code routeSources.route.testsetParseFailed}。 */
    public static final String TESTSETPARSEFAILED_SOURCE =
            "if (!parsed.ok) throw fail('VECTOR_QA_PARSE_FAILED', parsed.errors.join('；'), 400, { errors: parsed.errors, warnings: parsed.warnings });";

    /** {@code routeSources.route.equivalenceMissingText}。 */
    public static final String EQUIVALENCEMISSINGTEXT_SOURCE =
            "if (typeof (body && body.text) !== 'string') throw fail('VECTOR_QA_BAD_REQUEST', '缺少 text');";

    /** {@code routeSources.route.equivalenceBusy}。 */
    public static final String EQUIVALENCEBUSY_SOURCE =
            "if (activityOf(task.taskId).runs.length) throw fail('VECTOR_QA_TASK_BUSY', '有质检正在排队或运行，结束后再修改等价 ID 清单', 409);";

    /** {@code routeSources.route.suggestExclude}。 */
    public static final String SUGGESTEXCLUDE_SOURCE =
            "const exclude = ['1', 'true'].includes(url.searchParams.get('excludeNonIntent')) && !!task.config.intentColumn;";

    /** {@code routeSources.route.suggestText}。 */
    public static final String SUGGESTTEXT_SOURCE =
            "return { ...r, excludeNonIntent: !!intent, text: r.groups.map((g) => g.ids.join('；')).join('\\n') };";

    /** {@code routeSources.route.segments}。 */
    public static final String SEGMENTS_SOURCE =
            "const segments = pathname.slice(PREFIX.length).split('/').filter(Boolean);";

    /** {@code routeSources.route.routeNotFound}。 */
    public static final String ROUTENOTFOUND_SOURCE =
            "sendError(res, fail('VECTOR_QA_NOT_FOUND', '接口不存在', 404));";

    /** {@code routeSources.route.optionsHeaders}。 */
    public static final String OPTIONSHEADERS_SOURCE =
            "'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Methods': 'GET, POST, PUT, DELETE, OPTIONS', 'Access-Control-Allow-Headers': 'Content-Type',";

    /** {@code routeSources.route.urlParse}。 */
    public static final String URLPARSE_SOURCE =
            "try { url = new URL(req.url, 'http://' + (req.headers.host || 'localhost')); } catch { return false; }";

    /** {@code routeSources.route.prefixGuard}。 */
    public static final String PREFIXGUARD_SOURCE =
            "if (pathname !== PREFIX && !pathname.startsWith(PREFIX + '/')) return false;";

    /** {@code routeSources.route.rawSentinel}。 */
    public static final String RAWSENTINEL_SOURCE =
            ".then((data) => { if (data !== RAW) sendJson(res, 200, { success: true, data }); })";

    /** {@code routeSources.route.pruneTimer}。 */
    public static final String PRUNETIMER_SOURCE =
            "pruneTimer = setInterval(prune, PRUNE_INTERVAL_MS);";

    /** {@code routeSources.route.maintenanceReconcile}。 */
    public static final String MAINTENANCERECONCILE_SOURCE =
            "store.listTaskIds().forEach((id) => {";

    /** {@code routeSources.route.pruneCall}。 */
    public static final String PRUNECALL_SOURCE =
            "const removed = store.pruneExpiredTasks({ isBusy });";

    /** {@code routeSources.route.clearedKeys}。 */
    public static final String CLEAREDKEYS_SOURCE =
            "const CLEARED_KEYS = {\n"
            +             "  QWEN_KEY: '', DEEPSEEK_KEY: '', KIMI_KEY: '', GLM_KEY: '', VOLCANO_KEY: '',\n"
            +             "  SILICONFLOW_KEY: '', QWEN_EMBEDDING_API_KEY: '', LLM_KEY: '',\n"
            +             "};";

    /** {@code routeSources.route.routesTable}。 */
    public static final String ROUTESTABLE_SOURCE =
            "const ROUTES = [\n"
            +             "  ['GET', 'env', getEnv],\n"
            +             "  ['GET', 'tasks', listTasks],\n"
            +             "  ['POST', 'tasks', createTask],\n"
            +             "  ['GET', 'tasks/:id', getTask],\n"
            +             "  ['DELETE', 'tasks/:id', deleteTask],\n"
            +             "  ['PUT', 'tasks/:id/config', putConfig],\n"
            +             "  ['PUT', 'tasks/:id/intent', putIntent],\n"
            +             "  ['POST', 'tasks/:id/embed', startEmbed],\n"
            +             "  ['POST', 'tasks/:id/cancel', cancelTask],\n"
            +             "  ['POST', 'tasks/:id/runs', createRun],\n"
            +             "  ['GET', 'tasks/:id/runs/:runId', getRun],\n"
            +             "  ['GET', 'tasks/:id/runs/:runId/items', getItems],\n"
            +             "  ['GET', 'tasks/:id/runs/:runId/export', exportItems],\n"
            +             "  ['GET', 'tasks/:id/matrix', getMatrix],\n"
            +             "  ['POST', 'tasks/:id/testsets', uploadTestset],\n"
            +             "  ['POST', 'tasks/:id/testsets/:tsId/evaluate', evaluateTestset],\n"
            +             "  ['PUT', 'tasks/:id/equivalence', putEquivalence],\n"
            +             "  ['GET', 'tasks/:id/equivalence/suggest', suggestEquivalence],\n"
            +             "  ['POST', 'tasks/:id/clone', cloneTask],\n"
            +             "].map(([method, pattern, handler]) => ({ method, parts: pattern.split('/'), handler }));";

    /** {@code routeSources.route.matchRoute}。 */
    public static final String MATCHROUTE_SOURCE =
            "function matchRoute(method, segments) {\n"
            +             "  for (const r of ROUTES) {\n"
            +             "    if (r.method !== method || r.parts.length !== segments.length) continue;\n"
            +             "    const params = {};\n"
            +             "    const ok = r.parts.every((p, i) => {\n"
            +             "      if (p.startsWith(':')) { params[p.slice(1)] = segments[i]; return true; }\n"
            +             "      return p === segments[i];\n"
            +             "    });\n"
            +             "    if (ok) return { handler: r.handler, params };\n"
            +             "  }\n"
            +             "  return null;\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.taskListItem}。 */
    public static final String TASKLISTITEM_SOURCE =
            "function taskListItem(t) {\n"
            +             "  return {\n"
            +             "    taskId: t.taskId, name: t.name, fileName: t.fileName, fileSize: t.fileSize, status: t.status,\n"
            +             "    createdAt: t.createdAt, expiresAt: t.expiresAt, error: t.error || null,\n"
            +             "    preview: t.preview ? { idCount: t.preview.idCount, textCount: t.preview.textCount, uniqueTexts: t.preview.uniqueTexts } : null,\n"
            +             "    embedding: t.embedding && t.embedding.model ? { provider: t.embedding.provider, model: t.embedding.model, actualDim: t.embedding.actualDim || null } : null,\n"
            +             "    runs: (t.runs || []).length,\n"
            +             "    testsets: (t.testsets || []).length,\n"
            +             "  };\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.headlineOf}。 */
    public static final String HEADLINEOF_SOURCE =
            "function headlineOf(run) {\n"
            +             "  const s = run.summary;\n"
            +             "  if (!s) return null;\n"
            +             "  if (run.type === 'evaluate') {\n"
            +             "    return { rows: s.rows, positives: s.positives, negatives: s.negatives, accuracy: s.accuracy, topkRecall: s.topkRecall, indistinguishableRate: s.indistinguishableRate };\n"
            +             "  }\n"
            +             "  // 早于列内留一法的运行是跨列的单份 s.loo\n"
            +             "  const loo = s.looColumns\n"
            +             "    ? {\n"
            +             "      loo: s.looColumns.map((c) => ({\n"
            +             "        column: c.column, accuracy: c.accuracy, topkRecall: c.topkRecall, indistinguishableRate: c.indistinguishableRate, wrong: c.wrong,\n"
            +             "        ...(c.idTiers ? { zeroIds: c.idTiers.zero } : {}), // 早于按 ID 体检的运行没有\n"
            +             "      })),\n"
            +             "    }\n"
            +             "    : { accuracy: s.loo.accuracy, topkRecall: s.loo.topkRecall, indistinguishableRate: s.loo.indistinguishableRate, wrong: s.loo.wrong };\n"
            +             "  return {\n"
            +             "    ...loo,\n"
            +             "    duplicates: s.duplicates.texts,\n"
            +             "    // 早于易混淆 ID 对的运行没有 s.pairs\n"
            +             "    ...(s.pairs ? { pairsMust: s.pairs.must, pairsSuggest: s.pairs.suggest, pairsOptional: s.pairs.optional, sharedTexts: s.pairs.sharedTexts } : {}),\n"
            +             "    outliers: s.outliers.count,\n"
            +             "    ...(s.outliers.strong !== undefined ? { outliersStrong: s.outliers.strong } : {}), // 早于离群文本分级的运行没有\n"
            +             "  };\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.runSummaryOf}。 */
    public static final String RUNSUMMARYOF_SOURCE =
            "function runSummaryOf(run) {\n"
            +             "  return {\n"
            +             "    runId: run.runId, type: run.type, testsetId: run.testsetId || null, status: run.status, params: run.params,\n"
            +             "    createdAt: run.createdAt, startedAt: run.startedAt || null, finishedAt: run.finishedAt || null, error: run.error || null,\n"
            +             "    intent: publicIntent(run.intent),\n"
            +             "    headline: headlineOf(run),\n"
            +             "  };\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.getEnv}。 */
    public static final String GETENV_SOURCE =
            "async function getEnv() {\n"
            +             "  const s = embeddingService().embeddingStatus();\n"
            +             "  return { enabled: !!s.enabled, provider: s.provider || null, model: s.model || null, dim: s.dim || null };\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.detailOf}。 */
    public static final String DETAILOF_SOURCE =
            "function detailOf(task, run, check, { q, eq = [] } = {}) {\n"
            +             "  if (run.status !== 'done') throw fail('VECTOR_QA_STATUS_INVALID', '运行尚未完成', 409);\n"
            +             "  const all = run.type === 'evaluate' ? E.DETAIL_COLUMNS : C.DETAIL_COLUMNS;\n"
            +             "  if (!check || !Object.prototype.hasOwnProperty.call(all, check)) throw fail('VECTOR_QA_BAD_REQUEST', `check 须为 ${Object.keys(all).join(' / ')} 之一`);\n"
            +             "  const columns = all[check];\n"
            +             "  const raw = store.readJsonl(store.files.runDetail(store.taskDir(task.taskId), run.runId, check)) || [];\n"
            +             "  const display = raw.map((r) => {\n"
            +             "    const o = {};\n"
            +             "    columns.forEach(([key, , get]) => { const v = get ? get(r) : r[key]; o[key] = v === undefined ? null : v; });\n"
            +             "    return o;\n"
            +             "  });\n"
            +             "  const kw = String(q || '').trim().toLowerCase();\n"
            +             "  const own = (r, key) => (Object.prototype.hasOwnProperty.call(r, key) ? String(r[key]) : undefined);\n"
            +             "  const keep = raw.map((r, i) => eq.every(([key, v]) => own(r, key) === v)\n"
            +             "    && (!kw || columns.some(([key]) => String(display[i][key] === null ? '' : display[i][key]).toLowerCase().includes(kw))));\n"
            +             "  return { columns, raw: raw.filter((_, i) => keep[i]), display: display.filter((_, i) => keep[i]) };\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.startRun}。 */
    public static final String STARTRUN_SOURCE =
            "function startRun(task, { type, params, testsetId = null, intent = null }) {\n"
            +             "  const runId = store.newId('');\n"
            +             "  const run = {\n"
            +             "    runId, type, testsetId, status: 'queued', params,\n"
            +             "    equivalence: params.useEquivalence ? equivalenceSnapshotOf(task, intent) : null,\n"
            +             "    intent,\n"
            +             "    createdAt: nowIso(), startedAt: null, finishedAt: null, error: null,\n"
            +             "  };\n"
            +             "  store.writeJsonAtomic(store.files.run(store.taskDir(task.taskId), runId), run);\n"
            +             "  syncRun(task.taskId, run);\n"
            +             "  const job = { taskId: task.taskId, runId, cancelled: false, deleted: false, progress: null, child: null, exited: null, finished: false };\n"
            +             "  runQueue.push(job);\n"
            +             "  pumpRuns();\n"
            +             "  return { runId, status: job === runActive ? 'running' : 'queued', position: runPosition(job) };\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.spawnOptions}。 */
    public static final String SPAWNOPTIONS_SOURCE =
            "job.child = spawn(process.execPath, [WORKER, store.taskDir(job.taskId), job.runId], {\n"
            +             "      cwd: ROOT,\n"
            +             "      env: { ...process.env, ...CLEARED_KEYS },\n"
            +             "      stdio: ['ignore', 'ignore', 'pipe', 'ipc'],\n"
            +             "    });";

    /** {@code routeSources.route.withEquivalenceIntent}。 */
    public static final String WITHEQUIVALENCEINTENT_SOURCE =
            "function withEquivalenceIntent(task) {\n"
            +             "  const eq = task.equivalence;\n"
            +             "  if (!eq || !task.config) return task;\n"
            +             "  const column = task.config.intentColumn || '';\n"
            +             "  const values = task.config.intentValues || [];\n"
            +             "  const cached = eq.intent;\n"
            +             "  if (!column ? !cached : cached && cached.column === column && JSON.stringify(cached.values) === JSON.stringify(values)) return task;\n"
            +             "  let intent;\n"
            +             "  try { intent = equivalenceIntentOf(task, equivalenceGroupsOf(task.taskId)); } catch { return task; }\n"
            +             "  return updateTask(task.taskId, (t) => {\n"
            +             "    if (!t.equivalence) return;\n"
            +             "    if (intent) t.equivalence.intent = intent; else delete t.equivalence.intent;\n"
            +             "  }) || task;\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.cancelTaskWork}。 */
    public static final String CANCELTASKWORK_SOURCE =
            "function cancelTaskWork(taskId, deleted) {\n"
            +             "  const result = { embedding: false, testsets: 0, runs: 0 };\n"
            +             "  const count = (job) => { if (job.kind === 'task') result.embedding = true; else result.testsets++; };\n"
            +             "  for (let i = embedQueue.length - 1; i >= 0; i--) {\n"
            +             "    const job = embedQueue[i];\n"
            +             "    if (job.taskId !== taskId) continue;\n"
            +             "    embedQueue.splice(i, 1);\n"
            +             "    job.cancelled = true;\n"
            +             "    job.deleted = deleted;\n"
            +             "    if (!deleted) markEmbedCancelled(job);\n"
            +             "    count(job);\n"
            +             "  }\n"
            +             "  if (embedActive && embedActive.taskId === taskId) {\n"
            +             "    embedActive.cancelled = true;\n"
            +             "    embedActive.deleted = deleted;\n"
            +             "    count(embedActive);\n"
            +             "  }\n"
            +             "  for (let i = runQueue.length - 1; i >= 0; i--) {\n"
            +             "    const job = runQueue[i];\n"
            +             "    if (job.taskId !== taskId) continue;\n"
            +             "    runQueue.splice(i, 1);\n"
            +             "    job.cancelled = true;\n"
            +             "    job.deleted = deleted;\n"
            +             "    if (!deleted) markRunCancelled(job);\n"
            +             "    result.runs++;\n"
            +             "  }\n"
            +             "  if (runActive && runActive.taskId === taskId) {\n"
            +             "    runActive.cancelled = true;\n"
            +             "    runActive.deleted = deleted;\n"
            +             "    if (runActive.child) runActive.child.kill('SIGTERM');\n"
            +             "    result.runs++;\n"
            +             "  }\n"
            +             "  return result;\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.deleteTaskFully}。 */
    public static final String DELETETASKFULLY_SOURCE =
            "async function deleteTaskFully(taskId) {\n"
            +             "  deleting.add(taskId);\n"
            +             "  try {\n"
            +             "    const active = runActive && runActive.taskId === taskId ? runActive : null;\n"
            +             "    cancelTaskWork(taskId, true);\n"
            +             "    if (active && !active.finished) {\n"
            +             "      await waitFor(active.exited, KILL_WAIT_MS);\n"
            +             "      if (!active.finished && active.child) {\n"
            +             "        active.child.kill('SIGKILL');\n"
            +             "        await waitFor(active.exited, KILL_WAIT_MS);\n"
            +             "      }\n"
            +             "    }\n"
            +             "    store.deleteTask(taskId);\n"
            +             "  } finally {\n"
            +             "    deleting.delete(taskId);\n"
            +             "  }\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.reconcileTask}。 */
    public static final String RECONCILETASK_SOURCE =
            "function reconcileTask(task) {\n"
            +             "  if (!task) return task;\n"
            +             "  const id = task.taskId;\n"
            +             "  let changed = false;\n"
            +             "  if (task.status === 'embedding' && !findEmbedJob(id, 'task')) {\n"
            +             "    task.status = 'interrupted';\n"
            +             "    task.error = { code: 'VECTOR_QA_INTERRUPTED', message: '向量化过程中服务重启了，可以从断点重试' };\n"
            +             "    if (task.embedding) task.embedding.error = task.error.message;\n"
            +             "    changed = true;\n"
            +             "  }\n"
            +             "  (task.testsets || []).forEach((s) => {\n"
            +             "    if (s.status === 'embedding' && !findEmbedJob(id, 'testset', s.tsId)) {\n"
            +             "      s.status = 'interrupted';\n"
            +             "      s.error = '查询向量化过程中服务重启了，请重新上传测试集';\n"
            +             "      changed = true;\n"
            +             "    }\n"
            +             "  });\n"
            +             "  (task.runs || []).forEach((r, i) => {\n"
            +             "    if ((r.status !== 'queued' && r.status !== 'running') || findRunJob(id, r.runId)) return;\n"
            +             "    const file = store.files.run(store.taskDir(id), r.runId);\n"
            +             "    const run = store.readJsonSafe(file);\n"
            +             "    if (run && (run.status === 'queued' || run.status === 'running')) {\n"
            +             "      run.status = 'interrupted';\n"
            +             "      run.error = '质检过程中服务重启了，请重新发起';\n"
            +             "      run.finishedAt = nowIso();\n"
            +             "      delete run.pid;\n"
            +             "      store.writeJsonAtomic(file, run);\n"
            +             "    }\n"
            +             "    task.runs[i] = run ? runSummaryOf(run) : { ...r, status: 'interrupted' };\n"
            +             "    changed = true;\n"
            +             "  });\n"
            +             "  if (changed) store.writeTask(task);\n"
            +             "  return task;\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.intentScopeOf}。 */
    public static final String INTENTSCOPEOF_SOURCE =
            "function intentScopeOf(task, params) {\n"
            +             "  if (!params.excludeNonIntent) return null;\n"
            +             "  const extracted = store.readJsonSafe(store.files.texts(store.taskDir(task.taskId)));\n"
            +             "  if (!extracted) throw fail('VECTOR_QA_STATUS_INVALID', '缺少文本抽取结果，请重新确认字段配置', 409);\n"
            +             "  const s = T.intentSummary(sourceSheetOf(task), task.config, extracted);\n"
            +             "  if (!s) throw fail('VECTOR_QA_BAD_REQUEST', `意图标记列「${task.config.intentColumn}」不在表头中，请检查意图设置或关闭「排除非意图节点」`);\n"
            +             "  const excluded = new Set(s.excludedIds);\n"
            +             "  if (!extracted.ids.some((r) => r.texts.length && !excluded.has(r.id))) {\n"
            +             "    throw fail('VECTOR_QA_BAD_REQUEST', '排除非意图节点后没有可质检的 ID，请检查意图取值或关闭「排除非意图节点」');\n"
            +             "  }\n"
            +             "  const { valueCounts, distinctValues, ...scope } = s;\n"
            +             "  return scope;\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.parseBody}。 */
    public static final String PARSEBODY_SOURCE =
            "function parseBody(req) {\n"
            +             "  return new Promise((resolve, reject) => {\n"
            +             "    const parts = [];\n"
            +             "    let total = 0;\n"
            +             "    let tooLarge = false;\n"
            +             "    req.on('data', (chunk) => {\n"
            +             "      if (tooLarge) return;\n"
            +             "      total += chunk.length;\n"
            +             "      if (total > MAX_BODY_BYTES) {\n"
            +             "        tooLarge = true;\n"
            +             "        parts.length = 0;\n"
            +             "        reject(fail('REQUEST_TOO_LARGE', `请求体超过 ${MAX_BODY_BYTES / 1024 / 1024} MB`, 413));\n"
            +             "        return;\n"
            +             "      }\n"
            +             "      parts.push(chunk);\n"
            +             "    });\n"
            +             "    req.on('end', () => {\n"
            +             "      if (tooLarge) return;\n"
            +             "      try {\n"
            +             "        const body = parts.length ? Buffer.concat(parts).toString('utf8') : '';\n"
            +             "        resolve(body ? JSON.parse(body) : {});\n"
            +             "      } catch {\n"
            +             "        reject(fail('REQUEST_JSON_INVALID', 'JSON 请求体无效'));\n"
            +             "      }\n"
            +             "    });\n"
            +             "    req.on('error', reject);\n"
            +             "  });\n"
            +             "}\n"
            +             "";

    /** {@code routeSources.route.handleRequest}。 */
    public static final String HANDLEREQUEST_SOURCE =
            "function handleVectorQaRequest(req, res) {\n"
            +             "  let url;\n"
            +             "  try { url = new URL(req.url, 'http://' + (req.headers.host || 'localhost')); } catch { return false; }\n"
            +             "  const pathname = url.pathname;\n"
            +             "  if (pathname !== PREFIX && !pathname.startsWith(PREFIX + '/')) return false;\n"
            +             "\n"
            +             "  if (req.method === 'OPTIONS') {\n"
            +             "    res.writeHead(204, {\n"
            +             "      'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Methods': 'GET, POST, PUT, DELETE, OPTIONS', 'Access-Control-Allow-Headers': 'Content-Type',\n"
            +             "    });\n"
            +             "    res.end();\n"
            +             "    return true;\n"
            +             "  }\n"
            +             "  const segments = pathname.slice(PREFIX.length).split('/').filter(Boolean);\n"
            +             "  const matched = matchRoute(req.method, segments);\n"
            +             "  if (!matched) {\n"
            +             "    sendError(res, fail('VECTOR_QA_NOT_FOUND', '接口不存在', 404));\n"
            +             "    return true;\n"
            +             "  }\n"
            +             "  Promise.resolve()\n"
            +             "    .then(() => matched.handler({ req, res, url, params: matched.params }))\n"
            +             "    .then((data) => { if (data !== RAW) sendJson(res, 200, { success: true, data }); })\n"
            +             "    .catch((error) => sendError(res, error));\n"
            +             "  return true;\n"
            +             "}\n"
            +             "";

    /** 93 条逐字比对 + 条数守卫。 */
    public static void assertSources() {
        assertThat(VectorQaRoutesGolden.routeSource("route.prefix")).isEqualTo(PREFIX_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.maxBodyBytes")).isEqualTo(MAXBODYBYTES_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.pageSize")).isEqualTo(PAGESIZE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.maxPageSize")).isEqualTo(MAXPAGESIZE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.pruneIntervalMs")).isEqualTo(PRUNEINTERVALMS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.killWaitMs")).isEqualTo(KILLWAITMS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.statusLabels")).isEqualTo(STATUSLABELS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.xlsxMagic")).isEqualTo(XLSXMAGIC_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.sendJson")).isEqualTo(SENDJSON_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.failDefault")).isEqualTo(FAILDEFAULT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.sendErrorBody")).isEqualTo(SENDERRORBODY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.detailsOnlyWhenPresent")).isEqualTo(DETAILSONLYWHENPRESENT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.tooLarge")).isEqualTo(TOOLARGE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.emptyBodyIsObject")).isEqualTo(EMPTYBODYISOBJECT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.jsonInvalid")).isEqualTo(JSONINVALID_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.uploadFileName")).isEqualTo(UPLOADFILENAME_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.uploadMissingFileName")).isEqualTo(UPLOADMISSINGFILENAME_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.uploadExt")).isEqualTo(UPLOADEXT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.uploadMissingBase64")).isEqualTo(UPLOADMISSINGBASE64_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.uploadEmpty")).isEqualTo(UPLOADEMPTY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.xlsxMagicGuard")).isEqualTo(XLSXMAGICGUARD_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.parseFailed")).isEqualTo(PARSEFAILED_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.intParamDefault")).isEqualTo(INTPARAMDEFAULT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.intParamRange")).isEqualTo(INTPARAMRANGE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.contentDispositionAscii")).isEqualTo(CONTENTDISPOSITIONASCII_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.contentDisposition")).isEqualTo(CONTENTDISPOSITION_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.embedPosition")).isEqualTo(EMBEDPOSITION_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.runPosition")).isEqualTo(RUNPOSITION_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.activityDescribe")).isEqualTo(ACTIVITYDESCRIBE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.updateTaskGuard")).isEqualTo(UPDATETASKGUARD_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.taskNotFound")).isEqualTo(TASKNOTFOUND_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.taskBusy")).isEqualTo(TASKBUSY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.statusInvalid")).isEqualTo(STATUSINVALID_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.knownIdsMissing")).isEqualTo(KNOWNIDSMISSING_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.publicIntent")).isEqualTo(PUBLICINTENT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.intentScopeGuard")).isEqualTo(INTENTSCOPEGUARD_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.intentScopeEmpty")).isEqualTo(INTENTSCOPEEMPTY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.effectiveGroups")).isEqualTo(EFFECTIVEGROUPS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.equivalenceSnapshot")).isEqualTo(EQUIVALENCESNAPSHOT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.reconcileEmbedding")).isEqualTo(RECONCILEEMBEDDING_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.reconcileTestset")).isEqualTo(RECONCILETESTSET_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.reconcileRun")).isEqualTo(RECONCILERUN_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.noHeaderSheet")).isEqualTo(NOHEADERSHEET_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.createTaskName")).isEqualTo(CREATETASKNAME_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.autoSheet")).isEqualTo(AUTOSHEET_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.noUniqueTexts")).isEqualTo(NOUNIQUETEXTS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.intentNeedsTexts")).isEqualTo(INTENTNEEDSTEXTS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.embeddingDisabled")).isEqualTo(EMBEDDINGDISABLED_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.equivalenceMissing")).isEqualTo(EQUIVALENCEMISSING_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.loadRun")).isEqualTo(LOADRUN_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.runNotFound")).isEqualTo(RUNNOTFOUND_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.runNotDone")).isEqualTo(RUNNOTDONE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.checkUnknown")).isEqualTo(CHECKUNKNOWN_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.formatRaw")).isEqualTo(FORMATRAW_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.pageSlice")).isEqualTo(PAGESLICE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.exportFileName")).isEqualTo(EXPORTFILENAME_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.matrixMissing")).isEqualTo(MATRIXMISSING_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.finalizeError")).isEqualTo(FINALIZEERROR_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.testsetNotFound")).isEqualTo(TESTSETNOTFOUND_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.testsetBusy")).isEqualTo(TESTSETBUSY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.testsetNotReady")).isEqualTo(TESTSETNOTREADY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.dimMismatch")).isEqualTo(DIMMISMATCH_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.testsetParseFailed")).isEqualTo(TESTSETPARSEFAILED_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.equivalenceMissingText")).isEqualTo(EQUIVALENCEMISSINGTEXT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.equivalenceBusy")).isEqualTo(EQUIVALENCEBUSY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.suggestExclude")).isEqualTo(SUGGESTEXCLUDE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.suggestText")).isEqualTo(SUGGESTTEXT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.segments")).isEqualTo(SEGMENTS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.routeNotFound")).isEqualTo(ROUTENOTFOUND_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.optionsHeaders")).isEqualTo(OPTIONSHEADERS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.urlParse")).isEqualTo(URLPARSE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.prefixGuard")).isEqualTo(PREFIXGUARD_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.rawSentinel")).isEqualTo(RAWSENTINEL_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.pruneTimer")).isEqualTo(PRUNETIMER_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.maintenanceReconcile")).isEqualTo(MAINTENANCERECONCILE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.pruneCall")).isEqualTo(PRUNECALL_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.clearedKeys")).isEqualTo(CLEAREDKEYS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.routesTable")).isEqualTo(ROUTESTABLE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.matchRoute")).isEqualTo(MATCHROUTE_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.taskListItem")).isEqualTo(TASKLISTITEM_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.headlineOf")).isEqualTo(HEADLINEOF_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.runSummaryOf")).isEqualTo(RUNSUMMARYOF_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.getEnv")).isEqualTo(GETENV_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.detailOf")).isEqualTo(DETAILOF_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.startRun")).isEqualTo(STARTRUN_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.spawnOptions")).isEqualTo(SPAWNOPTIONS_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.withEquivalenceIntent")).isEqualTo(WITHEQUIVALENCEINTENT_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.cancelTaskWork")).isEqualTo(CANCELTASKWORK_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.deleteTaskFully")).isEqualTo(DELETETASKFULLY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.reconcileTask")).isEqualTo(RECONCILETASK_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.intentScopeOf")).isEqualTo(INTENTSCOPEOF_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.parseBody")).isEqualTo(PARSEBODY_SOURCE);
        assertThat(VectorQaRoutesGolden.routeSource("route.handleRequest")).isEqualTo(HANDLEREQUEST_SOURCE);
        int count = 0;
        for (java.util.Iterator<String> it = VectorQaRoutesGolden.root().path("routeSources").fieldNames();
             it.hasNext(); ) {
            it.next();
            count += 1;
        }
        assertThat(count).as("机械抽取串的条数").isEqualTo(VectorQaRoutesGolden.SOURCE_COUNT);
    }
}
