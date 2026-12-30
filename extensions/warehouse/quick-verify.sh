#!/bin/bash
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Builds and tests this module alone, in about a minute: style check, compile, unit tests, coverage check, jar.
#
# The module is a part of the FE build, and a build from fe/ with -am compiles the whole FE first. This script
# skips that. It takes the FE's own jars from a built FE distribution, installs them into a Maven repository of
# its own, and runs Maven on this module only. ~/.m2 is read, never written.
#
# The module is compiled against those jars, not against the FE sources. After a change to the FE, build the FE
# again (./build.sh --fe). The build from fe/ described in README.md stays the final check.
set -u
MODULE_DIR="$(cd "$(dirname "$0")" && pwd)"

usage() {
  cat <<EOF
Usage: quick-verify.sh [options] [maven arguments]

Runs "mvn verify" on this module alone, against the FE jars of a built FE distribution.
Maven arguments are passed on, for example -Dtest=UserDefinedWarehouseTest or -Dcheckstyle.skip=true.
A phase or goal among them replaces "verify".

Options:
  --fe-dist DIR   fe directory of a StarRocks distribution that holds the FE jars;
                  default: output/fe of this source tree                              (or FE_DIST)
  --online        let Maven download what the local repository lacks; the default is offline
  -h, --help      this text

Environment:
  JAVA_HOME       a JDK 17; looked up in the usual Debian and Ubuntu places when unset
  FE_JARS_REPO    where the FE jars are installed: a new or empty directory, or one that this
                  script made earlier, which it deletes and fills again after an FE build;
                  default: a directory per FE distribution
                  under \${XDG_CACHE_HOME:-~/.cache}/starrocks-warehouse-ext
  MAVEN_REPO      the local Maven repository to read; default: ~/.m2/repository

Needs Maven 3.9 or newer.
Exit status: the one of Maven, or 2 when the run could not start.
EOF
}

die() { echo "quick-verify.sh: $*" >&2; exit 2; }
abs_dir() { (cd "$1" 2>/dev/null && pwd); }

# ---------------------------------------------------------------- arguments

FE_DIST=${FE_DIST:-}
OFFLINE=-o
MVN_ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --fe-dist) [ $# -ge 2 ] || die "--fe-dist needs a directory"; FE_DIST=$2; shift 2 ;;
    --online)  OFFLINE=; shift ;;
    -h|--help) usage; exit 0 ;;
    *)         MVN_ARGS+=("$1"); shift ;;
  esac
done

# ---------------------------------------------------------------- what to build against

REPO_DIR=$(abs_dir "$MODULE_DIR/../..")
FE_POM=$REPO_DIR/fe/pom.xml
[ -f "$FE_POM" ] || die "no fe/pom.xml two levels above this module; the module builds only inside the StarRocks source tree"

# The module's parent version is the FE version it is built for.
FE_VERSION=$(sed -n '/<parent>/,/<\/parent>/s:.*<version>\(.*\)</version>.*:\1:p' "$MODULE_DIR/pom.xml" | head -1)
[ -n "$FE_VERSION" ] || die "cannot read the parent version from pom.xml"

[ -n "$FE_DIST" ] || FE_DIST=$REPO_DIR/output/fe
[ -d "$FE_DIST/lib" ] || die "no FE distribution in $FE_DIST. Build the FE first (./build.sh --fe), or pass --fe-dist"
FE_DIST=$(abs_dir "$FE_DIST")
FE_CORE=$FE_DIST/lib/fe-core-$FE_VERSION.jar
if [ ! -f "$FE_CORE" ]; then
  other=$(cd "$FE_DIST/lib" && ls fe-core-*.jar 2>/dev/null | head -1)
  die "the module is for FE $FE_VERSION, but $FE_DIST/lib has ${other:-no fe-core jar}. Build that FE version, or pass another --fe-dist"
fi

# ---------------------------------------------------------------- tools

command -v mvn >/dev/null || die "missing command: mvn"
mvn_version=$(mvn -v 2>/dev/null | sed 's/\x1b\[[0-9;]*m//g' | sed -n 's/^Apache Maven \([0-9][0-9.]*\).*/\1/p' | head -1)
[ -n "$mvn_version" ] || die "cannot read the Maven version from mvn -v"
[ "$(printf '%s\n' 3.9 "$mvn_version" | sort -V | head -1)" = 3.9 ] \
  || die "Maven $mvn_version is too old: the second, read-only repository needs Maven 3.9 or newer"

if [ -z "${JAVA_HOME:-}" ]; then
  for c in /usr/lib/jvm/java-17-openjdk-amd64 /usr/lib/jvm/java-17-openjdk; do
    if [ -x "$c/bin/javac" ]; then JAVA_HOME=$c; break; fi
  done
fi
[ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ] || die "set JAVA_HOME to a JDK 17"
"$JAVA_HOME/bin/java" -version 2>&1 | grep -q 'version "17' \
  || echo "quick-verify.sh: warning: JAVA_HOME is not a JDK 17; the FE build uses JDK 17" >&2
export JAVA_HOME

MAVEN_REPO=${MAVEN_REPO:-$HOME/.m2/repository}
[ -d "$MAVEN_REPO" ] || die "no local Maven repository in $MAVEN_REPO; set MAVEN_REPO"
if [ -z "${FE_JARS_REPO:-}" ]; then
  key=$(printf '%s' "$FE_DIST" | md5sum | cut -c1-8)
  FE_JARS_REPO=${XDG_CACHE_HOME:-$HOME/.cache}/starrocks-warehouse-ext/fe-$FE_VERSION-$key
fi
# The directory is deleted and filled again when the FE jars change, so it has to be one that this script made.
# The file .fe-jars marks those.
[ ! "$FE_JARS_REPO" -ef "$MAVEN_REPO" ] || die "FE_JARS_REPO is the local Maven repository; choose another directory"
if [ ! -f "$FE_JARS_REPO/.fe-jars" ] && [ -n "$(ls -A "$FE_JARS_REPO" 2>/dev/null)" ]; then
  die "$FE_JARS_REPO has files that this script did not put there. Set FE_JARS_REPO to a new or empty directory"
fi
# Maven writes to the first repository and only reads the second one.
REPOS=(-Dmaven.repo.local="$FE_JARS_REPO" -Dmaven.repo.local.tail="$MAVEN_REPO" -Dmaven.repo.local.tail.ignoreAvailability=true)

# ---------------------------------------------------------------- the FE jars

# The FE's own modules are the jars of the FE version that carry Maven metadata of com.starrocks.
fe_jars=()
for jar in "$FE_DIST"/lib/*-"$FE_VERSION".jar; do
  [ -f "$jar" ] || continue
  "$JAVA_HOME/bin/jar" tf "$jar" | grep -q '^META-INF/maven/com.starrocks/.*/pom.xml$' && fe_jars+=("$jar")
done
[ ${#fe_jars[@]} -gt 0 ] || die "no FE module jars for $FE_VERSION in $FE_DIST/lib"

# Installed again whenever a jar or fe/pom.xml changes: after an FE build, or with another distribution.
stamp=$(stat -c '%n %s %Y' "$FE_POM" "${fe_jars[@]}")
if [ "$stamp" != "$(cat "$FE_JARS_REPO/.fe-jars" 2>/dev/null)" ]; then
  echo "installing ${#fe_jars[@]} FE $FE_VERSION jars from $FE_DIST/lib into $FE_JARS_REPO"
  rm -rf "$FE_JARS_REPO"
  # Marked at once, so that the next run may delete what an interrupted one leaves behind
  { mkdir -p "$FE_JARS_REPO" && : > "$FE_JARS_REPO/.fe-jars"; } || die "cannot write to $FE_JARS_REPO"
  hint="If a Maven plugin is missing in $MAVEN_REPO, run once with --online"
  # The parent of every FE module
  mvn -q -B $OFFLINE "${REPOS[@]}" install:install-file -Dfile="$FE_POM" -DgroupId=com.starrocks \
    -DartifactId=starrocks-fe -Dversion="$FE_VERSION" -Dpackaging=pom || die "cannot install fe/pom.xml. $hint"
  # The jars bring their own pom. It is named to Maven because a shaded jar also holds the poms of its
  # dependencies, and newer versions of the install plugin refuse to choose.
  mkdir "$FE_JARS_REPO/.poms"
  for jar in "${fe_jars[@]}"; do
    pom=META-INF/maven/com.starrocks/$(basename "$jar" "-$FE_VERSION.jar")/pom.xml
    (cd "$FE_JARS_REPO/.poms" && "$JAVA_HOME/bin/jar" xf "$jar" "$pom") || die "cannot read $pom in $jar"
    mvn -q -B $OFFLINE "${REPOS[@]}" install:install-file -Dfile="$jar" -DpomFile="$FE_JARS_REPO/.poms/$pom" \
      || die "cannot install $jar. $hint"
  done
  printf '%s\n' "$stamp" > "$FE_JARS_REPO/.fe-jars"
fi

# The commit the FE jars were built from, and whether the FE sources have changed since. Tests do not count.
built_from=$("$JAVA_HOME/bin/javap" -cp "$FE_CORE" -constants com.starrocks.common.Version 2>/dev/null \
  | sed -n 's/.*STARROCKS_COMMIT_HASH = "\([0-9a-f]*\)".*/\1/p')
stale=
if [ -n "$built_from" ] && git -C "$REPO_DIR" cat-file -e "$built_from^{commit}" 2>/dev/null; then
  git -C "$REPO_DIR" diff --quiet "$built_from" -- fe gensrc ':(exclude,glob)fe/**/src/test/**' 2>/dev/null \
    || stale="the FE sources have changed since these FE jars were built (commit $built_from). This run compiles against the older jars; build the FE again with ./build.sh --fe"
fi

echo "module  : $MODULE_DIR (for FE $FE_VERSION)"
echo "FE jars : $FE_DIST/lib (${#fe_jars[@]} jars${built_from:+, built from commit $built_from})"
echo "Maven   : $mvn_version, JDK $JAVA_HOME${OFFLINE:+, offline}"
[ -n "$stale" ] && echo "quick-verify.sh: warning: $stale" >&2

# ---------------------------------------------------------------- run

# "verify" unless the arguments name a phase or goal themselves
goal=verify
for a in ${MVN_ARGS[@]+"${MVN_ARGS[@]}"}; do
  case "$a" in -*) ;; *) goal= ;; esac
done

mvn $OFFLINE "${REPOS[@]}" -f "$MODULE_DIR/pom.xml" ${MVN_ARGS[@]+"${MVN_ARGS[@]}"} $goal
status=$?
[ -n "$stale" ] && echo "quick-verify.sh: warning: $stale" >&2
exit $status
