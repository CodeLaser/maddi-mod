#!/usr/bin/env bash
# Checks the laws of the table of natures in Lean (README.md). Needs elan/lake; 15 seconds.
# After a change of the table, first regenerate the two table files, from the maddi-mod root:
#   LEANTABLE=write ./gradlew :maddi-modification-link:test --tests '*TestLinkNatureLean' --rerun
#   MONOTABLE=raise LEANTABLE=write ./gradlew :maddi-modification-link:test --tests '*TestLinkNatureLean' --rerun
set -eu
cd "$(dirname "$0")"
lake build 2>&1 | grep -v '^✔' | sed 's/^info: LinkAlgebra\/Report.lean:[0-9]*:0: //'
