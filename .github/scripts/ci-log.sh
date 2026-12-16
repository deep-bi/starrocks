#!/usr/bin/env bash
# Runs a CI step's command with its whole output in a log file and shows a short view of that file.
#
#     ci-log.sh <log file> <command> [<argument>...]
#
# The command writes to the log file only, so nothing that shows its output can hold it up or change
# its result. ci-log-view, inside the build container $CI_CONTAINER, reads the file as it grows and
# prints progress, errors, the BE test runner's lines and, after a failed test process, its last lines.
# The whole output is shown instead when CI_FULL_LOGS is 1, when RUNNER_DEBUG is 1 (for example on a
# re-run with debug logging) or when the viewer cannot run; and from the point where the viewer stops or
# has read nothing for CI_LOG_STALL_SECONDS (120). When the command fails after a start with the view,
# the last CI_LOG_TAIL (4000) lines of the log follow. CI_LOG_QUIET_SECONDS (300) is passed to the
# viewer as --quiet-after.
#
# <log file>.status says "running" until the command ends, then holds its exit code, which is also
# this script's exit code. A step that was cut off leaves "running" behind.
set -uo pipefail

if (( $# < 2 )); then
  echo 'usage: ci-log.sh <log file> <command> [<argument>...]' >&2
  exit 2
fi
log=$1
shift
name=${log##*/}
tail_lines=${CI_LOG_TAIL:-4000}
stall_limit=${CI_LOG_STALL_SECONDS:-120}
viewer=(docker exec -i "${CI_CONTAINER:-}" /usr/local/bin/ci-log-view --name "$name" --tail "$tail_lines"
        --quiet-after "${CI_LOG_QUIET_SECONDS:-300}")

mode=view
if [[ "${CI_FULL_LOGS:-0}" == 1 || "${RUNNER_DEBUG:-0}" == 1 ]]; then
  mode=full
elif ! docker exec "${CI_CONTAINER:-}" /usr/local/bin/ci-log-view --check < /dev/null > /dev/null 2>&1; then
  echo "ci-log: the log viewer does not run in the build container, so the whole output of $name follows"
  mode=full
fi
first_mode=$mode

: > "$log"
log_path=$(readlink -f "$log")
echo running > "$log.status"
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/ci-log.XXXXXXXX")
cmd=
tail_pid=
view_pid=

# Shows the log from byte $1 on, through the viewer in view mode.
follow() {
  if [[ $mode == view ]]; then
    mkfifo "$work/view-$1"
    "${viewer[@]}" < "$work/view-$1" &
    view_pid=$!
    tail -c "+$1" -F --pid="$cmd" "$log" 2> /dev/null > "$work/view-$1" &
    tail_pid=$!
  else
    view_pid=
    tail -c "+$1" -F --pid="$cmd" "$log" 2> /dev/null &
    tail_pid=$!
  fi
}

# How far tail has read the log, in bytes, or nothing.
read_offset() {
  local fd
  for fd in /proc/"$tail_pid"/fd/*; do
    if [[ "$(readlink "$fd" 2> /dev/null)" == "$log_path" ]]; then
      sed -n 's/^pos:[[:space:]]*//p' "/proc/$tail_pid/fdinfo/${fd##*/}" 2> /dev/null
      return
    fi
  done
}

stop_view() {
  kill -9 "$tail_pid" ${view_pid:+"$view_pid"} 2> /dev/null
  wait "$tail_pid" ${view_pid:+"$view_pid"} 2> /dev/null
}

# Shows the rest of the log without the viewer, from where tail had read to at the last check.
to_full() {
  local from=$(( ${last_offset:-0} + 1 ))
  stop_view
  printf 'ci-log: %s, so the rest of %s follows from byte %d as it comes\n' "$1" "$name" "$from"
  mode=full
  follow "$from"
}

on_signal() {
  # A cancelled or timed-out step: the status stays "running", for the job's last steps.
  trap - INT TERM
  kill "$cmd" 2> /dev/null
  stop_view
  rm -rf "$work"
  exit 143
}

"$@" <&0 > "$log" 2>&1 &
cmd=$!
trap on_signal INT TERM
follow 1

last_offset=
silent=0
while kill -0 "$cmd" 2> /dev/null; do
  sleep 5 &
  wait $! 2> /dev/null
  [[ $mode == view ]] || continue
  if ! kill -0 "$view_pid" 2> /dev/null; then
    # The viewer ends by itself only after the command, so look at the command after the viewer.
    kill -0 "$cmd" 2> /dev/null || break
    to_full 'the log viewer stopped'
    continue
  fi
  offset=$(read_offset)
  size=$(stat -c %s "$log" 2> /dev/null || echo 0)
  if [[ -n $offset && $offset == "$last_offset" ]] && (( offset < size )); then
    silent=$((silent + 5))
    if (( silent >= stall_limit )); then
      to_full "the log viewer has read nothing for $silent seconds"
      silent=0
    fi
  else
    silent=0
  fi
  last_offset=$offset
done
wait "$cmd"
status=$?
echo "$status" > "$log.status"

# tail stops once the command has ended and it has read the rest; the viewer then prints its last lines.
for _ in {1..60}; do
  if ! kill -0 "$tail_pid" 2> /dev/null && { [[ -z $view_pid ]] || ! kill -0 "$view_pid" 2> /dev/null; }; then
    break
  fi
  sleep 1
done
if kill -0 "$tail_pid" 2> /dev/null || { [[ -n $view_pid ]] && kill -0 "$view_pid" 2> /dev/null; }; then
  echo "ci-log: the view of $name did not finish within a minute after the command; stopping it"
fi
stop_view
trap - INT TERM
rm -rf "$work"

if (( status != 0 )) && [[ $first_mode == view ]]; then
  printf '\n%s: the command ended with exit code %d; the last %d lines of its output follow.\n' \
    "$name" "$status" "$tail_lines"
  tail -n "$tail_lines" "$log"
fi
exit "$status"
