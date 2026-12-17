#!/usr/bin/env bash
# @author xiesong @date 2026-12-02 @description 安装供 Shipyard 代理访问的官方 DBX Linux 浏览器版和 Oracle Agent
set -Eeuo pipefail
umask 077

dbx_version=0.6.76
oracle_version=0.1.82
install_root=
port=
action=install
unit=/etc/systemd/system/shipyard-dbx.service
env_file=/etc/shipyard-dbx.env
marker='# Managed by the Shipyard DBX installer'
dbx_package=
oracle_package=

fail() { printf '%s\n' "$*" >&2; exit 1; }

while (( $# )); do
    case "$1" in
        -h|--help)
            printf '%s\n' '安装: sudo bash shipyard-dbx-install.sh --dbx-package FILE [--oracle-package FILE] [--install-dir DIR] [--port PORT]' \
                '管理: sudo bash shipyard-dbx-install.sh --restart | --configure --install-dir DIR --port PORT | --uninstall'
            exit 0 ;;
        --restart|--configure|--uninstall)
            action=${1#--}
            shift ;;
        --dbx-package|--oracle-package|--install-dir|--port)
            (( $# >= 2 )) || fail "$1 缺少本地文件路径"
            case "$1" in
                --dbx-package) dbx_package=$2 ;;
                --oracle-package) oracle_package=$2 ;;
                --install-dir) install_root=$2 ;;
                --port) port=$2 ;;
            esac
            shift 2 ;;
        *) fail "不支持的参数 $1" ;;
    esac
done
if [[ "$action" == install ]]; then
    [[ -n "$dbx_package" && -r "$dbx_package" && -f "$dbx_package" ]] || fail '请指定 DBX 主包文件'
    [[ -z "$oracle_package" || ( -r "$oracle_package" && -f "$oracle_package" ) ]] || fail '无法读取 Oracle Agent 包'
fi

case "$(uname -s)/$(uname -m)" in
    Linux/x86_64)
        dbx_arch=x64
        oracle_arch=x64
        dbx_sha=5aa62f51f4ee72936b36617bc4ff916d478e2a7e76826406f9806490e3334f17
        oracle_sha=757e8a8cd777f0f04176982f92d99458a13e4a59cf462e4431b184b39ed3660e
        dbx_tar_sha=d0a384749744bc2a56499a76cb42138abc2f820b100bdacb57a273a43c4f7b38
        oracle_tar_sha=2f001c804ec7be7886f8e15b7f789044ca7f599eea35242f6ca669894986ab4d ;;
    Linux/aarch64|Linux/arm64)
        dbx_arch=arm64
        oracle_arch=aarch64
        dbx_sha=fc3d8fa1a91879864e80b6172a8651593111b146ad43f348336818d42174ec75
        oracle_sha=e0ba4eb03fdeb5568b31f1b8a41749edeab4a9f2864d65c5fa0e71d5177a9cbb
        dbx_tar_sha=c87e58cc7e9c7df55f0fe2d8739f14bb408d53ab0f6fc730aa2781ddb34a8117
        oracle_tar_sha=b92a00ee460343d8b42c6e710e1f5e01c2bd511edba5e66f976cbe3c19618a31 ;;
    *) fail '仅支持 x64 和 ARM64 Linux' ;;
esac

(( EUID == 0 )) || fail '请使用 sudo 运行安装脚本'
[[ -d /run/systemd/system ]] || fail '请在由 systemd 管理的 Linux 主机上运行'
for tool in systemctl flock sha256sum tar gzip install; do
    command -v "$tool" >/dev/null || fail "缺少系统依赖 $tool"
done
read -r _ systemd_version _ < <(systemctl --version)
[[ "$systemd_version" =~ ^[0-9]+$ ]] && (( systemd_version >= 235 )) || fail '需要 systemd 235 或更新版本'

exec 9>/run/shipyard-dbx-install.lock
flock -n 9 || fail '已有 DBX 管理任务正在运行'

check_path() {
    local path=$1
    [[ "$path" == /* && "$path" != / && "$path" =~ ^/[[:alnum:]_./\ -]+$ ]] || fail '请输入有效的 Linux 绝对安装路径'
    [[ "$(realpath -m -- "$path")" == "$path" ]] || fail '安装位置必须使用规范路径且不能经过符号链接'
}
unit_value() {
    local value
    value=$(sed -n "s/^$1=//p" "$unit")
    value=${value#\"}
    printf '%s' "${value%\"}"
}
check_release() {
    local directory=$1
    check_path "$directory"
    [[ "${directory##*/}" == "$dbx_version" && -d "$directory" && -x "$directory/dbx" && -x "$directory/bin/dbx-web-bin" ]] || fail 'DBX 安装目录不完整'
    [[ "$(stat -c %u -- "$directory")" == 0 && ( -f "$directory/.shipyard-dbx-release" || "$directory" == "/opt/shipyard-dbx/$dbx_version" ) ]] || fail '该目录并非 Shipyard 管理的 DBX 程序目录'
}
old_dir=
old_port=
old_pre=
if [[ -e "$unit" || -L "$unit" ]]; then
    [[ -f "$unit" && ! -L "$unit" && "$(head -n 1 "$unit")" == "$marker" ]] || fail "$unit 已存在，请确认现有服务"
    old_dir=$(unit_value WorkingDirectory)
    old_port=$(unit_value 'Environment=DBX_PORT')
    old_pre=$(unit_value ExecStartPre)
    if [[ -n "$old_pre" && "$old_pre" != "$old_dir/seed-oracle.sh" && "$old_pre" != "$old_dir/oracle-$oracle_version/seed-oracle.sh" ]]; then
        fail 'DBX Oracle Agent 配置无效'
    fi
    check_path "$old_dir"
    [[ "${old_dir##*/}" == "$dbx_version" && "$(unit_value ExecStart)" == "$old_dir/dbx" ]] || fail 'DBX 服务配置无效'
    [[ "$old_port" =~ ^[1-9][0-9]{0,4}$ ]] && (( old_port <= 65535 )) || fail 'DBX 服务端口无效'
fi
if [[ "$action" == uninstall ]]; then
    if [[ -n "$old_dir" ]]; then
        if [[ -e "$old_dir" || -L "$old_dir" ]]; then check_release "$old_dir"; fi
        systemctl disable --now shipyard-dbx.service 9>&-
        if [[ -d "$old_dir" ]]; then rm -rf --one-file-system -- "$old_dir"; fi
        rm -- "$unit"
        systemctl daemon-reload
    fi
    printf '%s\n' 'DBX 已卸载，连接配置和登录密码已保留。'
    exit 0
fi
if [[ "$action" != install && -z "$old_dir" ]]; then fail '尚未安装 DBX'; fi
dbx_auth_ready() (
    exec 8<>/dev/tcp/127.0.0.1/$port || exit 1
    printf 'GET /apps/dbx/api/auth/check HTTP/1.0\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n' >&8
    IFS= read -r -t 1 status <&8 || exit 1
    [[ "$status" == HTTP/*' 200 '* ]] || exit 1
    while IFS= read -r -t 1 header <&8; do
        [[ "$header" == $'\r' ]] && break
    done
    body=
    IFS= read -r -t 1 body <&8 || :
    [[ "$body" == *'"required":true'* ]]
)

wait_ready() {
    local attempt
    for (( attempt=0; attempt<30; attempt++ )); do
        if systemctl is-active --quiet shipyard-dbx.service && dbx_auth_ready 2>/dev/null &&
            [[ -z "$oracle_package" || -x /var/lib/shipyard-dbx/agents/drivers/oracle/agent ]]; then
            return 0
        fi
        sleep .5
    done
    return 1
}

if [[ "$action" == restart ]]; then
    check_release "$old_dir"
    systemctl restart shipyard-dbx.service 9>&-
    port=$old_port
    wait_ready || fail 'DBX 重启后未就绪，请查看 journalctl -u shipyard-dbx.service -n 50'
    printf '%s\n' 'DBX 已重启。'
    exit 0
fi
if [[ -z "$install_root" ]]; then
    if [[ -n "$old_dir" ]]; then install_root=$(dirname -- "$old_dir"); else install_root=/opt/shipyard-dbx; fi
fi
port=${port:-${old_port:-4224}}
check_path "$install_root"
[[ "$port" =~ ^[1-9][0-9]{0,4}$ ]] && (( port <= 65535 )) || fail '监听端口须为 1–65535 的整数'
version_dir="$install_root/$dbx_version"
if [[ -n "$old_dir" && ( "$version_dir" == "$old_dir/"* || "$old_dir" == "$version_dir/"* ) ]]; then
    fail '新旧 DBX 程序目录不能互相包含'
fi
if [[ -n "$old_dir" && "$action" == install && "$old_dir" != "$version_dir" ]]; then fail '请先修改当前安装位置，再补装离线包'; fi
if [[ -e "$version_dir" || -L "$version_dir" ]]; then check_release "$version_dir"; fi
if [[ "$old_port" != "$port" || -z "$old_dir" ]] || ! systemctl is-active --quiet shipyard-dbx.service; then
    if (exec 8<>/dev/tcp/127.0.0.1/"$port") 2>/dev/null; then fail "本机 $port 端口已占用"; fi
fi
if [[ ! -d "$install_root" ]]; then (umask 022; mkdir -p -- "$install_root"); fi
check_path "$install_root"

dbx_name="DBX_${dbx_version}_${dbx_arch}-browser-static.tar.gz"
oracle_name="dbx-agent-oracle-${oracle_version}-linux-${oracle_arch}"
version_dir="$install_root/$dbx_version"
oracle_dir="$version_dir/oracle-$oracle_version"
oracle_start_pre=
printf 'DBX 包: %s\n' "$dbx_name"

work=$(mktemp -d "$install_root/.install.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

verified_package() {
    local path=$1 expected_name=$2 digest=$3 tar_digest=$4 destination=$5
    cp -- "$path" "$destination"
    local actual
    actual=$(sha256sum -- "$destination")
    actual=${actual%% *}
    if [[ "$actual" == "$digest" ]]; then
        package_compressed=true
    elif [[ "$actual" == "$tar_digest" ]]; then
        package_compressed=false
    else
        fail "SHA-256 校验失败: $expected_name"
    fi
}

if [[ "$action" == configure ]]; then
    check_release "$old_dir"
    if [[ "$version_dir" != "$old_dir" ]]; then
        [[ ! -e "$version_dir" ]] || fail "目标程序目录已存在：$version_dir"
        cp -a -- "$old_dir" "$work/release"
        touch -- "$work/release/.shipyard-dbx-release"
        mv -T -- "$work/release" "$version_dir"
    fi
else
    verified_package "$dbx_package" "$dbx_name" "$dbx_sha" "$dbx_tar_sha" "$work/dbx.archive"
    dbx_tar_options=()
    if [[ "$package_compressed" == true ]]; then dbx_tar_options=(--gzip); fi
fi
if [[ -n "$oracle_package" ]]; then
    printf 'Oracle Agent 包: %s.tar.zst\n' "$oracle_name"
    verified_package "$oracle_package" "$oracle_name.tar.zst" "$oracle_sha" "$oracle_tar_sha" "$work/oracle.archive"
    oracle_tar_options=()
    if [[ "$package_compressed" == true ]]; then oracle_tar_options=(--zstd); fi
fi
if [[ ! -e "$version_dir" ]]; then
    install -d -m 0755 -- "$work/release"
    tar --extract "${dbx_tar_options[@]}" --file "$work/dbx.archive" --directory "$work/release" --strip-components=1 --no-same-owner
    [[ -x "$work/release/dbx" && -x "$work/release/bin/dbx-web-bin" ]] || fail 'DBX 浏览器包内容不完整'
    touch -- "$work/release/.shipyard-dbx-release"
    mv -T -- "$work/release" "$version_dir"
fi
[[ -x "$version_dir/dbx" && -x "$version_dir/bin/dbx-web-bin" ]] || fail "$version_dir 不完整，请检查安装目录"

if [[ -n "$oracle_package" && ! -e "$oracle_dir" ]]; then
    if (( ${#oracle_tar_options[@]} )); then
        command -v zstd >/dev/null || fail '请使用对应发行版的离线系统包安装 zstd 后重试'
    fi
    install -d -m 0755 -- "$work/oracle"
    tar "${oracle_tar_options[@]}" -xOf "$work/oracle.archive" "drivers/$oracle_name" > "$work/oracle/oracle-agent"
    [[ -s "$work/oracle/oracle-agent" ]] || fail 'Oracle Agent 包内容不完整'
    chmod 0755 "$work/oracle/oracle-agent"
    printf '{"installed_drivers":{"oracle":{"version":"%s","installed_at":"%s"}}}\n' \
        "$oracle_version" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$work/oracle/oracle-state.json"
    cat > "$work/oracle/seed-oracle.sh" <<'SEED'
#!/usr/bin/env bash
set -eu
umask 077
agents="$DBX_DATA_DIR/agents"
[[ ! -f "$agents/.shipyard-oracle-seeded" ]] || exit 0
driver="$agents/drivers/oracle"
release=$(dirname -- "$0")
install -d -m 0700 -- "$driver"
if [[ ! -e "$driver/agent" ]]; then
    install -m 0700 -- "$release/oracle-agent" "$driver/.shipyard-agent"
    mv -f -- "$driver/.shipyard-agent" "$driver/agent"
fi
if [[ ! -e "$agents/state.json" ]]; then
    install -m 0600 -- "$release/oracle-state.json" "$agents/state.json"
fi
touch -- "$agents/.shipyard-oracle-seeded"
SEED
    chmod 0755 "$work/oracle/seed-oracle.sh"
    chmod 0644 "$work/oracle/oracle-state.json"
    mv -T -- "$work/oracle" "$oracle_dir"
fi
if [[ -n "$oracle_package" ]]; then
    [[ -x "$oracle_dir/seed-oracle.sh" && -x "$oracle_dir/oracle-agent" && -r "$oracle_dir/oracle-state.json" ]] ||
        fail "$oracle_dir 不完整，请检查安装目录"
    oracle_start_pre="ExecStartPre=\"$oracle_dir/seed-oracle.sh\""
elif [[ -n "$old_pre" && "$old_pre" == "$old_dir/"* ]]; then
    oracle_start_pre="ExecStartPre=\"$version_dir/${old_pre#"$old_dir/"}\""
fi

if [[ ! -e "$env_file" ]]; then
    password=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')
    [[ "$password" =~ ^[a-f0-9]{48}$ ]] || fail '未能生成 DBX 登录密码'
    printf 'DBX_PASSWORD=%s\n' "$password" > "$work/dbx.env"
    install -m 0600 -- "$work/dbx.env" "$env_file"
fi
grep -Eq '^DBX_PASSWORD=.+$' "$env_file" || fail "$env_file 缺少 DBX_PASSWORD"

cat > "$work/dbx.service" <<UNIT
$marker
[Unit]
Description=DBX Browser Service for Shipyard
After=network.target

[Service]
DynamicUser=yes
StateDirectory=shipyard-dbx
StateDirectoryMode=0700
UMask=0077
WorkingDirectory=$version_dir
Environment=HOME=/var/lib/shipyard-dbx
Environment=DBX_DATA_DIR=/var/lib/shipyard-dbx
Environment=DBX_BIND_ADDR=127.0.0.1
Environment=DBX_PORT=$port
Environment=DBX_PUBLIC_BASE_PATH=/apps/dbx
Environment=DBX_DISABLE_PASSWORD=false
EnvironmentFile=$env_file
$oracle_start_pre
ExecStart="$version_dir/dbx"
Restart=on-failure
RestartSec=3
TimeoutStopSec=15

[Install]
WantedBy=multi-user.target
UNIT

if [[ -n "$old_dir" ]]; then cp -- "$unit" "$work/previous.service"; fi
was_running=false
if [[ -n "$old_dir" ]] && systemctl is-active --quiet shipyard-dbx.service; then was_running=true; fi
changed=false
if ! cmp -s -- "$work/dbx.service" "$unit"; then
    install -m 0644 -- "$work/dbx.service" "$unit"
    changed=true
fi
apply_service() {
    systemctl daemon-reload && systemctl enable shipyard-dbx.service >/dev/null || return 1
    if [[ "$changed" == true ]]; then
        systemctl restart shipyard-dbx.service 9>&- || return 1
    else
        systemctl start shipyard-dbx.service 9>&- || return 1
    fi
    wait_ready
}
if ! apply_service; then
    if [[ -f "$work/previous.service" ]]; then
        install -m 0644 -- "$work/previous.service" "$unit"
        systemctl daemon-reload || true
        if [[ "$was_running" == true ]]; then systemctl restart shipyard-dbx.service 9>&- || true; else systemctl stop shipyard-dbx.service 9>&- || true; fi
    else
        systemctl disable --now shipyard-dbx.service 9>&- || true
        rm -f -- "$unit"
        systemctl daemon-reload || true
    fi
    if [[ "$action" == configure && "$version_dir" != "$old_dir" ]]; then rm -rf --one-file-system -- "$version_dir"; fi
    fail 'DBX 未就绪，请查看 journalctl -u shipyard-dbx.service -n 50'
fi
if [[ "$action" == configure && "$version_dir" != "$old_dir" ]]; then rm -rf --one-file-system -- "$old_dir"; fi
printf 'DBX 已启动，监听 127.0.0.1:%s。\n' "$port"
printf '%s\n' '查看 DBX 登录密码: sudo cat /etc/shipyard-dbx.env'
