#!/bin/sh
# Reads turnutils_uclient's output on stdin and succeeds when the two test allocations relayed
# to each other and the client finished: only its summary line counts, and it must say
# "Total lost packets 0 (". A client that relayed everything but never finished (seen in CI on
# 2026-12-14: 12 of 12 packets back, then stopped by its 20 s limit) fails here: a coturn that
# relays but no longer answers the client's closing steps would look the same, and phones'
# calls could break when their allocation is refreshed. Callers retry instead: the relay's CI
# check up to three times, deploy.sh (coturn_works) until its time limit.
summary=$(grep -o "Total lost packets [0-9]* (" | tail -n 1)
[ "$summary" = "Total lost packets 0 (" ]
