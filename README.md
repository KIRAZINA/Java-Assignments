# Java Systems Engineering Portfolio

Eleven progressively harder projects that build — from raw primitive arrays up to a
Git-compatible server and a production-grade file-processing daemon. Every project uses
**zero shortcuts where it matters**: no `java.util` data structures where the point is the
data structure, no HTTP frameworks, no JSON libraries, no caching libraries, no Git libraries,
no file-watching frameworks. The "why" is always implemented by hand.

## The Catalog

### Tier 1 — Core Memory & Algorithmic Rigor

| Project | What it is | Engineering highlights |
|---|---|---|
| [CollectionList](CollectionList) | Generic list built on raw arrays | Anti-loitering (`modCount` fail-fast iterators), amortized growth, hand-written equality/hashCode |
| [DynamicStringArray](DynamicStringArray) | Primitive `String[]` container | 2× growth policy, bulk `addAll`, null-safe search, benchmark harness |
| [DynamicIntMatrix](DynamicIntMatrix) | 2-D `int[][]` matrix | Memory-safe resizing, strict boundary enforcement, null-row binary serialization, CSV escaping |

### Tier 2 — Advanced Concurrency

| Project | What it is | Engineering highlights |
|---|---|---|
| [Bank-Account-Simulator](Bank-Account-Simulator) | Concurrent account simulation engine | Deadlock avoidance via Coffman-condition analysis (global lock ordering), `StampedLock` optimistic reads, transactional integrity under load |
| [ConcurrentLRUCache](ConcurrentLRUCache) | Thread-safe LRU + TTL cache | Lock-free `LongAdder` metrics, custom serialization that preserves MRU→LRU order perfectly across restarts |

### Tier 3 — Systems Programming & I/O

| Project | What it is | Engineering highlights |
|---|---|---|
| [duplicate-file-finder](duplicate-file-finder) | Content-identical file detector | NIO `FileChannel` streaming digests, size→partial-hash→full-hash funnel so 99% of files never get fully read, crash-consistent atomic cache writes |
| [YamlJsonWatcher](YamlJsonWatcher) | YAML↔JSON conversion daemon | Resettable per-file debounce timers (safe for slow network copies), atomic moves with retry for Windows antivirus locks, WatchService OVERFLOW recovery + directory-recreation re-registration, structured `.error.json` diagnostics with exact line/column, graceful SIGTERM shutdown |

### Tier 4 — Distributed Systems Concepts

| Project | What it is | Engineering highlights |
|---|---|---|
| [InMemoryKeyValueStore](InMemoryKeyValueStore) | Dynamo-style KV store | Optimistic locking (`putIfVersion`), compare-and-swap, **vector clocks** with LAST_WRITE_WINS/MAX_MERGE/MANUAL conflict resolution, per-key atomicity via `compute()` without global locks, weak-reference memory management with LRU soft limits |
| [low-level-git-service](low-level-git-service) | Git smart HTTP server from scratch | Raw `ServerSocket` HTTP parsing, streaming SHA-1 over chunked reads, Git packfile codec (varint sizes, zlib, SHA-1 trailer), write-ahead-log transactions with crash rollback, FileLock-based ref CAS, per-hash lock striping — **verified end-to-end with real `git clone`/`git push`** |

### Tier 5 — Enterprise Resilience & Observability

| Project | What it is | Engineering highlights |
|---|---|---|
| [in-memory-search-engine](in-memory-search-engine) | TF-IDF document search | Inverted index, term-frequency/idf ranking from scratch, concurrent indexing without GC-thrashing collection choices |
| [optiCache_service](optiCache_service) | Cache-first Spring Boot aggregator | `CompletableFuture` request coalescing (100 concurrent misses → exactly one API call), dual write/access TTL policies, circuit breaker (CLOSED/OPEN/HALF_OPEN), stale-while-revalidate on virtual threads, full Micrometer observability through `/actuator/metrics` |

## Signature Problems Solved

- **Cache stampede protection** ([optiCache_service](optiCache_service)) — how a single
  `ThreadLocal` flag inside a `computeIfAbsent` mapping function gives exact
  initiator-vs-joiner attribution for coalesced requests.
- **Crash-safe object storage** ([low-level-git-service](low-level-git-service)) — WAL intent
  records before every mutation; startup replay rolls back anything without a COMMIT barrier,
  deleting only objects unreachable from surviving refs.
- **Per-key concurrency without global locks** ([InMemoryKeyValueStore](InMemoryKeyValueStore),
  [low-level-git-service](low-level-git-service)) — lock striping by key plus CAS ref updates;
  20 racing writers produce one linear chain, zero lost updates.
- **Daemon resilience** ([YamlJsonWatcher](YamlJsonWatcher)) — why debouncing must be
  *resettable* (a static sleep reads half-written FTP uploads) and why Windows throws spurious
  `AccessDeniedException` during moves.

## Build & Test

Each project is a standalone Maven module:

```bash
mvn -f low-level-git-service/pom.xml test      # includes real git integration tests
mvn -f optiCache_service/pom.xml test          # boots Spring context + actuator assertions
```

Toolchain: Java 17–21, Maven, JUnit 5, Mockito; Jackson/SnakeYAML only where formats demand it,
Spring Boot only in the service-tier projects.
