#!/usr/bin/env bash
# Shipyard container deployment (PYWORK runtime v2 contract), Bash 4.2 / CentOS 7. LF, UTF-8 without BOM.
# This script owns only containers carrying matching io.pywork.* labels.
set -euo pipefail
umask 077
# POSIX TZ offsets have the opposite sign and do not require zoneinfo files.
readonly DEFAULT_CONTAINER_TIMEZONE=UTC-8
usage() {
    cat <<'HELP'
Usage:
  shipyard-python-start.sh --project NAME --verify-only --sync --package FILE
  shipyard-python-start.sh --project NAME --restart --sync --package FILE -- python main.py all
Options:
  --image IMAGE          Default pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110
  --package FILE         Absolute path or filename under $PYWORK/sources
  --verify-only          Isolated dependency/import checks; WebKit check when resources mounted. No app/DB access.
  --restart             Create or replace only this script's managed project container
  --sync                Required: prepare a separate venv for this release before switching
  --online              Allow downloads when the release policy permits it
  --port NUMBER         Published host port, default 18120
  --container-port N    Container listening port, default 18120
  --bind ADDRESS        IPv4 bind address, default 0.0.0.0
  --health-path PATH    Container HTTP health endpoint, default /health
  --health-timeout N    Health deadline in seconds, default 120
  --mount HOST:DEST[:ro|rw]  Repeatable bind mount; default ro; missing HOST is created as a directory
  --env KEY=VALUE        Repeatable environment for checks and service (TZ defaults to UTC+08:00)
  --output ABS_DIR      New log directory, default $PYWORK/logs/container/PROJECT/TIME-PID
Environment:
  PYWORK=/srv/shipyard/python   UV is built into the image at /usr/local/bin/uv
  UV_CACHE_DIR=<optional host cache>   PYWORK_CONTAINER_TOOLS=<script-dir>/runtime-tools.py
The image must already be loaded. No automatic pull, systemd registration, or host PID kill.
Verification writes its isolated workspace and logs; missing explicit mount directories are created.
Production runs at /srv/project with /opt/pywork/venv; no release path is exposed to the app.
Host config/.env is mounted as /srv/project/.env; application resource mounts are explicit --mount options.
Mounts apply to checks and service. Existing files are supported; file mount sources must be provisioned first.
System binary/library directories cannot be replaced by resource mounts; install OS dependencies in the image.
HELP
}
die() { printf 'ERROR: %s\n' "$*" >&2; exit 2; }
value() { [[ $# -ge 2 && -n "$2" && "$2" != --* ]] || die "$1 requires a value"; }
docker_architecture() {
    case "${1,,}" in
        amd64|x86_64|x86-64|x64) printf 'amd64\n' ;;
        arm64|aarch64|arm64/v8) printf 'arm64\n' ;;
        *) printf '%s\n' "$1" ;;
    esac
}
select_native_image() {
    local reference="$1" daemon_os daemon_arch image_os image_arch detected metadata
    [[ "$reference" =~ ^[A-Za-z0-9][A-Za-z0-9._/:@-]{0,250}$ ]] || die 'Invalid image reference'
    command -v docker >/dev/null 2>&1 || die 'docker command is missing'
    detected="$(docker info --format '{{.OSType}} {{.Architecture}}')" || die 'Docker daemon is unavailable'
    read -r daemon_os daemon_arch <<< "$detected"
    daemon_arch="$(docker_architecture "$daemon_arch")"
    [[ "$daemon_os" == linux && ( "$daemon_arch" == amd64 || "$daemon_arch" == arm64 ) ]] \
        || die "Python runtime requires Linux ARM64 or X86_64; Docker reports $daemon_os/$daemon_arch"
    runtime_platform="$daemon_os/$daemon_arch"
    metadata="$(docker image inspect --format '{{.Id}} {{.Os}} {{.Architecture}}' "$reference")" \
        || die "Image missing: $reference. Import a $runtime_platform base image in Environment preparation."
    read -r runtime_image_id image_os image_arch <<< "$metadata"
    image_arch="$(docker_architecture "$image_arch")"
    [[ "$runtime_image_id" =~ ^sha256:[a-f0-9]{64}$ ]] || die 'Could not read the runtime image ID'
    [[ "$image_os/$image_arch" == "$runtime_platform" ]] \
        || die "Image $reference is $image_os/$image_arch; Docker requires $runtime_platform. Import the matching image."
    [[ "$(docker image inspect -f '{{index .Config.Labels "io.pywork.runtime"}}' "$runtime_image_id")" == 2 ]] || die 'Image must be PYWORK runtime v2 with embedded UV'
    [[ "$(docker image inspect -f '{{index .Config.Labels "io.pywork.uv.version"}}' "$runtime_image_id")" == 0.13.7 ]] || die 'Image UV version must be 0.13.7 for the supplied cache'
    inspected_reference="$reference"
}
root="${SHIPYARD_PYTHON_ROOT:-${PYWORK:-/srv/shipyard/python}}"
cache="${UV_CACHE_DIR:-}"
dependency_mode="${SHIPYARD_DEPENDENCY_MODE:-}"
tools="${PYWORK_CONTAINER_TOOLS:-$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)/runtime-tools.py}"
project="${SHIPYARD_PROJECT_CODE:-}"; image='pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110'
package="${SHIPYARD_ARTIFACT:-}"; verify=0; restart=0; sync=0; offline=1
# Explicit workbench arguments keep their own entrypoint; panel-only launches use project defaults.
if [[ -n "${SHIPYARD_PROJECT_CODE:-}" && $# -eq 0 ]]; then
    restart=1; sync=1
    set -- --image "${PYTHON_IMAGE:-pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110}" --port "${SERVER_PORT:-18120}" --container-port "${CONTAINER_PORT:-18120}" --bind "${BIND_ADDRESS:-127.0.0.1}" --health-path "${PYTHON_HEALTH_PATH:-/health}" "$@"
    command_file="$(mktemp)"
    trap 'rm -f -- "$command_file"' EXIT
    # Decode with the already-loaded runtime image; do not require host Python.
    panel_image="${PYTHON_IMAGE:-pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110}"
    select_native_image "$panel_image"
    docker run --rm -i --pull=never --platform "$runtime_platform" --network none \
        --env "TZ=$DEFAULT_CONTAINER_TIMEZONE" --env APP_COMMAND_JSON --env PYTHON_MOUNTS_JSON --env PYTHON_ONLINE \
        --entrypoint /usr/local/bin/python "$runtime_image_id" - > "$command_file" <<'PY'
import json, os, sys
args=json.loads(os.environ.get('APP_COMMAND_JSON','["python","main.py"]'))
if not isinstance(args,list) or not args or not all(isinstance(v,str) and v and '\0' not in v for v in args):
    raise ValueError('APP_COMMAND_JSON must be a nonempty JSON array of nonempty strings')
mounts=json.loads(os.environ.get('PYTHON_MOUNTS_JSON','[]'))
if not isinstance(mounts,list) or not all(isinstance(v,str) and v and not any(c in v for c in '\0\r\n') for v in mounts):
    raise ValueError('PYTHON_MOUNTS_JSON must be a JSON array of nonempty mount strings')
online=os.environ.get('PYTHON_ONLINE','false').lower()
if online not in ('true','false'):
    raise ValueError('PYTHON_ONLINE must be true or false')
options=['--online'] if online == 'true' else []
for mount in mounts:
    options.extend(['--mount',mount])
sys.stdout.buffer.write(b''.join(v.encode()+b'\0' for v in [*options,'--',*args]))
PY
    command_args=()
    while IFS= read -r -d '' value; do command_args+=("$value"); done < "$command_file"
    rm -f -- "$command_file"
    trap - EXIT
    set -- "$@" "${command_args[@]}"
fi
port=18120; container_port=18120; bind=0.0.0.0; deadline=120; health_path=/health; output=''
mount_specs=(); env_specs=()
while (( $# )); do
    case "$1" in
        --project) value "$@"; project="$2"; shift 2 ;;
        --image) value "$@"; image="$2"; shift 2 ;;
        --package) value "$@"; package="$2"; shift 2 ;;
        --verify-only) verify=1; shift ;;
        --restart) restart=1; shift ;;
        --sync) sync=1; shift ;;
        --online) offline=0; shift ;;
        --port) value "$@"; port="$2"; shift 2 ;;
        --container-port) value "$@"; container_port="$2"; shift 2 ;;
        --bind) value "$@"; bind="$2"; shift 2 ;;
        --health-path) value "$@"; health_path="$2"; shift 2 ;;
        --health-timeout) value "$@"; deadline="$2"; shift 2 ;;
        --mount) value "$@"; mount_specs+=("$2"); shift 2 ;;
        --env) value "$@"; env_specs+=("$2"); shift 2 ;;
        --output) value "$@"; output="$2"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        --) shift; break ;;
        *) die "Unknown option: $1" ;;
    esac
done
[[ "$project" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ && "$project" != . && "$project" != .. ]] || die 'Invalid project name'
(( verify + restart == 1 )) || die 'Choose exactly one of --verify-only / --restart'
(( sync == 1 )) || die '--sync is required for a new per-release virtualenv'
case "$dependency_mode" in
    FULL|DELTA) offline=1 ;;
    '') ;;
    *) die 'Invalid artifact dependency mode' ;;
esac
[[ "$root" == /* && ( -z "$cache" || "$cache" == /* ) && "$tools" == /* ]] || die 'PYWORK / UV_CACHE_DIR / PYWORK_CONTAINER_TOOLS must be absolute'
[[ "$root" != *','* && "$cache" != *','* && "$tools" != *','* ]] || die 'Docker mount paths cannot contain commas'
[[ "$image" != -* && "$image" != *' '* ]] || die 'Invalid image reference'
[[ "$bind" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || die '--bind must be an IPv4 address'
for n in "$port" "$container_port"; do
    [[ "$n" =~ ^[0-9]{1,5}$ ]] || die 'Port must be numeric'
    (( 10#$n >= 1 && 10#$n <= 65535 )) || die 'Port out of range'
done
[[ "$deadline" =~ ^[0-9]{1,4}$ ]] && (( 10#$deadline >= 5 )) || die 'Health timeout must be 5..9999 seconds'
[[ "$health_path" =~ ^/[A-Za-z0-9._/-]{0,254}$ && "$health_path" != //* ]] || die 'Invalid HTTP health path'
if (( restart )); then
    (( $# > 0 )) || die 'Expected -- python main.py all'
    [[ "$1" != */* && "$1" != . && "$1" != .. ]] || die 'Use executable name after --'
fi
service_args=("$@")
[[ "${inspected_reference:-}" == "$image" ]] || select_native_image "$image"
[[ -f "$tools" ]] || die "Runtime helper missing: $tools"
dependency_helper="$(dirname -- "$tools")/dependency-bundle.py"
[[ -f "$dependency_helper" ]] || die 'dependency-bundle.py is missing; refresh built-in runtime helpers'
delta_mount=()
delta_input=()
if [[ "$dependency_mode" == DELTA && -n "${SHIPYARD_DELTA_WHEEL_RESOURCES:-}" ]]; then
    delta_resources="$SHIPYARD_DELTA_WHEEL_RESOURCES"
    [[ "$delta_resources" == /* && "$delta_resources" != *,* && -d "$delta_resources" && ! -L "$delta_resources" ]] || die 'Invalid delta wheel repository directory'
    delta_mount=(--mount "type=bind,src=$delta_resources,dst=/opt/pywork/delta-wheels,readonly")
    delta_input=(--repository-wheel-input /opt/pywork/delta-wheels)
fi
check_bundle() {
    local container="$1" mode="$2" snapshot="${3:-}" runtime_root="$root/run/$project"
    local current_mount=() expected=() repository_mount=() repository_output=()
    [[ "$container" =~ ^shipyard-wheels-import-[A-Za-z0-9._-]+$ ]] || die 'Invalid preflight container name'
    [[ "$root" != / && ! -L "$root" && ! -L "$root/run" && ! -L "$runtime_root" ]] || die 'Invalid project runtime path'
    if [[ -d "$runtime_root" ]]; then
        current_mount=(--mount "type=bind,src=$runtime_root,dst=/project-runtime,readonly")
    fi
    [[ -z "$mode" ]] || expected=(--expected-mode "$mode")
    if [[ -n "$snapshot" ]]; then
        [[ "$snapshot" == /* && "$snapshot" != *,* && -d "$snapshot" && ! -L "$snapshot" ]] || die 'Invalid repository wheel stage'
        repository_mount=(--mount "type=bind,src=$snapshot,dst=/wheel-stage")
        repository_output=(--repository-wheel-output /wheel-stage/repository-wheels)
    fi
    docker run --rm --pull=never --platform "$runtime_platform" --name "$container" --network none \
        --env "TZ=$DEFAULT_CONTAINER_TIMEZONE" \
        --user "$(id -u):$(id -g)" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 2g --cpus 2 \
        --mount "type=bind,src=$dependency_helper,dst=/opt/pywork/dependency-bundle.py,readonly" \
        --mount "type=bind,src=$package,dst=/incoming.tar,readonly" ${current_mount[@]+"${current_mount[@]}"} \
        ${repository_mount[@]+"${repository_mount[@]}"} \
        ${delta_mount[@]+"${delta_mount[@]}"} \
        --env "SHIPYARD_PROJECT_CODE=$project" --env UV_PYTHON_DOWNLOADS=never --env UV_CACHE_DIR=/tmp/shipyard-uv-cache \
        --entrypoint /usr/local/bin/python "$runtime_image_id" /opt/pywork/dependency-bundle.py \
        --mode PREFLIGHT --image-id "$runtime_image_id" ${expected[@]+"${expected[@]}"} \
        ${repository_output[@]+"${repository_output[@]}"} ${delta_input[@]+"${delta_input[@]}"}
}
wheel_stage="${SHIPYARD_DEPENDENCY_WHEEL_STAGE:-}"
if [[ -n "$wheel_stage" ]]; then
    [[ -z "$dependency_mode" && "$wheel_stage" == /* && "$wheel_stage" != *,* && -d "$wheel_stage" && ! -L "$wheel_stage" ]] || die 'Invalid managed wheel stage'
    if [[ "${SHIPYARD_DEPENDENCY_COLLECT_ONLY:-}" == 1 ]]; then
        [[ "$package" == /* && "$package" != *,* && -f "$package" && ! -L "$package" ]] || die 'Invalid Python application archive'
        wheel_resources="${SHIPYARD_DEPENDENCY_RESOURCES:-}"
        [[ "$wheel_resources" == /* && "$wheel_resources" != *,* && -d "$wheel_resources" && ! -L "$wheel_resources" ]] || die 'Invalid dependency repository directory'
        online_policy="${PYTHON_ONLINE:-false}"
        online_policy="${online_policy,,}"
        [[ "$online_policy" == true || "$online_policy" == false ]] || die 'PYTHON_ONLINE must be true or false'
        collector=(docker run --rm --pull=never --platform "$runtime_platform" --name "shipyard-wheels-${wheel_stage##*/}"
            --env "TZ=$DEFAULT_CONTAINER_TIMEZONE"
            --user "$(id -u):$(id -g)" --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 --memory 2g --cpus 2
            --mount "type=bind,src=$wheel_stage,dst=/work"
            --mount "type=bind,src=$wheel_resources,dst=/wheel-resources,readonly"
            --mount "type=bind,src=$package,dst=/incoming.tar,readonly"
            --env "SHIPYARD_PROJECT_CODE=$project" --env UV_PYTHON_DOWNLOADS=never --env UV_CACHE_DIR=/tmp/shipyard-uv-cache
            --env PIP_CACHE_DIR=/tmp/shipyard-pip-cache --env PIP_DISABLE_PIP_VERSION_CHECK=1
            --workdir /work --entrypoint /usr/local/bin/python)
        status=0
        "${collector[@]}" --network none "$runtime_image_id" /work/dependency-bundle.py --mode MANAGED --image-id "$runtime_image_id" --offline || status=$?
        if (( status == 3 )) && [[ "$online_policy" == true || ( -z "${PYTHON_ONLINE+x}" && "$offline" == 0 ) ]]; then
            printf 'WHEEL_COLLECTION: resolving missing packages online\n'
            "${collector[@]}" "$runtime_image_id" /work/dependency-bundle.py --mode MANAGED --image-id "$runtime_image_id"
        elif (( status != 0 )); then
            if (( status == 3 )); then
                die 'Required compatible wheels are missing and online collection is disabled. See WHEEL_MISSING above.'
            fi
            exit "$status"
        fi
        if [[ -f "$wheel_stage/portable-preflight" ]]; then
            check_bundle "shipyard-wheels-${wheel_stage##*/}" ''
        elif [[ -f "$wheel_stage/legacy-resolver" ]]; then
            policy=(--network none)
            resolver=(--offline)
            if [[ "$online_policy" == true || ( -z "${PYTHON_ONLINE+x}" && "$offline" == 0 ) ]]; then
                policy=()
                resolver=()
            fi
            "${collector[@]}" ${policy[@]+"${policy[@]}"} \
                "$runtime_image_id" /work/dependency-bundle.py --mode LEGACY --image-id "$runtime_image_id" \
                ${resolver[@]+"${resolver[@]}"}
        fi
        exit 0
    fi
    [[ -d "$wheel_stage/install" && ! -L "$wheel_stage/install" ]] || die 'Managed install set is missing'
    wheel_stage="$wheel_stage/install"
    offline=1
fi
[[ -d "$root" && ! -L "$root" && "$root" != / ]] || die "Invalid work root"
root="$(cd -- "$root" && pwd -P)"
if [[ -n "$dependency_mode" && ! -d "$cache" ]]; then cache=''; fi
if [[ -n "$cache" ]]; then
    [[ -d "$cache" ]] || die "Configured UV cache is missing: $cache"
    cache="$(cd -- "$cache" && pwd -P)"
    [[ "$cache" != *','* ]] || die 'Docker mount paths cannot contain commas'
fi
tools="$(cd -- "$(dirname -- "$tools")" && pwd -P)/$(basename -- "$tools")"
if [[ -z "$package" ]]; then
    package="$(find "$root/sources" -maxdepth 1 -type f \( -name "$project.tar" -o -name "$project.tar.gz" -o -name "$project.tgz" -o -name "$project-*.tar" -o -name "$project-*.tar.gz" -o -name "$project-*.tgz" \) -printf '%T@ %p\n' | sort -nr | sed -n '1{s/^[^ ]* //;p}')"
elif [[ "$package" != /* ]]; then
    package="$root/sources/$package"
fi
[[ -f "$package" ]] || die "Package not found: $package"
package="$(cd -- "$(dirname -- "$package")" && pwd -P)/$(basename -- "$package")"
[[ "$package" != *','* ]] || die 'Package mount path contains a comma'
project_root="$root/run/$project"
[[ ! -L "$project_root" ]] || die 'Project directory must not be a symlink'
if [[ "${SHIPYARD_DEPENDENCY_PREFLIGHT_ONLY:-}" == 1 ]]; then
    [[ -n "$dependency_mode" ]] || die 'Missing dependency bundle mode'
    check_bundle "${SHIPYARD_DEPENDENCY_CHECK_CONTAINER:-}" "$dependency_mode" "${SHIPYARD_DEPENDENCY_REPOSITORY_STAGE:-}"
    exit 0
fi
stamp="$(date +%Y%m%d-%H%M%S)-$$"
release="$stamp"
name="${PYWORK_CONTAINER_NAME:-shipyard-$project}"
[[ "$name" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$ ]] || die "Invalid container name"
[[ -n "$output" ]] || output="$root/logs/container/$project/$stamp"
[[ "$output" == /* && ! -e "$output" ]] || die '--output must be an absolute NEW directory'
mkdir -p -- "$output" "$project_root"
output="$(cd -- "$output" && pwd -P)"
exec > >(tee "$output/deploy.log") 2>&1
printf 'DEPLOY_LOG=%s\n' "$output/deploy.log"
printf 'IMAGE=%s\nPLATFORM=%s\nPROJECT=%s\nMODE=%s\nPACKAGE=%s\nLOG_DIR=%s\n' "$image" "$runtime_platform" "$project" "$([[ "$verify" == 1 ]] && echo verify || echo deploy)" "$package" "$output"
artifact_hash="$(sha256sum < "$package")"
artifact_hash="${artifact_hash%% *}"
printf 'ARTIFACT_SHA256=%s\n' "$artifact_hash"
lock="$project_root/.container-deploy.lock"
mkdir "$lock" 2>/dev/null || die "Another container deployment holds $lock"
backup=''; staging=''; switching=0; new_created=0; old_stopped=0; success=0
# A matching name without ownership labels is never stopped/renamed/deleted.
managed() {
    [[ "$(docker inspect -f '{{index .Config.Labels "io.pywork.managed"}}' "$1" 2>/dev/null)" == 1 && "$(docker inspect -f '{{index .Config.Labels "io.pywork.project"}}' "$1" 2>/dev/null)" == "$project" ]]
}
remove_stale_backup_containers() {
    local container_id container_name container_ids
    container_ids="$(docker ps -aq --filter "name=$name-backup-" 2>/dev/null || true)"
    while IFS= read -r container_id; do
        [[ -n "$container_id" ]] || continue
        container_name="$(docker inspect -f '{{.Name}}' "$container_id" 2>/dev/null || true)"
        container_name="${container_name#/}"
        [[ "$container_name" == "$name-backup-"* ]] || continue
        managed "$container_id" || continue
        if docker rm -f "$container_id" >/dev/null 2>&1; then
            printf 'STALE_BACKUP_CONTAINER_REMOVED=%s\n' "$container_name"
        else
            printf 'WARNING: Stale backup container could not be removed: %s\n' "$container_name" >&2
        fi
    done <<< "$container_ids"
}
restore_runtime_directories() {
    local entry failed=0
    for entry in code venv; do
        if [[ ! -e "$staging/$entry" && -d "$project_root/$entry" ]]; then
            mv -T -- "$project_root/$entry" "$staging/$entry" || { failed=1; continue; }
        fi
        if [[ -d "$staging/previous-$entry" ]]; then
            mv -T -- "$staging/previous-$entry" "$project_root/$entry" || failed=1
        fi
    done
    return "$failed"
}
cleanup() {
    local status=$? rollback_ok=1
    if [[ -n "${parameter_env:-}" && -f "$parameter_env" ]]; then rm -f -- "$parameter_env"; fi
    trap - EXIT
    if (( success == 0 && restart == 1 )); then
        if (( new_created == 1 )) && managed "$name"; then
            if ! docker logs --tail 120 "$name" > "$output/failed-container.log" 2>&1; then
                printf 'WARNING: Failed to retrieve container logs; Docker output follows.\n'
            fi
            printf 'FAILED_CONTAINER_LOG=%s\n' "$output/failed-container.log"
            printf '%s\n' '--- Recent container output (up to 120 lines) ---'
            if [[ -s "$output/failed-container.log" ]]; then
                cat -- "$output/failed-container.log" || true
            else
                printf 'Container produced no log output.\n'
            fi
            printf '\n%s\n' '--- End container output ---'
            docker rm -f "$name" >/dev/null 2>&1 || rollback_ok=0
        fi
        if (( rollback_ok && ${switching:-0} )); then
            restore_runtime_directories || rollback_ok=0
        fi
        if (( ! rollback_ok )); then
            printf 'ROLLBACK_FAILED: retained staging at %s\n' "$staging" >&2
        elif [[ -n "$backup" ]] && managed "$backup"; then
            if docker rename "$backup" "$name" && docker start "$name"; then
                printf 'ROLLBACK: restored previous managed container. Its subsequent health must be checked.\n'
            else
                rollback_ok=0
                printf 'ROLLBACK_FAILED: inspect retained backup container and deployment log.\n' >&2
            fi
        elif (( old_stopped == 1 )) && managed "$name"; then
            docker start "$name" || true
        fi
    # A successful deployment no longer needs the stopped rollback container.
    elif (( success == 1 && restart == 1 )) && [[ -n "$backup" ]] && managed "$backup"; then
        if docker rm "$backup" >/dev/null 2>&1; then
            printf 'PREVIOUS_CONTAINER_REMOVED=%s\n' "$backup"
            backup=''
        else
            printf 'WARNING: Previous container could not be removed and remains stopped: %s\n' "$backup" >&2
        fi
    fi
    if (( restart && rollback_ok )) && [[ -n "${staging:-}" && -d "$staging" && ! -L "$staging" ]]; then
        rm -rf -- "$staging" || printf 'WARNING: Could not clean staging: %s\n' "$staging" >&2
        rmdir -- "$workspace/.staging" 2>/dev/null || true
    fi
    if (( success == 1 && restart == 1 )) && [[ -z "$backup" ]]; then
        remove_stale_backup_containers
        if [[ -n "${project_root:-}" && -L "$project_root/current" ]] &&
            [[ "$(readlink -- "$project_root/current")" =~ ^releases/[0-9]{8}-[0-9]{6}-[0-9]+/code$ ]]; then
            rm -- "$project_root/current" || printf 'WARNING: Could not remove the legacy current link\n' >&2
        fi
    fi
    rmdir "$lock" 2>/dev/null || true
    printf 'EXIT_CODE=%s LOG_DIR=%s\n' "$status" "$output"
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
if (( verify )); then
    workspace="$project_root/.container-verifications/$stamp"
    mkdir -p -- "$workspace"
else
    workspace="$project_root"
    [[ ! -L "$project_root/config" && ! -L "$project_root/config/.env" ]] || die "Config paths must not be symlinks"
    if docker inspect "$name" >/dev/null 2>&1; then
        managed "$name" || die "Container $name exists but is not owned by this script; left untouched"
    fi
fi
[[ ! -L "$workspace/.staging" ]] || die '.staging must not be a symlink'
staging="$workspace/.staging/$release"
mkdir -p -- "$workspace/config" "$workspace/.runtime"
shared=(--mount "type=bind,src=$dependency_helper,dst=/opt/pywork/dependency-bundle.py,readonly"
    --mount "type=bind,src=$tools,dst=/opt/pywork/runtime-tools.py,readonly"
    -e UV_LINK_MODE=copy -e UV_PYTHON_DOWNLOADS=never -e "SHIPYARD_DEPENDENCY_MODE=$dependency_mode")
install_mounts=(-e UV_CACHE_DIR=/tmp/shipyard-uv-cache)
if [[ -n "$cache" && ( -n "$wheel_stage" || -n "$dependency_mode" ) ]]; then
    # Each immutable image pins Python ABI, libc and uv. Only offline preparation can write.
    for part in "${runtime_platform//\//-}" "${runtime_image_id#sha256:}"; do
        cache="$cache/$part"
        [[ ! -L "$cache" ]] || die 'Unexpected link in installation cache'
        mkdir -p -- "$cache"
    done
    install_mounts=(--mount "type=bind,src=$cache,dst=/opt/uv/cache" -e UV_CACHE_DIR=/opt/uv/cache -e UV_NO_CONFIG=true)
fi
if [[ -z "$dependency_mode" && -z "$wheel_stage" && -n "${SHIPYARD_DEPENDENCY_RESOURCES:-}" ]]; then
    dependency_resources="$SHIPYARD_DEPENDENCY_RESOURCES"
    [[ "$dependency_resources" == /* && -d "$dependency_resources" && ! -L "$dependency_resources" && "$dependency_resources" != *,* ]] || die 'Invalid dependency repository directory'
    install_mounts+=(--mount "type=bind,src=$dependency_resources,dst=/opt/pywork/dependency-resources,readonly" -e SHIPYARD_DEPENDENCY_RESOURCES=/opt/pywork/dependency-resources)
fi
# The panel only exports validated environment names; do not log secret values.
parameter_env="$output/parameters.env"
# Names are a JSON array emitted by the panel, not shell source. Parse its
# deliberately restricted string grammar without eval or a host Python runtime.
write_parameter_environment() {
    local remaining="${SHIPYARD_PARAMETER_NAMES:-[]}" parameter_name parameter_value delimiter
    [[ "$remaining" =~ ^[[:space:]]*\[(.*)\][[:space:]]*$ ]] || die 'Invalid project environment names array'
    remaining="${BASH_REMATCH[1]}"
    [[ ! "$remaining" =~ ^[[:space:]]*$ ]] || return 0
    while :; do
        [[ "$remaining" =~ ^[[:space:]]*\"([A-Z][A-Z0-9_]{0,63})\"[[:space:]]*(.*)$ ]] || die 'Invalid project environment name'
        parameter_name="${BASH_REMATCH[1]}"
        remaining="${BASH_REMATCH[2]}"
        case "$parameter_name" in
            UV_*|SHIPYARD_DEPENDENCY_*|VIRTUAL_ENV|PATH|PYTHONHOME|PYTHONPATH|PYWORK_HOST_PROJECT_ROOT)
                die 'Project environment overrides a launcher-managed variable' ;;
            PYTHON_IMAGE|SERVER_PORT|CONTAINER_PORT|BIND_ADDRESS|APP_COMMAND_JSON|PYTHON_HEALTH_PATH|PYTHON_MOUNTS_JSON|PYTHON_ONLINE|PYWORK_CONTAINER_NAME) ;;
            *)
                parameter_value="${!parameter_name-}"
                [[ "$parameter_value" != *$'\n'* && "$parameter_value" != *$'\r'* ]] || die 'Container environment values cannot contain newlines'
                printf '%s=%s\n' "$parameter_name" "$parameter_value"
                ;;
        esac
        [[ ! "$remaining" =~ ^[[:space:]]*$ ]] || break
        [[ "$remaining" == ,* ]] || die 'Invalid project environment names separator'
        remaining="${remaining:1}"
    done
}
write_parameter_environment > "$parameter_env"

# Generic, explicit mounts: no project resource location is built into this script.
# Guard optional array expansions for Bash 4.2 with set -u.
extra_mounts=(); extra_env=(); mount_sources=(); mount_modes=(); mount_destinations=(); client_env_keys=(); client_env_values=()
for spec in ${mount_specs[@]+"${mount_specs[@]}"}; do
    src=''; dst=''; mode=''; extra=''
    IFS=: read -r src dst mode extra <<< "$spec"
    [[ -n "$src" && -n "$dst" && -z "$extra" ]] || die 'Use --mount HOST_ABS:CONTAINER_ABS[:ro|rw] (no colon in paths)'
    mode="${mode:-ro}"
    [[ "$mode" == ro || "$mode" == rw ]] || die '--mount mode must be ro or rw'
    [[ "$src" == /* && "$dst" == /* ]] || die '--mount paths must be absolute'
    [[ "$src" != *','* && "$dst" != *','* && "$spec" != *$'\n'* && "$spec" != *$'\r'* ]] || die 'Mount paths cannot contain commas or newlines'
    [[ ! -L "$src" || -e "$src" ]] || die "Mount source is a dangling symlink: $src"
    dst="${dst%/}"
    [[ -n "$dst" && "$dst" != *'//'* && "$dst/" != *'/../'* && "$dst/" != *'/./'* ]] || die 'Use a normalized container mount path, not root'
    # An empty bind mount over these paths can hide Python's ELF loader and libraries.
    # Check lexical paths as well as standard /lib -> /usr/lib aliases explicitly.
    for fixed in /bin /sbin /lib /lib64 /usr/bin /usr/sbin /usr/lib /usr/lib64 /usr/local/bin /usr/local/sbin /usr/local/lib; do
        [[ "$dst" != "$fixed" && "$fixed" != "$dst/"* && "$dst" != "$fixed/"* ]] || die "Mount overlaps a container runtime path: $src -> $dst. Install system dependencies in the image; mount application resources under /resources or /srv/project."
    done
    for fixed in /srv/project /opt/pywork/workspace /opt/pywork/venv /opt/uv/bin /opt/uv/cache /opt/pywork/runtime-tools.py /opt/pywork/dependency-bundle.py /opt/pywork/wheel-stage /tmp/shipyard-uv-cache /usr/local/bin /usr/local/lib; do
        [[ "$dst" != "$fixed" && "$fixed" != "$dst/"* ]] || die "Mount hides a launcher-managed path: $dst"
    done
    for fixed in /srv/project/.env /srv/project/.shipyard-dependencies /opt/pywork/workspace /opt/pywork/venv /opt/uv/bin /opt/uv/cache /opt/pywork/runtime-tools.py /opt/pywork/dependency-bundle.py /opt/pywork/wheel-stage /opt/pywork/delta-wheels /tmp/shipyard-uv-cache /usr/local/bin /usr/local/lib; do
        [[ "$dst" != "$fixed" && "$dst" != "$fixed/"* ]] || die "Mount overlaps a launcher-managed path: $dst"
    done
    for previous in ${mount_destinations[@]+"${mount_destinations[@]}"}; do
        [[ "$dst" != "$previous" ]] || die "Duplicate mount destination: $dst"
    done
    mount_sources+=("$src")
    mount_destinations+=("$dst")
    mount_modes+=("$mode")
done
# Check the image independently so mount/environment failures are distinguishable.
printf 'STEP=image-python (without project mounts or environment)\n'
if ! docker run --rm --pull=never --platform "$runtime_platform" --network none --env "TZ=$DEFAULT_CONTAINER_TIMEZONE" --entrypoint /usr/local/bin/python "$runtime_image_id" \
    -c 'import sys; print("IMAGE_PYTHON_READY=" + sys.executable)' > "$output/image-python.log" 2>&1; then
    cat -- "$output/image-python.log"
    die "Image Python cannot start without project mounts. Check the loaded runtime image, its architecture and interpreter dependencies; see $output/image-python.log"
fi
cat -- "$output/image-python.log"
# Validate every mount before creating any explicitly requested host directory.
# Missing sources represent directories; existing file mounts remain unchanged.
for index in ${!mount_sources[@]}; do
    src="${mount_sources[$index]}"
    if [[ ! -e "$src" ]]; then
        [[ ! -L "$src" ]] || die "Mount source is a dangling symlink: $src"
        mkdir -p -- "$src" || die "Cannot create mount source directory: $src"
        printf 'MOUNT_SOURCE_CREATED=%s\n' "$src"
    fi
    src="$(readlink -f -- "$src")" || die "Cannot resolve mount source: $src"
    arg="type=bind,src=$src,dst=${mount_destinations[$index]}"
    [[ "${mount_modes[$index]}" != ro ]] || arg+=',readonly'
    extra_mounts+=(--mount "$arg")
done
for spec in ${env_specs[@]+"${env_specs[@]}"}; do
    [[ "$spec" == *=* ]] || die '--env requires NAME=VALUE'
    key="${spec%%=*}"
    [[ "$key" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || die 'Invalid --env name'
    case "$key" in
        UV_*|SHIPYARD_DEPENDENCY_*|VIRTUAL_ENV|PATH|PYTHONHOME|PYTHONPATH|PYWORK_HOST_PROJECT_ROOT) die "Environment is managed by the launcher: $key" ;;
    esac
    [[ "$spec" != *$'\n'* && "$spec" != *$'\r'* ]] || die 'Container environment values cannot contain newlines'
    # Docker applies -e after every --env-file regardless of CLI order. Merge
    # once instead, retaining project values and otherwise the last client value.
    if ! grep -q "^${key}=" "$parameter_env"; then
        index=0
        for previous in ${client_env_keys[@]+"${client_env_keys[@]}"}; do
            [[ "$previous" != "$key" ]] || break
            index=$((index + 1))
        done
        client_env_keys[index]="$key"
        client_env_values[index]="$spec"
    fi
done
for spec in ${client_env_values[@]+"${client_env_values[@]}"}; do
    printf '%s\n' "$spec" >> "$parameter_env"
done
if ! grep -q '^TZ=' "$parameter_env"; then
    printf 'TZ=%s\n' "$DEFAULT_CONTAINER_TIMEZONE" >> "$parameter_env"
fi
extra_env+=(--env-file "$parameter_env")

runtime_configuration_hash() {
    {
        printf '%s\0' v1 "$runtime_platform" "$project_root" "$bind" "$port" "$container_port" "$health_path" \
            "${shared[@]}" ${extra_mounts[@]+"${extra_mounts[@]}"} -- "${service_args[@]}"
        LC_ALL=C sort "$parameter_env" | sha256sum
        sha256sum -- "$tools" "$dependency_helper"
        if [[ -f "$project_root/config/.env" ]]; then sha256sum < "$project_root/config/.env"; fi
    } | sha256sum | cut -d' ' -f1
}

wait_healthy() {
    local target="$1" end=$((SECONDS + 10#$deadline))
    while (( SECONDS < end )); do
        if [[ "$(docker inspect -f '{{.State.Running}}' "$target")" == true ]] && \
            docker exec "$target" /usr/local/bin/python /opt/pywork/runtime-tools.py health --port "$container_port" --path "$health_path" >/dev/null 2>&1; then
            return 0
        fi
        sleep 2
    done
    return 1
}

if (( restart )) && [[ "${SHIPYARD_LAUNCH_MODE:-publish}" == current ]] && \
    snapshot="$(docker inspect -f '{{.Id}} {{.Image}} {{.State.Status}} {{index .Config.Labels "io.pywork.release"}} {{index .Config.Labels "io.pywork.artifact"}} {{index .Config.Labels "io.pywork.config"}}' "$name" 2>/dev/null)"; then
    read -r container_id container_image container_state container_release container_artifact container_config <<< "$snapshot"
    if [[ "$container_id" =~ ^[a-f0-9]{64}$ && "$container_image" == "$runtime_image_id" && \
        "$container_artifact" == "$artifact_hash" && "$container_release" =~ ^[0-9]{8}-[0-9]{6}-[0-9]+$ && \
        -d "$project_root/code" && -d "$project_root/venv/bin" && \
        "$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/srv/project"}}{{.Source}}{{end}}{{end}}' "$container_id")" == "$project_root/code" && \
        "$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/opt/pywork/venv"}}{{.Source}}{{end}}{{end}}' "$container_id")" == "$project_root/venv" && \
        "$container_config" == "$(runtime_configuration_hash)" ]]; then
        managed "$container_id" || die 'Container ownership changed before restart'
        case "$container_state" in
            running) docker restart -t 30 "$container_id" ;;
            exited|created) docker start "$container_id" ;;
            *) die "Container is in state $container_state and cannot be safely restarted" ;;
        esac
        if ! wait_healthy "$container_id"; then
            docker logs --tail 120 "$container_id" || true
            die 'Health check failed after starting the existing container'
        fi
        printf 'CONTAINER_REUSED=%s release=%s\nSHIPYARD_CONTAINER_NAME=%s\n' "$container_id" "$container_release" "$name"
        success=1
        exit 0
    fi
fi
network=()
(( offline == 0 )) || network=(--network none)
# Temporary verification/preparation containers are uniquely named, remove themselves, and own no existing service.
job() {
    local step="$1" status
    local application_mounts=()
    if [[ "$step" == prepare || "$step" == smoke ]]; then
        application_mounts=(
            --mount "type=bind,src=$workspace/.staging/$release/code,dst=/srv/project"
            --mount "type=bind,src=$workspace/.staging/$release/venv,dst=/opt/pywork/venv"
            --workdir /srv/project
        )
    fi
    if [[ "$step" == prepare && -n "$wheel_stage" ]]; then
        application_mounts+=(--mount "type=bind,src=$wheel_stage,dst=/opt/pywork/wheel-stage,readonly"
            -e SHIPYARD_DEPENDENCY_WHEEL_STAGE=/opt/pywork/wheel-stage -e "SHIPYARD_DEPENDENCY_IMAGE_ID=$runtime_image_id")
    fi
    if [[ "$step" != prepare ]]; then
        application_mounts+=(-e UV_CACHE_DIR=/tmp/shipyard-uv-cache)
    else
        application_mounts+=("${install_mounts[@]}")
        application_mounts+=(${delta_mount[@]+"${delta_mount[@]}"})
    fi
    printf 'STEP=%s (with project mounts and environment)\n' "$step"
    docker run --rm --pull=never --platform "$runtime_platform" --name "$name-$1-$stamp" \
        --label io.pywork.managed=1 --label "io.pywork.project=$project" \
        ${network[@]+"${network[@]}"} "${shared[@]}" ${extra_mounts[@]+"${extra_mounts[@]}"} ${extra_env[@]+"${extra_env[@]}"} \
        --mount "type=bind,src=$workspace,dst=/opt/pywork/workspace" \
        ${application_mounts[@]+"${application_mounts[@]}"} \
        --mount "type=bind,src=$package,dst=/opt/pywork/incoming.tar,readonly" \
        --entrypoint /usr/local/bin/python "$runtime_image_id" "${@:2}" || {
            status=$?
            printf 'ERROR: Container step failed: %s (exit %s)\n' "$step" "$status" >&2
            if [[ "$step" == platform ]]; then
                printf 'Image Python passed without project mounts; review PYTHON_MOUNTS_JSON / --mount and project environment for runtime overrides.\n' >&2
            fi
            return "$status"
        }
}
if [[ "${SHIPYARD_WORKSPACE_MIGRATION:-}" == 1 && "${SHIPYARD_LAUNCH_MODE:-}" == current && $restart == 1 ]]; then
    # Preserve the copied release and virtual environment. The old container must
    # belong to this project and use the same artifact and runtime image.
    [[ -n "${container_id:-}" && "$container_artifact" == "$artifact_hash" && "$container_image" == "$runtime_image_id" ]] || die 'Cannot verify the copied running release'
    [[ -d "$project_root/code" && ! -L "$project_root/code" && -d "$project_root/venv/bin" && ! -L "$project_root/venv" && -f "$project_root/config/.env" ]] || die 'Copied runtime files are incomplete'
    [[ "$container_release" =~ ^[0-9]{8}-[0-9]{6}-[0-9]+$ ]] || die 'Invalid existing release identity'
    managed "$container_id" || die 'Container ownership changed before migration'
    release="$container_release"
    preserve_runtime=1
else
    preserve_runtime=0
fi
if (( ! preserve_runtime )); then
job platform -c 'import os,platform,sys,subprocess,time;print(sys.version);print(platform.libc_ver());print("CONTAINER_TIMEZONE="+os.environ["TZ"]+" OFFSET="+time.strftime("%z")+" LOCAL_TIME="+time.strftime("%Y-%m-%dT%H:%M:%S%z"),flush=True);subprocess.run(["/usr/local/bin/uv","--version"],check=True)'
job stage /opt/pywork/runtime-tools.py stage --release "$release"
mkdir -p -- "$workspace/.staging/$release/venv"
prepare=(/opt/pywork/runtime-tools.py prepare --release "$release")
(( offline == 0 )) || prepare+=(--offline)
job prepare "${prepare[@]}"
job smoke /opt/pywork/runtime-tools.py smoke --release "$release"
if (( verify )); then
    printf 'VERIFY_PASS: image UV install and isolated import checks passed; see WEBKIT_PASS / WEBKIT_NOT_PROVISIONED above.\n'
    printf 'VERIFICATION_DIR=%s\nApplication/database not started; existing containers unchanged.\n' "$workspace"
    success=1
    exit 0
fi
job config /opt/pywork/runtime-tools.py configuration --release "$release"
fi
for entry in code venv; do
    [[ ! -L "$project_root/$entry" && ( ! -e "$project_root/$entry" || -d "$project_root/$entry" ) ]] || die "Invalid fixed runtime directory: $entry"
done
# Recheck ownership just before any existing managed container is stopped.
if docker inspect "$name" >/dev/null 2>&1; then
    managed "$name" || die "Container ownership changed: $name"
    backup="$name-backup-$stamp"
    docker stop -t 30 "$name"
    old_stopped=1
    docker rename "$name" "$backup"
fi
if (( ! preserve_runtime )); then
switching=1
for entry in code venv; do
    if [[ -d "$project_root/$entry" ]]; then
        mv -T -- "$project_root/$entry" "$staging/previous-$entry"
    fi
    mv -T -- "$staging/$entry" "$project_root/$entry"
done
fi
docker create --pull=never --platform "$runtime_platform" --name "$name" --init --restart unless-stopped \
    --label io.pywork.managed=1 --label "io.pywork.project=$project" --label "io.pywork.release=$release" \
    --label "io.pywork.artifact=$artifact_hash" --label "io.pywork.config=$(runtime_configuration_hash)" \
    --log-opt max-size=20m --log-opt max-file=3 \
    "${shared[@]}" ${extra_mounts[@]+"${extra_mounts[@]}"} ${extra_env[@]+"${extra_env[@]}"} \
    --mount "type=bind,src=$project_root/code,dst=/srv/project" \
    --mount "type=bind,src=$project_root/venv,dst=/opt/pywork/venv" \
    --mount "type=bind,src=$project_root/config/.env,dst=/srv/project/.env,readonly" \
    --workdir /srv/project \
    -e "PYWORK_HOST_PROJECT_ROOT=$project_root" \
    -p "$bind:$port:$container_port" \
    --entrypoint /usr/local/bin/python "$runtime_image_id" \
    /opt/pywork/runtime-tools.py run --port "$container_port" -- "${service_args[@]}" >/dev/null
new_created=1
docker start "$name"
wait_healthy "$name" || die "Health check failed; recent container output follows. Log file: $output/failed-container.log"
printf 'DEPLOY_PASS: container=%s release=%s port=%s\n' "$name" "$release" "$port"
printf 'SHIPYARD_CONTAINER_NAME=%s\n' "$name"
printf 'LOGS: docker logs --tail 100 %s\n' "$name"
success=1
