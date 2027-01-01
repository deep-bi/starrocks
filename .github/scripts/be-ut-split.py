#!/usr/bin/env python3
"""Print the BE test programs that one part of the BE unit test workflow builds and runs.

    ./run-be-ut.sh ... --dry-run --build-target help | be-ut-split.py <part> --parts <number of parts>

Reads make's list of targets ("... base_test") from stdin and prints the part's programs, separated by spaces.
A part takes the programs its patterns match. The last part takes every program that is left, so a program that is
new upstream runs without a change here. It is an error when a pattern matches nothing, when two parts match the
same program, or when --parts, the number of jobs in the workflow's matrix, is not the number of parts here.
"""

import argparse
import fnmatch
import re
import sys

# Every program carries its own copy of the libraries it links. The ones in the first three lists, apart from
# connector_*, link the whole backend, so they are spread over the parts for the sake of the disk.
PARTS = {
    "starrocks_test": ["starrocks_test", "connector_*_test"],
    "storage": ["starrocks_dw_test", "engine_storage_migration_task_test", "compaction_task_test"],
    "backend": ["ai_project_*_test", "data_sink_result_test", "data_sink_tablet_test", "data_workflows_test",
                "module_bootstrap_test", "orchestration_test", "paimon_cpp_test", "script_test"],
}
REST = "modules"
# run-be-ut.sh never runs this one. starrocks_dw_test depends on it, so the storage part still compiles it.
NOT_RUN = ["builtin_functions_fuzzy_test"]
TARGET_RE = re.compile(r"^\.\.\. (\S+_test)$", re.MULTILINE)


def split(programs):
    """The programs of every part, in the order of its patterns, and the errors found."""
    errors = []
    parts = {}
    owner = {}
    for part, patterns in PARTS.items():
        parts[part] = []
        for pattern in patterns:
            found = fnmatch.filter(programs, pattern)
            if not found:
                errors.append("%s: no test program matches %s" % (part, pattern))
            for program in found:
                if program in owner:
                    errors.append("%s is in %s and in %s" % (program, owner[program], part))
                owner[program] = part
                parts[part].append(program)
    parts[REST] = [program for program in programs if program not in owner and program not in NOT_RUN]
    if not parts[REST]:
        errors.append("%s: no test program is left" % REST)
    return parts, errors


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("part", choices=list(PARTS) + [REST])
    parser.add_argument("--parts", type=int, required=True, help="number of jobs in the workflow's matrix")
    opts = parser.parse_args()
    programs = sorted(set(TARGET_RE.findall(sys.stdin.read())))
    parts, errors = split(programs)
    if opts.parts != len(parts):
        errors.append("the workflow runs %d parts, this script has %d: %s" % (opts.parts, len(parts), ", ".join(parts)))
    if errors:
        sys.exit("be-ut-split: " + "; ".join(errors))
    print(" ".join(parts[opts.part]))


if __name__ == "__main__":
    main()
