#!/bin/sh
# turn_relayed.sh EXPECTED < uclient-output
#
# Reads turnutils_uclient's output on stdin and succeeds when the two test allocations relayed
# to each other. Its summary line decides when there is one: "Total lost packets 0 (" passes,
# any other count fails. Without a summary (the client was stopped by its 20 s limit first, as in
# CI on 2026-12-14 with 12 of 12 packets back), its last progress line must show at least
# EXPECTED packets sent and every one of them back: a coturn that relayed the first few and then
# stalled fails. With -y -n 3 the client sends 12. Used by the relay's CI check and by deploy.sh.
expected=${1:?usage: turn_relayed.sh EXPECTED < uclient-output}
out=$(cat)
summary=$(printf '%s\n' "$out" | grep -o "Total lost packets [0-9]* (" | tail -n 1)
if [ -n "$summary" ]; then
    [ "$summary" = "Total lost packets 0 (" ]
    exit
fi
printf '%s\n' "$out" | grep -oE 'tot_send_msgs=[0-9]+, tot_recv_msgs=[0-9]+' | tail -n 1 \
    | awk -F'[=,]' -v want="$expected" \
        '{ sent = $2 + 0; received = $4 + 0 } END { exit !(sent >= want && sent == received) }'
