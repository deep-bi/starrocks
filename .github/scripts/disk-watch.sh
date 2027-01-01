#!/usr/bin/env bash
# Logs the free disk space while the BE tests build and run, and ends them before the disk is full. A full disk
# kills the GitHub runner itself, and the job's log and report go with it.
#
#     disk-watch.sh <log file> <container> [<MB to keep free>]
#
# Checks every 10 seconds and logs once a minute. Below the limit (6000 MB) it stops make and the linker or the test
# runner in the container, so the step fails and the steps after it still collect the results and the report.
set -uo pipefail

log=$1
container=$2
keep=${3:-6000}

for (( n = 0; ; n++ )); do
  free=$(df --output=avail -BM "${log%/*}" | tr -dc '0-9')
  if (( n % 6 == 0 || free < keep )); then
    printf '%s %s MB free\n' "$(date -u +%H:%M:%S)" "$free" >> "$log"
  fi
  if (( free < keep )); then
    echo "::error::Only $free MB of disk left, so the BE test build or run was stopped. Sizes: disk.log in the report."
    docker exec "$container" pkill -TERM -x 'make|ld\.lld'
    docker exec "$container" pkill -TERM -f /usr/local/bin/be-ut-runner
    exit 0
  fi
  sleep 10
done
