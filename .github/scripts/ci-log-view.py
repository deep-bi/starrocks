#!/usr/bin/env python3
"""Print a short view of a CI step's output while the step runs.

ci-log.sh writes a command's whole output to a log file and feeds the file, as it grows, to this
script, which runs inside the build container:

    tail -c +1 -F --pid=<command> <log> | ci-log-view --name <log file name>

It prints, with colour codes removed:
  - the BE test runner's lines ("[be-ut-runner] ..."),
  - after each test process that the runner reports as failed, crashed or hung: the last --tail lines
    of that process, folded into a group,
  - outside the runner's test processes: the section lines of build.sh and run-be-ut.sh, make's
    percentage when it reaches a new high, Maven's module and result lines, error lines and gtest result
    lines, at most --max-per-minute of them a minute, then a count of the rest,
  - a line after --quiet-after seconds in which it printed nothing.
It reads its input to the end and exits 0. After an internal error it prints every further line.

    ci-log-view --check             exits 0: Python and this script run here
    ci-log-view --replay < job.log  replays a job log downloaded from GitHub, timed by its timestamps
"""

import argparse
import calendar
import collections
import os
import re
import select
import sys
import time

ANSI_RE = re.compile(rb"\x1b\[[0-9;?]*[A-Za-z]")
STAMP_RE = re.compile(rb"^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.\d+)?Z ")
RUNNER = b"[be-ut-runner] "
PROCESS_START_RE = re.compile(rb"^\[be-ut-runner\] process \d+: ")
PROCESS_END_RE = re.compile(rb"^\[be-ut-runner\] process (\d+) ended after \S+: (.*)$")
CLEAN_END = b"all its tests ran, exit code 0"
PERCENT_RE = re.compile(rb"^\[ *(\d{1,3})%\] ")
SECTION_RE = re.compile(rb"^(?:Build [A-Z]|Successfully build |Run test: |\s*Starting to Run BE Unit Tests"
                        rb"|\[INFO\] (?:gtest_filter: |Split ))")
# rebuild-thirdparty.sh colours its own [INFO], [WARN] and [ERROR] tags.
NOTE_RE = re.compile(rb"^\x1b\[[0-9;]*m\[(?:INFO|WARN|ERROR)\]\x1b\[0m ")
MAVEN_RE = re.compile(rb"^\[INFO\] (?:Building .+ \[\d+/\d+\]$|BUILD (?:SUCCESS|FAILURE))")
# Compiler, Maven, make, CMake, Docker and gtest errors; sanitizer reports, crashes, CHECK failures and glog
# error and fatal lines, for output outside the runner's test processes.
ERROR_RE = re.compile(rb": (?:fatal )?error: |^\[ERROR\] |^make(?:\[\d+\])?: \*\*\* |^CMake Error|^FAILED: "
                      rb"|^ERROR: |^Error response from daemon|^\[  FAILED  \] |ERROR: (?:Address|Leak)Sanitizer"
                      rb"|^\*\*\* (?:SIG|Aborted at)|Check failed|: Failure$|^[EF]\d{4}(?:\d{4})? \d\d:\d\d:\d\d")
GTEST_RE = re.compile(rb"^\[==========\] \d+ tests? from \d+ test (?:suites?|cases?) ran\.|^\[  PASSED  \] \d+ tests?\.")


def fmt_duration(seconds):
    seconds = int(max(0, seconds))
    hours, rest = divmod(seconds, 3600)
    minutes, secs = divmod(rest, 60)
    if hours:
        return "%dh%02dm" % (hours, minutes)
    if minutes:
        return "%dm%02ds" % (minutes, secs)
    return "%ds" % secs


def text_of(raw, limit):
    """A printable line: colour codes and NUL bytes removed, cut to limit characters."""
    text = ANSI_RE.sub(b"", raw).replace(b"\x00", b"").rstrip(b"\r").decode("utf-8", "replace")
    if len(text) > limit:
        text = "%s ... (%d more characters)" % (text[:limit], len(text) - limit)
    return text


class View:
    """Decides, line by line, what the job log shows."""

    def __init__(self, opts, clock, out):
        self.opts = opts
        self.clock = clock
        self.out = out
        self.started = clock()
        self.last_print = self.started
        self.lines = 0
        self.last = b""
        self.ring = collections.deque(maxlen=max(1, opts.tail))
        self.in_process = False
        self.process_lines = 0
        self.test_lines_shown = 0
        self.high = -1
        self.window = self.started
        self.window_lines = 0
        self.held_back = 0
        self.raw = False

    def where(self):
        return "%s in the report artifact" % self.opts.name if self.opts.name else "the log file"

    def emit(self, text):
        self.out.write(text.encode("utf-8", "replace") + b"\n")
        self.out.flush()
        self.last_print = self.clock()

    def fail(self, error):
        """Shows every further line: the view must go on after its own error."""
        self.raw = True
        self.emit("[ci-log-view] internal error (%s: %s); every further line follows"
                  % (type(error).__name__, error))

    def feed(self, raw):
        self.lines += 1
        if not self.raw:
            try:
                self.handle(raw)
                return
            except Exception as error:
                self.fail(error)
        self.emit(text_of(raw, self.opts.width))

    def handle(self, raw):
        line = ANSI_RE.sub(b"", raw).rstrip(b"\r")
        self.last = line
        # The ring keeps the shown text, which is cut to --width characters, so its size stays bounded.
        text = text_of(line, self.opts.width)
        if line.startswith(RUNNER):
            match = PROCESS_END_RE.match(line)
            if match:
                self.emit(text)
                if match.group(2) != CLEAN_END:
                    self.show_process(match.group(1).decode(), text_of(match.group(2), 200))
                self.in_process = False
            elif PROCESS_START_RE.match(line):
                self.in_process = True
                self.process_lines = 0
                self.emit(text)
            else:
                self.process_lines += self.in_process
                self.emit(text)
            self.ring.append(text)
            return
        self.ring.append(text)
        if line.startswith(b"Run test: "):
            self.in_process = False
        if self.in_process:
            # Test output: shown only after the process fails.
            self.process_lines += 1
            return
        if self.wanted(raw, line):
            self.limited(text)

    def wanted(self, raw, line):
        match = PERCENT_RE.match(line)
        if match:
            value = int(match.group(1))
            if value < self.high - 20:
                self.high = -1  # the next make run starts again from 0%
            if value > self.high:
                self.high = value
                return True
            return False
        if SECTION_RE.match(line):
            if line.startswith(b"Build "):
                self.high = -1
            return True
        return bool(NOTE_RE.match(raw) or MAVEN_RE.match(line) or ERROR_RE.search(line) or GTEST_RE.match(line))

    def show_process(self, number, reason):
        count = min(self.process_lines, len(self.ring))
        if count == 0:
            return
        if self.test_lines_shown + count > self.opts.max_test_lines:
            self.emit("[ci-log-view] the output of test process %s is not shown: the view has shown %d lines of "
                      "test output, its limit; %s has all of it" % (number, self.test_lines_shown, self.where()))
            return
        self.test_lines_shown += count
        token = "ci-log-view-" + os.urandom(8).hex()
        lines = list(self.ring)[-count:]
        self.emit("::group::Last %d lines of test process %s (%s)" % (count, number, reason))
        # Test output must not run workflow commands, and an ::endgroup:: in it must not end the group.
        self.emit("::stop-commands::" + token)
        for text in lines:
            self.emit(text)
        self.emit("::%s::" % token)
        self.emit("::endgroup::")

    def limited(self, text):
        self.roll()
        if self.window_lines >= self.opts.max_per_minute:
            self.held_back += 1
            return
        self.window_lines += 1
        self.emit(text)

    def roll(self):
        now = self.clock()
        if now - self.window >= 60:
            if self.held_back:
                self.emit("[ci-log-view] %d more matching lines of the last minute are not shown; %s has them"
                          % (self.held_back, self.where()))
            self.window = now
            self.window_lines = 0
            self.held_back = 0

    def idle(self):
        if self.raw:
            return
        try:
            self.roll()
            now = self.clock()
            if now - self.last_print >= self.opts.quiet_after:
                self.emit("[ci-log-view] still running after %s, %d lines so far; the last: %s" % (
                    fmt_duration(now - self.started), self.lines, text_of(self.last, 300) if self.lines else "none"))
        except Exception as error:
            self.fail(error)

    def finish(self):
        if self.held_back:
            self.emit("[ci-log-view] %d more matching lines are not shown; %s has them" % (self.held_back, self.where()))
        self.emit("[ci-log-view] %d lines in %s; %s has all of them" % (
            self.lines, fmt_duration(self.clock() - self.started), self.where()))


class ReplayClock:
    """The time of the replayed line."""

    def __init__(self):
        self.now = 0.0

    def __call__(self):
        return self.now


def live(opts, out):
    view = View(opts, time.monotonic, out)
    fd = sys.stdin.fileno()
    pending = b""
    while True:
        ready, _, _ = select.select([fd], [], [], 1.0)
        if ready:
            chunk = os.read(fd, 1 << 16)
            if not chunk:
                break
            pending += chunk
            if b"\n" in pending:
                *complete, pending = pending.split(b"\n")
                for raw in complete:
                    view.feed(raw)
            if len(pending) > 1 << 20:
                view.feed(pending)
                pending = b""
        view.idle()
    if pending:
        view.feed(pending)
    view.finish()


def replay(opts, out):
    clock = ReplayClock()
    view = None
    for raw in sys.stdin.buffer:
        raw = raw.rstrip(b"\n")
        match = STAMP_RE.match(raw)
        if match:
            clock.now = float(calendar.timegm(time.strptime(match.group(1).decode(), "%Y-%m-%dT%H:%M:%S")))
            raw = raw[match.end():]
        if view is None:
            view = View(opts, clock, out)
        view.idle()
        view.feed(raw)
    if view is not None:
        view.finish()


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0], allow_abbrev=False)
    parser.add_argument("--name", default="", help="the log file's name, for the view's messages")
    parser.add_argument("--tail", type=int, default=4000, help="lines shown after a failed test process")
    parser.add_argument("--max-test-lines", type=int, default=100000, help="test output lines shown in all")
    parser.add_argument("--max-per-minute", type=int, default=100, help="matching lines shown a minute")
    parser.add_argument("--quiet-after", type=int, default=300, help="seconds without output before a line")
    parser.add_argument("--width", type=int, default=2000, help="characters shown of a line")
    parser.add_argument("--check", action="store_true", help="exit 0 at once")
    parser.add_argument("--replay", action="store_true", help="read a GitHub job log with timestamps")
    opts = parser.parse_args(argv)
    if opts.check:
        return 0
    out = sys.stdout.buffer
    try:
        if opts.replay:
            replay(opts, out)
        else:
            live(opts, out)
    except BrokenPipeError:
        # Nothing reads the view any more; ci-log.sh then shows the log itself.
        os._exit(0)
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
