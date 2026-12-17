#!/usr/bin/env bash
# Generic Shipyard Java launcher. Parameters are environment values, never eval'ed.
set -euo pipefail
umask 077
fail() { printf 'ERROR: %s\n' "$*" >&2; exit 2; }
root="${SHIPYARD_JAVA_ROOT:?Set Java work directory in the panel}"
project="${SHIPYARD_PROJECT_CODE:?Missing project code}"
artifact="${SHIPYARD_ARTIFACT:-}"
[[ "$project" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ && "$project" != . && "$project" != .. ]] || fail 'Invalid project code'
[[ "$root" == /* && -d "$root" && ! -L "$root" && "$root" != / ]] || fail 'Work root must be an existing absolute non-symlink directory'
root="$(cd -- "$root" && pwd -P)"
for dir in sources run logs; do
    [[ ! -L "$root/$dir" ]] || fail 'Managed directory must not be a symlink'
    mkdir -p -- "$root/$dir"
done
home="$root/run/$project"
[[ ! -L "$home" ]] || fail 'Project directory must not be a symlink'
mkdir -p -- "$home"
lock="$home/.launch-lock"
mkdir -- "$lock" 2>/dev/null || fail 'Another launch is in progress'
staged=''; previous=''
cleanup() {
    [[ -z "$staged" ]] || rm -f -- "$staged"
    [[ -z "$previous" ]] || rm -f -- "$previous"
    rmdir -- "$lock"
}
trap cleanup EXIT
jar="$home/application.jar"; pidfile="$home/application.pid"; identity="$home/application.identity"
[[ ! -L "$jar" && ! -L "$pidfile" && ! -L "$identity" && ! -L "$home/application.log" ]] || fail 'Managed files must not be symlinks'
[[ ! -e "$jar" || -f "$jar" ]] || fail 'Managed JAR path must be a regular file'
if [[ -n "$artifact" ]]; then
    [[ -f "$artifact" && ! -L "$artifact" && "$artifact" == "$root/sources/"*.jar && "$(realpath -- "$artifact")" == "$artifact" ]] || fail 'Artifact must be a regular JAR under work-root/sources'
fi
java_bin="$(command -v java)" || fail 'Java is not on PATH'
[[ "${JAVA_XMX_MB:-512}" =~ ^[0-9]{2,7}$ ]] || fail 'JAVA_XMX_MB must be a positive number in MB'
args=("-Xmx${JAVA_XMX_MB:-512}m" -XX:+HeapDumpOnOutOfMemoryError "-XX:HeapDumpPath=$home/heapdump.hprof")
# The same Java installation runs the platform's JSON/health helper.
launcher_support() {
    if [[ -n "${SHIPYARD_JAVA_SUPPORT_JAR:-}" && -f "$SHIPYARD_JAVA_SUPPORT_JAR" ]]; then
        "$java_bin" -Dloader.main=com.windsoft.shipyard.service.JavaLauncherSupport -cp "$SHIPYARD_JAVA_SUPPORT_JAR" org.springframework.boot.loader.PropertiesLauncher "$@"
    elif [[ -n "${SHIPYARD_JAVA_SUPPORT_CLASSPATH:-}" ]]; then
        "$java_bin" -cp "$SHIPYARD_JAVA_SUPPORT_CLASSPATH" com.windsoft.shipyard.service.JavaLauncherSupport "$@"
    else
        fail 'Set SHIPYARD_JAVA_SUPPORT_JAR to the Shipyard server JAR'
    fi
}
parse_json() {
    local raw="$1" target="$2" parsed line
    parsed="$(mktemp "$lock/arguments.XXXXXX")"
    if ! launcher_support arguments <<< "$raw" > "$parsed"; then
        rm -f -- "$parsed"
        fail 'Arguments must be JSON arrays of strings without newlines'
    fi
    while IFS= read -r line; do
        if [[ "$target" == jvm ]]; then args+=("$line"); else app+=("$line"); fi
    done < "$parsed"
    rm -f -- "$parsed"
}
app=(); [[ -z "${JAVA_JVM_ARGS_JSON:-}" || "$JAVA_JVM_ARGS_JSON" == '[]' ]] || parse_json "$JAVA_JVM_ARGS_JSON" jvm
[[ -z "${JAVA_APP_ARGS_JSON:-}" || "$JAVA_APP_ARGS_JSON" == '[]' ]] || parse_json "$JAVA_APP_ARGS_JSON" app
[[ -z "${SPRING_PROFILES_ACTIVE:-}" ]] || app+=("--spring.profiles.active=$SPRING_PROFILES_ACTIVE")
if [[ -n "${SERVER_PORT:-}" ]]; then [[ "$SERVER_PORT" =~ ^[0-9]{1,5}$ ]] && ((10#$SERVER_PORT>=1 && 10#$SERVER_PORT<=65535)) || fail 'Invalid SERVER_PORT';app+=("--server.port=$SERVER_PORT");fi

health_url="${SHIPYARD_JAVA_HEALTH_URL:-}"
if [[ -n "$health_url" ]]; then
    command -v timeout >/dev/null || fail 'timeout is required for the Java health check'
fi
probe_health() {
    if [[ -n "${SHIPYARD_JAVA_SUPPORT_JAR:-}" ]]; then
        timeout 8s "$java_bin" -Dloader.main=com.windsoft.shipyard.service.JavaLauncherSupport -cp "$SHIPYARD_JAVA_SUPPORT_JAR" org.springframework.boot.loader.PropertiesLauncher health "$health_url"
    elif [[ -n "${SHIPYARD_JAVA_SUPPORT_CLASSPATH:-}" ]]; then
        timeout 8s "$java_bin" -cp "$SHIPYARD_JAVA_SUPPORT_CLASSPATH" com.windsoft.shipyard.service.JavaLauncherSupport health "$health_url"
    else
        return 1
    fi
}
process_running() {
    local state
    kill -0 "$1" 2>/dev/null || return 1
    state="$(sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | awk '{print $1}')" || return 1
    [[ -n "$state" && "$state" != Z ]]
}
process_identity() {
    sed 's/^.*) //' "/proc/$1/stat" | awk '{print $20}'
}
stop_application() {
    local target="$1" expected="$2" actual n
    process_running "$target" || return 0
    actual="$(process_identity "$target")" || return 1
    [[ -n "$expected" && "$actual" == "$expected" ]] || return 1
    tr '\0' '\n' < "/proc/$target/cmdline" | grep -Fqx -- "$jar" || return 1
    kill -TERM "$target" || return 1
    for ((n=0;n<30;n++)); do
        process_running "$target" || return 0
        sleep 1
    done
    ! process_running "$target"
}
start_application() {
    local deadline
    nohup "$java_bin" "${args[@]}" -jar "$jar" "${app[@]}" >> "$home/application.log" 2>&1 < /dev/null &
    pid=$!
    expected=''
    sleep 1
    process_running "$pid" || return 1
    expected="$(process_identity "$pid")" || return 1
    [[ -n "$expected" ]] || return 1
    printf '%s\n' "$pid" > "$pidfile" && printf '%s\n' "$expected" > "$identity" || return 1
    if [[ -n "$health_url" ]]; then
        deadline=$((SECONDS + 120))
        while (( SECONDS < deadline )); do
            process_running "$pid" || return 1
            if probe_health && process_running "$pid"; then return 0; fi
            sleep 1
        done
        return 1
    fi
    return 0
}

if [[ "${SHIPYARD_WORKSPACE_MIGRATION:-}" == 1 && "${SHIPYARD_LAUNCH_MODE:-}" == current ]]; then
    [[ -f "$jar" && -n "$artifact" ]] && cmp -s -- "$artifact" "$jar" || fail 'Copied running JAR does not match the current artifact'
fi
if [[ -n "$artifact" ]] && { [[ "${SHIPYARD_LAUNCH_MODE:-publish}" != current ]] || ! cmp -s -- "$artifact" "$jar"; }; then
    staged="$(mktemp "$home/.application.next.XXXXXX")"
    cp -- "$artifact" "$staged"
    if [[ -f "$jar" ]]; then
        previous="$(mktemp "$home/.application.previous.XXXXXX")"
        cp -- "$jar" "$previous"
    fi
fi
[[ -n "$staged" || -f "$jar" ]] || fail 'No deployed JAR available'
was_running=0
if [[ -f "$pidfile" ]]; then
    read -r pid < "$pidfile";[[ "$pid" =~ ^[0-9]+$ && "$pid" -gt 1 ]] || fail 'Invalid stored PID'
    if process_running "$pid"; then
        [[ -f "$identity" ]] || fail 'Cannot verify previous process identity'
        stop_application "$pid" "$(cat -- "$identity")" || fail 'Previous process identity did not match or the process did not stop'
        was_running=1
    fi
fi
replaced=0
if [[ -n "$staged" ]]; then
    mv -fT -- "$staged" "$jar"
    replaced=1
fi
cd -- "$home"
if start_application; then
    printf 'SHIPYARD_PID=%s\n' "$pid"
    exit 0
fi
if ! stop_application "$pid" "$expected"; then
    [[ -z "$previous" ]] || printf 'PREVIOUS_JAR=%s\n' "$previous"
    previous=''
    fail 'Java application failed its startup check and could not be safely stopped; inspect application.log'
fi
rm -f -- "$pidfile" "$identity"
if (( replaced )); then
    if [[ -n "$previous" ]]; then
        mv -fT -- "$previous" "$jar"
        if (( was_running )); then
            if start_application; then
                printf 'ROLLBACK: restored previous JAR\nSHIPYARD_PID=%s\n' "$pid"
            else
                stop_application "$pid" "$expected" || true
                printf 'ROLLBACK_FAILED: previous JAR restored on disk; inspect application.log\n' >&2
            fi
        fi
    else
        rm -f -- "$jar"
    fi
fi
fail 'Java application failed its startup check; inspect application.log'
