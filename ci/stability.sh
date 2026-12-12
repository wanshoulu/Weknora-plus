#!/usr/bin/env bash
# stability.sh — 契约用例集稳定性验证：默认套件连跑 N 轮，证明不会随机变红
#
# 为什么需要它：一套会随机变红的契约用例比没有用例更糟——团队会学会「红了就重跑」，
# 真回归被当成抖动忽略掉。run-ci.sh 单轮绿不足以说明问题，必须在**整轮套件**层面
# 重复采样。README「稳定性」一节记录的 10 轮 / 3700 断言 / 0 失败就是本脚本产出的。
#
# 用法：
#   N=10 ./ci/stability.sh          # 默认 10 轮，约 15 分钟
#   N=3  ./ci/stability.sh          # 快速抽查
#
# 与 run-ci.sh 的区别：run-ci.sh 验「契约对不对」，本脚本验「契约断言稳不稳」。
# 两者都不写资产；本脚本额外在首尾比对一次资产指纹，作为整轮只读的终检。

set -u

CI_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(dirname "$CI_DIR")"
cd "$REPO_DIR" || exit 2

N="${N:-10}"
CI_GB_CONTAINER="${CI_GB_CONTAINER:-graph-builder}"
CI_GB_DATA_DIR="${CI_GB_DATA_DIR:-/data/graphs}"

command -v docker >/dev/null 2>&1 || { echo "需要 docker" >&2; exit 2; }

# 资产指纹：逐文件 md5 排序后再整体 md5。
# ★ 必须排除 quality/scans/ —— 该目录是 run-ci.sh 白名单放行的缓存，
#   每轮 quality-scan 都会重写（scanId 与时间戳都变）。不排除的话首尾必然不同，
#   会把「缓存刷新」误报成「资产被改」，这个假报实测踩过。
FP_CMD="find ${CI_GB_DATA_DIR} -type f -not -path '*/quality/scans/*' -exec md5sum {} \\; 2>/dev/null | sed 's|${CI_GB_DATA_DIR}/||' | sort"
CNT_CMD="find ${CI_GB_DATA_DIR} -type f -not -path '*/quality/scans/*' 2>/dev/null | wc -l"

vol_fp() { docker exec "$CI_GB_CONTAINER" sh -c "$FP_CMD" 2>/dev/null | md5sum | cut -d' ' -f1; }
vol_cnt() { docker exec "$CI_GB_CONTAINER" sh -c "$CNT_CMD" 2>/dev/null | tr -d ' '; }

echo "════════════════════════════════════════════════════"
echo " 稳定性验证：默认套件连跑 $N 轮"
echo "════════════════════════════════════════════════════"

vol0="$(vol_fp)"
cnt0="$(vol_cnt)"
if [ -z "$vol0" ]; then
  echo "取不到资产指纹（容器 $CI_GB_CONTAINER 不可用？）" >&2
  exit 2
fi
echo "起始资产指纹=$vol0（${cnt0} 文件，已排除 quality/scans/ 缓存）"
echo

if [ ! -f ci/run-ci.sh ]; then
  echo "找不到 ci/run-ci.sh（请在仓库根目录或用 CI_DIR 定位）" >&2
  exit 2
fi

bad_runs=0
total_pass=0
i=0
min_t=999999
max_t=0
while [ "$i" -lt "$N" ]; do
  i=$((i + 1))
  s=$(date +%s)
  out=$(bash ci/run-ci.sh 2>&1)
  rc=$?
  e=$(date +%s)
  dur=$((e - s))
  [ "$dur" -lt "$min_t" ] && min_t=$dur
  [ "$dur" -gt "$max_t" ] && max_t=$dur

  line=$(printf '%s' "$out" | grep -E '小结' | tail -1)
  p=$(printf '%s' "$line" | grep -oE 'PASS=[0-9]+' | head -1 | cut -d= -f2)
  f=$(printf '%s' "$line" | grep -oE 'FAIL=[0-9]+' | head -1 | cut -d= -f2)
  sk=$(printf '%s' "$line" | grep -oE 'SKIP=[0-9]+' | head -1 | cut -d= -f2)
  p="${p:-?}"; f="${f:-?}"; sk="${sk:-?}"
  [ "$p" != "?" ] && total_pass=$((total_pass + p))

  echo "run#$i  耗时 ${dur}s  PASS=$p FAIL=$f SKIP=$sk  退出码=$rc"

  # 任何 ✘ 行或非零退出码都算本轮不稳
  bad=$(printf '%s' "$out" | grep -E '✘' || true)
  if [ -n "$bad" ] || [ "$rc" -ne 0 ]; then
    bad_runs=$((bad_runs + 1))
    echo "  ── 本轮失败明细（这就是随机红，必须查清不能重跑了事）──"
    printf '%s\n' "$bad" | head -25
  fi
done

echo
vol1="$(vol_fp)"
cnt1="$(vol_cnt)"
echo "结束资产指纹=$vol1（${cnt1} 文件）"
if [ "$vol0" = "$vol1" ]; then
  echo "✓ $N 轮跑完，真实资产指纹逐字节未变"
else
  echo "✘ 资产指纹变化！ before=$vol0 after=$vol1"
  bad_runs=$((bad_runs + 1))
fi

echo "════════════════════════════════════════════════════"
echo " 出现失败/非零退出的轮次：$bad_runs / $N"
echo " 累计断言量：$total_pass"
echo " 单轮耗时区间：${min_t}~${max_t}s"
echo "════════════════════════════════════════════════════"

[ "$bad_runs" -eq 0 ] || exit 1
