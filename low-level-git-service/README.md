# Mini-Git: HTTP-Based Version Control Service

A small, framework-free Git-compatible version control service. It stores content-addressed
objects, updates references with compare-and-swap (CAS), records composite commits in a
write-ahead log (WAL), streams packfiles over raw HTTP, and interoperates with the native
`git` client for clone, fetch, pull, and push.

The project exists to make the protocol and storage mechanics visible: every HTTP request and
response is parsed or written by hand, without an HTTP framework, JSON library, or Git library.

## Project Essence

- **No web framework** - requests are parsed from `java.net.ServerSocket` streams by `RequestParser`.
- **No HTTP server dependency** - responses, chunked transfer, and status lines are written directly.
- **No JSON library** - diagnostics and status payloads are plain text.
- **Git-compatible storage** - SHA-1 object identifiers, zlib-compressed loose objects, refs, and
  pack v2 (`PACK` / version 2 / object count / SHA-1 trailer).
- **Durable intent** - the WAL makes `POST /commit` atomic across object publication and the HEAD move.

## Status and Verification

**144/144 automated tests pass** (`mvn clean test`, Java 21, Git 2.56 on Windows).

The suite covers path safety, SHA-1 hashing, object storage, ref CAS, WAL parsing and recovery,
checkpoint compaction, repository locking, packfile streaming, delta reconstruction, smart-protocol
error boundaries, and native Git end-to-end workflows.

Native Git coverage in `GitProtocolTest` includes:

- clone of an empty and a populated repository;
- commit, branch creation, lightweight tag creation, and branch/tag pushes;
- a second push of a large, barely changed file, with assertions that the client requested a
  **thin pack** (`--thin`) and reported at least one **delta object** (`(delta N)`);
- simultaneous fetch and pull from independent clones;
- simulated process death with an uncommitted WAL transaction, same-port server restart,
  rollback verification, and an immediate native `git push` retry.

Native tests are guarded by `assumeTrue(gitAvailable(), ...)`: they are skipped, not failed, when
the `git` executable is absent. The reported 144/144 is from a run with Git available.

## Quick Start

Requirements: JDK 21, Maven 3.8+, and (for end-to-end use) Git 2.x.

```bash
# Build (compiles and runs tests)
mvn clean test

# Start on port 8080 using ./repo-data as the repository root
java -cp target/classes minigit.server.HttpServer 8080 ./repo-data

# In another terminal: initialize once, then use native Git
curl -X POST http://localhost:8080/init
curl http://localhost:8080/status
git clone http://localhost:8080/ work
cd work
git config user.name  'Mini-Git User'
git config user.email 'user@example.com'
# ... create files, commit, then:
git push origin main
```

Command-line arguments:

| Argument | Default | Meaning |
|---|---|---|
| port | `8080` | TCP port; `0` asks the OS for an ephemeral port (useful in tests). |
| repository path | `.` | Directory that contains (or will contain) `.mini-git/`. |

The server creates `.mini-git/` only when `POST /init` is called for a new repository. On every
later startup it recovers the existing repository before accepting requests.

## Architecture

```text
native git / curl
        |  HTTP/1.1 (raw socket, one request per connection)
        v
HttpServer (bounded 50-thread pool, tracked sockets)
        |
        v
Router ---> Handlers ---> Repository
                         |-- ObjectStore       loose zlib objects + SHA-1
                         |-- RefManager        refs, HEAD, FileLock + CAS
                         |-- TransactionManager WAL, recovery, checkpoints
                         |-- RepositoryLockManager fair shared/exclusive lock
                         |-- StorageMetrics    counters and slow-op tracking
        |
        v
.mini-git/{objects, refs, HEAD, transactions/wal.log}
```

HTTP handling is deliberately thin: handlers validate protocol/media types, call repository
operations, and serialize a response. Storage and consistency rules live in `minigit.core`;
handlers do not duplicate them.

## Storage and Consistency

### Content-addressable objects

Every object is serialized as Git's canonical `type size\0content` byte sequence. Its SHA-1 is
both its identity and its path: `.mini-git/objects/ab/cdef...`. Writing the same content twice
converges on the same file. Object retrieval returns only the content bytes; `HEAD /objects/{hash}`
is an existence check. The direct object endpoint accepts a raw *serialized* object and is capped
at 10 MiB.

### References and CAS

`RefManager` stores direct refs as a 40-character hash and symbolic refs as `ref: <target>`.
`updateRefIfCurrent` takes an OS file lock, reads the current value inside the lock, and writes
only if it still equals the expected old hash. A stale push therefore receives a non-fast-forward
status instead of silently overwriting a concurrent winner.

### Write-ahead log

`POST /commit` is the composite atomic operation: it stores the commit object and moves `HEAD`
under one WAL transaction. The WAL records `BEGIN`, `WRITE_OBJECT`, `UPDATE_REF`, then `COMMIT`.
A transaction that never reaches `COMMIT` is rolled back at startup: ref changes are undone with
CAS guards and newly written, now-unreachable objects are deleted.

### Checkpointing

A checkpoint compacts the WAL to only transactions that still need rollback. It writes
`wal.log.checkpoint.tmp`, forces it, and atomically renames it over `wal.log`; malformed or
partially written logs are refused rather than discarded. `checkpoint.properties` records the
sequence, reason, counts, and byte sizes. The HTTP server's daemon checkpoint thread uses a
60-second default interval and is stopped during shutdown.

### Concurrency and garbage collection

`RepositoryLockManager` is a fair `ReentrantReadWriteLock` shared by the object store, ref manager,
and transaction manager. Ordinary writes and transactions take the shared read lock; reachability
GC takes the exclusive write lock, so it waits for active transactions and blocks new ones until
the sweep completes. Every acquisition has a 30-second bound and fails with
`RepositoryLockTimeoutException` instead of hanging.

`GET /orphans` lists unreachable objects without deleting them. `POST /gc` deletes them under the
exclusive lock. The lock is fair so a continuous stream of readers cannot starve GC.

## HTTP API

All responses are plain text unless noted. The smart Git endpoints use Git's pkt-line framing and
the media types Git expects.

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/` | Human-readable endpoint index. |
| `POST` | `/init` | Create the `.mini-git/` layout. `201` on success, `409` if already initialized. |
| `GET` | `/status` | Object/ref counts, HEAD, and branches. |
| `POST` | `/commit` | Atomic commit: body is `tree`, `parent` (empty for root), `author`, `message` on separate lines. |
| `PUT` | `/objects` | Store one raw serialized Git object (maximum 10 MiB); `201` with `Location: /objects/{hash}`. |
| `GET` | `/objects/{hash}` | Return object content bytes; `404` when absent. |
| `HEAD` | `/objects/{hash}` | `200` if present, `404` otherwise, no body. |
| `GET` | `/refs` | List refs as text. |
| `GET` | `/refs/{name}` | Read a ref (`name` may be `heads/main`, `refs/heads/main`, or `tags/v1`). |
| `PUT` | `/refs/{name}` | Create/update a **direct** ref; `201` for create, `200` for update. Symbolic refs use `/HEAD`. |
| `DELETE` | `/refs/{name}` | Delete a ref; `204` on success. HEAD cannot be deleted. |
| `GET` | `/HEAD` | Read HEAD. |
| `PUT` | `/HEAD` | Set HEAD to a hash or a `ref: refs/heads/...` target. |
| `POST` | `/pack` | Unpack a raw packfile and return the stored object hashes. |
| `GET` | `/pack?hash=...` | Stream a pack for one or more requested hashes. |
| `GET` | `/info/refs?service=git-upload-pack` | Smart HTTP discovery for fetch/clone. |
| `GET` | `/info/refs?service=git-receive-pack` | Smart HTTP discovery for push. |
| `POST` | `/git-upload-pack` | Smart fetch: closure expansion and streamed pack response. |
| `POST` | `/git-receive-pack` | Smart push: pack ingestion, CAS ref updates, status report. |
| `GET` | `/stats` | Storage analytics and operation counters. |
| `GET` | `/orphans` | Unreachable object hashes (no deletion). |
| `POST` | `/gc` | Sweep unreachable objects under the exclusive lock. |

### Smart HTTP behavior

The server implements the v0 smart HTTP workflow: `GET /info/refs` advertises refs and
capabilities (`report-status`, `delete-refs`), `POST /git-upload-pack` returns a pack for the
requested closure, and `POST /git-receive-pack` parses push commands followed by a raw pack.
Native Git's `clone`, `fetch`, `pull`, and `push` work against it. The server advertises no
`ofs-delta` capability, so native pushes normally use `REF_DELTA` entries against bases already
in the object store; the parser also accepts `OFS_DELTA` for other clients.

### Error boundaries

Failures before a valid Git negotiation are HTTP errors: `400` malformed or missing protocol data,
`404` uninitialized repository, `415` explicitly unsupported request media type. Failures after
negotiation stay inside a `200` smart-protocol response so Git can display them: an `ERR` pkt-line
for execution failures, or `unpack failed: ...` for a corrupt pack. `PktLine.sanitizeErrorMessage`
removes stack frames, Java class names, control characters, and caps the message at 512 characters.

## Streaming Packfiles and Chunked Transfer-Encoding

Packfiles are never materialized as one `byte[]` on the request or response path. `PackfileParser`
reads entry headers and zlib streams directly from an `InputStream`, and writes entries directly to
an `OutputStream`; both directions use fixed 64 KiB buffers. The trailing SHA-1 checksum is computed
incrementally as bytes pass through, so a corrupt or truncated pack is rejected after the stream is
consumed but before the caller applies ref updates.

- **Incoming `Content-Length` bodies** are exposed through a bounded stream, so a handler cannot
  read past the request body.
- **Incoming chunked bodies** are decoded incrementally by `ChunkedInputStream` (chunk sizes,
  extensions, CRLF framing, and trailers) without a whole-body buffer.
- **Outgoing pack responses** use `ChunkedOutputStream` and `Transfer-Encoding: chunked`.
  `ResponseWriter` emits chunks of at most 64 KiB and always terminates with the zero chunk.
- **Buffers** for zlib, pack copying, and body copying share the 64 KiB limit.

## Delta Objects

Real Git push clients often compress a new object as a delta rather than a full object.
`PackfileParser` resolves both delta encodings while streaming:

- `DeltaDecoder` parses Git's base-size/target-size varints and applies copy/insert instructions.
  Copy offset and size fields are selected by the opcode bits; a decoded copy size of zero means
  64 KiB. It rejects base-size mismatches, out-of-range copies, target overruns/underruns,
  truncated fields, zero-length inserts, and malformed varints with `IllegalArgumentException`.
- `OBJ_OFS_DELTA` encodes a backwards distance from the current entry header. A position-tracking
  pushback stream (`PackInput`) keeps exact logical pack offsets even though zlib reads ahead, and
  resolved objects are indexed by entry offset, supporting multi-object chains such as a delta of
  a delta.
- `OBJ_REF_DELTA` carries a 20-byte SHA-1. The parser first looks in a by-hash index of objects
  already decoded from this pack, then calls the `BaseObjectResolver`; receive-pack supplies
  `ObjectStore::retrieve`, so thin packs with bases already on the server work. Resolved targets
  are handed to the entry consumer, which stores them.
- **Memory:** transport, zlib, and copy buffers stay at 64 KiB and the raw pack is never
  materialized. Resolving arbitrary deltas requires maps of already-decoded objects by pack offset
  and by hash, so memory grows with inflated objects in the current pack, not with compressed pack
  size. `readPack(byte[])` naturally keeps its input and result in heap; streaming overloads avoid
  a second raw copy. The pack writer emits full objects, keeping the upload path simple.
- A malformed delta or missing base is reported as `unpack failed` by receive-pack; a delta is never
  exposed as a partial object.

`DeltaResolutionTest` covers copy/insert patches, multi-byte copy fields, the 64 KiB copy special
case, OFS chains, REF bases in the same pack, REF bases in `ObjectStore`, streaming storage, and
malformed patches/base references. `GitProtocolTest` performs a native second push and asserts both
`--thin` and a positive `(delta N)` count before re-cloning the result.

## Transactions, WAL, and Recovery

`POST /commit` runs through `TransactionManager`: it appends `BEGIN`, records the object write and
HEAD move, and only then appends `COMMIT`. Each record is flushed before the operation continues.

On server startup, an existing repository calls `Repository.recover()` before the listening socket
accepts a request. New repositories still initialize through `POST /init`. Recovery takes the
exclusive repository lock, scans the WAL, restores refs to their old values with CAS guards, deletes
unreachable objects written by failed transactions, and truncates the resolved log. Holding the
append lock across scan, rollback, and truncation prevents a new transaction from interleaving.

`WalParser` validates every record's command, exact token count, transaction id, object hashes, and
ref names. A crash can leave an unterminated final line, a partial token, or trailing NUL padding;
recovery truncates only that damaged tail to the last complete record boundary and replays the valid
prefix. Corruption followed by another non-blank record is fatal: recovery throws
`WALCorruptedException` with the file, line, and record preview, and server startup stops. Skipping
such a record could hide a `COMMIT` or an undo, so fail-closed is the only safe choice.

A checkpoint compacts the WAL to only open and aborted transactions; records from committed
transactions are dropped. The replacement is crash-safe: the new log is written to
`wal.log.checkpoint.tmp`, forced, and atomically renamed over the old log. A malformed log or a
partial final record causes the checkpoint to be refused rather than silently discarding rollback
data; only startup recovery repairs a damaged tail. An advisory `checkpoint.properties` file records
the sequence, reason, counts, and sizes.

Recovery truncates the WAL after a successful rollback, so a clean restart is O(1) in committed
history and a crash replays only work since the last checkpoint.

## Configuration

The server has two command-line arguments and no external configuration file. The remaining values
are compile-time constants in the code; changing them requires a rebuild.

| Setting | Default | Location |
|---|---|---|
| Listen port | `8080` | `HttpServer.main` / first CLI argument |
| Repository root | `.` | `HttpServer.main` / second CLI argument |
| HTTP worker threads | `50` | `HttpServer.MAX_THREADS` |
| Accept-loop timeout | `1000 ms` | `HttpServer.ACCEPT_TIMEOUT_MS` |
| Pack/body buffer | `64 KiB` | `ChunkedOutputStream`, `Request`, parser buffers |
| WAL checkpoint interval | `60 s` | `Repository.DEFAULT_CHECKPOINT_INTERVAL` |
| Repository lock timeout | `30 s` | `RepositoryLockManager.DEFAULT_TIMEOUT` |
| Slow-operation threshold | `100 ms` | `StorageMetrics.SLOW_THRESHOLD_MS` |
| Direct object upload limit | `10 MiB` | `ObjectHandlers` |

## Testing and Definition of Done

```bash
# Full suite; expected: BUILD SUCCESS, 144 tests, 0 failures/errors/skips
mvn clean test

# Native Git protocol tests only
mvn -Dtest=GitProtocolTest test

# Optional packet-level trace from native Git
mvn -Dtest=GitProtocolTest -Dgit.trace=true test
```

Tests create their repositories and Git working trees beneath JUnit's `@TempDir`, which deletes them
after each test. Native Git processes are waited for with a 90-second bound and forcibly terminated
on timeout. HTTP test harnesses stop the server and join its accept thread; a recovery test restarts
the same server instance on the same port after stopping the old accept loop.

**Definition of Done for this release:**

1. `mvn clean test` is green with no failures, errors, or skipped tests on a machine with native Git.
2. Native Git clone, first push, delta/thin second push, branch/tag push, parallel fetch/pull, and
   restart-and-retry push succeed.
3. WAL recovery removes uncommitted refs/objects and an immediate retry push observes the rolled-back
   baseline.
4. `HttpServer.stop()` drains the worker pool, closes tracked sockets, and stops checkpointing; test
   runs leave no repository, worktree, or server thread behind.
5. This README, the CLI arguments, endpoint table, and configuration constants match the code.

## System Boundary and Out-of-Scope Capabilities

This is a single-node educational implementation, not a replacement for a production Git hosting
service. **In scope:** one local filesystem repository, v0 smart HTTP, loose-object storage, pack
ingestion (full, OFS-delta, REF-delta, thin), refs, lightweight tags, CAS updates, WAL-backed atomic
commits, checkpoints, reachability GC, streaming HTTP, and observability.

**Explicitly out of scope:**

- **Authentication, authorization, and TLS.** The server speaks plain HTTP and must sit behind a
  trusted network boundary or reverse proxy if exposed.
- **Multi-node clustering, replication, or shared storage.** State is local to one process and one
  filesystem.
- **Git LFS, submodules, sparse/partial/shallow clone, and server-side hooks.** These require
  additional protocols and object types that are not implemented.
- **Packfile storage, repacking, and bitmap indexes.** Objects are stored loose; generated packs are
  transport artifacts.
- **SHA-256 object IDs, protocol v2, and pack v3.** Only SHA-1 and pack version 2 are supported.
- **Annotated and signed tags.** `ObjectType` supports commit, tree, and blob only; use lightweight
  tags, which point directly at a commit.
- **Server-side merge, rebase, conflict resolution, reflog, and fsck.** The service stores and
  transfers objects and refs; history manipulation belongs to the client.
- **Per-object fsync.** See the durability limitation below.

## Known Limitations

- **Object payload durability:** WAL records and ref updates are forced, but `ObjectStore` publishes
  object content without an explicit file fsync. A process crash is covered; sudden power loss may
  lose the most recent object payload even though its deterministic content hash allows it to be
  recreated or re-fetched.
- **Checkpoint is WAL compaction, not a repository snapshot:** committed objects and refs are already
  materialized on disk, so the checkpoint does not copy them.
- **Direct endpoints bypass the transaction:** `PUT /objects` and `PUT /refs/{name}` are individual
  operations; `POST /commit` is the composite atomic path.
- **Native push is not wrapped in one WAL transaction:** a pack is fully parsed and its objects stored
  before ref commands are applied. Each ref update is individually CAS-guarded; a multi-ref push can
  therefore succeed for earlier refs and fail for a later one, leaving unreachable objects for GC.
  This matches Git's per-ref status reporting but is not all-or-nothing across refs.
- **Layered, concrete dependencies:** handlers depend on the concrete `Repository` class rather than
  interfaces; there is no dependency-injection framework.

## Project Goal

Educational project for understanding HTTP protocol internals, content-addressable storage, Git
object and pack formats, delta reconstruction, write-ahead logging, and the cost of framework
abstractions.

---

**License:** Educational use only.