#!/usr/bin/env bash
# Compile the Java debuggee and launch it listening for a JDWP connection.
# The JVM suspends on start until a debugger attaches (port 5005 by default).
# Usage: ./run-jdwp.sh [port]
set -euo pipefail
cd "$(dirname "$0")"
PORT="${1:-5005}"
# -g is required: javac's default (-g:source,lines) omits the LocalVariableTable,
# so JDI's visibleVariables() throws AbsentInformationException and the debugger
# panel reports "no variables".
javac -g Debuggee.java
echo "JDWP listening on port $PORT (suspend=y) — attach a debugger now"
exec java -agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address="$PORT" Debuggee