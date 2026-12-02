#!/usr/bin/env bash
# 拉取 RTMPose 模型并逐个用 git blob SHA 校验。
#
# 本机实测：raw.githubusercontent.com / ghproxy.net / jsdelivr 均不可达，
# 只有 gh-proxy.com 可用且单连接约 65-120KB/s，所以支持 --only 分文件并行。
#
# 用法：
#   bash tools/fetch_models.sh                  # 补齐所有缺失的模型
#   bash tools/fetch_models.sh --only rtmpose-s # 只取某个文件（前缀匹配）
#
# 安全：每个文件有独立锁，禁止两个进程同时写同一个目标文件。
# （上一版就是因为两个任务并发写 rtmpose-s 把它写坏了。）
set -u
cd "$(dirname "$0")/.."
BASE="https://gh-proxy.com/https://raw.githubusercontent.com/yo-WASSUP/Good-GYM/master/models"
mkdir -p models

declare -A EXPECT=(
  ["yolox_nano_8xb8-300e_humanart-40f6f0d0.onnx"]="f8372b315f8dda56f1830ed564db2c1ab5de1ccf"
  ["rtmpose-t_simcc-body7_pt-body7_420e-256x192-026a1439_20230504.onnx"]="7b0ba9f6c5129dc1bce2dbe48b0fea796970e642"
  ["rtmpose-s_simcc-body7_pt-body7_420e-256x192-acd4a1ef_20230504.onnx"]="484074be46b708d90c06c1b58cc418f6269cc88b"
  ["rtmpose-m_simcc-body7_pt-body7_420e-256x192-e48f03d0_20230504.onnx"]="99800164738d90c78002ba3c5939377856f12626"
)

verify() { [ -f "models/$1" ] && [ "$(git hash-object "models/$1" 2>/dev/null)" = "${EXPECT[$1]}" ]; }

ONLY=""
if [ "${1:-}" = "--only" ]; then ONLY="${2:-}"; fi

fail=0
for f in "${!EXPECT[@]}"; do
  [ -n "$ONLY" ] && case "$f" in *"$ONLY"*) ;; *) continue ;; esac

  if verify "$f"; then echo "已存在且校验通过，跳过: $f"; continue; fi

  lock="models/.$f.lock"
  if ! mkdir "$lock" 2>/dev/null; then
    echo "另一个进程正在下载 $f，本次跳过"; continue
  fi
  trap 'rmdir "$lock" 2>/dev/null' EXIT

  rm -f "models/$f"   # 坏文件一律删掉重来，不做断点续传
  for attempt in 1 2 3; do
    echo "--- [$f] 第 $attempt 次下载 ---"
    curl -fsSL --retry 6 --retry-delay 3 --retry-all-errors -o "models/$f" "$BASE/$f" || echo "  curl 非零退出"
    if verify "$f"; then
      echo "  OK $(stat -c%s "models/$f") 字节"; break
    fi
    echo "  校验未通过（当前 $(stat -c%s "models/$f" 2>/dev/null || echo 0) 字节）"
    [ "$attempt" = 3 ] && { echo "  放弃 $f"; fail=1; }
  done
  rmdir "$lock" 2>/dev/null; trap - EXIT
done

echo "=== 汇总 ==="
for f in "${!EXPECT[@]}"; do
  if verify "$f"; then echo "OK   $f"; else echo "MISS $f"; fi
done
[ "$fail" = 0 ] && echo "ALL_VERIFIED" || echo "SOME_FAILED"
exit "$fail"
