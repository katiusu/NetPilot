#!/usr/bin/env bash
# 状态一致性守卫（CI 与本地推送前都跑）。
#
# 背景：NetPilot 出过「开关显示已开启、执行侧判 null 跳过」的双真源缺陷
# （旧门控在 core/NetPilot.kt 里直接读 DataCardStore.policies，而界面读 policyOf
# 的默认策略，于是没落盘过的卡在引擎里被判成「未启用」）。修法是把「有效状态」
# 收进 core/state/Effective.kt，写操作收进唯一 setter。本脚本守住这两条，
# 防止后续提交把旁路加回来。
#
# 用法：bash tools/guard_state.sh   （在仓库根目录执行，CI 同款）
set -u

fail=0
root="${1:-.}"
src="$root/app/src/main/java/io/github/katiusu/netpilot"

note() { printf '%s\n' "$1"; }
bad() { printf 'GUARD_FAIL: %s\n' "$1"; fail=1; }

if [ ! -d "$src" ]; then
  bad "找不到源码目录：$src（请在仓库根目录执行）"
  exit 1
fi

# 1) np_fake5g_enabled（MonitorSettings.KEY_ENABLED）只能由唯一 setter 写。
hits=$(grep -rn 'ConfigState\.set( *MonitorSettings\.KEY_ENABLED' "$src" --include='*.kt' || true)
while IFS= read -r line; do
  [ -z "$line" ] && continue
  case "$line" in
    "$src/core/NetPilot.kt:"*) ;;
    *) bad "KEY_ENABLED 被旁路写入（应走 NetPilot.setAutoDowngrade）：$line" ;;
  esac
done <<< "$hits"

# 2) 有效状态只从 Effective 读：别处不得直接读 KEY_ENABLED 当「是否启用」。
#    MonitorSettings.kt 是存取的底层实现（load 时读一次），允许。
hits=$(grep -rn 'ConfigState\.bool( *MonitorSettings\.KEY_ENABLED' "$src" --include='*.kt' || true)
while IFS= read -r line; do
  [ -z "$line" ] && continue
  case "$line" in
    "$src/core/state/Effective.kt:"*) ;;
    "$src/core/monitor/MonitorSettings.kt:"*) ;;
    *) bad "KEY_ENABLED 被旁路读取（应改读 Effective.monitor / autoDowngradeRequested）：$line" ;;
  esac
done <<< "$hits"

# 3) 降级门控不得直接读持久化卡策略（原 P0 缺陷的形态）。
#    合法读者只有三处：引擎按卡应用策略、双卡页列表、配置导入导出。
hits=$(grep -rn 'DataCardStore\.policies(' "$src/core/monitor" "$src/core/NetPilot.kt" --include='*.kt' 2>/dev/null || true)
while IFS= read -r line; do
  [ -z "$line" ] && continue
  bad "降级门控旁路读取卡策略（应走 Effective.policyForSubId / allowsQualityDowngrade）：$line"
done <<< "$hits"

if [ "$fail" -eq 0 ]; then
  note "GUARD_OK: 状态真源守卫通过"
fi
exit "$fail"
