#!/usr/bin/env bash
# Build the C++ debuggee with debug symbols and no optimization.
set -euo pipefail
cd "$(dirname "$0")"
CXX="${CXX:-g++}"
"$CXX" -g -O0 -Wall -o debuggee debuggee.cpp
echo "built debuggee"