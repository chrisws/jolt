# Debug Demos

Small debuggee programs for exercising Jolt's debugging support. The Java and
C++ programs mirror the same scenario so the same debugging workflow can be
tested against both backends (`JdbDebugger` and `GdbDebugger`).

## The scenario

Both programs compute `sum(data[i] * 2)` over the array `{3,1,4,1,5,9,2,6}`
(expected result **62**) using a three-deep call stack:

```
main -> computeSum -> valueAt
```

Good for testing: breakpoints, step over/into/out, continue/pause, stack frames,
variable inspection, and expression evaluation.

| Symbol      | Where        | Notes                    |
|-------------|--------------|--------------------------|
| `data`      | `main`       | the input array          |
| `total`     | `main`       | result of `computeSum`   |
| `sum`, `i`  | `computeSum` | loop accumulator / index |
| `data`, `i` | `valueAt`    | element being doubled    |

Suggested breakpoints: the `sum += valueAt(...)` line in `computeSum` (loop),
and the `return data[i] * 2;` line in `valueAt` (deepest frame).

## Java (`java/`)

Build and run listening for a debugger (suspends until attached):

```bash
cd debug-demos/java
./run-jdwp.sh 5005
```

`run-jdwp.sh` compiles with `javac -g`, which is required for variable
inspection: javac's default (`-g:source,lines`) omits the `LocalVariableTable`,
so JDI's `visibleVariables()` throws `AbsentInformationException` and the panel
reports "no variables" even while paused. Compiling by hand? Use `javac -g`.

Then start a session in **attach** mode. Pass `cwd` pointing at the debuggee's
source directory so JDB can resolve `stop at Debuggee.java:N`:

```bash
curl -s -X POST localhost:8080/api/debug/start \
  -H 'Content-Type: application/json' \
  -d '{"language":"java","mode":"attach","host":"localhost","port":5005,"cwd":"debug-demos/java"}'
```

Or **launch** mode (Jolt spawns the JVM with the JDWP agent):

```bash
curl -s -X POST localhost:8080/api/debug/start \
  -H 'Content-Type: application/json' \
  -d '{"language":"java","mode":"launch","target":"Debuggee","cwd":"debug-demos/java"}'
```

## C/C++ (`cpp/`)

Build with debug symbols:

```bash
cd debug-demos/cpp
./build.sh        # or: make
```

**Launch** mode (Jolt spawns the binary and attaches GDB to its PID):

```bash
curl -s -X POST localhost:8080/api/debug/start \
  -H 'Content-Type: application/json' \
  -d '{"language":"cpp","mode":"launch","target":"debug-demos/cpp/debuggee"}'
```

**Remote attach** mode (run the program under `gdbserver`, then connect):

```bash
cd debug-demos/cpp
gdbserver :5005 ./debuggee
```

```bash
curl -s -X POST localhost:8080/api/debug/start \
  -H 'Content-Type: application/json' \
  -d '{"language":"cpp","mode":"attach","host":"localhost","port":5005}'
```

## Inspecting a session

Replace `SID` with the `sessionId` returned by `/api/debug/start`:

```bash
# Set a breakpoint (file:line as the debuggee sees it)
curl -s -X POST localhost:8080/api/debug/breakpoint \
  -H 'Content-Type: application/json' \
  -d '{"sessionId":"SID","filePath":"Debuggee.java","line":18}'

# Step / continue / pause
curl -s -X POST localhost:8080/api/debug/step     -d '{"sessionId":"SID","direction":"over"}'
curl -s -X POST localhost:8080/api/debug/continue -d '{"sessionId":"SID"}'

# Inspect
curl -s "localhost:8080/api/debug/frames?sessionId=SID"
curl -s "localhost:8080/api/debug/variables?sessionId=SID&frame=0"
curl -s "localhost:8080/api/debug/evaluate?sessionId=SID&expr=sum"

# Stop
curl -s -X POST localhost:8080/api/debug/stop -d '{"sessionId":"SID"}'
```

## Notes

- The compiled artifacts (`Debuggee.class`, `debuggee`) are build outputs, not
  source — safe to delete with `make clean` or by removing the files.
- Exact `filePath`/`line` values depend on how the debuggee resolves source paths;
  adjust the breakpoint request to match what `/api/debug/state` reports.
