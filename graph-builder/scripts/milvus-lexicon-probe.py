#!/usr/bin/env python3
"""批次 0 联调探针：在真 Milvus 上验证「关键词词表 collection」的 schema 级假设。

对应 docs/07-milvus-keyword-recall.md §10.3 的 A1 / A2，外加几条顺手就能验的项：

  A1    dim=1 的 FloatVector + FLAT/L2 索引能否建表、能否 load（RK-1）
  A2    四个 Array<VarChar> 字段写空数组 [] 能否 upsert、能否原样读回（RK-2）
  U-3   字段名 `desc` 是否与保留字冲突
  附带  partition key 标记、describe 字段集合、count/filter、offset 翻页、pk 游标翻页、
        delete by pks、超长值的服务端行为、漏字段 upsert 的服务端行为、
        对占位向量发 search 会得到什么（RK-3 的实证）

只依赖 python3 标准库；不读写仓库内任何文件，默认只用一个独立的探针 collection，
跑完自动 drop（`KEEP=1` 可保留），**绝不触碰主 collection `graph_scene_text`**。

用法：
  python3 scripts/milvus-lexicon-probe.py
  MILVUS_URL=http://10.0.0.5:19530 MILVUS_TOKEN=xxx python3 scripts/milvus-lexicon-probe.py
  MILVUS_LEXICON_DIM=1 python3 scripts/milvus-lexicon-probe.py    # 复现「dim=1 被拒」（RK-1）
  SCHEMA_JSON=/tmp/lexicon-schema.json python3 scripts/milvus-lexicon-probe.py   # A16：对拍 Java 载荷
  KEEP=1 python3 scripts/milvus-lexicon-probe.py

环境变量：MILVUS_URL（默认 http://localhost:19530）、MILVUS_DB、MILVUS_TOKEN、
MILVUS_USER / MILVUS_PASSWORD、PROBE_COLLECTION（默认 graph_scene_text_lexicon_probe）、
MILVUS_LEXICON_DIM（默认 4，即批次 0 之后定稿的占位向量维度）、SCHEMA_JSON、KEEP。

批次 0 实测：Milvus 2.6.0 拒绝 dim=1（invalid dimension: 1. should be in range 2 ~ 32768）
⇒ 缺省值已从 1 改成定稿的 4；要复现当初的拒绝，显式给 MILVUS_LEXICON_DIM=1。
退出码：有 FAIL 时非 0，否则 0（INFO 项不计入）。
"""

import json
import os
import sys
import time
import urllib.error
import urllib.request

MILVUS_URL = os.environ.get("MILVUS_URL", "http://localhost:19530").rstrip("/")
BASE = MILVUS_URL + "/v2/vectordb"
DB_NAME = os.environ.get("MILVUS_DB", "").strip()
COLLECTION = os.environ.get("PROBE_COLLECTION", "graph_scene_text_lexicon_probe")
DIM = int(os.environ.get("MILVUS_LEXICON_DIM", "4"))
KEEP = os.environ.get("KEEP", "").strip() != ""
GRAPH_ID = "probe_g"
NUM_PARTITIONS = 16
ARRAY_MAX_CAPACITY = 512
ARRAY_ELEMENT_MAX_LENGTH = 512
SCALAR_FIELDS = [
    "pk", "graph_id", "leaf_ref", "scene_index", "title", "func_id", "menu",
    "scene_type", "desc", "rp_aliases", "rp_recall_terms", "rp_recall_term_sets",
    "rp_negative_examples",
]
VECTOR_FIELD = "placeholder_vector"
EXPECTED_FIELDS = SCALAR_FIELDS + [VECTOR_FIELD]
OUTPUT_FIELDS = [field for field in SCALAR_FIELDS if field != "graph_id"]
ZERO_VECTOR = [0.0] * DIM

results = []


def record(kind, name, ok, detail):
    results.append((kind, name, ok, detail))
    print("  %-4s  %-46s %s" % (kind, name, detail))


def check(name, ok, detail=""):
    record("PASS" if ok else "FAIL", name, bool(ok), detail)
    return bool(ok)


def info(name, detail):
    record("INFO", name, True, detail)


def auth_header():
    token = os.environ.get("MILVUS_TOKEN", "").strip()
    if token:
        return "Bearer " + token
    user = os.environ.get("MILVUS_USER", "").strip()
    password = os.environ.get("MILVUS_PASSWORD", "").strip()
    if user or password:
        return "Bearer " + user + ":" + password
    return ""


def call(path, body=None, timeout=180):
    """返回 (ok, parsed)。ok = HTTP 2xx 且业务 code == 0（与 MilvusClient.request 同口径）。"""
    payload = dict(body or {})
    if DB_NAME:
        payload = dict({"dbName": DB_NAME}, **payload)
    request = urllib.request.Request(BASE + "/" + path,
                                     data=json.dumps(payload).encode("utf-8"), method="POST")
    request.add_header("Content-Type", "application/json")
    header = auth_header()
    if header:
        request.add_header("Authorization", header)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status, text = response.status, response.read().decode("utf-8")
    except urllib.error.HTTPError as error:
        status, text = error.code, error.read().decode("utf-8", "replace")
    except Exception as error:
        return False, {"message": "transport error: %s" % error, "http": None}
    try:
        parsed = json.loads(text) if text.strip() else {}
    except json.JSONDecodeError:
        parsed = {"message": text[:300]}
    if not isinstance(parsed, dict):
        parsed = {"message": str(parsed)[:300]}
    parsed["http"] = status
    return status < 400 and parsed.get("code", 0) == 0, parsed


def param_of(field, key):
    """describeCollection 的 field.params 是 [{key,value}] 列表，不是对象。"""
    for item in (field.get("params") or []):
        if isinstance(item, dict) and item.get("key") == key:
            return str(item.get("value"))
    return ""


def message_of(parsed):
    text = str(parsed.get("message") or parsed.get("Message") or parsed.get("__raw__") or "")
    return (text[:220] + "…") if len(text) > 220 else text


def brief(parsed):
    return "http=%s code=%s %s" % (parsed.get("http"), parsed.get("code"), message_of(parsed))


def schema_payload():
    """逐字对齐 docs/07 §3.6 的建表载荷（dim 可由 MILVUS_LEXICON_DIM 覆盖）。"""
    def var_char(name, max_length, primary=False, partition_key=False):
        field = {"fieldName": name, "dataType": "VarChar"}
        if primary:
            field["isPrimary"] = True
        if partition_key:
            field["isPartitionKey"] = True
        field["elementTypeParams"] = {"max_length": str(max_length)}
        return field

    def array_field(name):
        return {"fieldName": name, "dataType": "Array", "elementDataType": "VarChar",
                "elementTypeParams": {"max_capacity": str(ARRAY_MAX_CAPACITY),
                                      "max_length": str(ARRAY_ELEMENT_MAX_LENGTH)}}

    fields = [
        var_char("pk", 200, primary=True),
        var_char("graph_id", 128, partition_key=True),
        var_char("leaf_ref", 200),
        {"fieldName": "scene_index", "dataType": "Int32"},
        var_char("title", 512),
        var_char("func_id", 64),
        var_char("menu", 1024),
        var_char("scene_type", 64),
        var_char("desc", 65535),
        array_field("rp_aliases"),
        array_field("rp_recall_terms"),
        array_field("rp_recall_term_sets"),
        array_field("rp_negative_examples"),
        {"fieldName": VECTOR_FIELD, "dataType": "FloatVector",
         "elementTypeParams": {"dim": str(DIM)}},
    ]
    return {
        "collectionName": COLLECTION,
        "schema": {"autoID": False, "enableDynamicField": False, "fields": fields},
        "indexParams": [{"metricType": "L2", "fieldName": VECTOR_FIELD,
                         "indexName": "placeholder_idx", "params": {"index_type": "FLAT"}}],
        "params": {"numPartitions": NUM_PARTITIONS},
    }


def probe_java_schema():
    """A16：Java 的 MilvusClient.buildLexiconCollectionSchema 产物与本探针载荷是否等价。

    给了 SCHEMA_JSON 才对拍（文件由 Java 侧导出，见 docs/07 §10.3 A16）；
    collectionName 各自取自己的，只比 schema 形态本身。
    """
    path = os.environ.get("SCHEMA_JSON", "").strip()
    if not path:
        info("A16 Java 载荷对拍", "未给 SCHEMA_JSON，跳过")
        return
    try:
        with open(path, encoding="utf-8") as handle:
            java = json.load(handle)
    except (OSError, ValueError) as error:
        check("A16 Java 载荷对拍", False, "读 %s 失败：%s" % (path, error))
        return
    java = dict(java)
    java["collectionName"] = COLLECTION
    mine = schema_payload()
    if java == mine:
        check("A16 Java 载荷对拍", True, "14 字段 / indexParams / params 与探针载荷全等")
        return
    differing = sorted(key for key in set(java) | set(mine) if java.get(key) != mine.get(key))
    check("A16 Java 载荷对拍", False, "顶层键不一致：%s" % ", ".join(differing))
    for key in differing:
        print("        java.%s = %s" % (key, json.dumps(java.get(key), ensure_ascii=False)[:400]))
        print("        probe.%s = %s" % (key, json.dumps(mine.get(key), ensure_ascii=False)[:400]))


def row(pk, leaf_key, title, func_id, menu, scene_type, desc,
        aliases, terms, term_sets, negatives):
    """一行词表实体，键序即 docs/07 §7.2 的样例键序。"""
    return {
        "pk": pk,
        "graph_id": GRAPH_ID,
        "leaf_ref": "%s:leaf:%s" % (GRAPH_ID, leaf_key),
        "scene_index": 0,
        "title": title,
        "func_id": func_id,
        "menu": menu,
        "scene_type": scene_type,
        "desc": desc,
        "rp_aliases": aliases,
        "rp_recall_terms": terms,
        "rp_recall_term_sets": term_sets,
        "rp_negative_examples": negatives,
        VECTOR_FIELD: ZERO_VECTOR,
    }


def query_all(filter_text=None, output_fields=None, limit=1000, offset=0):
    body = {
        "collectionName": COLLECTION,
        "filter": filter_text or 'graph_id == "%s"' % GRAPH_ID,
        "outputFields": output_fields or OUTPUT_FIELDS,
        "limit": limit,
        "offset": offset,
        "consistencyLevel": "Strong",
    }
    return call("entities/query", body)


ARRAY_FIELDS = ["rp_aliases", "rp_recall_terms", "rp_recall_term_sets", "rp_negative_examples"]


def unwrap_array(value):
    """Milvus 2.6.0 的 REST query 把 Array 字段返回成内部 proto-JSON 形态，需要拆包：

      非空 → {"Data": {"StringData": {"data": [...]}}}
      空   → {"Data": None}
      （也兼容未来版本直接返回纯数组）
    """
    if isinstance(value, list):
        return value
    if not isinstance(value, dict):
        return value
    data = value.get("Data", value.get("data"))
    if data is None:
        return []
    if isinstance(data, list):
        return data
    if isinstance(data, dict):
        for holder in ("StringData", "LongData", "JsonData", "FloatData", "BoolData"):
            inner = data.get(holder)
            if isinstance(inner, dict) and isinstance(inner.get("data"), list):
                return inner["data"]
            if isinstance(inner, list):
                return inner
    return value


def raw_shape(value):
    """把原始返回形态压成一行，供文档引用。"""
    return json.dumps(value, ensure_ascii=False)[:120]


def load_state_of(parsed):
    """归一化 loadState，口径对齐 MilvusClient.normalizeLoadState（loadState / load_state / state）。"""
    data = parsed.get("data")
    if isinstance(data, str):
        return data
    if isinstance(data, dict):
        for key in ("loadState", "load_state", "state"):
            if data.get(key):
                return str(data[key])
    return ""


def is_loaded(state):
    """口径对齐 MilvusClient.isLoadedState：含 loaded，且不含 not / loading。"""
    lowered = state.lower()
    return "loaded" in lowered and "not" not in lowered and "loading" not in lowered


def wait_loaded(deadline_seconds=120):
    started = time.time()
    last = {}
    while time.time() - started < deadline_seconds:
        ok, parsed = call("collections/get_load_state", {"collectionName": COLLECTION}, timeout=30)
        last = parsed
        if ok and is_loaded(load_state_of(parsed)):
            return True, parsed
        time.sleep(2)
    return False, last


def main():
    print("Milvus 词表 collection 探针")
    print("  url        = %s" % BASE)
    print("  db         = %s" % (DB_NAME or "(default)"))
    print("  collection = %s" % COLLECTION)
    print("  dim        = %d   numPartitions = %d" % (DIM, NUM_PARTITIONS))
    print("")

    print("[0] 连通性")
    ok, parsed = call("collections/list", {}, timeout=30)
    if not check("collections/list 可达", ok, brief(parsed)):
        return finish()
    existing = parsed.get("data") or []
    info("既有 collection", "%d 个%s" % (len(existing), "" if COLLECTION not in existing else "（含同名探针 collection，将先 drop）"))

    print("")
    print("[1] 清理同名探针 collection")
    if COLLECTION in existing:
        ok, parsed = call("collections/drop", {"collectionName": COLLECTION}, timeout=60)
        check("drop 旧探针 collection", ok, brief(parsed))
    else:
        info("无需清理", "不存在 %s" % COLLECTION)

    print("")
    print("[2] A1：dim=%d 建表（FLAT/L2 + partition key + numPartitions=%d）" % (DIM, NUM_PARTITIONS))
    ok, parsed = call("collections/create", schema_payload(), timeout=180)
    if not check("A1 建表成功（含字段名 `desc`）", ok, brief(parsed)):
        info("A1 回退建议", "RK-1：dim 下限实测为 2（缺省已定稿 4）；若报 `desc` 保留字冲突则按 U-3 改名 description")
        return finish()

    ok, parsed = call("collections/describe", {"collectionName": COLLECTION}, timeout=30)
    if check("describeCollection 成功", ok, brief(parsed)):
        data = parsed.get("data") or {}
        fields = data.get("fields") or []
        names = [field.get("name") for field in fields]
        check("字段名集合 == 14 个约定字段", sorted(names) == sorted(EXPECTED_FIELDS),
              "实际 %d 个：%s" % (len(names), ",".join(str(name) for name in names)))
        partition_keys = [field.get("name") for field in fields if field.get("partitionKey")]
        check("graph_id 是 partition key", partition_keys == ["graph_id"], "实际 %s" % partition_keys)
        vector = next((field for field in fields if field.get("name") == VECTOR_FIELD), {})
        actual_dim = param_of(vector, "dim")
        check("占位向量 dim == %d" % DIM, actual_dim == str(DIM),
              "实际 dim=%s type=%s" % (actual_dim, vector.get("type")))
        arrays = {field.get("name"): field for field in fields if field.get("type") == "Array"}
        check("四个 rp_* 都是 Array<VarChar> 类型", sorted(arrays) == sorted(
            ["rp_aliases", "rp_recall_terms", "rp_recall_term_sets", "rp_negative_examples"]),
              "实际 %s" % sorted(arrays))
        capacity_ok = all(param_of(field, "max_capacity") == str(ARRAY_MAX_CAPACITY)
                          and param_of(field, "max_length") == str(ARRAY_ELEMENT_MAX_LENGTH)
                          and field.get("elementType") == "VarChar" for field in arrays.values())
        check("数组 max_capacity=%d / 元素 max_length=%d 生效" % (ARRAY_MAX_CAPACITY, ARRAY_ELEMENT_MAX_LENGTH),
              capacity_ok, "实际 %s" % {name: (param_of(field, "max_capacity"), param_of(field, "max_length"),
                                             field.get("elementType")) for name, field in sorted(arrays.items())})
        check("desc 建为 VarChar(65535)（U-3 无保留字冲突）",
              param_of(next((f for f in fields if f.get("name") == "desc"), {}), "max_length") == "65535",
              "实际 %s" % param_of(next((f for f in fields if f.get("name") == "desc"), {}), "max_length"))
        check("numPartitions == %d" % NUM_PARTITIONS, str(data.get("partitionsNum")) == str(NUM_PARTITIONS),
              "实际 partitionsNum=%s shardsNum=%s" % (data.get("partitionsNum"), data.get("shardsNum")))
        check("enableDynamicField == false", data.get("enableDynamicField") is False,
              "实际 %r" % data.get("enableDynamicField"))
        index_names = [index.get("name") or index.get("indexName") for index in (data.get("indexes") or [])]
        check("占位向量索引已建（placeholder_idx / FLAT / L2）", "placeholder_idx" in index_names,
              "实际 %s" % (data.get("indexes") or index_names))

    print("")
    print("[2b] A16：Java 建表载荷对拍（SCHEMA_JSON）")
    probe_java_schema()

    print("")
    print("[3] A1：load + 等待 Loaded")
    ok, parsed = call("collections/load", {"collectionName": COLLECTION}, timeout=120)
    check("collections/load 成功", ok, brief(parsed))
    ok, parsed = wait_loaded()
    if not check("loadState == Loaded", ok, "loadState=%r %s" % (load_state_of(parsed), brief(parsed))):
        return finish()
    info("loadProgress", str((parsed.get("data") or {}).get("loadProgress")))

    print("")
    print("[4] A2：upsert 三行（空数组 / 非空数组 / 空串标量）")
    rows = [
        row("%s:scene:F0001:0" % GRAPH_ID, "F0001", "退款管理", "F0001", "转账汇款/跨行转账", "QUERY",
            "支持用户查询与发起退款", [], [], [], []),
        row("%s:scene:F0002:0" % GRAPH_ID, "F0002", "定点药店查询", "F0002", "生活缴费/医保", "QUERY",
            "查询医保定点药店", ["怎么查定点药店", "药店"], ["退款进度", "到账时间"], ["药店、定点", "医保 定点 药店"], []),
        row("%s:scene:F0003:0" % GRAPH_ID, "F0003", "空串标量行", "", "", "ASK", "", [], [], [], []),
    ]
    ok, parsed = call("entities/upsert", {"collectionName": COLLECTION, "data": rows}, timeout=180)
    if not check("A2 upsert 成功（四个 rp_* 写 []）", ok, brief(parsed)):
        info("A2 回退建议", "RK-2：改用 nullable:true + 缺席不写该键，并同步 §7.3 契约")
        return finish()
    info("upsertCount", str((parsed.get("data") or {}).get("upsertCount")))

    print("")
    print("[5] A2：读回校验（Strong 一致性）")
    ok, parsed = query_all()
    if not check("query 成功", ok, brief(parsed)):
        return finish()
    data = parsed.get("data") or []
    by_pk = {item.get("pk"): item for item in data}
    check("读回行数 == 3", len(data) == 3, "实际 %d 行" % len(data))
    empty_row = by_pk.get("%s:scene:F0001:0" % GRAPH_ID) or {}
    full_row = by_pk.get("%s:scene:F0002:0" % GRAPH_ID) or {}
    nested = all(isinstance(row.get(field), dict) for row in (empty_row, full_row) for field in ARRAY_FIELDS)
    check("Array 字段读回是嵌套 proto-JSON（消费侧必须 unwrap，§7.3）", nested,
          "空数组原始形态 %s；非空原始形态 %s" % (raw_shape(empty_row.get("rp_aliases")),
                                                raw_shape(full_row.get("rp_recall_term_sets"))))
    check("空数组 unwrap 后 == []（不是 null、不缺键）",
          all(unwrap_array(empty_row.get(field)) == [] for field in ARRAY_FIELDS),
          "实际 %s" % {field: unwrap_array(empty_row.get(field)) for field in ARRAY_FIELDS})
    check("非空数组 unwrap 后逐字相同（含顿号词组原文）",
          unwrap_array(full_row.get("rp_recall_term_sets")) == ["药店、定点", "医保 定点 药店"]
          and unwrap_array(full_row.get("rp_aliases")) == ["怎么查定点药店", "药店"]
          and unwrap_array(full_row.get("rp_recall_terms")) == ["退款进度", "到账时间"],
          "实际 term_sets=%s aliases=%s terms=%s" % (
              unwrap_array(full_row.get("rp_recall_term_sets")),
              unwrap_array(full_row.get("rp_aliases")),
              unwrap_array(full_row.get("rp_recall_terms"))))
    blank_row = by_pk.get("%s:scene:F0003:0" % GRAPH_ID) or {}
    check("空串标量读回为 \"\"（func_id / menu / desc）",
          blank_row.get("func_id") == "" and blank_row.get("menu") == "" and blank_row.get("desc") == "",
          "实际 func_id=%r menu=%r desc=%r" % (blank_row.get("func_id"), blank_row.get("menu"), blank_row.get("desc")))
    check("scene_index 读回为整数 0", empty_row.get("scene_index") == 0, "实际 %r" % empty_row.get("scene_index"))
    check("outputFields 不含占位向量时不回传它", VECTOR_FIELD not in empty_row, "实际键 %s" % sorted(empty_row))
    info("Array 字段原始返回形态（写进 §7.3 契约）",
         "空 = %s / 非空 = %s" % (raw_shape(empty_row.get("rp_negative_examples")),
                                 raw_shape(full_row.get("rp_recall_terms"))))

    print("")
    print("[6] count / 翻页 / 删除（prune 可行性）")
    ok, parsed = call("entities/query", {
        "collectionName": COLLECTION, "filter": 'graph_id == "%s"' % GRAPH_ID,
        "outputFields": ["count(*)"], "consistencyLevel": "Strong"}, timeout=60)
    count_value = None
    if check("count(*) 查询成功", ok, brief(parsed)):
        items = parsed.get("data") or []
        count_value = items[0].get("count(*)") if items else None
        check("count(*) == 3", str(count_value) == "3", "实际 %r" % count_value)

    ok, first_page = query_all(limit=2, offset=0)
    ok2, second_page = query_all(limit=2, offset=2)
    page_pks = [item.get("pk") for item in (first_page.get("data") or [])] + \
               [item.get("pk") for item in (second_page.get("data") or [])]
    check("offset 翻页取满 3 行且无重复", ok and ok2 and len(set(page_pks)) == 3,
          "第一页 %d 行 + 第二页 %d 行" % (len(first_page.get("data") or []), len(second_page.get("data") or [])))

    cursor_pk = sorted(by_pk)[0]
    ok, parsed = query_all(filter_text='graph_id == "%s" and pk > "%s"' % (GRAPH_ID, cursor_pk))
    check("pk 游标翻页可用（filter 支持 pk >）", ok and len(parsed.get("data") or []) == 2,
          "游标 %s → %d 行 %s" % (cursor_pk, len(parsed.get("data") or []), "" if ok else brief(parsed)))

    victim = "%s:scene:F0003:0" % GRAPH_ID
    ok, parsed = call("entities/delete", {"collectionName": COLLECTION,
                                           "filter": 'pk in ["%s"]' % victim}, timeout=60)
    if check("delete by filter（pruneStale 依赖）成功", ok, brief(parsed)):
        ok, parsed = call("entities/query", {
            "collectionName": COLLECTION, "filter": 'graph_id == "%s"' % GRAPH_ID,
            "outputFields": ["count(*)"], "consistencyLevel": "Strong"}, timeout=60)
        items = parsed.get("data") or []
        left = items[0].get("count(*)") if items else None
        check("删除后 count(*) == 2", str(left) == "2", "实际 %r" % left)

    print("")
    print("[7] 附带实证（INFO，不计入成败）")
    long_value = "长" * (ARRAY_ELEMENT_MAX_LENGTH + 1)
    ok, parsed = call("entities/upsert", {"collectionName": COLLECTION, "data": [
        row("%s:scene:F9999:0" % GRAPH_ID, "F9999", "超长元素行", "F9999", "", "QUERY", "",
            [], [long_value], [], [])]}, timeout=60)
    info("服务端对 %d 字符元素（上限 %d）的行为" % (len(long_value), ARRAY_ELEMENT_MAX_LENGTH),
         ("拒绝：" + brief(parsed)) if not ok else "接受（⇒ §3.5 的 build 阶段校验是唯一防线，硬失败策略仍必要）")
    if ok:
        call("entities/delete", {"collectionName": COLLECTION,
                                 "filter": 'pk in ["%s:scene:F9999:0"]' % GRAPH_ID}, timeout=60)

    partial = row("%s:scene:F8888:0" % GRAPH_ID, "F8888", "漏字段行", "F8888", "", "QUERY", "", [], [], [], [])
    partial.pop("menu")
    ok, parsed = call("entities/upsert", {"collectionName": COLLECTION, "data": [partial]}, timeout=60)
    if ok:
        ok_read, read = query_all(filter_text='pk == "%s:scene:F8888:0"' % GRAPH_ID)
        got = (read.get("data") or [{}])[0].get("menu", "<missing>")
        info("漏 menu 字段 upsert 后 menu 的值", "接受，读回 %r（⇒ §6.2「必须带全部 14 个字段」成立）" % got)
        call("entities/delete", {"collectionName": COLLECTION,
                                 "filter": 'pk in ["%s:scene:F8888:0"]' % GRAPH_ID}, timeout=60)
    else:
        info("漏 menu 字段 upsert 后 menu 的值", "服务端直接拒绝：" + brief(parsed))

    ok, parsed = call("entities/search", {
        "collectionName": COLLECTION, "data": [ZERO_VECTOR], "annsField": VECTOR_FIELD,
        "limit": 3, "outputFields": ["pk"], "filter": 'graph_id == "%s"' % GRAPH_ID}, timeout=60)
    if ok:
        distances = [item.get("distance") for item in (parsed.get("data") or [])]
        info("对占位向量发 search（RK-3 实证）",
             "不报错，返回 %d 行，distance=%s ⇒ 全是伪结果，§3.4 的「禁止 ANN」必须写进契约"
             % (len(distances), distances))
    else:
        info("对占位向量发 search（RK-3 实证）", "被拒绝：" + brief(parsed))

    print("")
    print("[7b] 长度上限的单位实测（字符 vs UTF-8 字节）—— 决定 §3.5 的 requireFit 怎么算")
    probe_length_unit()

    print("")
    print("[8] 清理")
    if KEEP:
        info("保留探针 collection", "KEEP=1，%s 未 drop（人工查看后请自行清理）" % COLLECTION)
    else:
        ok, parsed = call("collections/drop", {"collectionName": COLLECTION}, timeout=60)
        check("drop 探针 collection", ok, brief(parsed))

    return finish()


def try_upsert(pk_suffix, title, terms):
    """写一行探针数据，返回 (ok, parsed)；成功则顺手删掉，保持行数干净。"""
    pk = "%s:scene:%s:0" % (GRAPH_ID, pk_suffix)
    ok, parsed = call("entities/upsert", {"collectionName": COLLECTION, "data": [
        row(pk, pk_suffix, title, pk_suffix, "", "QUERY", "", [], terms, [], [])]}, timeout=60)
    call("entities/delete", {"collectionName": COLLECTION, "filter": 'pk in ["%s"]' % pk}, timeout=60)
    return ok, parsed


def probe_length_unit():
    """`title` 上限 512：用「300 个汉字 = 900 UTF-8 字节」区分服务端按字符还是按字节校验。"""
    han = "\u957f"
    accepted_300_han, parsed_300 = try_upsert("P0001", han * 300, [])
    accepted_170_han, _ = try_upsert("P0002", han * 170, [])
    accepted_512_ascii, _ = try_upsert("P0003", "a" * 512, [])
    accepted_513_ascii, parsed_513 = try_upsert("P0004", "a" * 513, [])

    if not accepted_300_han and accepted_170_han:
        unit = "UTF-8 字节"
    elif accepted_300_han:
        unit = "字符"
    else:
        unit = "无法判定"
    check("判定 max_length 的单位", unit != "无法判定",
          "**%s**（300 汉字/900 字节 %s；170 汉字/510 字节 %s；512 ASCII %s；513 ASCII %s）"
          % (unit, "被拒" if not accepted_300_han else "通过",
             "通过" if accepted_170_han else "被拒",
             "通过" if accepted_512_ascii else "被拒",
             "被拒" if not accepted_513_ascii else "通过"))
    if unit == "UTF-8 字节":
        info("§3.5 的直接影响",
             "requireFit 必须按 **UTF-8 字节数**校验（不是 String.length()）；A13 的实测 max 也要按字节重算"
             "（汉字 ×3）。服务端原文：%s" % message_of(parsed_300))
    else:
        info("§3.5 的直接影响", "按字符数校验即可（String.length()）；服务端对 513 ASCII 的原文：%s"
             % message_of(parsed_513))
    check("服务端确实强制上限（513 ASCII 被拒）", not accepted_513_ascii, brief(parsed_513))
    ok, parsed = call("entities/query", {
        "collectionName": COLLECTION, "filter": 'graph_id == "%s"' % GRAPH_ID,
        "outputFields": ["count(*)"], "consistencyLevel": "Strong"}, timeout=60)
    items = parsed.get("data") or []
    left = items[0].get("count(*)") if items else None
    check("长度探针行已全部清理干净（count 回到 2）", str(left) == "2", "实际 %r" % left)


def finish():
    failed = [item for item in results if item[0] == "FAIL"]
    passed = [item for item in results if item[0] == "PASS"]
    print("")
    print("=" * 72)
    print("结果：PASS %d / FAIL %d / INFO %d" % (len(passed), len(failed), len(results) - len(passed) - len(failed)))
    for item in failed:
        print("  FAIL  %s → %s" % (item[1], item[3]))
    print("=" * 72)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
