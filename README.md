# Concurrent Multithreaded File Search Utility

A concurrent directory scanner written in **Core Java** (no external frameworks).  
It uses a fixed `ExecutorService` thread pool, lock-free concurrent data structures, NIO.2 file APIs, and recursive directory traversal to search a file system quickly and safely.

---

## Project Structure

```
MultithreadedFileSearch/
├── README.md
├── src/
│   └── com/
│       └── filesearch/
│           ├── FileSearcher.java    ← main entry point, CLI, thread pool
│           ├── SearchWorker.java    ← Runnable; recursive directory traversal
│           └── ResultCollector.java ← thread-safe result store + metrics
└── test/
    └── com/
        └── filesearch/
            ├── ResultCollectorTest.java
            ├── SearchWorkerMatcherTest.java
            └── SearchWorkerIntegrationTest.java
```

---

## Prerequisites

| Requirement | Minimum version |
|-------------|----------------|
| JDK         | Java 8 (Java 11+ recommended) |
| OS          | Windows, macOS, Linux |

Verify your installation:

```bash
java  -version
javac -version
```

---

## Compile

Open a terminal and `cd` into the project root (the folder that contains `README.md`).

```bash
# Create the output directory for compiled .class files
mkdir -p out

# Compile all three source files in one pass
javac -d out src/com/filesearch/ResultCollector.java \
             src/com/filesearch/SearchWorker.java \
             src/com/filesearch/FileSearcher.java
```

> **Windows (Command Prompt):** replace `\` line-continuation with `^`, or put all three paths on one line.

```cmd
mkdir out
javac -d out src\com\filesearch\ResultCollector.java src\com\filesearch\SearchWorker.java src\com\filesearch\FileSearcher.java
```

---

## Run

### Interactive mode

```bash
java -cp out com.filesearch.FileSearcher
```

```
============================================================
     Multithreaded File Search Utility  –  v2.0
============================================================
  Thread pool size : 8

Enter root directory path to search: /home/user/projects
Enter search term (e.g. report.pdf  |  .txt  |  *.java): *.java

Starting search for "*.java" in "/home/user/projects" using 8 threads…

  [Progress] 142 directories scanned, 38 files found so far…

------------------------------------------------------------
  Search results for "*.java" in "/home/user/projects"

  [   1]  /home/user/projects/app/src/Main.java
  [   2]  /home/user/projects/lib/Utils.java
  ...

============================================================
  Total files found :            42
  Directories scanned :          187
  Time elapsed :                 318 ms
  Worker threads utilised :      8
============================================================

Would you like to perform another search? (yes/no): no

Goodbye!
```

### Non-interactive mode (scriptable)

```bash
# Basic usage
java -cp out com.filesearch.FileSearcher --dir /home/user --term "*.java"

# With options
java -cp out com.filesearch.FileSearcher \
    --dir /var/log \
    --term .log \
    --threads 16 \
    --quiet

# Regex mode
java -cp out com.filesearch.FileSearcher \
    --dir /home/user \
    --term "report_\d{4}\.pdf" \
    --regex
```

### All CLI options

```
Options:
  -d, --dir PATH      Root directory to search
  -t, --term PATTERN   Search term or pattern
      --threads N      Number of worker threads (default: CPU cores)
  -q, --quiet          Suppress warning messages
  -r, --regex          Treat search term as a regex
  -h, --help           Show this help message
```

---

## Search term formats

| Term you enter | What it matches |
|----------------|-----------------|
| `*.java`       | All files ending in `.java` (glob extension) |
| `.txt`         | All files ending in `.txt` (plain extension) |
| `report`       | Any file whose name **contains** "report" (case-insensitive) |
| `report.pdf`   | Any file whose name contains "report.pdf" |
| `test_*`       | All files whose name starts with "test_" (glob wildcard) |
| `data?.csv`    | Matches `data1.csv` but not `data12.csv` (single-char wildcard) |
| `--regex .*\.log$` | Full regex mode (use with `--regex` flag) |

---

## Configuration

| Constant | Location | Default | Description |
|----------|----------|---------|-------------|
| `DEFAULT_THREAD_POOL_SIZE` | `FileSearcher.java` | `availableProcessors()` | Number of worker threads |
| `EXECUTOR_TIMEOUT_SECONDS` | `FileSearcher.java` | `600` (10 min) | Max wait time for scan to finish |
| `PROGRESS_INTERVAL_SECONDS` | `FileSearcher.java` | `3` | Seconds between progress updates |

To increase the thread count for I/O-heavy network drives, use `--threads N` at the command line, or edit `DEFAULT_THREAD_POOL_SIZE` in `FileSearcher.java` before compiling.

---

## Key design decisions

| Feature | Implementation |
|---------|---------------|
| Concurrency | `Executors.newFixedThreadPool(N)` — bounded, reusable threads |
| Shutdown coordination | `AtomicInteger` pending-task counter + `Object.wait()/notifyAll()` barrier — main thread waits until all workers finish before calling `shutdown()`, eliminating the race condition of early shutdown rejecting child tasks |
| Result storage | `ConcurrentLinkedQueue<String>` — lock-free, non-blocking |
| File counter | `AtomicLong` — O(1) increment without synchronisation |
| Thread counter | `ConcurrentHashMap.newKeySet()` of thread IDs — tracks *unique* threads, not task count |
| Symlink protection | `Set<Path>` of real (canonical) paths — prevents infinite loops from circular symlinks |
| File system API | `java.nio.file` (NIO.2) — `DirectoryStream`, `Files.isDirectory()` with `LinkOption`, `Path.toRealPath()` for symlink resolution |
| Matching | `Predicate<String>` factory — supports glob extensions, wildcards, substring, and full regex |
| Output order | Results sorted alphabetically for consistent, readable output |
| Progress feedback | `ScheduledExecutorService` daemon thread prints scan progress every 3 seconds |
| Error resilience | Per-entry `try-catch` for `SecurityException`, `AccessDeniedException`, and general `Exception`; optional `--quiet` mode to suppress warnings |
| Resource safety | `executor.shutdown()` + `awaitTermination()` after all tasks complete; `Scanner` wrapped in `try-with-resources` |

---

## Running tests

The project includes JUnit 5 unit tests under `test/com/filesearch/`.

```bash
# Download JUnit 5 (if not already available)
mkdir -p lib
curl -L -o lib/junit-platform-console-standalone.jar \
  https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/1.10.2/junit-platform-console-standalone-1.10.2.jar

# Compile tests
javac -d out -cp out:lib/junit-platform-console-standalone.jar \
    test/com/filesearch/ResultCollectorTest.java \
    test/com/filesearch/SearchWorkerMatcherTest.java \
    test/com/filesearch/SearchWorkerIntegrationTest.java

# Run tests
java -jar lib/junit-platform-console-standalone.jar \
    --class-path out \
    --scan-class-path
```

---

## Troubleshooting

**`error: file not found`** — make sure you run `javac` from the project root and the paths to the `.java` files are correct.

**Scan seems slow** — try increasing the thread count with `--threads N` (e.g. `--threads 32`) for I/O-bound network or spinning-disk file systems.

**Many `[WARN]` messages** — normal on system folders (e.g. `/proc`, `C:\System Volume Information`).  The scan continues safely.  Use `--quiet` to suppress these messages; a summary count is always shown.

**Symlink loop detected** — if a directory is skipped with no visible warning, it's likely a circular symbolic link.  The scanner detects these automatically and prevents infinite recursion.
