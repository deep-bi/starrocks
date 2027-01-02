#!/usr/bin/env python3
"""Run a BE gtest binary for run-be-ut.sh and restart it after a failure.

When GTEST_PARALLEL names an executable, run-be-ut.sh calls
    $GTEST_PARALLEL <binary> --gtest_filter=<filter> --serialize_test_cases $GTEST_PARALLEL_OPTIONS
once its test environment is set up. This runner lists the tests that match the filter and runs
them in one process. A failed assertion, a crash or a hang (no output for --idle-timeout seconds)
ends that process. The next process starts with the test that ended it and goes on with the tests
that have not run yet. A test that fails again there, as the first test of a fresh process, is a
persistent failure, and the process after that starts with the next test.

Before it kills a hung process, the runner writes the process's threads and their stacks to
<results-dir>/<binary>-process<n>.stacks.txt. The stacks need eu-stack (elfutils) or gdb, and the
right to attach to the process (CAP_SYS_PTRACE in a container). Without them the file only lists the
threads.

Results go to <results-dir>/<binary>.json after every process and every 15 seconds, and a progress line
("<binary>: <done> of <tests> tests done ...") goes to the output every --progress-every seconds. The
runner exits 0 once the results are written, so run-be-ut.sh goes on to its next test binary.

    be-ut-runner --report <results-dir> [--expect starrocks_test,starrocks_dw_test]

prints the summary and exits 1 when a test failed persistently or did not run, a process failed
outside a test, a binary has no complete results, or an expected binary has none.
"""

import argparse
import collections
import datetime
import fnmatch
import glob
import json
import os
import re
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import time

RUN_RE = re.compile(rb"\[ RUN      \] ([^\s,]+)")
RESULT_RES = (
    ("ok", re.compile(rb"\[       OK \] ([^\s,]+)")),
    ("failed", re.compile(rb"\[  FAILED  \] ([^\s,]+)")),
    ("skipped", re.compile(rb"\[  SKIPPED \] ([^\s,]+)")),
)
SUITE_RE = re.compile(rb"^\[----------\] \d+ tests? from ([^\s,]+)( \(\d+ ms total\))?")
START_RE = re.compile(rb"^\[==========\] Running \d+ tests? from ")
END_RE = re.compile(rb"^\[==========\] \d+ tests? from \d+ test (?:suites?|cases?) ran\.")
FILTER_NOTE = b"Note: Google Test filter = "
NOTE_RE = re.compile(rb"ERROR: (?:Address|Leak)Sanitizer|^F\d{4}(?:\d{4})? \d\d:\d\d:\d\d|Check failed|"
                     rb": Failure$|\*\*\* SIG|\*\*\* Aborted at")
FATAL_RE = re.compile(r"^F\d{4}(?:\d{4})? \d\d:\d\d:\d\d")
DISABLED_PATTERNS = ("DISABLED_*", "*/DISABLED_*")
LEGEND = (
    "OK_AFTER_RESTART = the test failed, crashed or hung in a process with other tests, then passed as the "
    "first test of a fresh process.",
    "FAILED (persistent) = the test failed again as the first test of a fresh process; the next process "
    "started after it.",
    "SKIPPED = the test called GTEST_SKIP. DISABLED = gtest lists DISABLED_ tests but does not run them.",
    "NOT RUN = the runner stopped before the test ran. PROCESS FAILURES = a process failed outside a test, "
    "for example at exit after its last test.",
)


class Interrupted(Exception):
    pass


class ListError(Exception):
    pass


def on_signal(signum, frame):
    raise Interrupted(signum)


def now_iso():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def fmt_duration(seconds):
    seconds = int(round(seconds or 0))
    hours, rest = divmod(seconds, 3600)
    minutes, secs = divmod(rest, 60)
    if hours:
        return "%dh%02dm%02ds" % (hours, minutes, secs)
    if minutes:
        return "%dm%02ds" % (minutes, secs)
    return "%ds" % secs


def log(message):
    sys.stdout.buffer.write(("[be-ut-runner] %s\n" % message).encode("utf-8", "replace"))
    sys.stdout.buffer.flush()


def short(text, limit=400):
    text = " ".join(str(text).split())
    return text if len(text) <= limit else text[:limit - 3] + "..."


def decode(lines):
    return [line.decode("utf-8", "replace").rstrip() for line in lines]


def last_lines(lines, count=3):
    text = [line.strip() for line in decode(lines) if line.strip()]
    return " | ".join(text[-count:]) or "no output"


def describe(lines):
    """The first sanitizer, fatal-log, assertion or signal line of some output, or None."""
    text = decode(lines)
    for line in text:
        if "ERROR: AddressSanitizer" in line:
            return "ASAN: " + line.strip()
        if "ERROR: LeakSanitizer" in line:
            return "LSAN: " + line.strip()
    for line in text:
        if "Check failed" in line:
            return "CHECK failure: " + line.strip()
        if FATAL_RE.match(line):
            return "fatal log: " + line.strip()
    for index, line in enumerate(text):
        if line.endswith(": Failure"):
            parts = [part.strip() for part in text[index:index + 3] if part.strip()]
            return "assertion failed: " + " | ".join(parts)
    for marker in ("*** SIG", "*** Aborted at"):
        for line in text:
            if marker in line:
                return line.strip()
    return None


def exit_text(code):
    if code is None:
        return "no exit status"
    if code < 0:
        try:
            return "killed by " + signal.Signals(-code).name
        except ValueError:
            return "killed by signal %d" % -code
    return "exit code %d" % code


def kill_group(pid):
    try:
        os.killpg(pid, signal.SIGKILL)
    except OSError:
        pass


def dump_stacks(pid, path, timeout):
    """Writes the threads of a hung process and their stacks to a file."""
    # Leave out LD_LIBRARY_PATH and the like, which run-be-ut.sh sets for the test programs.
    env = {name: os.environ[name] for name in ("PATH", "HOME") if name in os.environ}
    tools = (
        # Function names only, quick and with little memory. So there are stacks even if gdb, which reads over
        # 1 GB of debug information for the source lines, runs out of time or memory.
        ["eu-stack", "-n", "100", "-p", str(pid)],
        ["gdb", "--batch", "-nx", "-iex", "set debuginfod enabled off", "-iex", "set auto-load python-scripts off",
         "-ex", "set width 0", "-ex", "thread apply all -s bt 100", "-p", str(pid)],
    )
    log("the process hangs, writing its threads and stacks to " + os.path.basename(path))
    try:
        with open(path, "wb", buffering=0) as out:
            out.write(b"== threads: id, state, name ==\n")
            for tid in sorted(os.listdir("/proc/%d/task" % pid), key=int):
                try:
                    with open("/proc/%d/task/%s/status" % (pid, tid), errors="replace") as handle:
                        status = dict(line.rstrip("\n").split(":\t", 1) for line in handle if ":\t" in line)
                except OSError:
                    continue  # the thread has ended
                out.write(("%s %s %s\n" % (tid, status.get("State"), status.get("Name"))).encode())
            for cmd in tools:
                out.write(("\n== %s ==\n" % cmd[0]).encode())
                began = time.monotonic()
                try:
                    result = exit_text(subprocess.run(cmd, stdin=subprocess.DEVNULL, stdout=out,
                                                      stderr=subprocess.STDOUT, env=env, timeout=timeout).returncode)
                except subprocess.TimeoutExpired:
                    result = "stopped after %d s" % timeout
                except OSError as error:
                    result = "not started, %s" % error
                result = "%s: %s, %s" % (cmd[0], result, fmt_duration(time.monotonic() - began))
                out.write((result + "\n").encode())
                log(result)
    except OSError as error:
        log("could not write the stacks: %s" % error)


def is_disabled(suite, test):
    return any(fnmatch.fnmatchcase(part, pattern) for part in (suite, test) for pattern in DISABLED_PATTERNS)


def parse_list(text):
    """(suite, test) pairs from --gtest_list_tests output; other lines are ignored."""
    tests = []
    suite = None
    for line in text.splitlines():
        if not line.strip():
            continue
        if line.startswith("  "):
            name = line.split("#", 1)[0].strip()
            if suite and name and " " not in name:
                tests.append((suite, name))
            continue
        head = line.split("#", 1)[0].strip()
        suite = head[:-1] if len(head) > 1 and head.endswith(".") and " " not in head else None
    return tests


class ProcessRun:
    """One test process: echoes its output and follows the gtest progress lines."""

    def __init__(self, cmd, names, opts, stacks, on_result, on_tick):
        self.cmd = cmd
        self.expected = names
        self.opts = opts
        self.stacks = stacks
        self.on_result = on_result
        self.on_tick = on_tick
        self.proc = None
        self.start_error = None
        self.rc = None
        self.started = False
        self.ended = False
        self.suite = None
        self.suite_ran = False
        self.current = None
        self.current_since = None
        self.current_lines = collections.deque(maxlen=300)
        self.current_notes = []
        self.follow = 0
        self.last_done = None
        self.done = {}
        self.progress = 0
        self.failed = None
        self.tail = collections.deque(maxlen=200)
        self.kill_kind = None
        self.kill_reason = None
        self.killed_at = None

    def kill(self, kind, reason):
        if self.kill_kind is None:
            self.kill_kind = kind
            self.kill_reason = reason
            self.killed_at = time.monotonic()
            kill_group(self.proc.pid)

    def kill_hung(self, reason):
        dump_stacks(self.proc.pid, self.stacks, self.opts.stack_timeout)
        self.kill("hang", reason)

    def current_ms(self):
        return int((time.monotonic() - self.current_since) * 1000) if self.current_since is not None else 0

    def test_output(self):
        """The running test's notable lines first, then its last lines."""
        return self.current_notes + list(self.current_lines)

    def handle(self, line):
        self.tail.append(line)
        if self.kill_kind is not None:
            return
        if self.current is not None:
            self.current_lines.append(line)
            if self.follow and len(self.current_notes) < 60:
                self.current_notes.append(line)
                self.follow -= 1
            elif len(self.current_notes) < 60 and NOTE_RE.search(line):
                self.current_notes.append(line)
                self.follow = 2 if line.endswith(b": Failure") else 0
        if START_RE.match(line):
            self.started = True
            return
        if END_RE.match(line):
            self.ended = True
            return
        match = SUITE_RE.match(line)
        if match:
            if match.group(2):
                self.suite = None
            else:
                self.suite = match.group(1).decode("utf-8", "replace")
                self.suite_ran = False
            return
        match = RUN_RE.search(line)
        if match:
            name = match.group(1).decode("utf-8", "replace")
            if name in self.expected and name not in self.done:
                self.current = name
                self.current_since = time.monotonic()
                self.current_lines = collections.deque([line], maxlen=300)
                self.current_notes = []
                self.follow = 0
                self.suite_ran = True
            return
        if self.current is None:
            return
        for status, regex in RESULT_RES:
            match = regex.search(line)
            if match and match.group(1).decode("utf-8", "replace") == self.current:
                name = self.current
                elapsed_ms = self.current_ms()
                self.done[name] = status
                self.current = None
                self.last_done = name
                if status == "failed":
                    self.failed = (name, self.test_output(), elapsed_ms)
                    self.kill("stop", "stopped after %s failed" % name)
                else:
                    self.progress += 1
                    self.on_result(name, status, elapsed_ms)
                return

    def feed(self, lines):
        out = sys.stdout.buffer
        for line in lines:
            if line.startswith(FILTER_NOTE) and len(line) > 400:
                # The filter names every test of the process; print its size instead.
                out.write(FILTER_NOTE + b"%d test names set by be-ut-runner\n"
                          % (line[len(FILTER_NOTE):].count(b":") + 1))
            else:
                out.write(line + b"\n")
            self.handle(line)
        out.flush()

    def pump(self):
        fd = self.proc.stdout.fileno()
        pending = b""
        last_output = last_tick = time.monotonic()
        exited_at = None
        while True:
            now = time.monotonic()
            if self.kill_kind is None:
                if now - last_output > self.opts.idle_timeout:
                    where = ("while running " + self.current) if self.current else (
                        "after " + (self.last_done or "the start"))
                    self.kill_hung("no output for %d s %s, process killed" % (self.opts.idle_timeout, where))
                elif self.current is not None and now - self.current_since > self.opts.test_timeout:
                    self.kill_hung("%s still running after %d s, process killed"
                                   % (self.current, self.opts.test_timeout))
            elif now - self.killed_at > 30:
                break  # a process that left the group keeps the pipe open
            if exited_at is None and self.proc.poll() is not None:
                exited_at = now
            if exited_at is not None and now - exited_at > 30:
                break  # the binary has exited and a process it started keeps writing
            if now - last_tick >= 15:
                last_tick = now
                self.on_tick()
            ready, _, _ = select.select([fd], [], [], 1.0)
            if not ready:
                if exited_at is not None and time.monotonic() - exited_at > 5:
                    break  # the binary has exited and a process it started keeps the pipe open
                continue
            chunk = os.read(fd, 65536)
            if not chunk:
                break
            last_output = time.monotonic()
            pending += chunk
            if b"\n" in pending:
                complete, pending = pending.rsplit(b"\n", 1)
                self.feed(complete.split(b"\n"))
            elif len(pending) > (1 << 20):
                self.feed([pending])
                pending = b""
        if pending:
            self.feed([pending])

    def run(self):
        try:
            self.proc = subprocess.Popen(self.cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                         stderr=subprocess.STDOUT, start_new_session=True)
        except OSError as error:
            self.start_error = str(error)
            return
        try:
            self.pump()
        finally:
            kill_group(self.proc.pid)
        self.rc = self.proc.wait()
        self.proc.stdout.close()


class BinaryRun:
    """Runs every test of one binary, restarting after failures, and keeps the results file."""

    def __init__(self, binary, gtest_filter, opts):
        self.binary = binary
        self.filter = gtest_filter
        self.opts = opts
        self.name = os.path.basename(binary)
        self.path = os.path.join(opts.results_dir, self.name + ".json")
        self.workdir = None
        self.t0 = time.monotonic()
        self.active = None
        self.last_progress = self.t0
        self.by_name = {}
        self.setup_failures = collections.Counter()
        self.data = {
            "binary": binary,
            "filter": gtest_filter,
            "state": "listing",
            "error": None,
            "started": now_iso(),
            "updated": None,
            "finished": None,
            "elapsed_s": 0,
            "options": {"idle_timeout_s": opts.idle_timeout, "test_timeout_s": opts.test_timeout,
                        "max_processes": opts.max_processes},
            "processes": [],
            "process_failures": [],
            "tests": [],
        }

    def save(self):
        self.data["elapsed_s"] = round(time.monotonic() - self.t0, 1)
        self.data["updated"] = now_iso()
        temporary = self.path + ".tmp"
        with open(temporary, "w") as handle:
            json.dump(self.data, handle, separators=(",", ":"))
        os.replace(temporary, self.path)

    def tick(self):
        """Called every 15 seconds while a test process runs."""
        self.save()
        now = time.monotonic()
        if self.opts.progress_every > 0 and now - self.last_progress >= self.opts.progress_every:
            self.last_progress = now
            log(self.progress_line())

    def progress_line(self):
        counts = collections.Counter(test["status"] for test in self.data["tests"])
        tests = len(self.data["tests"]) - counts["disabled"]
        done = tests - counts["pending"]
        line = "%s: %d of %d tests done (%d%%) after %s, %d failed, %d passed after a restart" % (
            self.name, done, tests, 100 * done // tests if tests else 100, fmt_duration(time.monotonic() - self.t0),
            counts["failed"], counts["ok_after_restart"])
        run = self.active
        if run is not None and run.current is not None:
            line += "; process %d is running %s (%s)" % (
                len(self.data["processes"]), run.current, fmt_duration(run.current_ms() / 1000.0))
        return line

    def list_tests(self):
        cmd = [self.binary, "--gtest_list_tests", "--gtest_color=no", "--gtest_filter=" + self.filter]
        log("listing the tests of %s with --gtest_filter=%s" % (self.name, self.filter))
        try:
            proc = subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                    start_new_session=True)
        except OSError as error:
            raise ListError("could not start %s: %s" % (self.binary, error))
        try:
            out, err = proc.communicate(timeout=self.opts.idle_timeout)
        except subprocess.TimeoutExpired:
            kill_group(proc.pid)
            out, err = proc.communicate()
            raise ListError("listing the tests did not finish in %d s: %s"
                            % (self.opts.idle_timeout, last_lines(err.splitlines())))
        finally:
            kill_group(proc.pid)
        tests = parse_list(out.decode("utf-8", "replace"))
        if not tests:
            raise ListError("listing the tests ended with %s and listed none: %s"
                            % (exit_text(proc.returncode), last_lines((out + err).splitlines())))
        if proc.returncode != 0:
            log("listing ended with %s after it listed %d tests" % (exit_text(proc.returncode), len(tests)))
        return tests

    def start(self, pending):
        names = [test["name"] for test in pending]
        number = len(self.data["processes"]) + 1
        flagfile = os.path.join(self.workdir, "filter-%d" % number)
        with open(flagfile, "w") as handle:
            # A flag file, because a filter naming thousands of tests exceeds the argument size limit.
            handle.write("--gtest_filter=" + ":".join(names) + "\n")
        cmd = [self.binary, "--gtest_flagfile=" + flagfile, "--gtest_color=no"]
        rerun = bool(pending[0].get("attempts"))
        record = {"n": number, "tests": len(names), "first": names[0], "rerun": rerun, "started": now_iso()}
        self.data["processes"].append(record)
        log("process %d: %d test(s), starting with %s%s" % (
            number, len(names), names[0], " (rerun)" if rerun else ""))
        self.save()

        def on_result(name, status, elapsed_ms):
            test = self.by_name[name]
            if status == "skipped":
                test["status"] = "skipped"
            else:
                test["status"] = "ok_after_restart" if test.get("attempts") else "ok"
            test["ms"] = elapsed_ms

        stacks = os.path.join(self.opts.results_dir, "%s-process%d.stacks.txt" % (self.name, number))
        run = ProcessRun(cmd, set(names), self.opts, stacks, on_result, self.tick)
        began = time.monotonic()
        self.active = run
        try:
            run.run()
        finally:
            self.active = None
        os.remove(flagfile)
        record["elapsed_s"] = round(time.monotonic() - began, 1)
        record["exit"] = "not started: " + run.start_error if run.start_error else exit_text(run.rc)
        if run.kill_kind is not None:
            record["end"] = run.kill_reason
        elif run.ended:
            record["end"] = "all its tests ran, " + record["exit"]
        elif run.current is not None:
            record["end"] = "%s during %s" % (record["exit"], run.current)
        else:
            record["end"] = "%s, outside any test" % record["exit"]
        log("process %d ended after %s: %s" % (number, fmt_duration(record["elapsed_s"]), record["end"]))
        return run, record

    def attempt(self, test, kind, reason, record, elapsed_ms, final=False):
        attempts = test.setdefault("attempts", [])
        attempts.append({"process": record["n"], "first": record["first"] == test["name"], "kind": kind,
                         "reason": short(reason), "ms": elapsed_ms})
        if final or len(attempts) >= 2:
            test["status"] = "failed"
        log("%s: attempt %d %s: %s" % (test["name"], len(attempts), kind, short(reason, 300)))

    def process_failure(self, record, reason):
        self.data["process_failures"].append({"process": record["n"], "reason": short(reason)})
        log("process %d failed outside a test: %s" % (record["n"], short(reason, 300)))

    def not_run(self, test, reason):
        test["status"] = "not_run"
        test["reason"] = short(reason)

    def check_exit(self, run, record):
        """Records a process that failed after its last test: a tear-down crash, a leak report, a hang."""
        if run.kill_kind == "hang":
            self.process_failure(record, run.kill_reason + ", after all its tests ran")
        elif run.rc != 0:
            self.process_failure(record, "%s after all its tests ran: %s"
                                 % (exit_text(run.rc), describe(run.tail) or last_lines(run.tail)))

    def stopped_in_test(self, run):
        """(test name, kind, reason, ms) when the process stopped inside a test, else None."""
        if run.failed is not None:
            name, lines, elapsed_ms = run.failed
            return name, "failed", describe(lines) or "assertion failed: " + last_lines(lines), elapsed_ms
        if run.current is None:
            return None
        if run.kill_kind == "hang":
            return run.current, "hang", run.kill_reason, run.current_ms()
        lines = run.test_output()
        reason = describe(lines) or describe(run.tail) or "%s: %s" % (exit_text(run.rc), last_lines(lines))
        return run.current, "crash", reason, run.current_ms()

    def stopped_outside_test(self, run):
        """(kind, reason) for a process that stopped between tests."""
        if run.start_error:
            return "crash", "could not start the binary: " + run.start_error
        if run.kill_kind == "hang":
            return "hang", run.kill_reason
        return "crash", describe(run.tail) or "%s: %s" % (exit_text(run.rc), last_lines(run.tail))

    def settle(self, run, record, pending):
        """Records how a process ended; returns whether any test changed state."""
        stopped = self.stopped_in_test(run)
        if stopped is not None:
            name, kind, reason, elapsed_ms = stopped
            self.attempt(self.by_name[name], kind, reason, record, elapsed_ms)
            return True
        if run.ended:
            self.check_exit(run, record)
            left = [test for test in pending if test["status"] == "pending"]
            for test in left:
                self.not_run(test, "listed, but gtest did not run it")
            return bool(run.progress or left)
        kind, reason = self.stopped_outside_test(run)
        if not run.started:
            self.process_failure(record, "the process ended before gtest started: " + reason)
            return bool(run.progress)
        if run.suite is not None and not run.suite_ran:
            tests = [test for test in pending if test["suite"] == run.suite and test["status"] == "pending"]
            if tests:
                self.setup_failures[run.suite] += 1
                what = "the process %s in the set-up of %s, before its first test: %s" % (
                    "hung" if kind == "hang" else "ended", run.suite, reason)
                if self.setup_failures[run.suite] >= 2:
                    for test in tests:
                        self.attempt(test, kind, what, record, 0, final=True)
                else:
                    self.attempt(tests[0], kind, what, record, 0)
                return True
        where = ("after %s finished" % run.last_done) if run.last_done else "before its first test"
        self.process_failure(record, "the process ended %s, outside any test: %s" % (where, reason))
        return bool(run.progress)

    def run_all(self):
        self.save()
        try:
            listed = self.list_tests()
        except ListError as error:
            self.data["state"] = "error"
            self.data["error"] = short(str(error), 1000)
            self.data["finished"] = now_iso()
            self.save()
            log("%s: %s" % (self.name, self.data["error"]))
            return
        for suite, test in listed:
            entry = {"name": suite + "." + test, "suite": suite,
                     "status": "disabled" if is_disabled(suite, test) else "pending"}
            self.data["tests"].append(entry)
            self.by_name[entry["name"]] = entry
        self.data["state"] = "running"
        log("%s: %d tests listed, %d of them disabled" % (
            self.name, len(listed), sum(1 for test in self.data["tests"] if test["status"] == "disabled")))
        idle = 0
        while True:
            pending = [test for test in self.data["tests"] if test["status"] == "pending"]
            if not pending:
                break
            if len(self.data["processes"]) >= self.opts.max_processes:
                for test in pending:
                    self.not_run(test, "the runner reached its limit of %d processes" % self.opts.max_processes)
                break
            run, record = self.start(pending)
            if self.settle(run, record, pending):
                idle = 0
            else:
                idle += 1
                if idle >= 2:
                    for test in pending:
                        if test["status"] == "pending":
                            self.not_run(test, "two processes in a row ended without a test result; the last: "
                                         + record["end"])
                    break
            self.save()
        self.data["state"] = "done"
        self.data["finished"] = now_iso()
        self.save()
        counts = collections.Counter(test["status"] for test in self.data["tests"])
        log("%s done in %s with %d process(es): %d ok, %d ok after restart, %d failed, %d skipped, "
            "%d disabled, %d not run, %d process failure(s)" % (
                self.name, fmt_duration(self.data["elapsed_s"]), len(self.data["processes"]), counts["ok"],
                counts["ok_after_restart"], counts["failed"], counts["skipped"], counts["disabled"],
                counts["not_run"], len(self.data["process_failures"])))

    def run(self):
        os.makedirs(self.opts.results_dir, exist_ok=True)
        self.workdir = tempfile.mkdtemp(prefix="be-ut-runner.")
        try:
            self.run_all()
        finally:
            shutil.rmtree(self.workdir, ignore_errors=True)


def listing(names, limit=200):
    shown = list(names[:limit])
    if len(names) > limit:
        shown.append("... and %d more" % (len(names) - limit))
    return shown


def summarize(data):
    """Summary lines for one binary, and the reasons it fails."""
    name = os.path.basename(data.get("binary", "?"))
    tests = data.get("tests", [])
    counts = collections.Counter(test["status"] for test in tests)
    failures = data.get("process_failures", [])
    processes = data.get("processes", [])
    state = data.get("state")
    not_run = [test for test in tests if test["status"] in ("not_run", "pending")]
    lines = ["== %s ==" % name,
             "filter: %s" % data.get("filter"),
             "time: %s in %d test process(es), started %s, last update %s" % (
                 fmt_duration(data.get("elapsed_s")), len(processes), data.get("started"), data.get("updated"))]
    reasons = []
    if state == "error":
        lines.append("ERROR: %s" % data.get("error"))
        reasons.append("%s: %s" % (name, data.get("error")))
    elif state != "done":
        lines.append("INCOMPLETE: the runner did not finish (%s); the tests it had not run are NOT RUN"
                     % (data.get("error") or "state " + str(state)))
        reasons.append("%s: incomplete" % name)
    lines += [
        "tests in %s: %d" % (name, len(tests)),
        "OK (first attempt): %d" % counts["ok"],
        "OK_AFTER_RESTART: %d" % counts["ok_after_restart"],
        "FAILED (persistent): %d" % counts["failed"],
        "SKIPPED (by the test itself): %d" % counts["skipped"],
        "DISABLED (gtest does not run DISABLED_ tests): %d" % counts["disabled"],
        "NOT RUN: %d" % len(not_run),
        "PROCESS FAILURES (outside a test): %d" % len(failures),
    ]
    if counts["failed"]:
        reasons.append("%s: %d persistent failure(s)" % (name, counts["failed"]))
    if not_run and state != "error":
        reasons.append("%s: %d test(s) not run" % (name, len(not_run)))
    if failures:
        reasons.append("%s: %d process failure(s)" % (name, len(failures)))

    def with_attempts(test):
        out = [test["name"]]
        for number, attempt in enumerate(test.get("attempts", []), 1):
            out.append("  attempt %d (process %d%s): %s [%s]" % (
                number, attempt["process"], ", first test" if attempt.get("first") else "", attempt["reason"],
                attempt["kind"]))
        return out

    failed = [test for test in tests if test["status"] == "failed"]
    if failed:
        lines += ["", "== FAILED (persistent) (%d) ==" % len(failed)]
        for test in failed:
            lines += with_attempts(test)
    if failures:
        lines += ["", "== PROCESS FAILURES (%d) ==" % len(failures)]
        lines += ["process %d: %s" % (failure["process"], failure["reason"]) for failure in failures]
    if not_run:
        lines += ["", "== NOT RUN (%d) ==" % len(not_run)]
        by_reason = collections.OrderedDict()
        for test in not_run:
            by_reason.setdefault(test.get("reason", "the runner stopped before it"), []).append(test["name"])
        for reason, names in by_reason.items():
            lines.append(reason + ":")
            lines += ["  " + item for item in listing(names)]
    restarted = [test for test in tests if test["status"] == "ok_after_restart"]
    if restarted:
        lines += ["", "== OK_AFTER_RESTART (%d) ==" % len(restarted)]
        for test in restarted:
            lines += with_attempts(test)
    skipped = [test["name"] for test in tests if test["status"] == "skipped"]
    if skipped:
        lines += ["", "== SKIPPED (%d) ==" % len(skipped)] + listing(skipped)
    disabled = [test["name"] for test in tests if test["status"] == "disabled"]
    if disabled:
        lines += ["", "== DISABLED (%d) ==" % len(disabled)] + listing(disabled)
    if processes:
        lines += ["", "== PROCESSES (%d) ==" % len(processes)]
        for process in processes:
            lines.append("%3d: %d test(s) from %s%s, %s, %s" % (
                process["n"], process["tests"], process["first"], " (rerun)" if process.get("rerun") else "",
                fmt_duration(process.get("elapsed_s")), process.get("end", "still running")))
    timed = sorted((test for test in tests if test.get("ms", 0) >= 1000), key=lambda test: test["ms"],
                   reverse=True)[:10]
    if timed:
        lines += ["", "== SLOWEST TESTS =="]
        lines += ["%9.1f s  %s" % (test["ms"] / 1000.0, test["name"]) for test in timed]
    return lines, reasons


def report(results_dir, expect):
    out = []
    reasons = []
    seen = set()
    results = []
    for path in glob.glob(os.path.join(results_dir, "*.json")):
        try:
            with open(path) as handle:
                results.append(json.load(handle))
        except (OSError, ValueError) as error:
            out += ["== %s ==" % os.path.basename(path), "unreadable results file: %s" % error, ""]
            reasons.append("%s: unreadable results" % os.path.basename(path))
    for data in sorted(results, key=lambda data: data.get("started") or ""):
        seen.add(os.path.basename(data.get("binary", "?")))
        lines, failing = summarize(data)
        out += lines + [""]
        reasons += failing
    for name in expect:
        if name not in seen:
            out += ["== %s ==" % name, "no results: the runner did not run for this binary", ""]
            reasons.append("%s: no results" % name)
    if not seen and not expect:
        reasons.append("no results in " + results_dir)
    result = "RESULT: " + ("FAIL: " + "; ".join(reasons) if reasons else "PASS")
    out = [result, ""] + out + list(LEGEND)
    sys.stdout.write("\n".join(out) + "\n")
    return 1 if reasons else 0


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0], allow_abbrev=False)
    parser.add_argument("binary", nargs="?", help="the gtest binary, as run-be-ut.sh passes it")
    parser.add_argument("--gtest_filter", default="*", help="the filter, as run-be-ut.sh passes it")
    parser.add_argument("--serialize_test_cases", action="store_true", help="passed by run-be-ut.sh; no effect")
    parser.add_argument("--results-dir", default="be-ut-results")
    parser.add_argument("--idle-timeout", type=int, default=1800, help="kill a process silent this long (s)")
    parser.add_argument("--test-timeout", type=int, default=3600, help="kill a test running this long (s)")
    parser.add_argument("--stack-timeout", type=int, default=600,
                        help="stop each tool that reads the stacks of a hung process after this long (s)")
    parser.add_argument("--max-processes", type=int, default=300, help="test processes per binary, at most")
    parser.add_argument("--progress-every", type=int, default=60, help="seconds between progress lines; 0: none")
    parser.add_argument("--skip-missing", action="store_true",
                        help="do nothing when the binary does not exist; name it in --expect to still need its results")
    parser.add_argument("--report", metavar="RESULTS_DIR", help="print the summary of RESULTS_DIR and exit")
    parser.add_argument("--expect", default="", help="comma-separated binaries that must have results")
    opts = parser.parse_args(argv)
    if opts.report:
        return report(opts.report, [name for name in opts.expect.split(",") if name])
    if not opts.binary:
        parser.error("a test binary is required unless --report is given")
    if opts.skip_missing and not os.path.exists(opts.binary):
        log("%s was not built here, skipped" % os.path.basename(opts.binary))
        return 0
    opts.results_dir = os.path.abspath(opts.results_dir)
    binary_run = BinaryRun(opts.binary, opts.gtest_filter, opts)
    for signum in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(signum, on_signal)
    try:
        binary_run.run()
    except Interrupted as error:
        signum = error.args[0]
        for other in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            signal.signal(other, signal.SIG_IGN)
        binary_run.data["state"] = "interrupted"
        binary_run.data["error"] = "the runner received " + signal.Signals(signum).name
        binary_run.save()
        log("%s: stopped by %s; results so far are in %s" % (
            binary_run.name, signal.Signals(signum).name, binary_run.path))
        return 128 + signum
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
