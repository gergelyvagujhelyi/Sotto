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
# A new nginx must pass `nginx -t` with nginx.conf first, or the running one stays. A new coturn
# must pass its health check within COTURN_HEALTHY_SECONDS, or the one before it comes back.
IMAGE_UPDATE_HOUR="${IMAGE_UPDATE_HOUR:-02}"
IMAGE_UPDATE_STAMP="${IMAGE_UPDATE_STAMP:-/var/lib/sotto/images-updated}"
COTURN_HEALTHY_SECONDS="${COTURN_HEALTHY_SECONDS:-150}"

# The image a running service's container was started from, and the name it was pulled by.
running_image() {
    local container
    container=$($COMPOSE ps -q "$1")
    [ -n "$container" ] || return 0
    docker inspect -f '{{.Image}} {{.Config.Image}}' "$container"
}

# A new coturn can't be tried beside the running one (both want port 3478), so it is tried in
# its place. coturn 4.19 already refused an option 4.6 took; should a later 4.x refuse one of
# turnserver.conf's and stop, or never answer STUN, calls through the relay would fail until
# someone noticed. Unless it is healthy in time, the name goes back on the image before it, and
# that one runs again; the next night tries the new one again.
keep_coturn_healthy() {
    local before="$1" name="$2" container status waited=0
    [ -n "$before" ] && [ -n "$name" ] || return 0
    container=$($COMPOSE ps -aq coturn)
    [ "$(docker inspect -f '{{.Image}}' "$container" 2>/dev/null)" != "$before" ] || return 0
    while [ "$waited" -lt "$COTURN_HEALTHY_SECONDS" ]; do
        status=$(docker inspect -f '{{.State.Health.Status}}' "$container" 2>/dev/null)
        if [ "$status" = healthy ]; then
            echo "$(date): the new coturn is healthy"
            return 0
        fi
        sleep 5
        waited=$((waited + 5))
    done
    echo "$(date): the new coturn isn't healthy after $COTURN_HEALTHY_SECONDS s; back to the one before"
    docker tag "$before" "$name" && $COMPOSE up -d --no-deps coturn \
        || echo "$(date): could not bring the coturn before back"
}

update_images() {
    local today
    today=$(date -u +%F)
    [ "$(date -u +%H)" = "$IMAGE_UPDATE_HOUR" ] || return 0
    [ "$(cat "$IMAGE_UPDATE_STAMP" 2>/dev/null)" != "$today" ] || return 0
    [ -n "$($COMPOSE ps --status running -q nginx 2>/dev/null)" ] || return 0
    mkdir -p "$(dirname "$IMAGE_UPDATE_STAMP")"
    # Before the work: a failure is logged and waits for the next night, not retried all hour.
    echo "$today" > "$IMAGE_UPDATE_STAMP"
    echo "$(date): updating images"
    # The images nginx and coturn run now, and their names, to go back to should a new one fail.
    local nginx_image nginx_name coturn_image coturn_name
    read -r nginx_image nginx_name <<< "$(running_image nginx)"
    read -r coturn_image coturn_name <<< "$(running_image coturn)"
    $COMPOSE pull --quiet db coturn nginx || echo "$(date): could not pull every image"
    $COMPOSE build --pull --quiet server || echo "$(date): could not rebuild the relay"
    if ! $COMPOSE run --rm --no-deps -T nginx nginx -t >/dev/null 2>&1; then
        # The name back on the running image: otherwise the next deploy would start the new
        # one, and nginx would be down. The next night tries the new one again.
        echo "$(date): the new nginx fails nginx -t; keeping the running nginx"
        docker tag "$nginx_image" "$nginx_name" || echo "$(date): could not keep the running nginx's image"
    fi
    $COMPOSE up -d || echo "$(date): restarting with the new images failed"
    keep_coturn_healthy "$coturn_image" "$coturn_name"
    docker image prune -f >/dev/null || true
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
    mkdir -p "$(dirname "$file")"
    printf '%s\n' "$content" > "$file"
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
    # whose image and settings didn't change keep running.
    $COMPOSE up -d --build
    docker image prune -f
    echo "$(date): Deploy complete"
else
    echo "$(date): New commits ($LOCAL -> $REMOTE) but server/ unchanged, skipping deploy"
fi

echo "$REMOTE" > "$LAST_DEPLOY_FILE"
