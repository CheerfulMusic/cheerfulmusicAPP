#!/bin/sh
# Draft, synthetic-only, inside the newly prepared distro. No services or global WSL edits.
set -eu
umask 077
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
B=/opt/qf-ha
MODE=${1:-plan}
if [ "$MODE" = plan ]; then
    printf '%s\n' 'DRAFT ONLY: bootstrap/serve/stop require --execute and this distro owner ID.'
    exit 0
fi
fail() { printf '%s\n' "$1" >&2; exit 1; }
[ "${2:-}" = --execute ] || fail EXPLICIT_EXECUTION_REQUIRED
RUN=$(cat "$B/owner.id")
PORT=${QF_REDIS_TLS_PORT:-}
printf '%s\n' "$PORT" | grep -Eq '^[1-9][0-9]{3,4}$'
test "$PORT" -ge 1024 && test "$PORT" -le 65535 && test "$PORT" -ne 6379
PORT_HEX=$(printf '%04X' "$PORT")
[ "${3:-}" = "$RUN" ] || fail WRONG_OWNER
printf '%s\n' "$RUN" | grep -Eq '^r[0-9a-f]{12}$' || fail INVALID_OWNER
[ "$(id -u)" = 0 ] || fail TEST_DISTRO_ROOT_REQUIRED
R=$B/run
BIN=$B/source/redis-8.2.11/src/redis-server
mkdir -p "$R"
chmod 700 "$R"

# Require existing delegated v2 controls. Never enable controllers on shared parents.
enter_scope() {
    test -r /sys/fs/cgroup/cgroup.controllers || fail CGROUP_V2_UNAVAILABLE
    CG=/sys/fs/cgroup/qf-ha-$RUN-$MODE
    mkdir -p "$CG"
    [ -z "$(cat "$CG/cgroup.procs")" ] || fail TEST_SCOPE_BUSY
    for knob in memory.max memory.swap.max pids.max cpu.max; do
        test -w "$CG/$knob" || fail CGROUP_CONTROLLERS_NOT_DELEGATED
    done
    if [ "$MODE" = bootstrap ]; then
        printf '1073741824\n' > "$CG/memory.max"
        printf '128\n' > "$CG/pids.max"
        printf '200000 100000\n' > "$CG/cpu.max"
    else
        printf '536870912\n' > "$CG/memory.max"
        printf '64\n' > "$CG/pids.max"
        printf '100000 100000\n' > "$CG/cpu.max"
    fi
    printf '0\n' > "$CG/memory.swap.max"
    printf '%s\n' "$$" > "$CG/cgroup.procs"
    for knob in memory.max memory.swap.max pids.max cpu.max; do
        printf '%s=' "$knob"; cat "$CG/$knob"
    done > "$R/limits-$MODE.txt"
}

listen_count() {
    awk -v port="$PORT_HEX" '$2 ~ (":" port "$") && $4=="0A" {n++} END {print n+0}' /proc/net/tcp /proc/net/tcp6
}
read_identity() {
    test -f "$R/pid.identity" || return 1
    read -r PID TICKS OWNER_PARENT PHASE CONFIG_SHA < "$R/pid.identity"
    case "$PID:$TICKS:$OWNER_PARENT" in *[!0-9:]*) return 1;; esac
    case "$PHASE" in LAUNCH|READY) ;; *) return 1;; esac
}
same_lifetime() {
    read_identity || return 1
    test -r "/proc/$PID/stat" || return 1
    [ "$(awk '{print $22}' "/proc/$PID/stat")" = "$TICKS" ] || return 1
    grep -q "/qf-ha-$RUN-serve$" "/proc/$PID/cgroup"
}
alive_lifetime() {
    same_lifetime && [ "$(awk '{print $3}' "/proc/$PID/stat")" != Z ]
}
direct_child() {
    same_lifetime || return 1
    [ "${CHILD_PID:-}" = "$PID" ] && [ "$OWNER_PARENT" = "$$" ] &&
        [ "$(awk '{print $4}' "/proc/$PID/stat")" = "$$" ]
}
owned_ready() {
    same_lifetime && [ "$PHASE" = READY ] &&
        [ "$(readlink "/proc/$PID/exe")" = "$BIN" ] &&
        [ "$(sha256sum "$R/redis.conf" | cut -d ' ' -f1)" = "$CONFIG_SHA" ]
}
record_identity() {
    printf '%s %s %s %s %s\n' "$PID" "$TICKS" "$OWNER_PARENT" "$1" "$CONFIG_SHA" > "$R/pid.identity.tmp"
    mv "$R/pid.identity.tmp" "$R/pid.identity"
}
capture_launch_child() {
    PID=$CHILD_PID
    test -r "/proc/$PID/stat" || return 1
    [ "$(awk '{print $4}' "/proc/$PID/stat")" = "$$" ] || return 1
    grep -q "/qf-ha-$RUN-serve$" "/proc/$PID/cgroup" || return 1
    TICKS=$(awk '{print $22}' "/proc/$PID/stat")
    OWNER_PARENT=$$
    CONFIG_SHA=$(sha256sum "$R/redis.conf" | cut -d ' ' -f1)
    record_identity LAUNCH
}
stop_ours() {
    if direct_child || owned_ready; then
        if alive_lifetime; then kill -TERM "$PID"; fi
        n=0
        while alive_lifetime && [ "$n" -lt 30 ]; do sleep 1; n=$((n+1)); done
        alive_lifetime && fail OWNED_REDIS_DID_NOT_STOP
        if [ "${CHILD_PID:-}" = "$PID" ]; then wait "$PID" || true; fi
    elif [ -f "$R/pid.identity" ]; then
        # A live but mismatched/reused PID is never signalled.
        read -r oldpid oldticks < "$R/pid.identity"
        test ! -d "/proc/$oldpid" || fail PID_OWNERSHIP_CHANGED
    fi
    [ "$(listen_count)" = 0 ] || fail TEST_PORT_STILL_LISTENING
}
cleanup_exit() {
    code=$?
    trap - EXIT INT TERM HUP
    if [ -n "${CHILD_PID:-}" ]; then
        # A gated direct child can be collected before exec; readlink is not a startup owner test.
        if ! same_lifetime || [ "$PID" != "$CHILD_PID" ]; then capture_launch_child || true; fi
        stop_ours
    fi
    exit "$code"
}

case "$MODE" in
bootstrap)
    enter_scope
    [ ! -e "$B/source" ] || fail SOURCE_ALREADY_PREPARED
    printf '%s\n' 'https://dl-cdn.alpinelinux.org/alpine/v3.23/main' > /etc/apk/repositories
    mkdir -p "$B/apks" "$B/source"
    apk update
    apk fetch --recursive --output "$B/apks" build-base linux-headers openssl-dev openssl ca-certificates
    (cd "$B/apks"; sha256sum ./*.apk > SHA256SUMS)
    apk add --no-network "$B"/apks/*.apk
    apk info -vv > "$B/build-packages.txt"
    find /var/cache/apk -type f -exec sha256sum '{}' ';' > "$B/apk-index-cache.sha256"
    { cc --version; make --version; openssl version; } > "$B/build-tool-versions.txt"
    printf '%s  %s\n' fba14b77c4bdcb2d5418b6741fc0cdaac4b78bc73eab9b2e5f3c255d597f16fa "$B/redis-source.tar.gz" | sha256sum -c -
    tar -xzf "$B/redis-source.tar.gz" -C "$B/source"
    make -C "$B/source/redis-8.2.11" -j2 BUILD_TLS=yes BUILD_WITH_MODULES=no MALLOC=libc
    "$BIN" --version > "$B/server-version.txt"
    "$B/source/redis-8.2.11/src/redis-cli" --version > "$B/cli-version.txt"
    sha256sum "$BIN" "$B/source/redis-8.2.11/src/redis-cli" > "$B/binaries.sha256"
    printf '%s\n' 'BUILT_ONLY; no Redis listener started. Preserve APK closure/hashes for replay.'
    ;;
serve)
    [ -x "$BIN" ] || fail BOOTSTRAP_REQUIRED
    [ "$(listen_count)" = 0 ] || fail TEST_PORT_BUSY
    alive_lifetime && fail ALREADY_RUNNING
    BUDGET=$(cat "$B/session-budget.seconds")
    case "$BUDGET" in ''|*[!0-9]*) fail INVALID_SESSION_BUDGET ;; esac
    [ "$BUDGET" -ge 60 ] && [ "$BUDGET" -le 7200 ] || fail INVALID_SESSION_BUDGET
    NOW=$(date +%s); MONO=$(cut -d . -f1 /proc/uptime); BOOT=$(cat /proc/sys/kernel/random/boot_id)
    if [ ! -f "$R/session-window.txt" ]; then
        printf '%s %s %s %s %s\n' "$NOW" "$((NOW+BUDGET))" "$MONO" "$BUDGET" "$BOOT" > "$R/session-window.txt"
    fi
    read -r START DEADLINE MONO_START APPROVED_BUDGET APPROVED_BOOT < "$R/session-window.txt"
    for value in "$START" "$DEADLINE" "$MONO_START" "$APPROVED_BUDGET"; do
        case "$value" in ''|*[!0-9]*) fail INVALID_RECORDED_SESSION_WINDOW ;; esac
    done
    [ "$APPROVED_BUDGET" = "$BUDGET" ] && [ "$APPROVED_BOOT" = "$BOOT" ] || fail SESSION_BUDGET_OR_BOOT_CHANGED
    [ "$NOW" -lt "$DEADLINE" ] && [ "$MONO" -lt "$((MONO_START+BUDGET))" ] || fail SESSION_BUDGET_EXHAUSTED
    enter_scope
    if [ ! -f "$R/server.crt" ]; then
        openssl req -x509 -newkey rsa:2048 -nodes -keyout "$R/ca.key" -out "$R/ca.crt" -days 2 -subj /CN=qf-ha-synthetic-ca > "$R/cert.log" 2>&1
        openssl req -newkey rsa:2048 -nodes -keyout "$R/server.key" -out "$R/server.csr" -subj /CN=localhost >> "$R/cert.log" 2>&1
        printf '%s\n' 'subjectAltName=DNS:localhost,IP:127.0.0.1' 'extendedKeyUsage=serverAuth' > "$R/server.ext"
        openssl x509 -req -in "$R/server.csr" -CA "$R/ca.crt" -CAkey "$R/ca.key" -CAcreateserial -out "$R/server.crt" -days 2 -extfile "$R/server.ext" >> "$R/cert.log" 2>&1
        openssl rand -hex 24 > "$R/app.password"
        openssl rand -hex 24 > "$R/observer.password"
        apphash=$(tr -d '\n' < "$R/app.password" | sha256sum | cut -d ' ' -f1)
        obshash=$(tr -d '\n' < "$R/observer.password" | sha256sum | cut -d ' ' -f1)
        printf '%s\n' 'user default off' > "$R/users.acl"
        printf 'user qftest_%s on #%s ~qingfeng:login:* ~qingfeng:{native-login:* ~qingfeng:{native-login-budget}:* ~qingfeng:{invite-budget}:* ~qingfeng:{sms-bridge}:* ~qingfeng:youtube:connection:* ~qingfeng:youtube:uploads:* ~{qingfeng-api-rate}:* ~{qingfeng}:agent:* +ping +hello +select +client|setname +client|setinfo +info +get +set +del +pttl +expire +pexpire +psetex +incr +hget +hlen +hincrby +zremrangebyscore +zcard +zadd +zscore +zrem +time +eval +evalsha\n' "$RUN" "$apphash" >> "$R/users.acl"
        printf 'user observe_%s on #%s +ping +hello +info +dbsize +acl|whoami +acl|dryrun +config|get\n' "$RUN" "$obshash" >> "$R/users.acl"
    fi
    for required in ca.crt server.crt server.key users.acl app.password observer.password; do
        test -s "$R/$required" || fail INCOMPLETE_SYNTHETIC_CONFIG
    done
    mkdir -p "$R/data"
    cat > "$R/redis.conf" <<EOF
bind 127.0.0.1
protected-mode yes
port 0
databases 1
tls-port $PORT
tls-cert-file $R/server.crt
tls-key-file $R/server.key
tls-ca-cert-file $R/ca.crt
tls-auth-clients no
tls-protocols "TLSv1.2 TLSv1.3"
aclfile $R/users.acl
daemonize no
dir $R/data
appendonly yes
appendfsync everysec
maxmemory 128mb
maxmemory-policy noeviction
save ""
loglevel notice
EOF
    GATE=$R/exec-gate-$$-$(date +%s)
    test ! -e "$GATE" || fail OLD_LAUNCH_GATE
    trap cleanup_exit EXIT
    trap 'exit 130' INT TERM HUP
    # The child cannot exec Redis until its direct PID/startTicks/cgroup are journalled.
    # If the parent dies before release, this gated shell exits itself after 20 seconds.
    /bin/sh -c 'n=0; until test -f "$1"; do test "$n" -lt 20 || exit 124; sleep 1; n=$((n+1)); done; test "$(cat "$1")" = "$4" || exit 125; exec "$2" "$3"' \
        qf-child "$GATE" "$BIN" "$R/redis.conf" "$RUN" > "$R/server.log" 2>&1 &
    CHILD_PID=$!
    capture_launch_child || fail CHILD_IDENTITY_NOT_REGISTERED
    printf '%s\n' "$RUN" > "$GATE.tmp"
    mv "$GATE.tmp" "$GATE"
    n=0
    until [ "$(listen_count)" = 1 ]; do
        alive_lifetime || fail REDIS_EXITED
        [ "$n" -lt 20 ] || fail START_TIMEOUT
        sleep 1; n=$((n+1))
    done
    awk '$2 ~ /:4005$/ && $4=="0A" && $2!="0100007F:4005" {bad=1} END {exit bad}' /proc/net/tcp
    openssl s_client -connect "127.0.0.1:$PORT" -servername localhost -CAfile "$R/ca.crt" -verify_hostname localhost -verify_return_error </dev/null > "$R/strict-tls.log" 2>&1
    [ "$(readlink "/proc/$PID/exe")" = "$BIN" ] || fail FINAL_EXE_MISMATCH
    REDISCLI_AUTH=$(cat "$R/observer.password") "$B/source/redis-8.2.11/src/redis-cli" --tls --cacert "$R/ca.crt" --sni localhost \
        -h 127.0.0.1 -p "$PORT" --user "observe_$RUN" INFO server | tr -d '\r' > "$R/server-info.txt"
    grep -Fx "process_id:$PID" "$R/server-info.txt" >/dev/null || fail FINAL_PID_MISMATCH
    grep -Fx "config_file:$R/redis.conf" "$R/server-info.txt" >/dev/null || fail FINAL_CONFIG_MISMATCH
    direct_child || fail FINAL_CHILD_CGROUP_MISMATCH
    [ "$(sha256sum "$R/redis.conf" | cut -d ' ' -f1)" = "$CONFIG_SHA" ] || fail FINAL_CONFIG_BYTES_CHANGED
    record_identity READY
    printf '%s\n' 'READY_LOCAL_TLS_ONLY; Windows-to-WSL TLS and dual-API semantics still require C acceptance.'
    while alive_lifetime; do
        [ "$(date +%s)" -lt "$DEADLINE" ] && [ "$(cut -d . -f1 /proc/uptime)" -lt "$((MONO_START+BUDGET))" ] || break
        sleep 1
    done
    ;;
stop)
    stop_ours
    printf '%s\n' 'OWNED_PID_STOPPED; no Linux TCP listener at test port. AOF/keys retained.'
    ;;
*) fail UNKNOWN_MODE ;;
esac
