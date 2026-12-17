#!/usr/bin/env bash
set -euo pipefail

export LC_ALL=C
export DEBIAN_FRONTEND=noninteractive
export NEEDRESTART_MODE=l

docker_packages=(docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin)
work_dir=''
offline_dir=''
legacy_command=false
apt_options=()

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
step() { printf '\n==> %s\n' "$*"; }
require() { command -v "$1" >/dev/null || die "Required command: $1"; }

usage() {
    cat <<'EOF'
Usage:
  bash shipyard-docker.sh check
  bash shipyard-docker.sh plan [--offline DIRECTORY] [--legacy-command]
  sudo bash shipyard-docker.sh install [--offline DIRECTORY] [--legacy-command]
  sudo bash shipyard-docker.sh pack OUTPUT_DIRECTORY

check   Probe the local Docker Engine and Compose. Makes no changes.
plan    Resolve packages without installing or starting services.
install Install Docker or add Compose to an existing official Docker Engine.
pack    Build an offline APT repository in a matching disposable Linux builder.
EOF
}

cleanup() {
    if [[ -n "$work_dir" ]]; then
        rm -rf -- "$work_dir"
    fi
}
trap cleanup EXIT

read_platform() {
    [[ $(uname -s) == Linux && -r /etc/os-release ]] || die 'Run this toolkit on Linux.'
    . /etc/os-release
    os_id=${ID:-unknown}
    codename=${VERSION_CODENAME:-unknown}
    kernel_arch=$(uname -m)
    case "$kernel_arch" in
        x86_64|amd64) kernel_arch=amd64 ;;
        aarch64|arm64) kernel_arch=arm64 ;;
    esac
    arch=$kernel_arch
    if command -v dpkg >/dev/null; then
        arch=$(dpkg --print-architecture)
    fi
    printf 'Platform: %s (%s, %s)\n' "${PRETTY_NAME:-$os_id}" "$codename" "$arch"
}

require_supported_platform() {
    [[ "$arch" == "$kernel_arch" ]] || die "Kernel architecture $kernel_arch does not match the native package architecture $arch."
    case "$os_id:$codename:$arch" in
        ubuntu:jammy:amd64|ubuntu:jammy:arm64|ubuntu:noble:amd64|ubuntu:noble:arm64|\
        debian:bookworm:amd64|debian:bookworm:arm64|debian:trixie:amd64|debian:trixie:arm64) ;;
        *) die "Installation is unsupported on $os_id/$codename/$arch." ;;
    esac
    require apt-get
    require dpkg-query
}

local_docker() {
    env -u DOCKER_CONTEXT -u DOCKER_HOST -u DOCKER_TLS -u DOCKER_TLS_VERIFY \
        -u DOCKER_CERT_PATH docker --host unix:///var/run/docker.sock "$@"
}

check_runtime() {
    local engine compose
    command -v docker >/dev/null || { printf 'Docker CLI: missing\n'; return 1; }
    if ! engine=$(local_docker version --format '{{.Server.Version}}' 2>&1) || [[ -z "$engine" ]]; then
        printf 'Local Docker Engine unavailable. %s\n' "$engine"
        return 1
    fi
    printf 'Docker Engine: %s\n' "$engine"
    if ! compose=$(local_docker compose version 2>&1); then
        printf 'Docker Compose plugin unavailable. %s\n' "$compose"
        return 1
    fi
    printf '%s\n' "$compose"
}

installed() {
    [[ $(dpkg-query -W -f='${Status}' "$1" 2>/dev/null) == 'install ok installed' ]]
}

require_systemd() {
    [[ $(cat /proc/1/comm) == systemd ]] && command -v systemctl >/dev/null \
        || die 'A Linux host booted with systemd is required for installation.'
}

require_clean_host() {
    local name status contents
    for name in docker.io docker-ce docker-ce-cli docker-engine docker-desktop docker-compose-plugin \
        docker-compose-v2 podman-docker containerd containerd.io runc moby-engine moby-cli; do
        status=$(dpkg-query -W -f='${db:Status-Status}' "$name" 2>/dev/null || true)
        case "$status" in
            ''|not-installed|config-files) ;;
            *) die "Existing or partially installed package $name. Review the host before installing Docker." ;;
        esac
    done
    for name in dockerd containerd; do
        if command -v "$name" >/dev/null; then
            die "Existing executable $name detected. Review its installation before proceeding."
        fi
    done
    for name in /var/lib/docker /var/lib/containerd; do
        if [[ -e "$name" || -L "$name" ]]; then
            [[ -d "$name" && ! -L "$name" ]] || die "Existing runtime path $name requires review."
            contents=$(find "$name" -mindepth 1 -maxdepth 1 -print -quit) \
                || die "Cannot inspect $name. Review it or run plan with sudo."
            [[ -z "$contents" ]] || die "Existing runtime data in $name. Review the host before installing Docker."
        fi
    done
    if [[ -e /etc/docker/daemon.json || -L /etc/docker/daemon.json || -S /var/run/docker.sock ]]; then
        die 'Existing Docker configuration or socket detected. Review the host before installing Docker.'
    fi
}

new_workspace() {
    work_dir=$(mktemp -d /tmp/shipyard-docker.XXXXXXXX)
    chmod 0755 "$work_dir"
    mkdir "$work_dir/sources" "$work_dir/lists" "$work_dir/cache" "$work_dir/apt-conf"
    apt_options=(
        -o "Dir::Etc::sourcelist=$work_dir/sources.list"
        -o "Dir::Etc::sourceparts=$work_dir/sources"
        -o "Dir::State::lists=$work_dir/lists"
        -o "Dir::Cache=$work_dir/cache"
        -o 'Acquire::Retries=2'
        -o 'Acquire::Languages=none'
        -o 'APT::Update::Error-Mode=any'
    )
}

configure_online() {
    local source index docker_url="https://download.docker.com/linux/$os_id" active_indexes
    if [[ -f /etc/apt/sources.list ]]; then
        ln -s /etc/apt/sources.list "$work_dir/sources.list"
    fi
    for source in /etc/apt/sources.list.d/*.list /etc/apt/sources.list.d/*.sources; do
        if [[ -f "$source" ]]; then
            ln -s "$source" "$work_dir/sources/${source##*/}"
        fi
    done
    for index in /var/lib/apt/lists/*_InRelease /var/lib/apt/lists/*_Release* /var/lib/apt/lists/*_Packages*; do
        if [[ -f "$index" && -r "$index" ]]; then
            cp -p -- "$index" "$work_dir/lists/"
        fi
    done
    active_indexes=$(apt_run --print-uris update)
    if [[ "$active_indexes" != *"$docker_url/dists/$codename/"* ]]; then
        require curl
        curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
            --connect-timeout 15 --max-time 60 "$docker_url/gpg" -o "$work_dir/docker.asc"
        chmod 0644 "$work_dir/docker.asc"
        printf 'deb [arch=%s signed-by=%s/docker.asc] %s %s stable\n' \
            "$arch" "$work_dir" "$docker_url" "$codename" > "$work_dir/sources/shipyard-docker.list"
    fi
}

configure_offline() {
    local expected_platform="$os_id $codename $arch"
    [[ -d "$offline_dir" ]] || die "Offline directory does not exist: $offline_dir"
    offline_dir=$(cd -- "$offline_dir" && pwd -P)
    [[ -f "$offline_dir/PLATFORM" && -f "$offline_dir/Packages" && -f "$offline_dir/SHA256SUMS" ]] \
        || die 'Offline bundle is missing PLATFORM, Packages or SHA256SUMS.'
    [[ $(cat "$offline_dir/PLATFORM") == "$expected_platform" ]] \
        || die "Offline bundle targets $(cat "$offline_dir/PLATFORM"). This host requires $expected_platform."
    step 'Verify offline package checksums'
    (cd -- "$offline_dir" && sha256sum --check --strict --quiet SHA256SUMS) \
        || die 'Offline checksum verification failed.'
    ln -s "$offline_dir" "$work_dir/repository"
    printf 'deb [trusted=yes] file:%s/repository ./\n' "$work_dir" > "$work_dir/sources/offline.list"
    printf 'Dir::Etc::parts "%s/apt-conf";\nDir::Etc::main "%s/apt.conf";\n' \
        "$work_dir" "$work_dir" > "$work_dir/offline.conf"
    # The bundle can be stored under a directory inaccessible to the _apt user.
    apt_options+=(-o 'APT::Sandbox::User=root')
}

apt_run() {
    if [[ -n "$offline_dir" ]]; then
        APT_CONFIG="$work_dir/offline.conf" apt-get "${apt_options[@]}" "$@"
    else
        apt-get "${apt_options[@]}" "$@"
    fi
}

prepare_apt() {
    new_workspace
    if [[ -n "$offline_dir" ]]; then
        configure_offline
    else
        configure_online
    fi
    step 'Load package indexes'
    apt_run update || die 'Could not load package indexes. Inspect the APT output above.'
}

add_legacy_command() {
    if command -v docker-compose >/dev/null || [[ -e /usr/local/bin/docker-compose || -L /usr/local/bin/docker-compose ]]; then
        printf 'Existing docker-compose command retained.\n'
        return
    fi
    mkdir -p /usr/local/bin
    (
        umask 022
        set -o noclobber
        printf '#!/bin/sh\nexec docker compose "$@"\n' > /usr/local/bin/docker-compose
    )
    chmod 0755 /usr/local/bin/docker-compose
    printf 'Legacy command installed at /usr/local/bin/docker-compose.\n'
}

plan_or_install() {
    local action=$1 changes package status
    local -a targets=("${docker_packages[@]}")
    local compose_only=false
    shift
    while (($#)); do
        case "$1" in
            --offline)
                [[ $# -ge 2 && -n "$2" && "$2" != --* ]] || die '--offline requires a directory.'
                offline_dir=$2
                shift 2 ;;
            --legacy-command) legacy_command=true; shift ;;
            *) die "Unknown argument: $1" ;;
        esac
    done

    if check_runtime; then
        if $legacy_command && [[ "$action" == install ]]; then
            [[ $EUID == 0 ]] || die 'Creating the legacy command requires root.'
            add_legacy_command
        fi
        printf 'Docker and Compose are ready.\n'
        return
    fi

    require_supported_platform
    if [[ "$action" == install ]]; then
        [[ $EUID == 0 ]] || die 'Installation requires root (sudo).'
        require_systemd
        require flock
        exec 9>/run/lock/shipyard-docker.lock
        flock -n 9 || die 'Another Docker installation is running.'
    fi

    if command -v docker >/dev/null; then
        local_docker version --format '{{.Server.Version}}' >/dev/null 2>&1 \
            || die 'A Docker CLI is present but the local daemon is unavailable. Check service state and socket access.'
        installed docker-ce && installed docker-ce-cli \
            || die 'Docker is managed by another provider. Use that provider to install Compose.'
        compose_only=true
        targets=(docker-compose-plugin)
        step 'Add Compose to the existing Docker Engine'
    else
        require_clean_host
        step 'Install Docker Engine, Buildx and Compose'
    fi

    prepare_apt
    step 'Resolve installation plan'
    if ! changes=$(apt_run --simulate --no-remove --no-install-recommends install "${targets[@]}" 2>&1); then
        printf '%s\n' "$changes" >&2
        die 'APT could not resolve a package plan without removals.'
    fi
    printf '%s\n' "$changes"
    if $compose_only; then
        while read -r status package _; do
            case "$status" in
                Inst|Conf)
                    [[ ${package%%:*} == docker-compose-plugin ]] \
                        || die "Adding Compose would also change $package. Review the package plan." ;;
            esac
        done <<< "$changes"
    fi
    [[ "$action" == install ]] || return 0

    step 'Install packages'
    apt_run --assume-yes --no-remove --no-install-recommends install "${targets[@]}" \
        || die 'Package installation failed. Review the APT output and dpkg status before retrying.'
    if ! $compose_only; then
        step 'Enable and start Docker'
        systemctl enable --now docker.service \
            || die 'Docker is installed. Check journalctl -u docker.service and start it after resolving the service error.'
    fi
    step 'Verify local Engine and Compose'
    check_runtime || die 'Packages installed but local Docker or Compose did not pass verification.'
    if $legacy_command; then
        add_legacy_command
    fi
}

pack_offline() {
    local output=$1
    [[ $EUID == 0 ]] || die 'Pack requires root in a disposable build environment.'
    require_supported_platform
    require dpkg-scanpackages
    [[ -d "$output" && -z $(ls -A -- "$output") ]] || die 'Pack output must be an existing empty directory.'
    output=$(cd -- "$output" && pwd -P)

    prepare_apt
    step 'Download Docker and transitive APT dependencies'
    mkdir "$work_dir/archives"
    touch "$work_dir/empty-dpkg-status"
    apt_run -o "Dir::State::status=$work_dir/empty-dpkg-status" \
        -o "Dir::Cache::archives=$work_dir/archives" --download-only --assume-yes --no-remove \
        --no-install-recommends install "${docker_packages[@]}"

    step 'Index offline repository and write checksums'
    cp -- "$work_dir/archives/"*.deb "$output/"
    (
        cd -- "$output"
        dpkg-scanpackages . /dev/null > Packages
        printf '%s %s %s\n' "$os_id" "$codename" "$arch" > PLATFORM
        sha256sum -- PLATFORM Packages ./*.deb > SHA256SUMS
    )
    printf 'Offline repository ready at %s\n' "$output"
}

case "${1:-help}" in
    check)
        [[ $# == 1 ]] || die 'check takes no arguments.'
        read_platform
        check_runtime ;;
    plan|install)
        read_platform
        plan_or_install "$@" ;;
    pack)
        [[ $# == 2 && -n "$2" ]] || die 'pack requires an output directory.'
        read_platform
        pack_offline "$2" ;;
    help|--help|-h) usage ;;
    *) usage >&2; exit 1 ;;
esac
