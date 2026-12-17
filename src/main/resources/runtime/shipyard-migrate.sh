#!/usr/bin/env bash
# @author xiesong @date 2026-12-03 @description 使用平台 JAR 内置 Java 迁移工具
set -euo pipefail
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
args=("$@")
package=''
for ((i=0; i<${#args[@]}; i++)); do
    case "${args[i]}" in
        --source) source_dir=${args[i+1]:?缺少源目录}; ((i+=1)); ;;
        --jar) package=${args[i+1]:?缺少 JAR}; ((i+=1)); ;;
        --help|-h) printf '%s\n' 'bash shipyard-migrate.sh --target DIRECTORY [--jar FILE] [--mode direct|nginx] [--access-port PORT] [--service-port PORT]'; exit 0 ;;
    esac
done
if [[ -z "$package" ]]; then
    if [[ -f "$source_dir/shipyard-server.jar" ]]; then package="$source_dir/shipyard-server.jar"; else package="$source_dir/app/shipyard-server.jar"; fi
fi
[[ -f "$package" ]] || { printf '找不到新版 JAR: %s\n' "$package" >&2; exit 1; }
java_bin=${JAVA_BIN:-java}
if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" && -z "${JAVA_BIN:-}" ]]; then java_bin="$JAVA_HOME/bin/java"; fi
exec "$java_bin" -Dloader.main=com.windsoft.shipyard.service.PlatformMigrationCli -cp "$package" org.springframework.boot.loader.PropertiesLauncher --source "$source_dir" --jar "$package" ${args[@]+"${args[@]}"}
