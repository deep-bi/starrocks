#!/usr/bin/env python3
"""Write a UT report to the job summary: step results, per-module counts, failed and flaky tests, Maven errors"""

import argparse
import glob
import html
import os
import re
import xml.etree.ElementTree as ET

# Lists stop at LIMIT rows and texts at WIDTH characters, which keeps the
# report well under the 1 MiB GitHub allows for one step's summary
LIMIT = 100
WIDTH = 200
ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
# javac prints File.java:[line,column], checkstyle File.java:line[:column]:, and the JaCoCo coverage
# check names the missed limits in warnings before it fails the build
MAVEN_ERROR = re.compile(r"\[ERROR\] (?:\S+\.java:(?:\[\d+|\d+(?::\d+)?: )|Failed to execute goal )"
                         r"|\[WARNING\] Rule violated for ")
LEVEL = re.compile(r"\[(?:ERROR|WARNING)\]\s*")
COUNTS = ("reports", "tests", "failures", "errors", "skipped")


def one_line(text, width=WIDTH):
    text = " ".join(str(text or "").split())
    return text if len(text) <= width else text[:width - 3] + "..."


def cell(text, width=WIDTH):
    text = html.escape(one_line(text, width).replace("\\", "\\\\"), quote=False)
    return text.replace("|", "\\|").replace("`", "\\`")


def more(count, where):
    return [f"{count - LIMIT} more in {where}.", ""] if count > LIMIT else [""]


def test_name(case):
    # Surefire reports a failed @BeforeAll as a test without a name (version 3) or named like its class (version 2)
    group, name = case.get("classname", ""), case.get("name", "")
    return group if name in ("", group) else f"{group}.{name}"


def read_report(path):
    root = ET.parse(path).getroot()
    if root.tag not in ("testsuite", "testsuites"):
        raise ValueError("Expected testsuite or testsuites")
    cases = list(root.iter("testcase"))
    if root.get("tests") is not None and int(root.get("tests")) != len(cases):
        raise ValueError("Declared test count does not match testcase entries")
    counts = dict(tests=len(cases), failures=0, errors=0, skipped=0)
    failed = []
    for case in cases:
        test = test_name(case)
        for kind in ("failure", "error"):
            problem = case.find(kind)
            if problem is not None:
                failed.append(dict(test=test, result=kind,
                                   message=problem.get("message") or problem.get("type") or problem.text))
        if (case.get("status") == "notrun" or case.get("result") in ("suppressed", "skipped")
                or case.find("skipped") is not None):
            counts["skipped"] += 1
    for kind in ("failures", "errors"):
        # Counted as check_ut_reports.py counts them: a suite can report more than its test cases show
        counters = [int(suite.get(kind, "0")) for suite in root.iter()
                    if suite.tag in ("testsuite", "testsuites")]
        if any(count < 0 for count in counters):
            raise ValueError("Negative result count")
        reported = max(counters, default=0)
        actual = sum(case.find(kind[:-1]) is not None for case in cases)
        counts[kind] = max(reported, actual)
        if reported > actual:
            failed.append(dict(test=root.get("name") or os.path.basename(path), result=f"suite {kind}",
                               message=f"{reported - actual} reported without a failing test case"))
    return counts, failed


def outcomes(path):
    """The result of each test in a report. With several results for one name, the worst counts."""
    order = ("passed", "was skipped", "failed")
    results = {}
    for case in ET.parse(path).getroot().iter("testcase"):
        if case.find("failure") is not None or case.find("error") is not None:
            result = "failed"
        elif case.find("skipped") is not None:
            result = "was skipped"
        else:
            result = "passed"
        test = test_name(case)
        results[test] = max(result, results.get(test, result), key=order.index)
    return results


def second_run(first_run):
    """The tests that failed in the first run, with their result in the second one as "again".

    first_run keeps the reports of the classes that failed, under their old paths. The second run wrote new ones there.
    """
    results = []
    for path in sorted(glob.glob(f"{first_run}/**/TEST-*.xml", recursive=True)):
        _, failed = read_report(path)
        try:
            again = outcomes(os.path.relpath(path, first_run))
        except (ET.ParseError, OSError):
            again = {}
        group = os.path.basename(path)[len("TEST-"):-len(".xml")]
        for item in failed:
            if item["test"] == group and group not in again:
                # The class failed before or after its tests: all of them have to do
                result = "failed" if "failed" in again.values() else "passed" if "passed" in again.values() else None
            else:
                result = again.get(item["test"])
            results.append(dict(item, again=result or "did not run"))
    return results


def maven_errors(paths, workspace):
    entries = []
    for path in paths:
        try:
            with open(path, errors="replace") as stream:
                follow = False
                for line in stream:
                    line = ANSI.sub("", line).strip()
                    level = LEVEL.match(line)
                    body = line[level.end():] if level else line
                    if follow and body.startswith(("symbol:", "location:")):
                        entries[-1] += "; " + " ".join(body.split())
                        continue
                    follow = False
                    if MAVEN_ERROR.match(line):
                        entries.append(body.replace(workspace.rstrip("/") + "/", ""))
                        follow = ".java:[" in body
        except OSError:
            continue
    # Maven repeats compile errors in its final summary
    return list(dict.fromkeys(one_line(entry, 2 * WIDTH) for entry in entries))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--step", action="append", default=[], metavar="NAME=OUTCOME",
                        help="a test step and its outcome")
    parser.add_argument("--log", action="append", default=[], help="a build log to scan for Maven errors")
    parser.add_argument("--roots", nargs="+", default=["fe", "extensions", "java-extensions"],
                        help="directories searched for surefire reports")
    parser.add_argument("--first-run", metavar="DIR",
                        help="reports of the classes that failed in the first run and were run again")
    args = parser.parse_args()

    modules, failed, invalid = {}, [], []
    for top in args.roots:
        for path in sorted(glob.glob(f"{top}/**/target/surefire-reports/TEST-*.xml", recursive=True)):
            total = modules.setdefault(path.split("/target/surefire-reports/")[0], dict.fromkeys(COUNTS, 0))
            total["reports"] += 1
            try:
                counts, problems = read_report(path)
            except (ET.ParseError, OSError, ValueError) as exc:
                invalid.append(dict(report=path, error=str(exc)))
                continue
            for key in COUNTS[1:]:
                total[key] += counts[key]
            failed += problems
    rerun = second_run(args.first_run) if args.first_run else []
    flaky = [item for item in rerun if item["again"] == "passed"]
    # Those that failed again are in the reports of the second run already
    failed += [dict(item, result=f"{item['result']}, then {item['again']}")
               for item in rerun if item["again"] not in ("passed", "failed")]
    errors = maven_errors(args.log, os.environ.get("GITHUB_WORKSPACE") or os.getcwd())
    steps = [step.partition("=")[::2] for step in args.step]

    out = ["### Unit test report", ""]
    if steps:
        out += ["; ".join(f"{name}: **{outcome or 'unknown'}**" for name, outcome in steps) + ".", ""]
    if modules:
        out += ["| Module | Reports | Tests | Failures | Errors | Skipped |", "|---|---:|---:|---:|---:|---:|"]
        for module, total in sorted(modules.items()):
            out.append(f"| {cell(module)} | " + " | ".join(str(total[key]) for key in COUNTS) + " |")
        out += ["| **Total** | " + " | ".join(str(sum(total[key] for total in modules.values()))
                                           for key in COUNTS) + " |", ""]
    else:
        out += ["No test reports found.", ""]
    if failed:
        out += [f"#### Failed tests ({len(failed)})", "", "| Test | Result | Message |", "|---|---|---|"]
        out += [f"| {cell(item['test'])} | {item['result']} | {cell(item['message'])} |" for item in failed[:LIMIT]]
        out += more(len(failed), "the uploaded reports")
    if flaky:
        out += [f"#### Flaky tests ({len(flaky)})", "",
                "Failed in the first run and passed when their classes ran a second time.", "",
                "| Test | First result | Message |", "|---|---|---|"]
        out += [f"| {cell(item['test'])} | {item['result']} | {cell(item['message'])} |" for item in flaky[:LIMIT]]
        out += more(len(flaky), "the uploaded reports")
    if errors:
        out += [f"#### Maven errors ({len(errors)})", "", "<pre>"]
        out += [html.escape(error, quote=False) for error in errors[:LIMIT]]
        out += ["</pre>"] + more(len(errors), "the step logs")
    if invalid:
        out += [f"#### Unreadable reports ({len(invalid)})", ""]
        out += [f"- {cell(item['report'])}: {cell(item['error'])}" for item in invalid[:LIMIT]]
        out += more(len(invalid), "the uploaded reports")
    if any(outcome == "failure" for _, outcome in steps) and not (failed or errors or invalid):
        out += ["A test step failed without a failed test or a Maven error to show: "
                "look for a timeout or a crash in the step log.", ""]

    text = "\n".join(out) + "\n"
    print(text, end="")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as stream:
            stream.write(text)


if __name__ == "__main__":
    main()
