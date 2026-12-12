#!/usr/bin/env python3
"""Write a UT report to the job summary: step results, per-module counts, failed tests and Maven errors"""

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
        test = f"{case.get('classname', '')}.{case.get('name', '')}"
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
