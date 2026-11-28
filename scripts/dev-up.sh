#!/usr/bin/env bash
# 拉起本地测试环境：后端 fat jar 同源托管前端页面，一个进程出 API + UI。
#
#   scripts/dev-up.sh                       用仓内 ./data（可能是空库，资产列表为空）
#   PORT=8080 scripts/dev-up.sh             换端口
#   DATA_DIR=/abs/path/data scripts/dev-up.sh   指定已有数据目录
#   SKIP_BUILD=1 scripts/dev-up.sh          跳过 jar / 前端产物的按需构建
#   JAVA_OPTS="-Xmx2g" scripts/dev-up.sh    透传堆与 GC 参数（默认空 = JVM 默认堆，约物理内存 1/4）
#   EMBEDDING_CACHE_MAX_ENTRIES=3000 scripts/dev-up.sh
#                                           限住向量缓存条数（常驻堆 ≈ 条数 × 29KB），
#                                           小内存机器部署大图时防 OutOfMemoryError
#   DEFAULT_TEMPLATE_KEY=template.intent.v4 scripts/dev-up.sh
#                                           注册资产不给模板来源时兜底到内置模板
#                                           （**刻意偏离 Node 的 400 契约**，默认关闭）
#
# 每套环境固定的配置建议写 config/config.yml（拷 config/config.yml.example 改值）；
# 本脚本末尾传的是真环境变量，优先级高于它 ⇒ 临时覆盖照样生效。
# ⚠ 脚本**不 source .env**：Spring Boot 也不读 .env。
#
# 依赖：JDK 17；产物缺失时会按需调用 mvn / npm（SKIP_BUILD=1 可跳过）。
#
# 想要一份有内容的数据目录：把现成的 data/ 拷一份再用 DATA_DIR 指过去，或直接指向你已有的库。
# 空库起来也能用——模板库会自动播种，注册资产时选内置模板即可。
#
# 模板库不用手工铺：服务启动时会把 jar 内置的 template.intent.v4.json 补进 DATA_DIR
# （幂等、绝不覆盖已有文件），日志里能看到「模板库 补 N 个 / 已有 M 个」。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PORT="${PORT:-3000}"
JAR="graph-builder-server/target/graph-builder-server-1.0.0.jar"
# 调用方没给就用仓内 ./data；给了就原样透传（真环境变量优先级高于 config/config.yml）。
# DEFAULT_TEMPLATE_KEY 不在这里赋值：由 exec 直接继承调用方环境，没设就是**关闭**（同 Node 契约）。
DATA_DIR="${DATA_DIR:-$ROOT/data}"

if [ "${SKIP_BUILD:-}" = "" ]; then
  if [ ! -f "$JAR" ]; then
    echo "[dev-up] 构建后端 fat jar"
    mvn -B -DskipTests package
  fi
  if [ ! -f web/dist/index.html ]; then
    echo "[dev-up] 构建前端产物"
    npm run build:web
  fi
fi

echo "[dev-up] DATA_DIR=$DATA_DIR"
echo "[dev-up] WEB_DIST_DIR=${WEB_DIST_DIR:-web/dist}"
echo "[dev-up] 前端   http://localhost:$PORT/"
echo "[dev-up] 探活   http://localhost:$PORT/healthz"
echo "[dev-up] 资产   http://localhost:$PORT/api/org-graph/assets"
# JAVA_OPTS 刻意不加引号：要按空格拆成多个参数（空值时等于没传）
DATA_DIR="$DATA_DIR" PORT="$PORT" exec java ${JAVA_OPTS:-} -jar "$JAR"
