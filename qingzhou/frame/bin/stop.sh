#!/bin/sh
# 停止实例: sh bin/stop.sh [实例名] [--force]，停止逻辑统一在 launcher 的 stop 命令（跨平台单一实现）

export qingzhou_home=$(dirname -- "$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd -P)")

java -jar "${qingzhou_home}/bin/qingzhou-launcher.jar" stop "$@"