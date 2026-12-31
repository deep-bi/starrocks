#!/usr/bin/env python3
"""Run the test classes that failed a second time, once, and fail unless all of them pass then"""

import argparse
import glob
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

import ut_report

# When Maven ignores test failures, Surefire 2 reports a test JVM that crashed or timed out only in the log
CRASH = re.compile(r"SurefireBooterForkException|The forked VM terminated without|There was a timeout.*in the fork")
# Printed by Surefire for every module with a failed test, and for every class with one
FAILURE = "for the individual test results"
FAILED_CLASS = re.compile(r"<<< (?:FAILURE|ERROR)! --? in ([\w.$]+)\s*$")


def annotate(command, message):
    escaped = message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::{command}::{escaped}")


def stop(message):
    annotate("error", message)
    sys.exit(1)


def failed_reports(roots):
    """The classes that failed, by the path of their report"""
    reports = {}
    for root in roots:
        for path in sorted(glob.glob(f"{root}/**/target/surefire-reports/TEST-*.xml", recursive=True)):
            try:
                _, failed = ut_report.read_report(path)
            except (ET.ParseError, OSError, ValueError) as exc:
                stop(f"Not running failed tests again: {path} is unreadable ({exc}).")
            if failed:
                reports[path] = os.path.basename(path)[len("TEST-"):-len(".xml")]
    return reports


def move_reports(name, path, first_run):
    """Out of the way of the second run, which writes files of the same names"""
    directory = os.path.dirname(path)
    os.makedirs(os.path.join(first_run, directory), exist_ok=True)
    for file in (os.path.basename(path), f"{name}.txt", f"{name}-output.txt"):
        source = os.path.join(directory, file)
        if os.path.exists(source):
            os.replace(source, os.path.join(first_run, source))


def move_files(source, target):
    """Moves every file below source to the same place below target, except those that target has already"""
    for directory, _, files in os.walk(source):
        destination = os.path.join(target, os.path.relpath(directory, source))
        os.makedirs(destination, exist_ok=True)
        for file in files:
            if not os.path.exists(os.path.join(destination, file)):
                os.replace(os.path.join(directory, file), os.path.join(destination, file))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", required=True, help="log of the first run")
    parser.add_argument("--first-run", required=True, metavar="DIR",
                        help="where the reports of the classes that failed in the first run are kept")
    parser.add_argument("--max-classes", type=int, default=5,
                        help="run nothing again when more classes than this failed")
    parser.add_argument("--roots", nargs="+", default=["fe"], help="directories searched for surefire reports")
    parser.add_argument("command", nargs="+", help="command that runs tests; the class names are added to it")
    args = parser.parse_args()

    failure = False
    failed_classes = set()
    with open(args.log, errors="replace") as stream:
        for line in stream:
            if CRASH.search(line):
                stop("Not running failed tests again: a test JVM crashed, and its tests have no report.")
            failure = failure or FAILURE in line
            if match := FAILED_CLASS.search(line):
                failed_classes.add(match.group(1))
    reports = failed_reports(args.roots)
    missing = sorted(failed_classes - set(reports.values()))
    if missing:
        stop(f"Not running failed tests again: no report shows the failure of {', '.join(missing)}.")
    if not reports:
        if failure:
            stop("Not running failed tests again: a test failed, and no report shows it.")
        print("No test failed.")
        return
    if len(reports) > args.max_classes:
        stop(f"Not running failed tests again: {len(reports)} classes failed, the limit is {args.max_classes}.")

    for path, name in reports.items():
        move_reports(name, path, args.first_run)
    classes = sorted(set(reports.values()))
    print(f"Test classes that failed and run again: {', '.join(classes)}", flush=True)
    # The build of fe-core deletes its target directory first, and with it the reports of the classes that passed
    passed = args.first_run + "-passed"
    directories = [directory for root in args.roots
                   for directory in glob.glob(f"{root}/**/target/surefire-reports", recursive=True)]
    for directory in directories:
        move_files(directory, os.path.join(passed, directory))
    try:
        status = subprocess.run(args.command + [",".join(classes)]).returncode
    finally:
        for directory in directories:
            move_files(os.path.join(passed, directory), directory)
        shutil.rmtree(passed)

    results = ut_report.second_run(args.first_run)
    for item in results:
        if item["again"] == "passed":
            annotate("warning title=Flaky test", f"{item['test']} failed in the first run and passed in the second.")
        else:
            annotate("error title=Failed test",
                     f"{item['test']} failed in the first run and {item['again']} in the second.")
    if status:
        stop(f"The second run ended with status {status}.")
    # A test of these classes that passed at first can fail now
    broken = failed_reports(args.roots)
    if broken:
        stop(f"Tests failed in the second run: {', '.join(broken.values())}.")
    if any(item["again"] != "passed" for item in results):
        stop("Not every test that failed in the first run passed in the second.")


if __name__ == "__main__":
    main()
