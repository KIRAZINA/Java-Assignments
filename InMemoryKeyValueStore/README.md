# In-Memory Key-Value Store

A thread-safe, generic In-Memory Key-Value Store implementation in Java with JSON persistence, an append-only write-ahead log (WAL), automatic snapshots, and Time-to-Live (TTL) support.

## Features

- **Generic Types**: Supports any Key and Value types that are Gson-compatible.
- **Thread-Safety**: Uses `ConcurrentHashMap` for efficient concurrent access with atomic operations.
- **JSON Persistence**: Save and load the store's state to/from a JSON file using Google Gson.
- **Durable WAL**: Append-only, fsynced operation log with exact MVCC/vector-clock replay, partial-tail tolerance, and snapshot-driven truncation.
- **Auto-Snapshots**: Background task to periodically save the store's state to a file.
- **TTL (Time-to-Live)**: Automatic expiration of entries with background cleaner thread.
- **Atomic Operations**: Includes `putIfAbsent`, `computeIfAbsent`, `computeIfPresent` for thread-safe conditional operations.
- **Multi-Version Values & Vector Clocks**: Retains concurrent versions per key and uses causal clocks to distinguish sequential updates from real conflicts.
- **Conflict Resolution**: `LAST_WRITE_WINS`, `MAX_MERGE`, and `MANUAL` strategies, plus optimistic locking (`putIfVersion`) and compare-and-swap.
- **Bounded Memory**: Soft memory limit with an O(1) access-ordered LRU index and optional weak-reference values.
- **Optional Support**: `getOptional()` method for safe null-handling.
- **Clean Architecture**: Follows standard Maven project structure and clean code principles.
- **Comprehensive Testing**: 109 JUnit tests with Awaitility for async testing.

## TTL (Time-to-Live) Support

Keys can have an optional expiration time, making this store suitable for caching scenarios:

```java
InMemoryKeyValueStore<String, User> store = new InMemoryKeyValueStore<>();

// Put with 1 hour TTL
store.put("session:abc123", user, 3600);

// Check remaining TTL
long remaining = store.getRemainingTTL("session:abc123");

// Check if key has TTL
if (store.hasTTL("session:abc123")) {
    // Key will expire automatically
}

// Set default TTL for all future puts
store.setDefaultTTL(300); // 5 minutes
store.put("temp:data", data); // Uses default TTL

// Start background cleaner (removes expired entries periodically)
store.startCleaner();

// Manual cleanup
int removed = store.removeExpired();
```

### TTL Behavior

- **Automatic Expiration**: Expired entries return `null` on `get()` and are automatically removed
- **Background Cleaner**: Optional thread that periodically removes expired entries
- **Persistence Integration**: Expired entries are excluded from `saveToFile()` by default
- **Atomic Operations**: TTL-aware `putIfAbsent` and `computeIfAbsent`

## Memory Management and O(1) LRU Eviction

`MemoryManager` enforces the store's soft byte budget without scanning the key space.
Recency is maintained by an access-ordered `LinkedHashMap`, and byte accounting is
guarded by the same dedicated monitor:

- `registerInsert` records the approximate value size and promotes the key to MRU in **O(1)**.
- `touch` (called by reads) promotes an existing key to MRU in **O(1)**.
- `registerDelete` / `unregister` remove accounting and recency state in **O(1)**.
- `enforceLimit(evictor)` polls only the eldest key, invokes the store's eviction callback,
  and repeats until usage is under budget. It no longer copies or sorts the key space.

Because the recency index and size map share one lock, ordering pointers and byte totals
cannot diverge under concurrent inserts, reads, deletes, and evictions. The eviction callback
is reentrant, so it can safely call `unregister` while the manager is polling the victim.

| Metric | Meaning |
|--------|---------|
| `getMaxMemoryBytes()` | Configured soft byte limit |
| `getEstimatedUsedBytes()` / `getCurrentSizeBytes()` | Approximate bytes currently accounted |
| `getKeyCount()` | Keys currently tracked by the memory manager |
| `getMemoryPressure()` | Percentage of the soft limit in use; warnings above 80% |

Values are sized approximately as `keyBytes + valueBytes + ENTRY_OVERHEAD`, where the value
is serialized to JSON. This is deliberately conservative and honours custom Gson adapters.
Eviction remains compatible with MVCC entries: the store removes the whole key through
`removeKeyForEviction`, records an eviction metric, and unregisters its memory accounting.

## Generics Limitations

Due to Java type erasure, this store has limitations when deserializing generic types:

### Simple Types (Recommended)
For simple types, use the default constructor:
```java
// Works correctly out of the box
InMemoryKeyValueStore<String, User> store = new InMemoryKeyValueStore<>();
InMemoryKeyValueStore<String, Integer> store = new InMemoryKeyValueStore<>();
```

### Complex Generic Types
For complex generic types (e.g., `List<User>`, `Map<String, Object>`), provide a TypeToken:
```java
import com.google.gson.reflect.TypeToken;
import java.util.List;
import java.util.Map;

// For List<User> values
TypeToken<Map<String, List<User>>> token = new TypeToken<>() {};
InMemoryKeyValueStore<String, List<User>> store = new InMemoryKeyValueStore<>(token);
```

### Why This Matters
Gson uses runtime type information for deserialization. Without explicit TypeToken:
- `List<User>` may deserialize as `List<LinkedTreeMap>` instead of `List<User>`
- Nested generics will lose their type information

## Supported Types

This store uses Gson for serialization. Keys and values should be types that Gson can serialize/deserialize natively:

- **Primitive wrappers**: `Integer`, `Long`, `Double`, `Boolean`, `Float`, `Short`, `Byte`, `Character`
- **String**
- **POJOs**: Classes with a no-arg constructor and standard getters/setters
- **Arrays and Collections**: Of the above types

> ⚠️ **Note**: For complex generic types, always use the TypeToken constructor.

## Getting Started

### Prerequisites

- Java 17 or higher
- Maven 3.6+

### Build

Run the following command to build the project and run tests:

```bash
mvn clean install
```

## Usage Examples

### Basic CRUD Operations

```java
import com.example.store.InMemoryKeyValueStore;
import com.example.store.StorePersistenceException;

public class Main {
    public static void main(String[] args) throws StorePersistenceException {
        InMemoryKeyValueStore<String, Integer> store = new InMemoryKeyValueStore<>();

        // Basic put and get
        store.put("user:1:age", 25);
        Integer age = store.get("user:1:age");
        System.out.println("Age: " + age);

        // Get with default value
        Integer height = store.getOrDefault("user:1:height", 170);
        System.out.println("Height: " + height);

        // Check if key exists
        if (store.containsKey("user:1:age")) {
            System.out.println("Age is stored");
        }

        // Remove a key
        boolean removed = store.remove("user:1:age");
        System.out.println("Removed: " + removed);
    }
}
```

### Atomic Operations

```java
InMemoryKeyValueStore<String, Integer> store = new InMemoryKeyValueStore<>();

// putIfAbsent - only sets value if key doesn't exist
store.putIfAbsent("counter", 0);
Integer previous = store.putIfAbsent("counter", 100); // Returns 0, value stays 0

// computeIfAbsent - compute value lazily and atomically
Integer value = store.computeIfAbsent("expensive-key", k -> {
    // This computation only happens if the key is absent
    return calculateExpensiveValue(k);
});
```

### Vector Clocks and Conflict Resolution

Every write carries a vector clock whose counters identify the causal history of the value.
A write first merges its observed causal context (normally the element-wise maximum clock
from the key's retained versions), then increments the writing node's counter. Because a
node name is the current thread name in this JVM simulation, use distinct thread names to
model distinct replicas.

- **Sequential writes replace**: if the new clock dominates the old one (the writer had
  observed the previous value), the old version is dropped instead of being reported as
  a conflict.
- **Concurrent writes are retained**: if two writers branch from the same observed clock,
  their clocks are concurrent and both versions are kept until resolution.
- **Fresh keys start fresh**: a brand-new key with no causal history gets a clock containing
  only the writing node.

```java
InMemoryKeyValueStore<String, String> store = new InMemoryKeyValueStore<>();

// Two replicas observe the same base state, then write independently.
VectorClock observed = store.getVectorClock("profile");
Thread a = new Thread(() -> store.put("profile", "from-A", observed), "replica-A");
Thread b = new Thread(() -> store.put("profile", "from-B", observed), "replica-B");
a.start();
b.start();
a.join();
b.join();

// Two concurrent versions are retained (get() returns the most recently written one).
List<InMemoryKeyValueStore.Entry<String>> versions = store.getConflicts("profile");

// Resolve explicitly. MAX_MERGE keeps a merged clock that dominates both branches.
store.resolveConflict("profile", "merged", ResolutionStrategy.MaxMerge.INSTANCE);
```

Normal `put(key, value)` calls capture the key's current causal context immediately
before writing, so a caller that reads a value and then writes it receives a causal
update rather than a false conflict. The clock-aware overloads are for replication
clients that already have an explicitly observed base clock.

## Durable WAL and Crash Recovery

The WAL is an optional, append-only sequence of newline-delimited JSON records. Every
successful modifying operation appends one record and forces it to stable storage with
`FileChannel.force(false)` before the mutator returns. Each record contains:

- the operation (`PUT`, `DELETE`, `RESOLVE`, or `CLEAR`),
- a store-assigned sequence number used to restore logical order,
- the key (except for `CLEAR`), and
- a one-key payload holding the **complete version list**: every value, vector clock,
  optimistic-lock version, expiration timestamp, and last-write timestamp.

Keeping the full version list, rather than only the newest value, is what allows crash
recovery to restore unresolved conflicts, merged clocks, TTL metadata, and multi-version
state exactly.

### Enabling and recovering

```java
// Option 1: open/replay the WAL in the constructor
InMemoryKeyValueStore<String, String> store =
        new InMemoryKeyValueStore<>("data.wal");

// Option 2: attach it explicitly (recommended when configuration is loaded later)
InMemoryKeyValueStore<String, String> configured = new InMemoryKeyValueStore<>();
configured.enableWAL("data.wal"); // existing records are replayed here

store.put("key", "value");
store.remove("old-key");
store.resolveConflict("key", "resolved", ResolutionStrategy.Manual.INSTANCE);
store.clear();
```

A fresh process restores durable state by calling `enableWAL(...)` (or constructing with a
WAL path). `loadFromFile(snapshot)` first loads the snapshot and then automatically replays
any remaining WAL records, so writes made after the latest snapshot are not lost.

### Recovery rules

1. Valid records are sorted by their sequence number and applied in order. Sequence numbers
   matter because a mutation may finish computing before an earlier mutation finishes its
   append; sorting restores the logical order.
2. A record's payload replaces the entire version list for its key; it is therefore
   idempotent if a snapshot already contains the same state.
3. `DELETE` removes the key, while `CLEAR` removes every key written before it.
4. A malformed or truncated final line is ignored, and all valid preceding records are kept.
   On open, a missing trailing newline is repaired so a later append cannot be concatenated
   onto the damaged tail.
5. A WAL file that was never snapshotted can be replayed on its own; no JSON snapshot is
   required.

### Snapshot interaction

`saveToFile` writes the snapshot to a temporary file, fsyncs it, moves it into place
atomically, and only after that succeeds truncates the WAL to zero bytes. Truncation is
serialized against WAL appends, so a crash cannot leave a completed snapshot with an
untracked post-snapshot mutation.

| WAL method | Description |
|------------|-------------|
| `InMemoryKeyValueStore(String walPath)` | Opens and replays a WAL during construction |
| `enableWAL(String/Path walPath)` | Opens a WAL and replays existing records |
| `recoverFromWAL()` / `replayWAL()` | Replays the attached WAL again (idempotent) |
| `getWALPath()` / `isWALEnabled()` | Reports the active WAL path and whether one is attached |
| `getWAL()` | Returns the attached `StoreWAL`, or null |
| `truncateWAL()` | Forces the WAL back to zero bytes |
| `disableWAL()` | Closes and detaches the WAL |

### Working with Custom Objects

```java
public class User {
    private String name;
    private int age;
    
    // Required: no-arg constructor for Gson
    public User() {}
    
    public User(String name, int age) {
        this.name = name;
        this.age = age;
    }
    
    // Getters and setters...
}

// Usage
InMemoryKeyValueStore<String, User> userStore = new InMemoryKeyValueStore<>();
userStore.put("user:1", new User("Alice", 30));
User user = userStore.get("user:1");
```

### Persistence

```java
InMemoryKeyValueStore<String, String> store = new InMemoryKeyValueStore<>();
store.put("key1", "value1");
store.put("key2", "value2");

// Save to file
store.saveToFile("store.json");

// Load from file (overwrites existing data)
InMemoryKeyValueStore<String, String> newStore = new InMemoryKeyValueStore<>();
newStore.loadFromFile("store.json");

// Load and merge with existing data
InMemoryKeyValueStore<String, String> mergeStore = new InMemoryKeyValueStore<>();
mergeStore.put("existing", "data");
mergeStore.loadFromFile("store.json", true); // merge=true preserves existing data
```

### Auto-Snapshot

```java
InMemoryKeyValueStore<String, String> store = new InMemoryKeyValueStore<>();

// Start auto-snapshot every 60 seconds
store.startAutoSnapshot("snapshot.json", 60);

// Check if auto-snapshot is running
if (store.isAutoSnapshotRunning()) {
    System.out.println("Auto-snapshot is active");
}

// Stop snapshotting when shutting down
store.stopAutoSnapshot();
```

### Getting All Keys

```java
InMemoryKeyValueStore<String, Integer> store = new InMemoryKeyValueStore<>();
store.put("a", 1);
store.put("b", 2);
store.put("c", 3);

// Get an unmodifiable snapshot of all keys
Set<String> keys = store.keySet();
System.out.println("Keys: " + keys); // [a, b, c]

// Note: The set is a snapshot and won't reflect later changes
store.put("d", 4);
// keys still contains [a, b, c]
```

## API Reference

### Basic Operations

| Method | Description |
|--------|-------------|
| `put(K key, V value)` | Associates the specified value with the specified key |
| `get(K key)` | Returns the value for the specified key, or null |
| `getOptional(K key)` | Returns an Optional containing the value, or empty Optional |
| `getOrDefault(K key, V defaultValue)` | Returns the value or defaultValue if not found |
| `remove(K key)` | Removes the mapping for the specified key |
| `containsKey(K key)` | Returns true if the store contains the specified key |
| `size()` | Returns the number of key-value mappings |
| `isEmpty()` | Returns true if the store is empty |
| `clear()` | Removes all mappings |
| `keySet()` | Returns an unmodifiable snapshot of all keys |

### Atomic Operations

| Method | Description |
|--------|-------------|
| `putIfAbsent(K key, V value)` | Associates value with key only if not already present |
| `putIfAbsent(K key, V value, long ttlSeconds)` | Same with TTL |
| `computeIfAbsent(K key, Function mapper)` | Computes value if key is absent |
| `computeIfAbsent(K key, Function mapper, long ttlSeconds)` | Same with TTL |
| `computeIfPresent(K key, BiFunction mapper)` | Computes new value if key is present; can remove entry by returning null |

### Multi-Version and Causal Operations

| Method | Description |
|--------|-------------|
| `put(K key, V value, VectorClock observedClock)` | Writes with an explicit causal base; merges it and increments the current node |
| `put(K key, V value, long ttlSeconds, VectorClock observedClock)` | Same, with TTL |
| `getVectorClock(K key)` | Returns the latest retained vector clock for a key |
| `getConflicts(K key)` | Returns all retained versions, including concurrent branches |
| `getVersion(K key)` | Returns the latest optimistic-lock version, or 0 when absent |
| `putIfVersion(K key, V value, long expectedVersion)` | Applies the write only when the version matches |
| `compareAndSet(K key, V expectedValue, V newValue)` | Applies the write only when the current value matches |
| `resolveConflict(K key, V resolvedValue, ResolutionStrategy strategy)` | Collapses a conflict with `LAST_WRITE_WINS`, `MAX_MERGE`, or `MANUAL` |
| `getMetrics()` | Returns counters for gets, puts, hits, misses, deletes, evictions, and conflicts |

### TTL Operations

| Method | Description |
|--------|-------------|
| `put(K key, V value, long ttlSeconds)` | Associates value with TTL in seconds |
| `getRemainingTTL(K key)` | Returns remaining TTL in seconds, or -1 if no TTL |
| `hasTTL(K key)` | Returns true if key has TTL set |
| `setDefaultTTL(long ttlSeconds)` | Sets default TTL for future puts |
| `removeExpired()` | Manually removes all expired entries |
| `startCleaner()` | Starts background cleaner thread |
| `stopCleaner()` | Stops background cleaner thread |
| `isCleanerRunning()` | Checks if cleaner is active |
| `shutdown()` | Stops all background threads |

### Memory Metrics

| Method | Description |
|--------|-------------|
| `getEstimatedUsedBytes()` / `getCurrentSizeBytes()` | Approximate bytes currently accounted |
| `getMaxMemoryBytes()` | Configured soft byte limit |
| `getKeyCount()` | Keys currently tracked by the memory manager |
| `getMemoryPressure()` | Percentage of the soft limit currently used |
| `getMetrics()` | Operation counters, including evictions |

### Persistence Operations

| Method | Description |
|--------|-------------|
| `saveToFile(String filePath)` | Saves the store to a JSON file atomically, then truncates the WAL |
| `loadFromFile(String filePath)` | Loads the store from a JSON file (overwrites) and replays the WAL |
| `loadFromFile(String filePath, boolean merge)` | Loads with option to merge with existing data and replay the WAL |
| `enableWAL(String/Path walPath)` | Opens a WAL and replays existing records |
| `recoverFromWAL()` / `replayWAL()` | Replays the attached WAL (idempotent) |
| `truncateWAL()` | Resets the WAL to zero bytes |
| `disableWAL()` | Closes and detaches the WAL |
| `getWALPath()` | Returns the active WAL path, or null |

### Auto-Snapshot Operations

| Method | Description |
|--------|-------------|
| `startAutoSnapshot(String filePath, long intervalSeconds)` | Starts periodic snapshots |
| `stopAutoSnapshot()` | Stops the auto-snapshot thread |
| `isAutoSnapshotRunning()` | Returns true if auto-snapshot is active |

## Running Tests

The project includes comprehensive JUnit tests covering:

- Basic CRUD operations
- Null handling
- Atomic operations and optimistic concurrency
- Concurrency scenarios
- Vector-clock causality: sequential updates merge, concurrent branches conflict
- Conflict resolution strategies (`LAST_WRITE_WINS`, `MAX_MERGE`, `MANUAL`)
- TTL, memory limits, weak references, and metrics
- Memory-manager O(1) LRU order, `touch` promotion, high-volume eviction, and concurrent
  register/evict consistency
- Persistence (save/load/merge)
- WAL persistence for `put`, `remove`, and `resolveConflict`; full restart recovery without a
  snapshot; snapshot-driven truncation; malformed/partial-tail tolerance; conditional and
  batch mutation replay; TTL and vector-clock metadata recovery
- Auto-snapshot functionality
- Edge cases and error handling

```bash
mvn test
```

## Thread Safety

All operations are thread-safe:

- **Read operations**: Non-blocking, using `ConcurrentHashMap`'s lock-free reads
- **Write operations**: Use `ConcurrentHashMap`'s internal locking for thread safety
- **Atomic operations**: `putIfAbsent` and `computeIfAbsent` are atomic
- **Auto-snapshot**: Uses a dedicated single-thread executor with proper synchronization
- **WAL**: Appends and snapshot truncation are serialized by one persistence lock; the WAL
  channel itself serializes writes and forces each record. Recovery applies records through
  the same thread-safe map and suppresses recursive WAL logging.

## Error Handling

The store uses `StorePersistenceException` for all persistence-related errors:

```java
try {
    store.saveToFile("data.json");
} catch (StorePersistenceException e) {
    System.err.println("Failed to save: " + e.getMessage());
    if (e.getCause() != null) {
        e.getCause().printStackTrace();
    }
}
```

Common scenarios that throw `StorePersistenceException`:

- File cannot be written (permission denied, disk full)
- File cannot be read (permission denied)
- JSON parsing fails (corrupted file)
- Loaded data contains null keys
- A WAL cannot be opened, replayed, or truncated

If a WAL append itself fails after an in-memory mutation has already linearized, the mutator
throws `IllegalStateException` rather than silently acknowledging a non-durable write.

## Null Handling

- **Null keys**: Not allowed, will throw `IllegalArgumentException`
- **Null values**: Not allowed (due to `ConcurrentHashMap` limitations), will throw `IllegalArgumentException`

> ⚠️ **Note**: `ConcurrentHashMap` does not support null keys or values. If you need to represent "no value", consider using an optional wrapper or a sentinel value.

## Dependencies

- **Gson 2.10.1**: JSON serialization
- **JUnit Jupiter 5.10.0**: Testing framework
- **Awaitility 4.2.0**: Async testing support

## License

This project is part of the Java Assignments repository for educational purposes.
