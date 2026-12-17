#!/usr/bin/env bash
set -Eeuo pipefail
umask 027
script=$(readlink -f -- "${BASH_SOURCE[0]}")
root=$(cd -- "$(dirname -- "$script")/.." && pwd -P)
conf="$root/conf"
run="$root/run"
logs="$root/logs"
jar="$root/app/shipyard-server.jar"
staged="$root/updates/shipyard-server.jar"
state="$conf/launch.conf"
proxy_dir="$conf/nginx"
mkdir -p -- "$run" "$logs" "$proxy_dir" "$root/app" "$root/updates"
[[ -e "$proxy_dir/routes.conf" ]] || touch "$proxy_dir/routes.conf"
container="shipyard-nginx-$(printf %s "$root" | sha256sum | cut -c1-12)"
mode=direct
access_port=8210
service_port=8210
nginx_image=${SHIPYARD_NGINX_IMAGE:-nginx:stable-alpine}
[[ ! -f "$conf/runtime.env" ]] || { set -a; source "$conf/runtime.env"; set +a; }
[[ ! -f "$conf/migrated.env" ]] || source "$conf/migrated.env"
export QUICK_DEPLOY_DB_PATH="${QUICK_DEPLOY_DB_PATH:-$root/db/deploy.db}"
export QUICK_DEPLOY_UPLOAD_DIR="${QUICK_DEPLOY_UPLOAD_DIR:-$root/uploads}"
export SHIPYARD_RESOURCE_ROOT="${SHIPYARD_RESOURCE_ROOT:-$root}"
export SHIPYARD_INSTALL_DIR="$root"
nginx_image=${SHIPYARD_NGINX_IMAGE:-$nginx_image}
cd -- "$root"
fail() { printf '%s\n' "$*" >&2; exit 1; }

port() {
    [[ "$1" =~ ^[1-9][0-9]{0,4}$ ]] && (( $1 <= 65535 ))
}

valid_config() {
    port "$access_port" && port "$service_port" || fail '端口必须为 1–65535 的整数'
    case "$mode" in
        direct) [[ "$access_port" == "$service_port" ]] || fail '直连模式的访问端口和服务端口必须一致' ;;
        nginx) [[ "$access_port" != "$service_port" ]] || fail '代理模式的访问端口和服务端口必须分开' ;;
        *) fail '模式必须为 direct 或 nginx' ;;
    esac
}

exec 9>"$run/launcher.lock"
flock -w 2 9 || fail '已有启动、重载或升级任务正在执行'

if [[ -f "$state" ]]; then
    while IFS='=' read -r key value; do
        case "$key" in
            mode) mode=$value ;;
            access_port) access_port=$value ;;
            service_port) service_port=$value ;;
            db_path) export QUICK_DEPLOY_DB_PATH="$value" ;;
            upload_path) export QUICK_DEPLOY_UPLOAD_DIR="$value" ;;
            resource_root) export SHIPYARD_RESOURCE_ROOT="$value" ;;
        esac
    done < "$state"
fi
valid_config

save_config() {
    local temporary
    temporary=$(mktemp "$conf/.launch.XXXXXX")
    printf 'mode=%s\naccess_port=%s\nservice_port=%s\ndb_path=%s\nupload_path=%s\nresource_root=%s\n' \
        "$mode" "$access_port" "$service_port" "$QUICK_DEPLOY_DB_PATH" "$QUICK_DEPLOY_UPLOAD_DIR" "$SHIPYARD_RESOURCE_ROOT" > "$temporary"
    mv -f -- "$temporary" "$state"
}

read_options() {
    local access_set=0 service_set=0
    while (( $# )); do
        [[ $# -ge 2 ]] || fail "缺少 $1 的值"
        case "$1" in
            --mode) mode=$2 ;;
            --access-port) access_port=$2; access_set=1 ;;
            --service-port) service_port=$2; service_set=1 ;;
            *) fail "未知选项 $1" ;;
        esac
        shift 2
    done
    if [[ "$mode" == direct ]]; then
        if (( access_set && !service_set )); then service_port=$access_port; fi
        if (( service_set && !access_set )); then access_port=$service_port; fi
    fi
    valid_config
}

running() {
    [[ -s "$run/shipyard.pid" ]] || return 1
    read -r pid < "$run/shipyard.pid"
    [[ "$pid" =~ ^[0-9]+$ ]] && [[ -r "/proc/$pid/cmdline" ]] || return 1
    grep -sFzxq -- "$jar" "/proc/$pid/cmdline"
}

proxy_running() {
    [[ "$(docker inspect --format '{{.State.Running}}' "$container" 2>/dev/null)" == true ]]
}

stop_java() {
    if running; then
        kill -TERM "$pid" || return 1
        for ((i=0; i<100; i++)); do running || break; sleep .2; done
        if running; then printf 'Shipyard 仍在停止中，PID %s\n' "$pid" >&2; return 1; fi
    fi
    rm -f -- "$run/shipyard.pid"
}

healthy() {
    [[ -s "$run/instance" ]] || return 1
    local instance
    read -r instance < "$run/instance"
    curl --noproxy '*' -fsS --max-time 2 -D - -o /dev/null "http://127.0.0.1:$1/api/v2/auth/session" 2>/dev/null \
        | tr -d '\r' | grep -Fxi "X-Shipyard-Launch-Instance: $instance" >/dev/null
}

wait_java() {
    local launched=$1 i
    for ((i=0; i<90; i++)); do
        # The command line can change while the child execs nohup and Java.
        kill -0 "$launched" 2>/dev/null || return 1
        if healthy "$service_port"; then sleep .2; running && return 0; fi
        sleep 1
    done
    return 1
}

start_java() {
    local listen=0.0.0.0
    [[ "$mode" != nginx ]] || listen=127.0.0.1
    export SHIPYARD_DEPLOY_MODE="$mode" SHIPYARD_PUBLIC_PORT="$access_port" SHIPYARD_BACKEND_PORT="$service_port"
    read -r SHIPYARD_LAUNCH_INSTANCE < /proc/sys/kernel/random/uuid || return 1
    export SHIPYARD_LAUNCH_INSTANCE
    printf '%s\n' "$SHIPYARD_LAUNCH_INSTANCE" > "$run/instance" || return 1
    mkdir -p -- "$(dirname -- "$QUICK_DEPLOY_DB_PATH")" "$QUICK_DEPLOY_UPLOAD_DIR" || return 1
    # Do not evaluate shell expressions in JAVA_OPTS.
    # Bash < 4.4 treats an empty array as unset under nounset.
    local -a java_options=()
    if [[ -n "${JAVA_OPTS:-}" ]]; then read -r -a java_options <<< "$JAVA_OPTS"; fi
    local -a app_args=()
    if declare -p SHIPYARD_MIGRATED_JAVA_OPTIONS >/dev/null 2>&1; then
        java_options=( ${SHIPYARD_MIGRATED_JAVA_OPTIONS[@]+"${SHIPYARD_MIGRATED_JAVA_OPTIONS[@]}"} )
        app_args=( ${SHIPYARD_MIGRATED_APP_ARGS[@]+"${SHIPYARD_MIGRATED_APP_ARGS[@]}"} )
    fi
    local launched
    nohup "${JAVA_BIN:-java}" ${java_options[@]+"${java_options[@]}"} -jar "$jar" \
        ${app_args[@]+"${app_args[@]}"} "--server.address=$listen" "--server.port=$service_port" \
        >>"$logs/shipyard.log" 2>&1 </dev/null 9>&- &
    launched=$!
    printf '%s\n' "$launched" > "$run/shipyard.pid" || return 1
    wait_java "$launched"
}

write_nginx() {
    local listen=$1 upstream=$2
    cat > "$proxy_dir/default.conf" <<'NGINX' || return 1
map $http_upgrade $shipyard_connection {
    default upgrade;
    '' close;
}
map $http_cookie $shipyard_app_cookie {
    default $http_cookie;
    "~(?:^|;\s*)SHIPYARD_LOGIN=[^;]*(?:;[^;]*)*;\s*SHIPYARD_LOGIN=" '';
    "~^SHIPYARD_LOGIN=[^;]*(?:;\s*(?<cookies_after>.*))?$" $cookies_after;
    "~^(?<cookies_before>.+?);\s*SHIPYARD_LOGIN=[^;]*(?<cookies_tail>;.*)?$" $cookies_before$cookies_tail;
}
NGINX
    cat >> "$proxy_dir/default.conf" <<'NGINX'
server {
    listen __LISTEN__;
    server_name _;
    absolute_redirect off;
    client_max_body_size 4097m;
    client_body_timeout 600s;
    proxy_http_version 1.1;
    proxy_read_timeout 600s;
    proxy_send_timeout 600s;
    proxy_buffering off;
    proxy_request_buffering off;
    location = /__shipyard_proxy_access {
        internal;
        proxy_pass http://127.0.0.1:__UPSTREAM__/api/v2/service-proxy/access;
        proxy_method GET;
        proxy_pass_request_body off;
        proxy_set_header Content-Length "";
        proxy_set_header Host $http_host;
        proxy_set_header Cookie $http_cookie;
        proxy_set_header Authorization "";
    }
    location = /api/v2/service-proxy/access { return 404; }
    include /etc/shipyard-nginx/routes.conf;
    location ^~ /apps/ { return 404; }
    location / {
        proxy_pass http://127.0.0.1:__UPSTREAM__;
        proxy_set_header Host $http_host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection $shipyard_connection;
    }
}
NGINX
    sed -i "s/__LISTEN__/$listen/g; s/__UPSTREAM__/$upstream/g" "$proxy_dir/default.conf"
}

# Mount the directory to observe atomic replacement of routes.conf on reload.
nginx_args() {
    nginx_mounts=(--network host --mount "type=bind,src=$proxy_dir,dst=/etc/shipyard-nginx,readonly")
}

nginx_command() {
    printf '%s\n' 'events {} http { include /etc/nginx/mime.types; include /etc/shipyard-nginx/default.conf; }'
}

ensure_main_config() {
    nginx_command > "$proxy_dir/nginx.conf"
}

test_proxy() {
    nginx_args
    docker run --rm "${nginx_mounts[@]}" --entrypoint nginx "$nginx_image" -t -c /etc/shipyard-nginx/nginx.conf
}

start_proxy() {
    write_nginx "$access_port" "$service_port" && ensure_main_config && test_proxy || return 1
    docker run -d --name "$container" "${nginx_mounts[@]}" --entrypoint nginx "$nginx_image" \
        -c /etc/shipyard-nginx/nginx.conf -g 'daemon off;' >/dev/null || return 1
    for ((i=0; i<30; i++)); do healthy "$access_port" && return 0; sleep .3; done
    return 1
}

stop_proxy() {
    if docker inspect "$container" >/dev/null 2>&1; then docker rm -f "$container" >/dev/null; fi
}

start_stack() {
    [[ -f "$jar" ]] || { printf '缺少 %s\n' "$jar" >&2; return 1; }
    if ! start_java; then return 1; fi
    if [[ "$mode" == nginx ]]; then start_proxy; fi
}

stop_stack() {
    if [[ "$1" == nginx ]]; then stop_proxy || return 1; fi
    stop_java
}

backup_database() {
    local backup=$1 source suffix
    source=$(realpath -m -- "$QUICK_DEPLOY_DB_PATH") || return 1
    # The platform is stopped. Preserve any uncheckpointed WAL or hot journal with the main file.
    if [[ ! -e "$source" ]]; then
        [[ ! -e "$source-wal" && ! -e "$source-journal" ]]
        return
    fi
    for suffix in '' -wal -journal; do
        if [[ -e "$source$suffix" ]]; then
            [[ -f "$source$suffix" ]] && cp -p -- "$source$suffix" "$backup/deploy.db$suffix" || return 1
        fi
    done
}

switch_stack() {
    local old_mode=$mode old_access=$access_port old_service=$service_port
    read_options "$@"
    if ! running; then
        if start_stack && save_config; then return 0; fi
        stop_stack "$mode" || true
        fail '启动失败，配置未保存，请查看 logs/shipyard.log'
    fi
    if [[ "$old_mode/$old_access/$old_service" == "$mode/$access_port/$service_port" ]]; then
        healthy "$access_port" || fail '当前入口未通过健康检查'
        return
    fi
    if [[ "$mode" == nginx ]]; then
        docker image inspect "$nginx_image" >/dev/null 2>&1 || docker pull "$nginx_image"
        if [[ "$old_mode" == direct ]]; then
            write_nginx "$access_port" "$service_port" && ensure_main_config && test_proxy
        fi
    fi
    if stop_stack "$old_mode" && start_stack && save_config; then return 0; fi
    stop_stack "$mode" || fail '切换失败且新进程未停止，请查看启动日志'
    mode=$old_mode access_port=$old_access service_port=$old_service
    if start_stack; then fail '切换失败，已恢复原模式和端口'; fi
    fail '切换失败，原入口未恢复，请查看启动日志'
}

load_upgrade_target() {
    destination=$root
    old_mode=$mode old_access=$access_port old_service=$service_port
    if [[ -f "$root/updates/next-launch.conf" ]]; then
        while IFS='=' read -r key value; do
            case "$key" in
                work_directory) destination=$value ;;
                mode) mode=$value ;;
                access_port) access_port=$value ;;
                service_port) service_port=$value ;;
            esac
        done < "$root/updates/next-launch.conf"
    fi
    valid_config
    if [[ "$destination" != "$root" ]]; then
        [[ "$destination" == /* && -d "$(dirname -- "$destination")" ]] || fail '目标工作目录的上级不存在'
        destination=$(realpath -m -- "$destination")
        [[ "$destination" != / && "$destination" != "$root" && "$destination/" != "$root/"*             && "$root/" != "$destination/"* && ! -e "$destination" && ! -L "$destination" ]]             || fail '目标工作目录须为尚不存在的独立目录'
    fi
    if [[ "$mode" == nginx ]]; then
        if grep -Eq "proxy_pass http://127[.]0[.]0[.]1:($access_port|$service_port)/;" "$proxy_dir/routes.conf"; then
            fail '新平台端口与已配置的服务代理端口冲突'
        fi
        docker image inspect "$nginx_image" >/dev/null 2>&1 || docker pull "$nginx_image"
    fi
}

restore_database() {
    local backup=$1 target suffix
    target=$(realpath -m -- "$QUICK_DEPLOY_DB_PATH") || return 1
    for suffix in '' -wal -journal -shm; do
        if [[ -e "$target$suffix" || -L "$target$suffix" ]]; then
            # Keep files from the failed startup for diagnosis, including its sidecars.
            mv -- "$target$suffix" "$backup/failed.db$suffix" || return 1
        fi
    done
    for suffix in '' -wal -journal; do
        if [[ -f "$backup/deploy.db$suffix" ]]; then
            cp -p -- "$backup/deploy.db$suffix" "$target$suffix" || return 1
        fi
    done
}

restore_old_stack() {
    mode=$old_mode access_port=$old_access service_port=$old_service
    start_stack
}

apply_update() {
    [[ -s "$staged" && -s "$jar" ]] || fail '更新 JAR 或当前 JAR 不存在'
    local backup destination old_mode old_access old_service
    load_upgrade_target
    if [[ "$destination" != "$root" ]]; then
        # The migration CLI will stop and roll back the old launcher itself.
        flock -u 9
        exec 9>&-
        "${JAVA_BIN:-java}" -Dloader.main=com.windsoft.shipyard.service.PlatformMigrationCli \
            -cp "$staged" org.springframework.boot.loader.PropertiesLauncher \
            --source "$root" --target "$destination" --jar "$staged" \
            --mode "$mode" --access-port "$access_port" --service-port "$service_port"
        return
    fi
    backup=$(mktemp -d "$root/updates/recovery.XXXXXX")
    cp -p -- "$jar" "$backup/shipyard-server.jar"
    if [[ "$destination" == "$root" && "$mode" == nginx && "$old_mode" == direct ]]; then
        write_nginx "$access_port" "$service_port" && ensure_main_config && test_proxy
    fi
    stop_stack "$old_mode" || fail '无法停止当前版本，未替换 JAR'
    if ! backup_database "$backup"; then
        restore_old_stack || true
        fail "SQLite 备份失败，原 JAR 未替换，恢复目录 $backup"
    fi
    if cp -- "$staged" "$root/app/.next.jar" && mv -f -- "$root/app/.next.jar" "$jar" && start_stack && save_config; then
        rm -f -- "$root/updates/next-launch.conf"
        printf '更新已通过入口探测，恢复目录 %s\n' "$backup"
        return
    fi
    stop_stack "$mode" || fail "更新失败，新进程未停止，恢复目录 $backup"
    restore_database "$backup" || fail "更新失败，数据库需要手动恢复，恢复目录 $backup"
    cp -p -- "$backup/shipyard-server.jar" "$jar"
    if restore_old_stack; then fail "更新失败，已恢复旧 JAR 和数据库，恢复目录 $backup"; fi
    fail "更新失败，旧入口未恢复，恢复目录 $backup"
}

reload_proxy() {
    local revision=${1:-}
    [[ "$mode" == nginx ]] && proxy_running || fail 'Nginx 代理尚未运行'
    docker exec "$container" nginx -t -c /etc/shipyard-nginx/nginx.conf || return 1
    docker exec "$container" nginx -s reload -c /etc/shipyard-nginx/nginx.conf || return 1
    [[ -n "$revision" ]] || return 0
    # Old and new workers can both accept fresh connections briefly during a graceful reload.
    local verified=0
    for ((i=0; i<24; i++)); do
        if [[ "$(curl --noproxy '*' -fsS --max-time 1 "http://127.0.0.1:$access_port/__shipyard_route_revision" 2>/dev/null)" == "$revision" ]]; then
            verified=$((verified + 1))
            if (( verified >= 5 )); then return 0; fi
        else
            verified=0
        fi
        sleep .25
    done
    fail 'Nginx 未应用新代理版本'
}

preview_proxy() {
    local preview_port=${1:-18211}
    port "$preview_port" && [[ "$preview_port" != "$access_port" && "$preview_port" != "$service_port" ]] || fail '预览端口无效或与平台端口冲突'
    [[ "$mode" == direct ]] && running || fail '请在直连平台运行时预览'
    docker image inspect "$nginx_image" >/dev/null 2>&1 || docker pull "$nginx_image"
    write_nginx "127.0.0.1:$preview_port" "$service_port"
    ensure_main_config
    test_proxy
    nginx_args
    local preview_container="$container-preview"
    if docker inspect "$preview_container" >/dev/null 2>&1; then docker rm -f "$preview_container" >/dev/null; fi
    docker run --rm -d --name "$preview_container" "${nginx_mounts[@]}" --entrypoint nginx "$nginx_image" \
        -c /etc/shipyard-nginx/nginx.conf -g 'daemon off;' >/dev/null
    for ((i=0; i<30; i++)); do
        if healthy "$preview_port"; then
            docker stop "$preview_container" >/dev/null
            printf '本机预览通过，当前访问端口仍为 %s\n' "$access_port"
            return
        fi
        sleep .3
    done
    docker stop "$preview_container" >/dev/null || true
    fail 'Nginx 本机预览未通过'
}

command=${1:-help}
if (( $# )); then shift; fi
case "$command" in
    start|switch-mode|restart|apply-update)
        if [[ -s "$root/updates/migrated-to" ]]; then
            fail "该安装已迁移到 $(cat -- "$root/updates/migrated-to")"
        fi
        case "$command" in
            start|switch-mode) switch_stack "$@" ;;
            restart) [[ $# == 0 ]] || fail '修改端口请使用 switch-mode'; stop_stack "$mode"; start_stack ;;
            apply-update) apply_update ;;
        esac ;;
    stop) stop_stack "$mode" ;;
    status)
        status=stopped
        if running; then status=starting; healthy "$access_port" && status=ready; fi
        printf 'mode=%s\naccess_port=%s\nservice_port=%s\nstatus=%s\n' "$mode" "$access_port" "$service_port" "$status" ;;
    stage-proxy) preview_proxy "$@" ;;
    reload-proxy) reload_proxy "$@" ;;
    *) printf '用法: %s {start|stop|restart|status|switch-mode|stage-proxy}\n' "$script"
       printf '%s\n' 'start / switch-mode 支持 --mode direct|nginx --access-port PORT --service-port PORT' ;;
esac
