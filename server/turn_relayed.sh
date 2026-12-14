#!/bin/sh
# Reads turnutils_uclient's output on stdin and succeeds when the two test allocations relayed
# to each other: its summary says no packet was lost, or, when the client was stopped before it
# printed one (its 20 s time limit; seen in CI on 2026-12-14 with 12 of 12 packets back), its
# last progress line shows every packet it sent came back. Used by the relay's CI check and by
# deploy.sh (coturn_relays).
out=$(cat)
printf '%s\n' "$out" | grep -q "Total lost packets 0 (" && exit 0
printf '%s\n' "$out" | grep -oE 'tot_send_msgs=[0-9]+, tot_recv_msgs=[0-9]+' | tail -n 1 \
    | awk -F'[=,]' '{ sent = $2 + 0; received = $4 + 0 } END { exit !(sent > 0 && sent == received) }'
