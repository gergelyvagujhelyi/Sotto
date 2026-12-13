#!/bin/bash
set -eo pipefail
export PATH="/usr/local/bin:/usr/bin:/bin:$PATH"
# Pull-based deploy: checks for new commits on develop and redeploys if changed.
# Install in cron: */5 * * * * /path/to/ChatControll/server/deploy.sh >> /var/log/chatcontroll-deploy.log 2>&1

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
    if $COMPOSE run --rm --no-deps -T nginx nginx -t >/dev/null 2>&1; then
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

# Every night the images nginx, coturn and the database run are pulled again, and the relay's
# own is rebuilt on a fresh Python base (its packages stay at requirements.txt's versions), so
# their security fixes arrive by themselves. Compose then restarts only what changed: calls
# drop, and phones reconnect within seconds. At 02 UTC (03 or 04 in Sweden and Serbia), once a
# night; skipped while nginx is down (a certificate renewal), tried again 5 minutes later.
# A new nginx or coturn has to work, or the one before it stays (start_checked); a deploy that
# brings a new one is checked the same way.
IMAGE_UPDATE_HOUR="${IMAGE_UPDATE_HOUR:-02}"
IMAGE_UPDATE_STAMP="${IMAGE_UPDATE_STAMP:-/var/lib/sotto/images-updated}"
COTURN_HEALTHY_SECONDS="${COTURN_HEALTHY_SECONDS:-150}"
# Where TURN_SECRET is, for the check that coturn relays (from the repository's root).
TURN_ENV_FILE="${TURN_ENV_FILE:-server/.env}"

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

# Whether coturn relays: two allocations through it, with credentials made from TURN_SECRET as
# the relay makes them for phones, send each other packets and lose none (as two relayed phones
# do, through the machine's own address). Its health check only asks for a STUN answer.
coturn_relays() {
    local secret
    secret=$(sed -n 's/^TURN_SECRET=//p' "$TURN_ENV_FILE" 2>/dev/null | tail -1)
    [ -n "$secret" ] || return 0  # nothing to make credentials with: the health check alone
    $COMPOSE exec -T -e TURN_CHECK_SECRET="$secret" coturn sh -c \
        'turnutils_uclient -W "$TURN_CHECK_SECRET" -u "$(( $(date +%s) + 600 )):deploy-check" -y -n 3 -l 100 127.0.0.1 2>&1' \
        | grep -q "Total lost packets 0 ("
}

# A new coturn can't be tried beside the running one (both want port 3478), so it is tried in
# its place. coturn 4.19 already refused an option 4.6 took; should a later 4.x refuse one of
# turnserver.conf's and stop, or not relay, calls through the relay would fail until someone
# noticed. Unless it is healthy and relays in time, the image before it is put back under the
# name compose uses, and runs again; the next night tries the new one again.
keep_coturn_working() {
    local before="$1" container waited=0
    [ -n "$before" ] || return 0
    container=$($COMPOSE ps -aq coturn 2>/dev/null) || true
    [ "$(docker inspect -f '{{.Image}}' "$container" 2>/dev/null)" != "$before" ] || return 0
    while [ "$waited" -lt "$COTURN_HEALTHY_SECONDS" ]; do
        if [ "$(docker inspect -f '{{.State.Health.Status}}' "$container" 2>/dev/null)" = healthy ] \
            && coturn_relays; then
            echo "$(date): the new coturn answers and relays"
            return 0
        fi
        sleep 5
        waited=$((waited + 5))
    done
    echo "$(date): the new coturn doesn't work after $COTURN_HEALTHY_SECONDS s; back to the one before"
    docker tag "$before" "$(compose_image coturn)" && $COMPOSE up -d --no-deps coturn \
        || echo "$(date): could not bring the coturn before back"
}

# Starts whatever changed, given the images nginx and coturn ran before (running_image). A new
# nginx must pass `nginx -t` with nginx.conf first (compose run pulls it if it's new): if it
# fails, the running image is put back under the name compose uses, so neither this start nor a
# later deploy runs the failing one. Then a new coturn has to work (keep_coturn_working).
start_checked() {
    local nginx_before="$1" coturn_before="$2"
    if ! $COMPOSE run --rm --no-deps -T nginx nginx -t >/dev/null 2>&1; then
        if [ -n "$nginx_before" ]; then
            echo "$(date): the new nginx fails nginx -t; keeping the running nginx"
            docker tag "$nginx_before" "$(compose_image nginx)" \
                || echo "$(date): could not keep the running nginx's image"
        else
            echo "$(date): nginx fails nginx -t, and none ran before"
        fi
    fi
    $COMPOSE up -d || echo "$(date): starting what changed failed"
    keep_coturn_working "$coturn_before"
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
    $COMPOSE pull --quiet db coturn nginx || echo "$(date): could not pull every image"
    $COMPOSE build --pull --quiet server || echo "$(date): could not rebuild the relay"
    start_checked "$nginx_before" "$coturn_before"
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

LAST_DEPLOY_FILE="/tmp/chatcontroll-last-deploy"
git fetch origin develop --quiet
LOCAL=$(cat "$LAST_DEPLOY_FILE" 2>/dev/null || echo "none")
REMOTE=$(git rev-parse origin/develop)

# Always ensure working tree matches origin/develop
git reset --hard origin/develop --quiet

# Every run, also when nothing new arrived: the first run after this script changed, a
# deploy that failed halfway, or a hand-made change all get the repo's nginx.conf applied.
apply_nginx_conf
apply_mss_clamp || echo "$(date): could not set the MSS clamp"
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
    start_checked "$nginx_before" "$coturn_before"
    tidy_docker
    echo "$(date): Deploy complete"
else
    echo "$(date): New commits ($LOCAL -> $REMOTE) but server/ unchanged, skipping deploy"
fi

echo "$REMOTE" > "$LAST_DEPLOY_FILE"
