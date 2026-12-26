#!/bin/bash
# 批量生成 DSH 内核锁文件（已存在的跳过）。用法: genlocks.sh v1 v2 ...
cd /tmp/locks || exit 1
for v in "$@"; do
  out="dsh-$v.package-lock.json"
  [ -f "$out" ] && { echo "SKIP $v (已有)"; continue; }
  d="w-$v"; rm -rf "$d"; mkdir "$d"
  echo "{\"dependencies\":{\"@deepseek-ai/dsh\":\"$v\"}}" > "$d/package.json"
  T0=$(date +%s)
  # 元数据从 npmmirror 拉（国内快），生成后把下载地址改写回官方域名：
  # 包内容与 integrity 校验和完全相同；官方域名在手机端会被 npm 按 --registry 自动改写
  if (cd "$d" && npm install --package-lock-only --registry https://registry.npmmirror.com --ignore-scripts >/dev/null 2>"$d.err"); then
    sed -i 's#https://registry.npmmirror.com/#https://registry.npmjs.org/#g' "$d/package-lock.json"
    mv "$d/package-lock.json" "$out"
    echo "OK   $v  $(( $(date +%s) - T0 ))s  $(stat -c %s "$out") B"
  else
    echo "FAIL $v  $(head -c 160 "$d.err" | tr '\n' ' ')"
  fi
done
echo "已完成: $(ls dsh-*.package-lock.json 2>/dev/null | wc -l)/29"
