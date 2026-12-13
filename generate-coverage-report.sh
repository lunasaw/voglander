#!/usr/bin/env bash
# Run once and propagate every failure, including missing or empty coverage.
set -euo pipefail
cd "$(dirname "$0")"
mvn -P'!ossrh,backend-regression' -B -ntp -Dmaven.javadoc.skip=true "$@" clean verify
report=voglander-coverage-report/target/site/jacoco-aggregate
test -s "$report/index.html"
python3 scripts/backend-regression/coverage.py "$report/jacoco.xml" voglander-*/target/surefire-reports
echo "$PWD/$report/index.html"
