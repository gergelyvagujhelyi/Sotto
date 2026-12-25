#!/bin/bash
set -eo pipefail
export PATH="/usr/local/bin:/usr/bin:/bin:$PATH"
# Pull-based deploy: checks for new commits on develop and redeploys if changed.
# Install in cron: */5 * * * * /path/to/ChatControll/server/deploy.sh >> /var/log/chatcontroll-deploy.log 2>&1

# This script's own path and contents: `git reset --hard` below may replace it (see there).
SELF="$(readlink -f "$0")"
SELF_HASH=$(sha256sum < "$SELF")

LOCK="/tmp/chatcontroll-deploy.lock"
exec 200>"$LOCK"
flock -n 200 || { echo "$(date): Deploy already running, skipping"; exit 0; }

REPO_ROOT="$(dirname "$0")/.."
cd "$REPO_ROOT"

COMPOSE="docker compose -f server/docker-compose.yml"

# nginx.conf and nginx-relay-hostname.sh are bind-mounted as single files: `git reset --hard`
# replaces the files, but the running nginx keeps reading the old ones, and `up -d` doesn't
# recreate nginx for them. So compare what nginx is running with the repo's files, and when
# they differ, check the new ones with `nginx -t` and recreate nginx. Skipped while nginx is
# down (a certificate renewal stops it and starts it again by itself).
apply_nginx_conf() {
    local running wanted
    # The script is missing in an nginx started before it existed: compare without it then.
    running=$($COMPOSE exec -T nginx sh -c 'cat /etc/nginx/conf.d/default.conf; cat /docker-entrypoint.d/40-relay-hostname.sh 2>/dev/null || true' 2>/dev/null | sha256sum | cut -d' ' -f1) || return 0
    [ -n "$running" ] || return 0
    wanted=$(cat server/nginx.conf server/nginx-relay-hostname.sh | sha256sum | cut -d' ' -f1)
    # Empty output from a failed exec hashes to this; treat it as "nginx not running".
    [ "$running" != "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" ] || return 0
    [ "$running" = "$wanted" ] && return 0
    echo "$(date): nginx.conf changed, checking it"
    if nginx_config_ok; then
        $COMPOSE up -d --force-recreate nginx
        echo "$(date): nginx recreated with the new nginx.conf"
    else
        echo "$(date): the new nginx.conf fails nginx -t; keeping the running nginx"
    fi
}

# Phones behind some home lines (PPPoE, VPNs) lose full-size packets to and from the relay
# without being told (a path MTU "black hole"): small requests work, but a message send stalls
# for seconds or hangs, and so does fetching a few messages at once (seen 2026-11-26 from a home
# Wi-Fi in Serbia: an 81 KB fetch took 14 s, the phone gave up and got nothing; the same phones
# were fine on mobile data). Both ways on the HTTPS port, packets are kept to MSS_CLAMP bytes:
# the relay's SYN-ACK asks phones for small ones, and the phones' SYN is rewritten so the relay
# sends small ones. nginx, which holds the phones' connections, also probes for black holes itself
# (tcp_mtu_probing, set on its container in docker-compose.yml: its network namespace doesn't
# take the host's). Every run, so it's back after a reboot. MSS_CLAMP=0 in the environment leaves
# the firewall alone. IPv4 only: the relay has no IPv6 address (add ip6tables rules if it gets one).
ensure_mangle_rule() {
    iptables -t mangle -C "$@" 2>/dev/null && return 0
    iptables -t mangle -A "$@" && echo "$(date): MSS clamp set ($1)"
}

apply_mss_clamp() {
    local mss="${MSS_CLAMP:-1360}"
    [ "$mss" != "0" ] || return 0
    command -v iptables >/dev/null || return 0
    local rc=0
    # Phones send small packets (the relay's SYN-ACK), and the relay does (the phones' SYN).
    ensure_mangle_rule POSTROUTING -p tcp --sport 443 --tcp-flags SYN,ACK SYN,ACK -j TCPMSS --set-mss "$mss" || rc=1
    ensure_mangle_rule PREROUTING -p tcp --dport 443 --tcp-flags SYN,RST SYN -j TCPMSS --set-mss "$mss" || rc=1
    # The host's own connections too; never lowers an admin's 2 (always probe).
    [ "$(sysctl -n net.ipv4.tcp_mtu_probing 2>/dev/null)" != "0" ] || sysctl -qw net.ipv4.tcp_mtu_probing=1 || true
    return $rc
}

# docker-compose.yml's mem_reservation keeps the relay's, the database's and nginx's memory from
# going out to the disk (#132). Linux caps it at what the group they are in, system.slice, has
# reserved itself, which is nothing by default: so the sum of the three is reserved there. Not a
# limit on anything, and kept over a reboot by systemd. RESERVED_MEMORY_MB=0 takes it away.
reserve_memory() {
    local wanted now
    command -v systemctl >/dev/null && [ -f /sys/fs/cgroup/system.slice/memory.low ] || return 0
    wanted=$(( ${RESERVED_MEMORY_MB:-256} * 1024 * 1024 ))
    now=$(cat /sys/fs/cgroup/system.slice/memory.low)
    [ "$now" = "$wanted" ] && return 0
    systemctl set-property system.slice "MemoryLow=$wanted" || return 1
    echo "$(date): reserved $wanted bytes of memory for the relay"
}

# Every night the images nginx and coturn run are pulled again, and the relay's
# own is rebuilt on a fresh Python base (its packages stay at requirements.txt's versions), so
# their security fixes arrive by themselves. Compose then restarts only what changed: calls
# drop, and phones reconnect within seconds. At 02 UTC (03 or 04 in Sweden and Serbia), once a
# night; skipped while nginx is down (a certificate renewal), tried again 5 minutes later.
# A new nginx or coturn has to work, or the one before it stays (start_checked); a deploy that
# brings a new one is checked the same way.
IMAGE_UPDATE_HOUR="${IMAGE_UPDATE_HOUR:-02}"
IMAGE_UPDATE_STAMP="${IMAGE_UPDATE_STAMP:-/var/lib/sotto/images-updated}"
COTURN_HEALTHY_SECONDS="${COTURN_HEALTHY_SECONDS:-150}"

# The image a service's running container was started from; empty when none runs.
running_image() {
    local container
    container=$($COMPOSE ps -q "$1" 2>/dev/null) || true
    [ -n "$container" ] || return 0
    docker inspect -f '{{.Image}}' "$container" 2>/dev/null || true
}

# The image name docker-compose.yml gives a service now: what compose starts, which may differ
# from the name the running container was pulled by (a commit that changed it).
compose_image() {
    # From the whole config: `config --images <service>` lists its dependencies' images too.
    $COMPOSE config 2>/dev/null \
        | awk -v service="$1:" '/^[^ ]/ {s = ""} /^  [^ ]/ {s = $1} s == service && /^    image: / {print $2; exit}'
}

# Whether coturn relays: two allocations through it, with credentials made from its secret as
# the relay makes them for phones, send each other packets and lose none (as two relayed phones
# do, through the machine's own address). Its health check only asks for a STUN answer. The
# secret is the one coturn runs with, from its own command line (it is process 1): .env's line
# may have quotes or a comment compose takes off. At most 20 s, or a coturn that takes packets
# and never relays them would hold this script (and its lock) for good.
COTURN_RELAY_CHECK='
secret=$(tr "\0" "\n" < /proc/1/cmdline | sed -n "s/^--static-auth-secret=//p")
[ -n "$secret" ] || { echo "Total lost packets 0 (no secret: health check alone)"; exit 0; }
timeout 20 turnutils_uclient -W "$secret" -u "$(( $(date +%s) + 600 )):deploy-check" -y -n 3 -l 100 127.0.0.1 2>&1
'

coturn_relays() {
    local out
    # Read whole, then searched: `| grep -q` would stop reading at the match, and with pipefail
    # the client's next write (SIGPIPE) would count as a failure.
    out=$($COMPOSE exec -T coturn sh -c "$COTURN_RELAY_CHECK" 2>&1) || true
    server/turn_relayed.sh <<< "$out"
}

# A new coturn can't be tried beside the running one (both want port 3478), so it is tried in
# its place. coturn 4.19 already refused an option 4.6 took; should a later 4.x refuse one of
# turnserver.conf's and stop, or not relay, calls through the relay would fail until someone
# noticed. Unless it is healthy and relays in time, the image before it is put back under the
# name compose uses, and runs again; the next night tries the new one again.
# Whether coturn is healthy and relays within COTURN_HEALTHY_SECONDS (by the clock: a check of
# coturn_relays can take up to 20 s itself).
coturn_works() {
    local container deadline
    container=$($COMPOSE ps -aq coturn 2>/dev/null) || true
    deadline=$((SECONDS + COTURN_HEALTHY_SECONDS))
    while [ "$SECONDS" -lt "$deadline" ]; do
        if [ "$(docker inspect -f '{{.State.Health.Status}}' "$container" 2>/dev/null)" = healthy ] \
            && coturn_relays; then
            return 0
        fi
        sleep 5
    done
    return 1
}

keep_coturn_working() {
    local before="$1" container
    [ -n "$before" ] || return 0
    container=$($COMPOSE ps -aq coturn 2>/dev/null) || true
    [ "$(docker inspect -f '{{.Image}}' "$container" 2>/dev/null)" != "$before" ] || return 0
    if coturn_works; then
        echo "$(date): the new coturn answers and relays"
        return 0
    fi
    echo "$(date): the new coturn doesn't work after $COTURN_HEALTHY_SECONDS s; back to the one before"
    docker tag "$before" "$(compose_image coturn)" && $COMPOSE up -d --no-deps coturn \
        || echo "$(date): could not bring the coturn before back"
}

# turnserver.conf is bind-mounted as a single file, like nginx.conf, and coturn reads it only
# when it starts: a commit that changed only the file (a new denied-peer-ip, say) waited for
# some other restart of coturn. So compare what coturn runs with the repository's file, and
# when they differ, start coturn again with it. Should the same commit bring a new coturn image,
# that one is checked as any new image is (keep_coturn_working); otherwise a coturn that doesn't
# relay with the new file is reported here (CI starts coturn with the file and relays through it,
# so such a file shouldn't get this far).
apply_coturn_conf() {
    local running wanted before
    running=$($COMPOSE exec -T coturn cat /etc/turnserver.conf 2>/dev/null | sha256sum | cut -d' ' -f1) || return 0
    # Empty output (coturn not running) hashes to this.
    [ "$running" != "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" ] || return 0
    wanted=$(sha256sum < server/turnserver.conf | cut -d' ' -f1)
    [ "$running" = "$wanted" ] && return 0
    echo "$(date): turnserver.conf changed, starting coturn again with it"
    before=$(running_image coturn)
    if ! $COMPOSE up -d --no-deps --force-recreate coturn; then
        echo "$(date): could not start coturn again"
        return 0
    fi
    if [ "$(running_image coturn)" != "$before" ]; then
        keep_coturn_working "$before"
    elif coturn_works; then
        echo "$(date): coturn relays with the new turnserver.conf"
    else
        echo "$(date): coturn doesn't relay with the new turnserver.conf after $COTURN_HEALTHY_SECONDS s"
    fi
}

# Whether nginx (the image compose would start) takes nginx.conf, in a container of its own.
nginx_config_ok() {
    $COMPOSE run --rm --no-deps -T nginx nginx -t >/dev/null 2>&1
}

# The relay's lines about slow sends (#132). Docker deletes a container's log with the container,
# and each deploy replaces the relay's: so they are copied out before. A container that stays has
# its lines copied again next time, so each is kept once; at most the newest 2000.
SLOW_SENDS_LOG="${SLOW_SENDS_LOG:-/var/lib/sotto/slow-sends.log}"
save_slow_sends() {
    local container
    container=$($COMPOSE ps -aq server 2>/dev/null) || true
    [ -n "$container" ] || return 0
    mkdir -p "$(dirname "$SLOW_SENDS_LOG")" && touch "$SLOW_SENDS_LOG" || return 1
    # No match is fine (`|| true`). Sorted by time: each line starts with it.
    { cat "$SLOW_SENDS_LOG"; docker logs "$container" 2>&1 | grep -F '"Slow send: ' || true; } \
        | sort -u | tail -n 2000 > "$SLOW_SENDS_LOG.new" && mv "$SLOW_SENDS_LOG.new" "$SLOW_SENDS_LOG"
}

# Starts whatever changed, given the images nginx and coturn ran before (running_image). A new
# nginx must pass `nginx -t` with nginx.conf first (compose run pulls it if it's new): if it
# fails, the running image is put back under the name compose uses, so neither this start nor a
# later deploy runs the failing one. Then a new coturn has to work (keep_coturn_working).
# Fails when compose couldn't start everything: a deploy then isn't recorded as done, and the
# next run tries again.
start_checked() {
    local nginx_before="$1" coturn_before="$2" started=0
    save_slow_sends || echo "$(date): could not save the lines about slow sends"
    if ! nginx_config_ok; then
        if [ -n "$nginx_before" ]; then
            echo "$(date): the new nginx fails nginx -t; keeping the running nginx"
            docker tag "$nginx_before" "$(compose_image nginx)" \
                || echo "$(date): could not keep the running nginx's image"
        else
            echo "$(date): nginx fails nginx -t, and none ran before"
        fi
    fi
    if ! $COMPOSE up -d; then
        echo "$(date): starting what changed failed"
        started=1
    fi
    keep_coturn_working "$coturn_before"
    return "$started"
}

# Unused images, and build cache not used for a week: a nightly rebuild on a new Python base
# leaves a few hundred MB of cache behind each time, on a 30 GB disk.
tidy_docker() {
    docker image prune -f >/dev/null || true
    docker builder prune -f --filter until=168h >/dev/null || true
}

update_images() {
    local today nginx_before coturn_before
    today=$(date -u +%F)
    [ "$(date -u +%H)" = "$IMAGE_UPDATE_HOUR" ] || return 0
    [ "$(cat "$IMAGE_UPDATE_STAMP" 2>/dev/null)" != "$today" ] || return 0
    [ -n "$($COMPOSE ps --status running -q nginx 2>/dev/null)" ] || return 0
    # Before the work: a failure is logged and waits for the next night, not retried all hour.
    # Without the stamp it would run every 5 minutes, so then it doesn't run at all.
    if ! { mkdir -p "$(dirname "$IMAGE_UPDATE_STAMP")" && echo "$today" > "$IMAGE_UPDATE_STAMP"; }; then
        echo "$(date): can't write $IMAGE_UPDATE_STAMP; not updating images"
        return 1
    fi
    echo "$(date): updating images"
    nginx_before=$(running_image nginx)
    coturn_before=$(running_image coturn)
    $COMPOSE pull --quiet coturn nginx || echo "$(date): could not pull every image"
    $COMPOSE build --pull --quiet server || echo "$(date): could not rebuild the relay"
    start_checked "$nginx_before" "$coturn_before" || true  # the next night tries again
    tidy_docker
    echo "$(date): images up to date"
}

# The machine's own updates (unattended-upgrades): Debian's, plus the Docker engine and Google's
# guest tools, which it left alone. They install at 02:30 UTC instead of a random time after
# 06:00, when the family may be on a call; a Docker update restarts every container. When an
# update needs a reboot (a new kernel), the machine restarts at 03:00 UTC and everything comes
# back by itself (restart: unless-stopped; this script sets the MSS clamp again within 5 minutes).
# Written here, so the setup is in the repository and comes back on a rebuilt machine.
write_if_changed() {
    local file="$1" content="$2"
    [ "$(cat "$file" 2>/dev/null)" = "$content" ] && return 1
    if ! { mkdir -p "$(dirname "$file")" && printf '%s\n' "$content" > "$file"; }; then
        echo "$(date): could not write $file"
        return 2
    fi
    echo "$(date): wrote $file"
}

ensure_host_updates() {
    command -v unattended-upgrade >/dev/null || return 0
    write_if_changed /etc/apt/apt.conf.d/52sotto-unattended-upgrades '// Written by Sotto'"'"'s server/deploy.sh (ensure_host_updates); changes here are overwritten.
Unattended-Upgrade::Origins-Pattern {
        "origin=Docker,label=Docker CE";
        "origin=google-compute-engine-${distro_codename}-stable";
};
Unattended-Upgrade::Automatic-Reboot "true";
Unattended-Upgrade::Automatic-Reboot-WithUsers "true";
Unattended-Upgrade::Automatic-Reboot-Time "03:00";' || true
    if write_if_changed /etc/systemd/system/apt-daily-upgrade.timer.d/sotto.conf '# Written by Sotto'"'"'s server/deploy.sh (ensure_host_updates).
[Timer]
OnCalendar=
OnCalendar=*-*-* 02:30
RandomizedDelaySec=0'; then
        systemctl daemon-reload && systemctl restart apt-daily-upgrade.timer
    fi
    return 0
}

# The commit last deployed. Kept out of /tmp, which a reboot empties: the first run after the
# 03:00 reboot that some updates need found no record and rebuilt and restarted the relay.
LAST_DEPLOY_DIR="/var/lib/chatcontroll-deploy"
LAST_DEPLOY_FILE="$LAST_DEPLOY_DIR/last-deploy"
mkdir -p "$LAST_DEPLOY_DIR"
git fetch origin develop --quiet
LOCAL=$(cat "$LAST_DEPLOY_FILE" 2>/dev/null || echo "none")
REMOTE=$(git rev-parse origin/develop)

# Always ensure working tree matches origin/develop
git reset --hard origin/develop --quiet

# `git reset` may have just replaced this script, but bash goes on reading the copy it opened:
# run the new one instead, so a change to deploy.sh applies to the very deploy that brings it.
# Once only. The lock is let go first; the new script takes it again.
if [ -z "${SOTTO_DEPLOY_RERUN:-}" ] && [ "$(sha256sum < "$SELF")" != "$SELF_HASH" ]; then
    echo "$(date): deploy.sh changed, running the new one"
    export SOTTO_DEPLOY_RERUN=1
    exec 200>&-
    exec bash "$SELF" "$@"
fi

# Every run, also when nothing new arrived: the first run after this script changed, a
# deploy that failed halfway, or a hand-made change all get the repo's nginx.conf applied.
apply_nginx_conf
apply_coturn_conf || echo "$(date): could not apply turnserver.conf"
apply_mss_clamp || echo "$(date): could not set the MSS clamp"
reserve_memory || echo "$(date): could not reserve memory for the relay"
ensure_host_updates || echo "$(date): could not set up the machine's updates"
update_images || echo "$(date): the image update stopped"

if [ "$LOCAL" = "$REMOTE" ]; then
    exit 0
fi

# Validate LOCAL commit still exists (could be GC'd after force-push)
if [ "$LOCAL" != "none" ] && ! git rev-parse --verify "$LOCAL^{commit}" >/dev/null 2>&1; then
    echo "$(date): Previous commit $LOCAL no longer exists, forcing deploy"
    LOCAL="none"
fi

SERVER_CHANGES=$(git diff --name-only "$LOCAL" "$REMOTE" -- server/ 2>/dev/null || echo "unknown")
if [ "$LOCAL" = "none" ] || [ -n "$SERVER_CHANGES" ]; then
    echo "$(date): Server changed ($LOCAL -> $REMOTE), deploying"
    # Rebuild the app image and apply every change in the compose file. Services
    # whose image and settings didn't change keep running; a new nginx or coturn has to work.
    nginx_before=$(running_image nginx)
    coturn_before=$(running_image coturn)
    $COMPOSE build server
    if ! start_checked "$nginx_before" "$coturn_before"; then
        # Not recorded as deployed: the next run (in 5 minutes) deploys it again.
        echo "$(date): Deploy failed, trying again next time"
        exit 1
    fi
    tidy_docker
    echo "$(date): Deploy complete"
else
    echo "$(date): New commits ($LOCAL -> $REMOTE) but server/ unchanged, skipping deploy"
fi

echo "$REMOTE" > "$LAST_DEPLOY_FILE"
