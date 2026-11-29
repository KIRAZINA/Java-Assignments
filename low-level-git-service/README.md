# Mini-Git: HTTP-Based Version Control Service

Minimal Git-like version control system accessible via HTTP. Implemented without frameworks to demonstrate HTTP protocol internals.

## Project Essence

- **No frameworks** - only `java.net.ServerSocket`
- **No HTTP servers** - raw socket implementation  
- **No JSON libraries** - manual serialization
- **Git-like storage** - content-addressable storage with SHA-1

## Project Status

### ✅ Working (142/142 tests):
- PathUtils: path management
- Sha1Hasher: SHA-1 hashing
- ObjectStore: content-addressed object storage
- RefManager: reference management and CAS updates
- TransactionManager: WAL atomicity, strict parsing, crash recovery, checkpointing, garbage collection
- HTTP endpoints: objects, refs, commits, packfiles, smart Git protocol
- CheckpointTest: compaction, crash-safe replacement, periodic scheduling, recovery truncation
- WALParserTest: tail truncation, NUL padding, fatal middle corruption, valid-prefix preservation
- RepositoryConcurrencyTest: parallel transactions, GC writer priority, exclusive sweep, bounded wait, lock release
- PackfileStreamingTest: large pack streaming, chunked HTTP requests/responses, SHA-1 trailer verification
- DeltaResolutionTest: copy/insert decoding, OFS/REF reconstruction, delta chains, malformed patches
- GitProtocolErrorTest: pkt-line ERR framing, sanitized diagnostics, 400/404/415 boundaries, native Git error display

## Quick Start

```bash
# Build
mvn clean compile

# Start server
java -cp target/classes minigit.server.HttpServer

# Usage examples
curl -X POST http://localhost:8080/init
curl -X PUT --data-binary @file.txt http://localhost:8080/objects
curl http://localhost:8080/status
```

## Architecture

```
HTTP Server → Router → Handlers → Core (ObjectStore, RefManager, TransactionManager) → File System
```

The committed repository state lives in the object store and ref files. The write-ahead log at
`.mini-git/transactions/wal.log` records transactional intent; a checkpoint compacts it to only
the work that may still need to be rolled back.

## Endpoints

- `POST /init` - initialize repository
- `GET /status` - repository status  
- `PUT /objects` - store object
- `GET /objects/{hash}` - retrieve object
- `GET/PUT /refs/{name}` - manage references

### `POST /commit`
This is a composite **RPC-style endpoint** that:
1. Creates a commit GitObject
2. Updates `HEAD` to point to the new commit

For a pure REST workflow, use:
1. `PUT /objects` — to create the commit object manually
2. `PUT /refs/heads/main` — to advance the branch reference

## Streaming Packfiles and Chunked Transfer-Encoding

Packfiles are never materialized as one `byte[]` on the request or response path. `PackfileParser`
reads entry headers and zlib streams directly from an `InputStream`, and writes entries directly to
an `OutputStream`; both directions use fixed 64 KB buffers. The trailing SHA-1 checksum is computed
incrementally as bytes pass through, so a corrupt or truncated pack is rejected after the stream is
consumed but before the caller applies ref updates.

- **Incoming `Content-Length` bodies:** exposed through a bounded stream, so handlers cannot read past
  the request body.
- **Incoming `Transfer-Encoding: chunked` bodies:** decoded incrementally by `ChunkedInputStream`
  (chunk sizes, extensions, CRLF framing, and trailers), with no whole-body buffer.
- **Outgoing pack responses:** written with `ChunkedOutputStream` and `Transfer-Encoding: chunked`.
  `ResponseWriter` emits chunks of at most 64 KB and always terminates the response with the zero
  chunk; no `Content-Length` is sent for these responses.
- **Buffers:** zlib inflation/deflation, pack copying, and body copying share a 64 KB limit.

## Delta Objects (`OFS_DELTA` / `REF_DELTA`)

Real Git push clients often compress a new object as a delta rather than a full object.
`PackfileParser` now resolves both delta encodings while streaming:

- `DeltaDecoder` parses Git's base-size/target-size varints and applies copy/insert
  instructions. Copy offset and size fields are selected by the opcode bits; a decoded copy
  size of zero means 64 KiB. It rejects base-size mismatches, out-of-range copies, target
  overruns/underruns, truncated fields, zero-length inserts, and malformed varints with
  `IllegalArgumentException`.
- `OBJ_OFS_DELTA` encodes a backwards distance from the current entry header. A position-
  tracking pushback stream (`PackInput`) keeps exact logical pack offsets even though zlib
  reads ahead, and resolved objects are indexed by entry offset. That supports multi-object
  chains such as a delta of a delta.
- `OBJ_REF_DELTA` carries a 20-byte SHA-1. The parser first looks in a by-hash index of
  objects already decoded from this pack, then calls an optional `BaseObjectResolver`; the
  receive-pack path supplies `ObjectStore::retrieve`, so thin packs with bases already on
  the server work. Resolved targets are handed to the entry consumer, which stores them.
- **Memory:** transport, zlib, and copy buffers stay at 64 KiB and the raw pack is never
  materialized. Resolving arbitrary deltas requires maps of already-decoded objects by pack
  offset and by hash, so memory grows with the inflated objects in the current pack, not with
  the compressed pack size. `readPack(byte[])` naturally keeps its input and result in heap;
  the streaming overloads avoid a second raw copy. The pack writer still emits full objects,
  keeping the upload path simple.
- A malformed delta or missing base is reported as `unpack failed` by receive-pack; a delta
  is never exposed as a partial object.

`DeltaResolutionTest` covers known-buffer copy/insert patches, multi-byte copy fields, the
64 KiB copy special case, OFS chains, REF bases in the same pack, REF bases in `ObjectStore`,
streaming storage, and malformed patches/base references. `GitProtocolTest` also performs a
real Git second push and re-clone, exercising Git's own delta packing end to end.

## Smart-Protocol Errors and HTTP Status Boundaries

Smart HTTP clients treat a failed status in the middle of negotiation poorly. The server therefore
separates failures that happen **before** a protocol exchange from failures that happen **during**
one:

- **HTTP 400** — malformed or missing negotiation data (bad pkt-lines, no `want`/`done`, invalid
  push command).
- **HTTP 404** — the repository has not been initialized.
- **HTTP 415** — the request declares an explicitly unsupported `Content-Type`.
- **HTTP 200 + protocol payload** — after a valid negotiation, execution failures such as a
  missing object, corrupt commit/tree, lock timeout, or transaction abort are returned as a
  pkt-line `ERR <message>` packet. A corrupt pushed pack yields the standard
  `unpack failed: <message>` status report instead.

`PktLine.error(...)` builds the ERR frame. `PktLine.sanitizeErrorMessage(...)` flattens the reason
to one line, removes stack-trace frames and leading Java exception class names, strips control
characters, and caps the text at 512 characters. Native Git displays it as
`fatal: remote error: <message>`, while internal class names and stack frames never reach the wire.

## Transactions, WAL, and Checkpoints

`POST /commit` runs through `TransactionManager`: it appends `BEGIN`, records the object write and
HEAD move, and only then appends the `COMMIT` success barrier. Each record is flushed before the
operation continues.

On startup, `Repository.initialize()` replays the WAL. Any transaction without a `COMMIT` record —
including one that ended with `ABORT` — has its ref changes undone (CAS-guarded) and its unreachable
objects deleted. Recovery holds the append lock for the whole scan/rollback/truncate sequence, so no
new transaction can interleave.

`WalParser` validates every record's command, exact token count, transaction id, object hashes, and
ref names. A crash can leave an unterminated final line, a partial token, or trailing NUL padding;
recovery truncates only that damaged tail to the last complete record boundary and replays the valid
prefix. Corruption followed by another non-blank record is fatal: recovery throws
`WALCorruptedException` with the file, line, and record preview, and repository initialization stops.
Skipping such a record could hide a `COMMIT` or an undo, so fail-closed is the only safe choice.

A checkpoint compacts the WAL to only the transactions that still need rollback: open and aborted
transactions. Records belonging to committed transactions are dropped. The replacement is
crash-safe: the new log is written to `wal.log.checkpoint.tmp`, forced, and atomically renamed over
the old log. A malformed log or a partial final record causes the checkpoint to be refused rather
than silently discarding rollback data; only startup recovery repairs a damaged tail. An advisory
`checkpoint.properties` file records the sequence, reason, counts, and sizes.

The HTTP server starts a daemon checkpoint thread with a 60-second default interval and stops it
before shutting down. Recovery also truncates the WAL after a successful rollback, so a clean
restart is O(1) and a crash replays only work since the last checkpoint.

### Concurrency control with GC

`Repository` owns a fair `RepositoryLockManager` shared by `ObjectStore`, `RefManager`, and
`TransactionManager`. Transactions take the **shared read lock** from `BEGIN` through
`COMMIT`/`ABORT`/close, so concurrent object writes and ref updates run in parallel. Reachability
GC takes the **exclusive write lock**, waiting for all active transactions to drain and preventing
new ones from acquiring the lock until the sweep finishes. The fair queue prevents GC starvation;
every acquisition has a bounded 30-second wait and fails with `RepositoryLockTimeoutException`
rather than hanging forever. Direct `/objects` and `/refs` operations also take the read lock for
their individual operation.

## Known Limitations
- **Object payload durability:** WAL records and ref updates are forced, but `ObjectStore` publishes
  object content without an explicit file fsync. A process crash is covered; sudden power loss may
  lose the most recent object payload even though its deterministic content hash allows it to be
  recreated or re-fetched.
- **Checkpoint is WAL compaction, not a repository snapshot:** committed objects and refs are
  already materialized on disk, so the checkpoint does not copy them.
- **Direct endpoints bypass the transaction:** `PUT /objects` and `PUT /refs/{name}` are individual
  operations; `POST /commit` is the composite atomic path.
- **Hexagonal Architecture:** Currently uses a layered architecture where handlers depend directly on the concrete `Repository` class rather than interfaces.

## Project Goal

Educational project to understand:
- How HTTP protocol works
- Content-addressable storage principles
- Git internals
- Cost of framework abstractions

---

**License:** Educational use only.
