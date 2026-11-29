package com.example.store;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.ref.WeakReference;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * A production-grade, thread-safe in-memory key-value store that explores
 * <strong>advanced concurrency patterns</strong>, <strong>memory management</strong>,
 * and <strong>distributed-systems concepts</strong> (eventual consistency, conflict
 * resolution via vector clocks) on top of a {@link ConcurrentHashMap} base.
 *
 * <h2>Feature map</h2>
 * <ul>
 *   <li><b>Optimistic locking</b> &mdash; every entry carries a monotonic {@code version};
 *       {@link #putIfVersion(Object, Object, long)} only applies a write if the caller's
 *       expected version matches (the classic "check-and-set" used by etcd/Consul).</li>
 *   <li><b>Compare-and-swap</b> &mdash; {@link #compareAndSet(Object, Object, Object)} updates
 *       a value only if it currently equals an expected value, using
 *       {@link ConcurrentHashMap#compute(Object, java.util.function.BiFunction)} for atomicity.</li>
 *   <li><b>Batch atomicity</b> &mdash; {@link #putAll(Map)} and {@link #getAll(Set)} operate
 *       per-key with minimal locking so no other keys are blocked.</li>
 *   <li><b>Vector clocks</b> &mdash; each entry stores a {@link VectorClock} so concurrent writes
 *       from different "nodes" (threads) can be detected as conflicts and reconciled.</li>
 *   <li><b>Memory budget</b> &mdash; a soft byte limit with LRU eviction and optional weak references.</li>
 *   <li><b>Observability</b> &mdash; {@link StoreMetrics} counters plus slow-operation WARNING logs.</li>
 *   <li><b>Type-safe persistence</b> &mdash; Gson with a custom {@link EntryTypeAdapterFactory}
 *       and mandatory {@code TypeToken}s for complex generic values (e.g. {@code List<User>}).</li>
 * </ul>
 *
 * <h2>Concurrency model</h2>
 * <p>The backing map is {@code ConcurrentHashMap<K, List<Entry<V>>>}. The list normally holds a
 * single version; when a write <em>conflicts</em> with an existing version (their vector clocks are
 * concurrent) the store keeps <em>both</em> versions so the conflict is observable and resolvable.
 * Every mutation goes through {@link ConcurrentHashMap#compute(Object, BiFunction)} which gives us
 * per-key atomicity without locking the whole map.</p>
 *
 * @param <K> the type of keys maintained by this store
 * @param <V> the type of mapped values
 * @author Java Assignments Team
 * @version 4.0
 */
public class InMemoryKeyValueStore<K, V> {

    private static final Logger LOGGER = Logger.getLogger(InMemoryKeyValueStore.class.getName());
    private static final long NO_TTL = -1L;
    private static final long DEFAULT_CLEANER_INTERVAL_SECONDS = 60L;

    /**
     * Backing store: key -> list of versions (normally one; multiple on conflict).
     * Lists are small and replaced wholesale inside {@code compute}, so they need not be concurrent.
     */
    private final ConcurrentHashMap<K, List<Entry<V>>> store;

    /** Gson {@code Type} used for persistence; carries the full generic shape for correct deserialization. */
    private final Type typeToken;

    /** Expected value type for deserialization validation (null when erased / unknown). */
    private final Type valueType;

    /** Per-"node" (thread) logical clocks for vector-clock causality tracking. */
    private final ConcurrentHashMap<String, Long> nodeCounters = new ConcurrentHashMap<>();

    /** Single Gson instance shared for serialization, sizing and persistence. */
    private volatile Gson gson;

    /** Memory policy collaborator. */
    private final MemoryManager<K, V> memoryManager;

    /** Operation metrics. */
    private final StoreMetrics metrics = new StoreMetrics();

    /** Custom Gson type adapters registered by the caller. */
    private final Map<Type, Object> customAdapters = new ConcurrentHashMap<>();

    /** Soft memory limit in bytes. */
    private final long maxMemoryBytes;

    /** Store-wide default: should values be kept in {@link WeakReference}s? */
    private volatile boolean useWeakReferences;

    private volatile ScheduledExecutorService snapshotExecutor;
    private volatile ScheduledExecutorService cleanerExecutor;
    private final ExecutorService replicationExecutor =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "StoreReplicationThread");
                t.setDaemon(true);
                return t;
            });

    private final Object snapshotLock = new Object();
    private final Object cleanerLock = new Object();

    private volatile long defaultTTLSeconds = NO_TTL;
    private volatile long cleanerIntervalSeconds;

    // ==================== Constructors ====================

    /** Default store: 100&nbsp;MB soft limit, strong references, 60&nbsp;s cleaner. */
    public InMemoryKeyValueStore() {
        this(DEFAULT_CLEANER_INTERVAL_SECONDS);
    }

    /** Store with a custom cleaner interval; default memory policy. */
    public InMemoryKeyValueStore(long cleanerIntervalSeconds) {
        this(MemoryManager.DEFAULT_MAX_MEMORY_BYTES, false, cleanerIntervalSeconds);
    }

    /** Store with an explicit soft memory limit and weak-reference toggle (default cleaner). */
    public InMemoryKeyValueStore(long maxMemoryBytes, boolean useWeakReferences) {
        this(maxMemoryBytes, useWeakReferences, DEFAULT_CLEANER_INTERVAL_SECONDS);
    }

    /** Fully configured store. */
    public InMemoryKeyValueStore(long maxMemoryBytes, boolean useWeakReferences, long cleanerIntervalSeconds) {
        this.store = new ConcurrentHashMap<>();
        this.typeToken = new TypeToken<Map<K, List<Entry<V>>>>() {}.getType();
        this.valueType = null;
        this.maxMemoryBytes = maxMemoryBytes;
        this.useWeakReferences = useWeakReferences;
        this.cleanerIntervalSeconds = cleanerIntervalSeconds;
        this.gson = buildGson();
        this.memoryManager = new MemoryManager<>(maxMemoryBytes, useWeakReferences, this.gson);
    }

    /**
     * Store constructed with an explicit {@code TypeToken} so complex generic values
     * (e.g. {@code Map<String, List<User>>}) round-trip correctly through Gson.
     */
    public InMemoryKeyValueStore(TypeToken<? extends Map<K, List<Entry<V>>>> typeToken) {
        this(typeToken, DEFAULT_CLEANER_INTERVAL_SECONDS);
    }

    /** TypeToken store with a custom cleaner interval. */
    public InMemoryKeyValueStore(TypeToken<? extends Map<K, List<Entry<V>>>> typeToken, long cleanerIntervalSeconds) {
        this.store = new ConcurrentHashMap<>();
        this.typeToken = typeToken.getType();
        this.valueType = extractValueType(this.typeToken);
        this.maxMemoryBytes = MemoryManager.DEFAULT_MAX_MEMORY_BYTES;
        this.useWeakReferences = false;
        this.cleanerIntervalSeconds = cleanerIntervalSeconds;
        this.gson = buildGson();
        this.memoryManager = new MemoryManager<>(maxMemoryBytes, useWeakReferences, this.gson);
    }

    /**
     * Store built from a value {@link Class}. This is the "type-erasure guard": complex generic
     * types (collections, maps, arrays) cannot be reified at runtime, so we <strong>refuse</strong>
     * to build a store for them without a proper {@code TypeToken} and explain why.
     *
     * @param valueClass the runtime class of {@code V}
     * @throws IllegalArgumentException if {@code valueClass} is a collection, map or array
     */
    public InMemoryKeyValueStore(Class<?> valueClass) {
        this.store = new ConcurrentHashMap<>();
        this.typeToken = new TypeToken<Map<K, List<Entry<V>>>>() {}.getType();
        this.valueType = valueClass;
        this.maxMemoryBytes = MemoryManager.DEFAULT_MAX_MEMORY_BYTES;
        this.useWeakReferences = false;
        this.cleanerIntervalSeconds = DEFAULT_CLEANER_INTERVAL_SECONDS;
        if (isComplexGenericType(valueClass)) {
            throw new IllegalArgumentException(
                    "Cannot safely infer the generic type for '" + valueClass.getName() + "' due to Java type erasure. "
                    + "Complex types (Collection/Map/array) REQUIRE an explicit TypeToken, e.g. "
                    + "new InMemoryKeyValueStore<>(new TypeToken<Map<String, List<User>>>() {})");
        }
        this.gson = buildGson();
        this.memoryManager = new MemoryManager<>(maxMemoryBytes, useWeakReferences, this.gson);
    }

    // ==================== Gson / serialization setup ====================

    private Gson buildGson() {
        GsonBuilder builder = new GsonBuilder().setPrettyPrinting();
        // The Entry adapter is what lets us transparently serialize strong OR weak-referenced values.
        builder.registerTypeAdapterFactory(new EntryTypeAdapterFactory());
        for (Map.Entry<Type, Object> e : customAdapters.entrySet()) {
            builder.registerTypeAdapter(e.getKey(), e.getValue());
        }
        return builder.create();
    }

    /** Registers a custom Gson serializer/deserializer (e.g. for {@code Instant}, {@code BigDecimal}). */
    public void registerTypeAdapter(Type type, Object adapter) {
        customAdapters.put(type, adapter);
        this.gson = buildGson();
        this.memoryManager.setSizingGson(this.gson);
    }

    // ==================== TTL Configuration ====================

    public void setDefaultTTL(long ttlSeconds) {
        this.defaultTTLSeconds = ttlSeconds > 0 ? ttlSeconds : NO_TTL;
    }

    public long getDefaultTTL() {
        return defaultTTLSeconds;
    }

    public void setCleanerInterval(long intervalSeconds) {
        if (intervalSeconds > 0) {
            this.cleanerIntervalSeconds = intervalSeconds;
        }
    }

    /** Enables or disables weak-reference storage for subsequently created entries. */
    public void setUseWeakReferences(boolean useWeakReferences) {
        this.useWeakReferences = useWeakReferences;
    }

    public boolean isUsingWeakReferences() {
        return useWeakReferences;
    }

    // ==================== Basic CRUD Operations ====================

    /**
     * Maps {@code key} to {@code value} (with default TTL if configured).
     * On a conflict with an existing version (concurrent vector clock) the new version is
     * retained alongside the old one for later resolution.
     *
     * @return the previous value, or null if the key was absent
     */
    public V put(K key, V value) {
        return put(key, value, defaultTTLSeconds);
    }

    public V put(K key, V value, long ttlSeconds) {
        validateNotNull(key, "Key");
        validateNotNull(value, "Value");
        return putInternal(key, value, ttlSeconds, observedClock(key));
    }

    /**
     * Writes a value using a caller-supplied causal context. The context is merged with
     * the writer's node counter and then incremented before insertion. Two replicas that
     * pass the same base context from different nodes therefore produce <em>concurrent</em>
     * clocks, and both versions are retained for conflict resolution.
     *
     * <p>Ordinary {@link #put(Object, Object)} calls obtain the context from the store
     * immediately before the write; this overload is intended for callers that already
     * know which causal state they observed (for example a replication client).</p>
     *
     * @param observedClock the causal state observed by the writer (must not be null)
     */
    public V put(K key, V value, VectorClock observedClock) {
        return put(key, value, defaultTTLSeconds, observedClock);
    }

    /**
     * Clock-aware variant of {@link #put(Object, Object, long)}.
     */
    public V put(K key, V value, long ttlSeconds, VectorClock observedClock) {
        validateNotNull(key, "Key");
        validateNotNull(value, "Value");
        validateNotNull(observedClock, "ObservedClock");
        return putInternal(key, value, ttlSeconds, observedClock);
    }

    private V putInternal(K key, V value, long ttlSeconds, VectorClock observedClock) {
        long start = System.nanoTime();
        try {
            final long now = System.currentTimeMillis();
            final String nodeId = Thread.currentThread().getName();
            final Long expiresAt = ttlSeconds > 0
                    ? now + TimeUnit.SECONDS.toMillis(ttlSeconds) : null;

            final V[] previous = (V[]) new Object[1];
            final boolean[] applied = {false};
            store.compute(key, (k, versions) -> {
                Entry<V> currentLatest = versions == null || versions.isEmpty() ? null : latest(versions);
                Entry<V> e = new Entry<>(value, expiresAt,
                        currentLatest == null ? 1L : currentLatest.getVersion() + 1, now,
                        nextClock(nodeId, observedClock), useWeakReferences);

                final boolean[] conflicted = {false};
                List<Entry<V>> merged = mergeWrite(versions, e, applied, conflicted);
                if (applied[0]) {
                    previous[0] = currentLatest == null ? null : currentLatest.getValue();
                    if (conflicted[0]) {
                        metrics.incrementConflicts();
                    } else {
                        metrics.incrementPuts();
                    }
                } else {
                    previous[0] = currentLatest == null ? null : currentLatest.getValue();
                }
                return merged;
            });
            if (applied[0]) {
                memoryManager.registerInsert(key, value, now);
                memoryManager.enforceLimit(this::removeKeyForEviction);
            }
            return previous[0];
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "put", key);
        }
    }

    public V get(K key) {
        long start = System.nanoTime();
        metrics.incrementGets(); // count every read attempt (hit or miss) for observability
        try {
            List<Entry<V>> versions = store.get(key);
            if (versions == null || versions.isEmpty()) {
                return null;
            }
            Entry<V> latest = latest(versions);
            if (latest.isExpired()) {
                store.remove(key, versions);
                memoryManager.unregister(key);
                return null;
            }
            V val = latest.getValue();
            if (val == null) {
                // Weak reference reclaimed by GC -> treat as a miss and prune the entry.
                store.compute(key, (k, vers) -> {
                    if (vers == null) return null;
                    List<Entry<V>> filtered = vers.stream()
                            .filter(en -> en.getValue() != null)
                            .collect(Collectors.toList());
                    return filtered.isEmpty() ? null : filtered;
                });
                memoryManager.unregister(key);
                return null;
            }
            latest.touch();
            memoryManager.touch(key, System.currentTimeMillis());
            return val;
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "get", key);
        }
    }

    public Optional<V> getOptional(K key) {
        return Optional.ofNullable(get(key));
    }

    public V getOrDefault(K key, V defaultValue) {
        validateNotNull(defaultValue, "DefaultValue");
        V value = get(key);
        return value != null ? value : defaultValue;
    }

    public long getRemainingTTL(K key) {
        List<Entry<V>> versions = store.get(key);
        if (versions == null || versions.isEmpty()) {
            return -1;
        }
        Entry<V> latest = latest(versions);
        if (latest.isExpired()) {
            store.remove(key, versions);
            memoryManager.unregister(key);
            return -1;
        }
        return latest.getRemainingTTLSeconds();
    }

    public boolean hasTTL(K key) {
        List<Entry<V>> versions = store.get(key);
        if (versions == null || versions.isEmpty()) {
            return false;
        }
        Entry<V> latest = latest(versions);
        if (latest.isExpired()) {
            store.remove(key, versions);
            memoryManager.unregister(key);
            return false;
        }
        return latest.hasTTL();
    }

    public boolean remove(K key) {
        long start = System.nanoTime();
        try {
            List<Entry<V>> versions = store.remove(key);
            if (versions == null || versions.isEmpty()) {
                return false;
            }
            boolean hadValid = hasValid(versions);
            if (hadValid) {
                metrics.incrementDeletes();
            }
            memoryManager.unregister(key);
            return hadValid;
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "remove", key);
        }
    }

    public boolean containsKey(K key) {
        List<Entry<V>> versions = store.get(key);
        if (versions == null || versions.isEmpty()) {
            return false;
        }
        if (!hasValid(versions)) {
            store.remove(key, versions);
            memoryManager.unregister(key);
            return false;
        }
        return true;
    }

    // ==================== Task 1: Advanced Concurrency ====================

    /**
     * Optimistic concurrency control. Applies the write only if the entry's current version
     * equals {@code expectedVersion}, bumping the version on success. Equivalent to the
     * check-and-set loops used by transactional KV stores.
     *
     * @return true if the version matched and the value was updated
     */
    public boolean putIfVersion(K key, V value, long expectedVersion) {
        long start = System.nanoTime();
        validateNotNull(key, "Key");
        validateNotNull(value, "Value");
        try {
            final long now = System.currentTimeMillis();
            final String nodeId = Thread.currentThread().getName();
            final Long expiresAt = defaultTTLSeconds > 0
                    ? now + TimeUnit.SECONDS.toMillis(defaultTTLSeconds) : null;
            final boolean[] ok = {false};
            store.compute(key, (k, versions) -> {
                if (versions == null || versions.isEmpty()) {
                    return null; // nothing to compare against -> version mismatch
                }
                Entry<V> latest = latest(versions);
                if (latest.getVersion() != expectedVersion) {
                    return versions; // version drift -> reject
                }
                ok[0] = true;
                Entry<V> e = new Entry<>(value, expiresAt, expectedVersion + 1, now,
                        nextClock(nodeId, maxClock(activeVersions(versions))), useWeakReferences);
                metrics.incrementPuts();
                return List.of(e);
            });
            if (ok[0]) {
                memoryManager.registerInsert(key, value, now);
                memoryManager.enforceLimit(this::removeKeyForEviction);
            }
            return ok[0];
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "putIfVersion", key);
        }
    }

    /**
     * Classic compare-and-swap. Updates the value only if it currently equals
     * {@code expectedValue}. Atomicity comes from {@link ConcurrentHashMap#compute(Object, BiFunction)}.
     *
     * @return true if the value matched and was swapped
     */
    public boolean compareAndSet(K key, V expectedValue, V newValue) {
        long start = System.nanoTime();
        validateNotNull(key, "Key");
        validateNotNull(newValue, "NewValue");
        try {
            final long now = System.currentTimeMillis();
            final String nodeId = Thread.currentThread().getName();
            final Long expiresAt = defaultTTLSeconds > 0
                    ? now + TimeUnit.SECONDS.toMillis(defaultTTLSeconds) : null;
            final boolean[] ok = {false};
            store.compute(key, (k, versions) -> {
                if (versions == null || versions.isEmpty()) {
                    return null;
                }
                Entry<V> latest = latest(versions);
                V current = latest.getValue();
                if (current == null ? expectedValue != null : !current.equals(expectedValue)) {
                    return versions; // value mismatch -> reject
                }
                ok[0] = true;
                Entry<V> e = new Entry<>(newValue, expiresAt, latest.getVersion() + 1, now,
                        nextClock(nodeId, maxClock(activeVersions(versions))), useWeakReferences);
                metrics.incrementPuts();
                return List.of(e);
            });
            if (ok[0]) {
                memoryManager.registerInsert(key, newValue, now);
                memoryManager.enforceLimit(this::removeKeyForEviction);
            }
            return ok[0];
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "compareAndSet", key);
        }
    }

    /**
     * Atomically inserts many entries. Each key is swapped atomically via {@code compute}; because
     * keys are independent there is no global lock, yet no caller ever observes a corrupt (half-built)
     * value for any single key.
     */
    public void putAll(Map<K, V> entries) {
        long start = System.nanoTime();
        validateNotNull(entries, "Entries");
        try {
            final long now = System.currentTimeMillis();
            final String nodeId = Thread.currentThread().getName();
            final Long expiresAt = defaultTTLSeconds > 0
                    ? now + TimeUnit.SECONDS.toMillis(defaultTTLSeconds) : null;
            for (Map.Entry<K, V> e : entries.entrySet()) {
                K key = e.getKey();
                V value = e.getValue();
                validateNotNull(key, "Key");
                validateNotNull(value, "Value");
                final VectorClock observed = observedClock(key);
                store.compute(key, (k, versions) -> {
                    Entry<V> currentLatest = versions == null || versions.isEmpty() ? null : latest(versions);
                    Entry<V> nv = new Entry<>(value, expiresAt,
                            currentLatest == null ? 1L : currentLatest.getVersion() + 1, now,
                            nextClock(nodeId, observed), useWeakReferences);

                    final boolean[] applied = {false};
                    final boolean[] conflicted = {false};
                    List<Entry<V>> merged = mergeWrite(versions, nv, applied, conflicted);
                    if (applied[0]) {
                        if (conflicted[0]) {
                            metrics.incrementConflicts();
                        } else {
                            metrics.incrementPuts();
                        }
                    }
                    return merged;
                });
                memoryManager.registerInsert(key, value, now);
            }
            memoryManager.enforceLimit(this::removeKeyForEviction);
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "putAll", null);
        }
    }

    /**
     * Returns a snapshot map of the requested keys. Missing (or expired/collected) keys are omitted.
     * Each key is read independently, so other keys are never blocked.
     */
    public Map<K, V> getAll(Set<K> keys) {
        long start = System.nanoTime();
        validateNotNull(keys, "Keys");
        try {
            Map<K, V> result = new HashMap<>();
            for (K key : keys) {
                V v = get(key);
                if (v != null) {
                    result.put(key, v);
                }
            }
            return result;
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "getAll", null);
        }
    }

    // ==================== Task 3: Distributed Systems ====================

    /** @return every retained version of {@code key} (with its vector clock) for manual resolution. */
    public List<Entry<V>> getConflicts(K key) {
        List<Entry<V>> versions = store.get(key);
        if (versions == null || versions.isEmpty()) {
            return List.of();
        }
        return List.copyOf(versions);
    }

    /** Returns the latest vector clock for a key, or an empty clock if absent. */
    public VectorClock getVectorClock(K key) {
        List<Entry<V>> versions = store.get(key);
        if (versions == null || versions.isEmpty()) {
            return new VectorClock();
        }
        return latest(versions).getVectorClock();
    }

    /** Returns the latest optimistic-lock version for a key, or 0 if absent. */
    public long getVersion(K key) {
        List<Entry<V>> versions = store.get(key);
        if (versions == null || versions.isEmpty()) {
            return 0;
        }
        return latest(versions).getVersion();
    }

    /**
     * Collapses a conflict on {@code key} to a single resolved value using the given strategy.
     */
    public void resolveConflict(K key, V resolvedValue, ResolutionStrategy strategy) {
        validateNotNull(key, "Key");
        validateNotNull(resolvedValue, "ResolvedValue");
        validateNotNull(strategy, "ResolutionStrategy");
        final long now = System.currentTimeMillis();
        final String nodeId = Thread.currentThread().getName();
        store.compute(key, (k, versions) -> {
            if (versions == null || versions.isEmpty()) {
                return null;
            }
            Entry<V> latest = latest(versions);
            Entry<V> resolved;
            if (strategy instanceof ResolutionStrategy.LastWriteWins) {
                Entry<V> newest = versions.stream()
                        .max(Comparator.comparingLong(Entry::getLastWriteMillis)).orElse(latest);
                resolved = new Entry<>(newest.getValue(), newest.getExpiresAtEpochMillis(),
                        newest.getVersion() + 1, now,
                        nextClock(nodeId, maxClock(activeVersions(versions))), useWeakReferences);
            } else if (strategy instanceof ResolutionStrategy.MaxMerge) {
                resolved = new Entry<>(resolvedValue, latest.getExpiresAtEpochMillis(),
                        latest.getVersion() + 1, now,
                        nextClock(nodeId, maxClock(activeVersions(versions))), useWeakReferences);
            } else { // MANUAL
                resolved = new Entry<>(resolvedValue, latest.getExpiresAtEpochMillis(),
                        latest.getVersion() + 1, now,
                        nextClock(nodeId, maxClock(activeVersions(versions))), useWeakReferences);
            }
            metrics.incrementPuts();
            return List.of(resolved);
        });
        memoryManager.registerInsert(key, resolvedValue, now);
        memoryManager.enforceLimit(this::removeKeyForEviction);
    }

    /**
     * Simulates asynchronous replication of a value to another "node". The actual transport is
     * faked by logging on a background executor; this models the fire-and-forget replication used
     * by eventually-consistent systems.
     */
    public void replicateTo(K key, V value, String targetNodeId) {
        validateNotNull(key, "Key");
        validateNotNull(value, "Value");
        validateNotNull(targetNodeId, "TargetNodeId");
        replicationExecutor.submit(() -> {
            try {
                Thread.sleep(1); // stand in for network latency
                LOGGER.info(() -> "Replicated key='" + key + "' to node='" + targetNodeId
                        + "' (async eventual-consistency simulation)");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    // ==================== Atomic Operations (TTL-aware) ====================

    public V putIfAbsent(K key, V value) {
        return putIfAbsent(key, value, defaultTTLSeconds);
    }

    public V putIfAbsent(K key, V value, long ttlSeconds) {
        long start = System.nanoTime();
        validateNotNull(key, "Key");
        validateNotNull(value, "Value");
        try {
            final long now = System.currentTimeMillis();
            final String nodeId = Thread.currentThread().getName();
            final Long expiresAt = ttlSeconds > 0 ? now + TimeUnit.SECONDS.toMillis(ttlSeconds) : null;
            final V[] result = (V[]) new Object[1];
            store.compute(key, (k, versions) -> {
                if (versions == null || versions.isEmpty() || allExpired(versions)) {
                    Entry<V> e = new Entry<>(value, expiresAt, 1L, now,
                            nextClock(nodeId, new VectorClock()), useWeakReferences);
                    result[0] = null;
                    metrics.incrementPuts();
                    return List.of(e);
                }
                result[0] = latest(versions).getValue();
                return versions;
            });
            if (result[0] == null) {
                memoryManager.registerInsert(key, value, now);
                memoryManager.enforceLimit(this::removeKeyForEviction);
            }
            return result[0];
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "putIfAbsent", key);
        }
    }

    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
        return computeIfAbsent(key, mappingFunction, defaultTTLSeconds);
    }

    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction, long ttlSeconds) {
        long start = System.nanoTime();
        validateNotNull(key, "Key");
        if (mappingFunction == null) {
            throw new NullPointerException("Mapping function cannot be null.");
        }
        try {
            final long now = System.currentTimeMillis();
            final String nodeId = Thread.currentThread().getName();
            final V[] result = (V[]) new Object[1];
            final boolean[] inserted = {false};
            store.compute(key, (k, versions) -> {
                if (versions == null || versions.isEmpty() || allExpired(versions)) {
                    V nv = mappingFunction.apply(key);
                    validateNotNull(nv, "Computed value");
                    Long expiresAt = ttlSeconds > 0 ? now + TimeUnit.SECONDS.toMillis(ttlSeconds) : null;
                    Entry<V> e = new Entry<>(nv, expiresAt, 1L, now,
                            nextClock(nodeId, new VectorClock()), useWeakReferences);
                    result[0] = nv;
                    inserted[0] = true;
                    metrics.incrementPuts();
                    return List.of(e);
                }
                result[0] = latest(versions).getValue();
                return versions;
            });
            if (inserted[0]) {
                memoryManager.registerInsert(key, result[0], now);
                memoryManager.enforceLimit(this::removeKeyForEviction);
            }
            return result[0];
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "computeIfAbsent", key);
        }
    }

    public V computeIfPresent(K key, BiFunction<? super K, ? super V, ? extends V> remappingFunction) {
        long start = System.nanoTime();
        validateNotNull(key, "Key");
        if (remappingFunction == null) {
            throw new NullPointerException("Remapping function cannot be null.");
        }
        try {
            final long now = System.currentTimeMillis();
            final String nodeId = Thread.currentThread().getName();
            final V[] result = (V[]) new Object[1];
            store.compute(key, (k, versions) -> {
                if (versions == null || versions.isEmpty() || allExpired(versions)) {
                    result[0] = null;
                    return null;
                }
                Entry<V> latest = latest(versions);
                V nv = remappingFunction.apply(key, latest.getValue());
                if (nv == null) {
                    result[0] = null;
                    metrics.incrementDeletes();
                    return null;
                }
                validateNotNull(nv, "Remapped value");
                Entry<V> e = new Entry<>(nv, latest.getExpiresAtEpochMillis(), latest.getVersion() + 1, now,
                        nextClock(nodeId, maxClock(activeVersions(versions))), useWeakReferences);
                result[0] = nv;
                metrics.incrementPuts();
                return List.of(e);
            });
            if (result[0] != null) {
                memoryManager.registerInsert(key, result[0], now);
                memoryManager.enforceLimit(this::removeKeyForEviction);
            }
            return result[0];
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "computeIfPresent", key);
        }
    }

    // ==================== Store Management ====================

    public Set<K> keySet() {
        removeExpired();
        return Set.copyOf(store.keySet());
    }

    public int size() {
        int count = 0;
        for (List<Entry<V>> versions : store.values()) {
            if (hasValid(versions)) {
                count++;
            }
        }
        return count;
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    public void clear() {
        store.clear();
        memoryManager.reset();
    }

    public int removeExpired() {
        int removed = 0;
        for (Map.Entry<K, List<Entry<V>>> e : store.entrySet()) {
            List<Entry<V>> filtered = e.getValue().stream()
                    .filter(v -> !v.isExpired() && v.getValue() != null)
                    .collect(Collectors.toList());
            if (filtered.isEmpty()) {
                if (store.remove(e.getKey()) != null) {
                    removed++;
                    memoryManager.unregister(e.getKey());
                }
            } else if (filtered.size() != e.getValue().size()) {
                store.put(e.getKey(), filtered);
            }
        }
        return removed;
    }

    // ==================== Task 4: Observability ====================

    /** @return a summary of all operation counters and slow-operation counts. */
    public Map<String, Long> getMetrics() {
        return metrics.getMetrics();
    }

    /** @return current estimated memory usage as a percentage (0-100) of the soft limit. */
    public double getMemoryPressure() {
        return memoryManager.getMemoryPressure();
    }

    public long getEstimatedUsedBytes() {
        return memoryManager.getEstimatedUsedBytes();
    }

    /** Alias for {@link #getEstimatedUsedBytes()} using the common metrics vocabulary. */
    public long getCurrentSizeBytes() {
        return memoryManager.getCurrentSizeBytes();
    }

    /** @return number of keys currently tracked by the memory manager */
    public int getKeyCount() {
        return memoryManager.getKeyCount();
    }

    public long getMaxMemoryBytes() {
        return maxMemoryBytes;
    }

    public void setSlowOperationThresholdMs(long millis) {
        metrics.setSlowOperationThresholdMs(millis);
    }

    public long getSlowOperationThresholdMs() {
        return metrics.getSlowOperationThresholdMs();
    }

    // ==================== Persistence Operations ====================

    public void saveToFile(String filePath) throws StorePersistenceException {
        saveToFile(filePath, true);
    }

    public void saveToFile(String filePath, boolean excludeExpired) throws StorePersistenceException {
        long start = System.nanoTime();
        try (Writer writer = new FileWriter(filePath)) {
            Map<K, List<Entry<V>>> toSave;
            if (excludeExpired) {
                toSave = store.entrySet().stream()
                        .filter(e -> hasValid(e.getValue()))
                        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            } else {
                toSave = new HashMap<>(store);
            }
            gson.toJson(toSave, writer);
        } catch (IOException e) {
            throw new StorePersistenceException("Failed to save store to file: " + filePath, e);
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "saveToFile", null);
        }
    }

    public void loadFromFile(String filePath) throws StorePersistenceException {
        loadFromFile(filePath, false);
    }

    @SuppressWarnings("unchecked")
    public void loadFromFile(String filePath, boolean merge) throws StorePersistenceException {
        File file = new File(filePath);
        if (!file.exists()) {
            return;
        }
        long start = System.nanoTime();
        try (Reader reader = new FileReader(filePath)) {
            Map<K, List<Entry<V>>> loaded = gson.fromJson(reader, typeToken);
            if (loaded != null) {
                validateLoadedTypes(loaded);
                if (!merge) {
                    store.clear();
                    memoryManager.reset();
                }
                for (Map.Entry<K, List<Entry<V>>> e : loaded.entrySet()) {
                    if (e.getKey() == null) {
                        throw new StorePersistenceException(
                                "Loaded data contains null keys, which are not allowed in this store.");
                    }
                    List<Entry<V>> valid = e.getValue() == null ? List.of()
                            : e.getValue().stream()
                                .filter(v -> v != null && v.getValue() != null && !v.isExpired())
                                .collect(Collectors.toList());
                    if (!valid.isEmpty()) {
                        store.put(e.getKey(), valid);
                        memoryManager.registerInsert(e.getKey(), latest(valid).getValue(),
                                System.currentTimeMillis());
                    }
                }
            }
        } catch (JsonSyntaxException e) {
            throw new StorePersistenceException(
                    "Failed to parse JSON from file: " + filePath + ". The file may be corrupted.", e);
        } catch (StorePersistenceException e) {
            throw e;
        } catch (Exception e) {
            throw new StorePersistenceException("Failed to load store from file: " + filePath, e);
        } finally {
            logSlowIfNeeded(System.nanoTime() - start, "loadFromFile", null);
        }
    }

    // ==================== Auto-Snapshot ====================

    public void startAutoSnapshot(String filePath, long intervalSeconds) {
        if (intervalSeconds <= 0) {
            throw new IllegalArgumentException("Interval must be positive.");
        }
        synchronized (snapshotLock) {
            stopAutoSnapshot();
            snapshotExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "StoreAutoSnapshotThread");
                t.setDaemon(true);
                return t;
            });
            snapshotExecutor.scheduleAtFixedRate(() -> {
                try {
                    saveToFile(filePath);
                } catch (StorePersistenceException e) {
                    LOGGER.severe("Auto-snapshot failed: " + e.getMessage());
                }
            }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
        }
    }

    public void stopAutoSnapshot() {
        synchronized (snapshotLock) {
            if (snapshotExecutor != null && !snapshotExecutor.isShutdown()) {
                snapshotExecutor.shutdown();
                try {
                    if (!snapshotExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                        snapshotExecutor.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    snapshotExecutor.shutdownNow();
                    Thread.currentThread().interrupt();
                }
                snapshotExecutor = null;
            }
        }
    }

    public boolean isAutoSnapshotRunning() {
        synchronized (snapshotLock) {
            return snapshotExecutor != null && !snapshotExecutor.isShutdown();
        }
    }

    // ==================== Background Cleaner ====================

    public void startCleaner() {
        synchronized (cleanerLock) {
            stopCleaner();
            cleanerExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "StoreCleanerThread");
                t.setDaemon(true);
                return t;
            });
            cleanerExecutor.scheduleAtFixedRate(
                    this::removeExpired,
                    cleanerIntervalSeconds,
                    cleanerIntervalSeconds,
                    TimeUnit.SECONDS
            );
        }
    }

    public void stopCleaner() {
        synchronized (cleanerLock) {
            if (cleanerExecutor != null && !cleanerExecutor.isShutdown()) {
                cleanerExecutor.shutdown();
                try {
                    if (!cleanerExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                        cleanerExecutor.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    cleanerExecutor.shutdownNow();
                    Thread.currentThread().interrupt();
                }
                cleanerExecutor = null;
            }
        }
    }

    public boolean isCleanerRunning() {
        synchronized (cleanerLock) {
            return cleanerExecutor != null && !cleanerExecutor.isShutdown();
        }
    }

    /** Stops all background threads (snapshot, cleaner, replication). */
    public void shutdown() {
        stopAutoSnapshot();
        stopCleaner();
        replicationExecutor.shutdownNow();
    }

    // ==================== Private Helpers ====================

    /**
     * Returns the active causal context for {@code key}: the element-wise maximum of every
     * retained version's clock. Expired or garbage-collected versions do not contribute.
     */
    private VectorClock observedClock(K key) {
        return maxClock(activeVersions(store.get(key)));
    }

    /** Merges every retained clock into one element-wise maximum clock. */
    private VectorClock maxClock(List<Entry<V>> versions) {
        VectorClock merged = new VectorClock();
        if (versions == null) {
            return merged;
        }
        for (Entry<V> entry : versions) {
            if (entry.getVectorClock() != null) {
                merged = merged.merge(entry.getVectorClock());
            }
        }
        return merged;
    }

    /** @return the versions that can still participate in a write/conflict decision. */
    private List<Entry<V>> activeVersions(List<Entry<V>> versions) {
        if (versions == null || versions.isEmpty()) {
            return List.of();
        }
        List<Entry<V>> active = new ArrayList<>(versions.size());
        for (Entry<V> entry : versions) {
            if (!entry.isExpired() && entry.getValue() != null) {
                active.add(entry);
            }
        }
        return active;
    }

    /**
     * Inserts {@code incoming} into the version list according to causality.
     *
     * <ul>
     *   <li>If the incoming clock dominates an old clock, the old version is superseded and dropped.</li>
     *   <li>If the clocks are concurrent, the old version is retained and the incoming version is appended.</li>
     *   <li>If an old clock dominates the incoming clock, the incoming write is stale and is discarded.</li>
     * </ul>
     *
     * @param applied    set to {@code true} when the incoming version becomes part of the store
     * @param conflicted set to {@code true} when at least one concurrent version was retained
     * @return the replacement version list
     */
    private List<Entry<V>> mergeWrite(List<Entry<V>> versions, Entry<V> incoming,
                                      boolean[] applied, boolean[] conflicted) {
        List<Entry<V>> active = activeVersions(versions);
        if (active.isEmpty()) {
            applied[0] = true;
            return List.of(incoming);
        }

        VectorClock incomingClock = incoming.getVectorClock();
        List<Entry<V>> retained = new ArrayList<>(active.size() + 1);
        boolean concurrent = false;

        for (Entry<V> existing : active) {
            VectorClock existingClock = existing.getVectorClock();
            if (existingClock == null) {
                retained.add(existing);
                concurrent = true;
                continue;
            }
            if (incomingClock.dominates(existingClock)) {
                continue; // incoming supersedes this version
            }
            if (existingClock.dominates(incomingClock)) {
                // The store already has a causally newer version; never resurrect an older write.
                applied[0] = false;
                conflicted[0] = false;
                return active;
            }
            if (incomingClock.equals(existingClock)) {
                continue; // duplicate causal version; replace rather than duplicate the list
            }
            retained.add(existing);
            concurrent = true;
        }

        if (concurrent) {
            retained.add(incoming);
            applied[0] = true;
            conflicted[0] = true;
            return retained;
        }

        applied[0] = true;
        conflicted[0] = false;
        return List.of(incoming);
    }

    /** Builds the next vector clock for the current writer node by merging the observed causal
     * context with the node's monotonic counter. A fresh key starts with an empty context, so the
     * first write is just {@code {nodeId: 1}} (unless that node has already advanced elsewhere). */
    private VectorClock nextClock(String nodeId, VectorClock observed) {
        VectorClock base = observed == null ? new VectorClock() : observed;
        long counter = nodeCounters.compute(nodeId, (id, current) -> {
            long next = current == null ? 1L : current + 1L;
            return Math.max(next, base.getCounter(id) + 1L);
        });
        return base.merge(new VectorClock(Map.of(nodeId, counter)));
    }

    private boolean removeKeyForEviction(K key) {
        List<Entry<V>> removed = store.remove(key);
        if (removed != null && !removed.isEmpty()) {
            memoryManager.unregister(key);
            metrics.incrementEvictions();
            return true;
        }
        return false;
    }

    private Entry<V> latest(List<Entry<V>> versions) {
        Entry<V> best = versions.get(0);
        for (Entry<V> e : versions) {
            if (e.getLastWriteMillis() > best.getLastWriteMillis()) {
                best = e;
            }
        }
        return best;
    }

    private boolean allExpired(List<Entry<V>> versions) {
        if (versions == null || versions.isEmpty()) {
            return true;
        }
        for (Entry<V> e : versions) {
            if (!e.isExpired() && e.getValue() != null) {
                return false;
            }
        }
        return true;
    }

    private boolean hasValid(List<Entry<V>> versions) {
        if (versions == null || versions.isEmpty()) {
            return false;
        }
        for (Entry<V> e : versions) {
            if (!e.isExpired() && e.getValue() != null) {
                return true;
            }
        }
        return false;
    }

    private void validateLoadedTypes(Map<K, List<Entry<V>>> loaded) throws StorePersistenceException {
        if (valueType == null) {
            return; // erased type -> cannot validate
        }
        Class<?> expectedRaw = valueType instanceof Class
                ? (Class<?>) valueType
                : (valueType instanceof ParameterizedType
                    ? (Class<?>) ((ParameterizedType) valueType).getRawType() : null);
        if (expectedRaw == null || expectedRaw == Object.class) {
            return;
        }
        for (Map.Entry<K, List<Entry<V>>> e : loaded.entrySet()) {
            if (e.getValue() == null) {
                continue;
            }
            for (Entry<V> entry : e.getValue()) {
                V val = entry.getValue();
                if (val != null && !expectedRaw.isInstance(val)) {
                    throw new StorePersistenceException(
                            String.valueOf(e.getKey()), expectedRaw, val, val.getClass());
                }
            }
        }
    }

    private static boolean isComplexGenericType(Class<?> type) {
        return Collection.class.isAssignableFrom(type)
                || Map.class.isAssignableFrom(type)
                || type.isArray();
    }

    /** Extracts the value type {@code V} from a {@code Map<K, List<Entry<V>>>} type token. */
    private static Type extractValueType(Type mapType) {
        if (mapType instanceof ParameterizedType) {
            Type value = ((ParameterizedType) mapType).getActualTypeArguments()[1];
            if (value instanceof ParameterizedType) {
                Type entryType = ((ParameterizedType) value).getActualTypeArguments()[0];
                if (entryType instanceof ParameterizedType) {
                    return ((ParameterizedType) entryType).getActualTypeArguments()[0];
                }
            }
        }
        return null;
    }

    private void validateNotNull(Object value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " cannot be null.");
        }
    }

    private void logSlowIfNeeded(long elapsedNanos, String operation, K key) {
        long ms = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        if (ms > metrics.getSlowOperationThresholdMs()) {
            LOGGER.warning(() -> String.format(
                    "SLOW OPERATION: op=%s key=%s durationMs=%d threshold=%dms",
                    operation, String.valueOf(key), ms, metrics.getSlowOperationThresholdMs()));
        }
    }

    // ==================== Entry (per-version wrapper) ====================

    /**
     * One version of a stored value. Effectively immutable: the only field that ever changes is
     * {@code lastAccessMillis} (used for LRU bookkeeping). Values may be held directly (strong
     * reference) or inside a {@link WeakReference} when weak-reference mode is enabled.
     */
    public static class Entry<V> {
        private final V value;
        private final Long expiresAtEpochMillis;
        private final long version;
        private final long lastWriteMillis;
        private final VectorClock vectorClock;
        private final WeakReference<V> weakRef;
        private final boolean useWeakReferences;
        private volatile long lastAccessMillis;

        public Entry(V value, Long expiresAt, long version, long lastWriteMillis,
                     VectorClock vectorClock, boolean useWeakReferences) {
            this.useWeakReferences = useWeakReferences;
            if (useWeakReferences) {
                this.weakRef = new WeakReference<>(value);
                this.value = null;
            } else {
                this.value = value;
                this.weakRef = null;
            }
            this.expiresAtEpochMillis = expiresAt;
            this.version = version;
            this.lastWriteMillis = lastWriteMillis;
            this.vectorClock = vectorClock;
            this.lastAccessMillis = System.currentTimeMillis();
        }

        public V getValue() {
            if (useWeakReferences) {
                return weakRef == null ? null : weakRef.get();
            }
            return value;
        }

        public Long getExpiresAtEpochMillis() {
            return expiresAtEpochMillis;
        }

        public long getVersion() {
            return version;
        }

        public long getLastWriteMillis() {
            return lastWriteMillis;
        }

        public VectorClock getVectorClock() {
            return vectorClock;
        }

        public boolean isExpired() {
            return expiresAtEpochMillis != null && System.currentTimeMillis() > expiresAtEpochMillis;
        }

        public boolean hasTTL() {
            return expiresAtEpochMillis != null;
        }

        public long getRemainingTTLSeconds() {
            if (expiresAtEpochMillis == null) {
                return -1;
            }
            long remaining = expiresAtEpochMillis - System.currentTimeMillis();
            return remaining > 0 ? TimeUnit.MILLISECONDS.toSeconds(remaining) : -1;
        }

        public void touch() {
            this.lastAccessMillis = System.currentTimeMillis();
        }

        public long getLastAccessMillis() {
            return lastAccessMillis;
        }
    }

    // ==================== Gson Entry adapter ====================

    /**
     * Handles (de)serialization of {@link Entry}. The key trick: it always serializes the
     * <em>dereferenced</em> value (so weak-referenced values are written correctly) and rebuilds
     * entries in strong mode on load (a reloaded store should not silently drop values to GC).
     */
    private static final class EntryTypeAdapterFactory implements TypeAdapterFactory {
        @Override
        @SuppressWarnings("unchecked")
        public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            if (type.getRawType() != Entry.class) {
                return null;
            }
            Type valueType = extractValueType(type.getType());
            return (TypeAdapter<T>) new EntryTypeAdapter(gson, valueType);
        }

        private static Type extractValueType(Type type) {
            if (type instanceof ParameterizedType) {
                Type[] args = ((ParameterizedType) type).getActualTypeArguments();
                if (args.length > 0) {
                    return args[0];
                }
            }
            return Object.class;
        }
    }

    private static final class EntryTypeAdapter extends TypeAdapter<Entry> {
        private final Gson gson;
        private final Type valueType;

        EntryTypeAdapter(Gson gson, Type valueType) {
            this.gson = gson;
            this.valueType = valueType;
        }

        @Override
        public void write(JsonWriter out, Entry value) throws IOException {
            JsonObject obj = new JsonObject();
            Object v = value.getValue();
            obj.add("value", v == null ? JsonNull.INSTANCE : gson.toJsonTree(v, valueType));
            obj.add("expiresAtEpochMillis", value.expiresAtEpochMillis == null
                    ? JsonNull.INSTANCE : new JsonPrimitive(value.expiresAtEpochMillis));
            obj.add("version", new JsonPrimitive(value.version));
            obj.add("lastWriteMillis", new JsonPrimitive(value.lastWriteMillis));
            obj.add("vectorClock", gson.toJsonTree(value.vectorClock));
            gson.getAdapter(JsonElement.class).write(out, obj);
        }

        @Override
        public Entry read(JsonReader in) throws IOException {
            JsonElement elem = gson.getAdapter(JsonElement.class).read(in);
            JsonObject obj = elem.getAsJsonObject();
            Object v = obj.has("value") && !obj.get("value").isJsonNull()
                    ? gson.fromJson(obj.get("value"), valueType) : null;
            Long expiresAt = obj.has("expiresAtEpochMillis") && !obj.get("expiresAtEpochMillis").isJsonNull()
                    ? obj.get("expiresAtEpochMillis").getAsLong() : null;
            long version = obj.has("version") ? obj.get("version").getAsLong() : 1L;
            long lastWrite = obj.has("lastWriteMillis") ? obj.get("lastWriteMillis").getAsLong()
                    : System.currentTimeMillis();
            VectorClock vc = obj.has("vectorClock") && !obj.get("vectorClock").isJsonNull()
                    ? gson.fromJson(obj.get("vectorClock"), VectorClock.class) : new VectorClock();
            return new Entry<>(v, expiresAt, version, lastWrite, vc, false);
        }
    }
}
