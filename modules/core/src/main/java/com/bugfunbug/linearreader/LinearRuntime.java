package com.bugfunbug.linearreader;

import com.bugfunbug.linearreader.config.LinearConfig;
import com.bugfunbug.linearreader.linear.DHPregenMonitor;
import com.bugfunbug.linearreader.linear.IdleRecompressor;
import com.bugfunbug.linearreader.linear.LinearRegionFile;
import com.bugfunbug.linearreader.linear.MCAConverter;
import com.bugfunbug.linearreader.linear.BulkMcaConverter;
import com.bugfunbug.linearreader.linear.ZstdSupport;
import com.bugfunbug.linearreader.minecraftapi.ChunkNbtAdapter;
import com.bugfunbug.linearreader.minecraftapi.MinecraftFamily;
import com.bugfunbug.linearreader.minecraftapi.WorldPathResolver;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.server.level.ServerPlayer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.function.IntSupplier;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.concurrent.atomic.LongAdder;

/**
 * Shared runtime/service layer.
 *
 * Loader entrypoints should only bootstrap config and wire lifecycle events into
 * this class. All storage-facing runtime behavior lives here.
 */
public final class LinearRuntime {

    public static final String MOD_ID = "linearreader";
    public static final Logger LOGGER = LogManager.getLogger(MOD_ID);

    private static volatile LinearRuntime INSTANCE;
    private static volatile MinecraftFamily MINECRAFT_FAMILY;
    private static volatile WorldPathResolver WORLD_PATH_RESOLVER;

    /** Absolute paths of pinned region files. Populated from disk on server start. */
    private static final Set<Path> PINNED_PATHS = ConcurrentHashMap.newKeySet();

    /** One IntSupplier per open RegionFileStorage — evicts everything currently evictable, returns count evicted. */
    private static final Set<IntSupplier> STORAGE_CACHES = ConcurrentHashMap.newKeySet();

    /** World root path — set on server start, used by commands and pin persistence. */
    private static volatile Path worldRoot;

    /**
     * The currently running server, tracked independently of any single
     * CommandSourceStack - needed because CommandSourceStack.getServer() can
     * come back null at the very early moment Minecraft builds the client's
     * command tree on join (before spawn), which would otherwise wrongly
     * deny singleplayer-owner access to LinearReader commands at exactly
     * that moment.
     */
    private static volatile MinecraftServer CURRENT_SERVER;

    private static final AtomicInteger FLUSH_THREAD_N = new AtomicInteger(0);
    private static final long INTEGRATED_FLUSH_STARTUP_GRACE_NS = 20_000_000_000L;
    private static final long DEDICATED_FLUSH_STARTUP_GRACE_NS = 5_000_000_000L;

    /**
     * Queue of dirty regions waiting to be flushed.
     * Accessed on the server thread via lifecycle hooks.
     */
    private final Deque<LinearRegionFile> flushQueue = new ArrayDeque<>();

    // O(1) membership check — ArrayDeque.contains() is O(n).
    private final Set<LinearRegionFile> queuedRegions =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final AtomicInteger queuedFlushCount = new AtomicInteger(0);
    private final AtomicInteger inFlightFlushCount = new AtomicInteger(0);

    private ExecutorService flushExecutor;
    private Set<LinearRegionFile> inFlightFlushes = Collections.emptySet();
    private boolean dedicatedServer;
    private int tickCounter;
    private long serverStartNs;

    private LinearRuntime() {}

    public static LinearRuntime install(MinecraftFamily minecraftFamily) {
        Objects.requireNonNull(minecraftFamily, "minecraftFamily");
        ensureEnvironmentCompatibility();

        MINECRAFT_FAMILY = minecraftFamily;
        WORLD_PATH_RESOLVER = minecraftFamily.worldPathResolver();

        LinearRuntime runtime = INSTANCE;
        if (runtime != null) {
            return runtime;
        }

        synchronized (LinearRuntime.class) {
            runtime = INSTANCE;
            if (runtime == null) {
                runtime = new LinearRuntime();
                INSTANCE = runtime;
                DHPregenMonitor.install();
                LOGGER.info("[LinearReader] Initialized — using .linear format exclusively.");
            }
            return runtime;
        }
    }

    private static void ensureEnvironmentCompatibility() {
        try {
            ZstdSupport.ensureAvailable();
        } catch (ZstdSupport.ZstdUnavailableException e) {
            LOGGER.fatal(
                    "[LinearReader] Refusing to start: zstd is unavailable, so worlds would be able to load without being safely writable.",
                    e
            );
            throw e;
        }
    }

    public static Path getWorldRoot() {
        return worldRoot;
    }

    public static Path resolveWorldRoot(MinecraftServer server) {
        return worldPathResolver().resolveWorldRoot(server);
    }

    private static Path normalizeRegionPath(Path regionFilePath) {
        return regionFilePath.toAbsolutePath().normalize();
    }

    public static boolean isPinned(Path regionFilePath) {
        return isPinnedNormalized(normalizeRegionPath(regionFilePath));
    }

    public static boolean isPinnedNormalized(Path normalizedRegionFilePath) {
        return PINNED_PATHS.contains(normalizedRegionFilePath);
    }

    public static void pinRegion(Path regionFilePath) {
        PINNED_PATHS.add(normalizeRegionPath(regionFilePath));
        StoragePolicyManager.updatePinnedRegionCount(PINNED_PATHS.size());
        savePinsEagerly();
    }

    public static void unpinRegion(Path regionFilePath) {
        PINNED_PATHS.remove(normalizeRegionPath(regionFilePath));
        StoragePolicyManager.updatePinnedRegionCount(PINNED_PATHS.size());
        savePinsEagerly();
    }

    public static Set<Path> getPinnedPaths() {
        return Collections.unmodifiableSet(PINNED_PATHS);
    }

    /**
     * Maps a dimension ResourceKey to its region folder path under worldRoot.
     * Returns null if worldRoot is not yet set.
     */
    public static Path regionFolderForDimension(ResourceKey<Level> dim) {
        Path root = worldRoot;
        if (root == null) return null;
        return regionFolderForDimension(root, dim);
    }

    public static Path regionFolderForDimension(Path worldRoot, ResourceKey<Level> dim) {
        return worldPathResolver().resolveRegionFolder(worldRoot, dim);
    }

    public static void onRegionStorageOpened(Path regionFolder) {
        minecraftFamily().regionStorageHooks().onStorageOpened(regionFolder);
    }

    public static void registerStorageCache(IntSupplier evictAll) {
        STORAGE_CACHES.add(evictAll);
    }

    public static int clearAllStorageCaches() {
        int total = 0;
        for (IntSupplier cache : STORAGE_CACHES) {
            total += cache.getAsInt();
        }
        return total;
    }

    public static Path resolveLinearRegionPath(Path regionFolder, ChunkPos chunkPos) {
        return minecraftFamily().regionStorageHooks().resolveLinearRegionPath(regionFolder, chunkPos);
    }

    public static void convertLegacyRegionIfNeeded(Path regionFolder, ChunkPos chunkPos) throws IOException {
        MCAConverter.convertRegionIfNeeded(regionFolder, chunkPos.getRegionX(), chunkPos.getRegionZ());
    }

    public static ChunkNbtAdapter chunkNbtAdapter() {
        return minecraftFamily().chunkNbtAdapter();
    }

    public static RegionFile openVanillaRegionFile(Path regionFilePath, Path regionFolder, boolean sync)
            throws IOException {
        return minecraftFamily().regionStorageHooks().openVanillaRegionFile(regionFilePath, regionFolder, sync);
    }

    @FunctionalInterface
    private interface RegionIoTask {
        void run(LinearRegionFile region) throws IOException;
    }

    /**
     * Explicit save/close barriers must finish live region flushes.
     * Backup writes are still best-effort async work on a separate executor.
     */
    public static void flushRegionsBlocking(List<LinearRegionFile> regions) throws IOException {
        flushRegionsBlocking(regions, null);
    }

    /**
     * Same as {@link #flushRegionsBlocking(List)}, but lets the caller force
     * a specific zstd level for every region in this batch instead of the
     * adaptive policy level. Pass {@code null} for normal behavior.
     */
    public static void flushRegionsBlocking(List<LinearRegionFile> regions, Integer compressionLevelOverride)
            throws IOException {
        runRegionIoTasksTimed(regions, "flush", region -> region.flush(true, compressionLevelOverride));
    }

    public static void closeRegionsBlocking(List<LinearRegionFile> regions) throws IOException {
        runRegionIoTasksTimed(regions, "close", LinearRegionFile::close);
    }

    /**
     * Times the entire blocking flush/close barrier and warns if it took
     * longer than the slow-I/O threshold. This is the call path that blocks
     * the invoking thread (the main server thread, when triggered by a
     * vanilla flush=true save or /save-all flush) until every region in the
     * batch finishes, so a slow value here maps directly to a perceived
     * server stall — unlike the per-region warnings in LinearRegionFile,
     * which don't say anything about the overall blocking duration.
     */
    private static void runRegionIoTasksTimed(List<LinearRegionFile> regions, String action,
                                              RegionIoTask task) throws IOException {
        if (regions.isEmpty()) {
            runRegionIoTasks(regions, action, task);
            return;
        }

        int threshold = LinearConfig.getSlowIoThresholdMs();
        long startNs = System.nanoTime();
        try {
            runRegionIoTasks(regions, action, task);
        } finally {
            long elapsedNs = System.nanoTime() - startNs;
            long elapsedMs = elapsedNs / 1_000_000L;
            LinearStats.recordBlockingBarrier(elapsedNs,
                    "Server thread".equals(Thread.currentThread().getName()));
            if (threshold >= 0 && elapsedMs > threshold) {
                LOGGER.warn(
                        "[LinearReader] Slow blocking {} barrier: {} region(s) took {}ms total "
                                + "(threshold {}ms) - this blocks the calling thread until every region "
                                + "finishes.\n{}",
                        action, regions.size(), elapsedMs, threshold, LinearRegionFile.diagnosticContext());
            }
        }
    }

    private static void runRegionIoTasks(List<LinearRegionFile> regions, String action,
                                         RegionIoTask task) throws IOException {
        if (regions.isEmpty()) return;
        if (regions.size() == 1) {
            task.run(regions.get(0));
            return;
        }

        int threadCount = Math.min(regions.size(),
                Math.max(1, Math.min(Runtime.getRuntime().availableProcessors() / 2, 4)));
        if (threadCount <= 1) {
            IOException first = null;
            for (LinearRegionFile region : regions) {
                try {
                    task.run(region);
                } catch (IOException e) {
                    if (first == null) first = e;
                }
            }
            if (first != null) throw first;
            return;
        }

        ExecutorService executor = Executors.newFixedThreadPool(threadCount, r -> {
            Thread t = new Thread(r, "linearreader-" + action + "-barrier");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            return t;
        });
        List<Future<?>> futures = new ArrayList<>(regions.size());
        try {
            for (LinearRegionFile region : regions) {
                futures.add(executor.submit(() -> {
                    task.run(region);
                    return null;
                }));
            }

            IOException first = null;
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    if (first == null) {
                        first = new IOException("[LinearReader] Interrupted during blocking " + action + '.', e);
                    }
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    IOException io = cause instanceof IOException ioe
                            ? ioe
                            : new IOException("[LinearReader] Blocking " + action + " failed", cause);
                    if (first == null) first = io;
                }
            }
            if (first != null) throw first;
        } finally {
            executor.shutdownNow();
        }
    }

    private boolean backgroundFlushesAllowed(long nowNs) {
        long graceNs = dedicatedServer
                ? DEDICATED_FLUSH_STARTUP_GRACE_NS
                : INTEGRATED_FLUSH_STARTUP_GRACE_NS;
        return nowNs - serverStartNs >= graceNs;
    }

    private void initExecutor() {
        flushQueue.clear();
        queuedRegions.clear();
        queuedFlushCount.set(0);
        inFlightFlushCount.set(0);
        tickCounter = 0;
        serverStartNs = System.nanoTime();
        inFlightFlushes = Collections.newSetFromMap(new ConcurrentHashMap<>());
        final int threadCount = dedicatedServer ? 2 : 1;
        final int threadPriority = dedicatedServer ? Thread.NORM_PRIORITY - 1 : Thread.NORM_PRIORITY - 1;
        flushExecutor = Executors.newFixedThreadPool(threadCount, r -> {
            Thread t = new Thread(r, "linearreader-flush-" + FLUSH_THREAD_N.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(threadPriority);
            return t;
        });
    }

    public static int currentLiveCompressionLevel() {
        return StoragePolicyManager.currentCompressionLevel();
    }

    /**
     * Submits an eviction-triggered region flush.
     * Safe to call from any thread including c2me storage threads.
     */
    public static void submitFlush(LinearRegionFile region) {
        LinearRuntime instance = INSTANCE;
        if (instance == null
                || instance.flushExecutor == null
                || instance.flushExecutor.isShutdown()) {
            try {
                region.flush(true);
            } catch (IOException e) {
                LOGGER.error("[LinearReader] Fallback flush failed for {}: {}",
                        region, e.getMessage(), e);
            } finally {
                LinearRegionFile.ALL_OPEN.remove(region);
                region.releaseChunkData();
            }
            return;
        }
        if (!instance.inFlightFlushes.add(region)) return;
        instance.inFlightFlushCount.incrementAndGet();
        instance.flushExecutor.submit(() -> {
            try {
                region.flush(true);
            } catch (IOException | RuntimeException e) {
                LOGGER.error("[LinearReader] Async eviction flush failed for {}: {}",
                        region, e.getMessage(), e);
            } finally {
                instance.inFlightFlushes.remove(region);
                instance.inFlightFlushCount.decrementAndGet();
                LinearRegionFile.ALL_OPEN.remove(region);
                region.releaseChunkData();
            }
        });
    }

    /**
     * Emergency backstop for RegionFileStorageMixin's linearGetOrCreate when the
     * cache is full and every entry is dirty/flushing (nothing evictable).
     *
     * Deliberately does NOT remove the region from the caller's cache, from
     * ALL_OPEN, or call releaseChunkData() - all of those are only safe once a
     * region has genuinely been retired. Doing that here, while the region may
     * still be touched again before this flush finishes, would risk a second
     * LinearRegionFile instance being created for the same file path, and the
     * two racing on the same disk write. Instead this just prioritizes flushing
     * the worst-offending dirty region so it becomes clean - and therefore
     * evictable/resident-trimmable through the existing, already-safe paths -
     * on a subsequent pass. Rate-limited so a sustained cache-full condition
     * can't spam the flush executor.
     */
    public static void maybePanicFlush(Iterable<LinearRegionFile> candidates) {
        LinearRuntime instance = INSTANCE;
        if (instance == null || instance.flushExecutor == null || instance.flushExecutor.isShutdown()) return;

        long nowNs = System.nanoTime();
        if (!StoragePolicyManager.shouldAttemptPanicFlush(nowNs)) return;

        LinearRegionFile worst = null;
        double worstPriority = Double.NEGATIVE_INFINITY;
        for (LinearRegionFile candidate : candidates) {
            if (!candidate.isDirty() || candidate.isFlushing()) continue;
            double priority = StoragePolicyManager.pressureFlushPriority(candidate, nowNs);
            if (priority > worstPriority) {
                worstPriority = priority;
                worst = candidate;
            }
        }
        if (worst == null) return;

        final LinearRegionFile toFlush = worst;
        instance.flushExecutor.submit(() -> {
            try {
                toFlush.flush(true);
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("[LinearReader] Panic flush failed for {}: {}", toFlush, e.getMessage());
            }
        });
        LOGGER.warn("[LinearReader] Region cache is full with no clean candidates - "
                + "priority-flushing {} to relieve memory pressure.", toFlush);
    }

    private static final LongAdder EVICT_IDLE_FAR = new LongAdder();
    private static final LongAdder EVICT_IDLE_NEAR = new LongAdder();
    private static final LongAdder EVICT_FALLBACK = new LongAdder();

    public static long evictionsIdleFar()  { return EVICT_IDLE_FAR.sum(); }
    public static long evictionsIdleNear() { return EVICT_IDLE_NEAR.sum(); }
    public static long evictionsFallback() { return EVICT_FALLBACK.sum(); }

    /**
     * Picks which cached region to evict, or Long.MIN_VALUE if nothing is evictable.
     * Hard exclusions (pinned/dirty/flushing) are unchanged. Preference order:
     *   1. idle region not near any player (LRU among them)
     *   2. idle region near a player (LRU among them)
     *   3. any evictable region (LRU) - identical to the old behavior
     * "Idle" = not accessed within the resident-trim recent-access window.
     * The map iterates MRU -> LRU, so the last match wins (same convention as before).
     * Caller holds the storage lock; this touches no locks of its own.
     */
    public static long chooseEvictionKey(Path storageFolder, Long2ObjectMap<LinearRegionFile> cache) {
        Path dimensionRoot = storageFolder == null
                ? null
                : storageFolder.toAbsolutePath().normalize().getParent();
        long recentNs = StoragePolicyManager.recentAccessWindowNs();

        long lruAny = Long.MIN_VALUE;
        long lruIdleNear = Long.MIN_VALUE;
        long lruIdleFar = Long.MIN_VALUE;
        for (Long2ObjectMap.Entry<LinearRegionFile> entry : Long2ObjectMaps.fastIterable(cache)) {
            LinearRegionFile candidate = entry.getValue();
            if (candidate == null
                    || isPinnedNormalized(candidate.getNormalizedPath())
                    || !candidate.canEvictFromCache()) {
                continue;
            }
            long key = entry.getLongKey();
            lruAny = key;
            if (candidate.accessedWithin(recentNs)) continue;
            if (PlayerProximity.isNear(dimensionRoot, candidate.regionX, candidate.regionZ)) {
                lruIdleNear = key;
            } else {
                lruIdleFar = key;
            }
        }

        if (lruIdleFar != Long.MIN_VALUE)  { EVICT_IDLE_FAR.increment();  return lruIdleFar; }
        if (lruIdleNear != Long.MIN_VALUE) { EVICT_IDLE_NEAR.increment(); return lruIdleNear; }
        if (lruAny != Long.MIN_VALUE)      { EVICT_FALLBACK.increment();  return lruAny; }
        return Long.MIN_VALUE;
    }

    public static void queueDirtyRegionsForSave() {
        LinearRuntime instance = INSTANCE;
        if (instance == null
                || instance.flushExecutor == null
                || instance.flushExecutor.isShutdown()) {
            return;
        }
        instance.onLevelSave();
    }

    public void onServerStarting(MinecraftServer server) {
        CURRENT_SERVER = server;
        dedicatedServer = server.isDedicatedServer();
        initExecutor();
        StoragePolicyManager.reset(dedicatedServer);
        worldRoot = resolveWorldRoot(server);
        IdleRecompressor.startAutoDetector();

        migrateLegacyBackups();
        loadPins();
        recoverStartupTempFiles();
        if (LinearConfig.isBulkConvertOnLoad()) {
            BulkMcaConverter.convertAll(worldRoot);
        } else {
            BulkMcaConverter.start(worldRoot);
        }
    }

    public void onServerStopping() {
        CURRENT_SERVER = null;
        PlayerProximity.clear();
        IdleRecompressor.shutdown();
        savePins();
        DHPregenMonitor.notifyServerStopping();

        flushQueue.clear();
        queuedRegions.clear();
        queuedFlushCount.set(0);

        if (flushExecutor != null) {
            flushExecutor.shutdown();
        }

        try {
            flushRegionsBlocking(dirtyRegionsSnapshot());
        } catch (IOException e) {
            LOGGER.error("[LinearReader] Shutdown blocking flush failed: {}", e.getMessage(), e);
        }

        if (flushExecutor != null) {
            try {
                if (!flushExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                    LOGGER.warn("[LinearReader] Flush executor did not finish within 10s on shutdown.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOGGER.warn("[LinearReader] Interrupted while waiting for flush executor on shutdown.");
            }
        }

        inFlightFlushes.clear();
        inFlightFlushCount.set(0);

        try {
            flushRegionsBlocking(dirtyRegionsSnapshot());
        } catch (IOException e) {
            LOGGER.error("[LinearReader] Final shutdown flush failed: {}", e.getMessage(), e);
        }

        LinearRegionFile.shutdownBackupExecutor();
        StoragePolicyManager.reset(false);
        worldRoot = null;
        PINNED_PATHS.clear();
        flushExecutor = null;
        LOGGER.info("[LinearReader] Shutdown complete — all region flushes finished.");
    }

    public void onLevelSave() {
        if (flushExecutor == null || flushExecutor.isShutdown()) return;
        if (!dedicatedServer) {
            // Integrated servers share a JVM with the client render thread.
            // Draining full-region compression work in the background causes
            // visible multi-second stalls while exploring, so singleplayer
            // relies on vanilla save barriers instead of async save draining.
            return;
        }

        int queued = 0;
        for (LinearRegionFile region : LinearRegionFile.ALL_OPEN) {
            if (region.isDirty() && queueRegion(region)) {
                queued++;
            }
        }
        if (queued > 0) {
            int ratePerTick = StoragePolicyManager.flushBudgetPerTick();
            if (queued > ratePerTick * 5) {
                LOGGER.info("[LinearReader] World save: {} dirty region(s) queued (draining at {} per tick).",
                        queued, ratePerTick);
            } else {
                LOGGER.debug("[LinearReader] World save: {} dirty region(s) queued.", queued);
            }
        }
    }

    public void onServerTick() {
        if (flushExecutor == null || flushExecutor.isShutdown()) return;

        StoragePolicyManager.onServerTick(queuedFlushCount.get(), inFlightFlushCount.get());

        tickCounter++;
        if (tickCounter % 20 == 0) {
            PlayerProximity.refresh(CURRENT_SERVER);
            long nowNs = System.nanoTime();

            Runtime jvmRuntime = Runtime.getRuntime();
            long heapHeadroom = jvmRuntime.maxMemory() - (jvmRuntime.totalMemory() - jvmRuntime.freeMemory());
            if (StoragePolicyManager.isCriticalMemoryPressure(heapHeadroom)) {
                List<LinearRegionFile> emergencyCandidates = new ArrayList<>();
                for (LinearRegionFile region : LinearRegionFile.ALL_OPEN) {
                    if (region.isDirty() && !region.isFlushing() && !queuedRegions.contains(region)) {
                        emergencyCandidates.add(region);
                    }
                }
                if (!emergencyCandidates.isEmpty()) {
                    java.util.Map<LinearRegionFile, Long> estimatedRamBytes =
                            new IdentityHashMap<>(emergencyCandidates.size());
                    for (LinearRegionFile region : emergencyCandidates) {
                        estimatedRamBytes.put(region, region.estimateRamBytes());
                    }
                    emergencyCandidates.sort(java.util.Comparator
                            .comparingLong((LinearRegionFile region) -> estimatedRamBytes.get(region))
                            .reversed());
                    int emergencyLimit = Math.min(emergencyCandidates.size(), 8);
                    int queuedNow = 0;
                    for (int i = 0; i < emergencyLimit; i++) {
                        if (queueRegion(emergencyCandidates.get(i))) {
                            queuedNow++;
                        }
                    }
                    if (queuedNow > 0) {
                        LOGGER.warn("[LinearReader] Critical memory pressure detected ({}MB heap headroom) - "
                                        + "force-flushing {} of the largest dirty region(s) immediately, "
                                        + "bypassing normal throttling.",
                                heapHeadroom / (1024 * 1024), queuedNow);
                    }
                }
            }

                if (backgroundFlushesAllowed(nowNs)) {
                List<LinearRegionFile> dirtyCandidates = new ArrayList<>();
                List<LinearRegionFile> trickleCandidates = new ArrayList<>();
                int dirtyCount = 0;
                for (LinearRegionFile region : LinearRegionFile.ALL_OPEN) {
                    if (region.isDirty()) {
                        dirtyCount++;
                    }
                    if (StoragePolicyManager.shouldQueueBackgroundFlush(region, nowNs)) {
                        queueRegion(region);
                        continue;
                    }
                    if (StoragePolicyManager.shouldConsiderPressureFlush(region, nowNs)) {
                        dirtyCandidates.add(region);
                        continue;
                    }
                    if (!dedicatedServer && region.isDirty() && !region.isFlushing()) {
                        trickleCandidates.add(region);
                    }
                }

                int dirtyLimit = StoragePolicyManager.pressureFlushDirtyRegionLimit(
                        DHPregenMonitor.effectiveCacheSize(),
                        queuedFlushCount.get(),
                        inFlightFlushCount.get()
                );
                if (dirtyCandidates.size() > dirtyLimit) {
                    java.util.Map<LinearRegionFile, Double> priorities =
                            new IdentityHashMap<>(dirtyCandidates.size());
                    for (LinearRegionFile region : dirtyCandidates) {
                        priorities.put(region, StoragePolicyManager.pressureFlushPriority(region, nowNs));
                    }
                    dirtyCandidates.sort(java.util.Comparator
                            .comparingDouble((LinearRegionFile region) -> priorities.get(region))
                            .reversed());
                    int toQueue = dirtyCandidates.size() - dirtyLimit;
                    for (int i = 0; i < toQueue; i++) {
                        queueRegion(dirtyCandidates.get(i));
                    }
                }

                if (!trickleCandidates.isEmpty()) {
                    long trickleResidentBytes = 0L;
                    for (LinearRegionFile candidate : trickleCandidates) {
                        trickleResidentBytes += candidate.estimateRamBytes();
                    }
                    boolean memoryPressure = trickleResidentBytes > StoragePolicyManager.residentBudgetBytes();

                    List<LinearRegionFile> eligible = new ArrayList<>();
                    for (LinearRegionFile candidate : trickleCandidates) {
                        if (StoragePolicyManager.shouldTrickleFlushSingleplayer(
                                candidate, nowNs, dirtyCount, memoryPressure)) {
                            eligible.add(candidate);
                        }
                    }

                    if (!eligible.isEmpty()) {
                        // Compute each candidate's priority exactly once - a Comparator lambda
                        // that calls pressureFlushPriority(...) directly recomputes it on every
                        // pairwise comparison during sort(), which gets expensive once "eligible"
                        // is large (e.g. under a loosened quiet threshold where most dirty regions
                        // qualify at once). Precomputing avoids adding CPU overhead on the Server
                        // thread - the exact thread this change exists to protect.
                        java.util.Map<LinearRegionFile, Double> priorities = new IdentityHashMap<>(eligible.size());
                        for (LinearRegionFile region : eligible) {
                            priorities.put(region, StoragePolicyManager.pressureFlushPriority(region, nowNs));
                        }
                        eligible.sort(java.util.Comparator
                                .comparingDouble((LinearRegionFile region) -> priorities.get(region))
                                .reversed());
                        int limit = StoragePolicyManager.trickleFlushCandidateLimit(dirtyCount, memoryPressure);
                        int queued = 0;
                        for (int i = 0; i < eligible.size() && queued < limit; i++) {
                            if (queueRegion(eligible.get(i))) {
                                queued++;
                            }
                        }
                        if (queued > 0) {
                            StoragePolicyManager.noteTrickleFlush(nowNs);
                        }
                    }
                }
            }
        }

        if (flushQueue.isEmpty()) return;

        int limit = StoragePolicyManager.flushBudgetPerTick();
        int submitted = 0;
        Iterator<LinearRegionFile> it = flushQueue.iterator();
        while (it.hasNext() && submitted < limit) {
            LinearRegionFile region = it.next();
            it.remove();
            queuedRegions.remove(region);
            queuedFlushCount.decrementAndGet();
            if (!inFlightFlushes.add(region)) continue;
            inFlightFlushCount.incrementAndGet();
            submitted++;
            flushExecutor.submit(() -> {
                try {
                    region.flush(true);
                } catch (IOException | RuntimeException e) {
                    LOGGER.error("[LinearReader] Async flush failed for {}: {}",
                            region, e.getMessage(), e);
                } finally {
                    inFlightFlushes.remove(region);
                    inFlightFlushCount.decrementAndGet();
                }
            });
        }
    }

    private boolean queueRegion(LinearRegionFile region) {
        if (!queuedRegions.add(region)) return false;
        flushQueue.add(region);
        queuedFlushCount.incrementAndGet();
        return true;
    }

    private void loadPins() {
        PINNED_PATHS.clear();

        Path root = worldRoot;
        if (root == null) return;

        Path pinsFile = root.resolve("data/linearreader/pinned_regions.txt");
        if (!Files.exists(pinsFile)) return;
        try {
            Path normalizedRoot = root.toAbsolutePath().normalize();
            int loaded = 0;
            for (String line : Files.readAllLines(pinsFile)) {
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                PINNED_PATHS.add(normalizedRoot.resolve(line).toAbsolutePath().normalize());
                loaded++;
            }
            if (loaded > 0) {
                LOGGER.info("[LinearReader] Loaded {} pinned region(s).", loaded);
            }
            StoragePolicyManager.updatePinnedRegionCount(PINNED_PATHS.size());
        } catch (IOException e) {
            LOGGER.warn("[LinearReader] Could not load pin list: {}", e.getMessage());
        }
    }

    private static void savePinsEagerly() {
        Path root = worldRoot;
        if (root == null) return;

        Path pinsFile = root.resolve("data/linearreader/pinned_regions.txt");
        try {
            Files.createDirectories(pinsFile.getParent());
            Path normalizedRoot = root.toAbsolutePath().normalize();
            List<String> lines = PINNED_PATHS.stream()
                    .filter(p -> p.startsWith(normalizedRoot))
                    .map(p -> normalizedRoot.relativize(p).toString().replace('\\', '/'))
                    .sorted()
                    .collect(Collectors.toList());
            Files.write(pinsFile, lines);
            LOGGER.debug("[LinearReader] Saved {} pinned region(s) eagerly.", lines.size());
        } catch (IOException e) {
            LOGGER.warn("[LinearReader] Could not eagerly save pin list: {}", e.getMessage());
        }
    }

    private void savePins() {
        savePinsEagerly();
    }

    private void recoverStartupTempFiles() {
        Path root = worldRoot;
        if (root == null) return;

        int recovered = 0;
        int deleted = 0;
        try (Stream<Path> stream = Files.walk(root)) {
            Iterable<Path> paths = () -> stream.filter(Files::isRegularFile).iterator();
            for (Path path : paths) {
                String fileName = path.getFileName().toString();
                if (fileName.endsWith(".recompress.wip")) {
                    try {
                        Files.delete(path);
                    } catch (IOException e) {
                        LOGGER.warn("[LinearReader] Could not clean recompress temp file {}: {}",
                                fileName, e.getMessage());
                    }
                    continue;
                }
                if (!fileName.endsWith(".linear.wip")) continue;

                String realName = fileName.substring(0, fileName.length() - 4);
                Path realPath = path.resolveSibling(realName);
                if (isValidLinearFile(path)) {
                    try {
                        Files.move(path, realPath, StandardCopyOption.REPLACE_EXISTING);
                        LOGGER.warn("[LinearReader] Recovered .wip file: {} -> {}",
                                fileName, realName);
                        recovered++;
                    } catch (IOException e) {
                        LOGGER.error("[LinearReader] Could not rename {} to {}: {}",
                                fileName, realName, e.getMessage());
                    }
                } else {
                    try {
                        Files.delete(path);
                        LOGGER.warn("[LinearReader] Deleted incomplete .wip file: {}", fileName);
                        deleted++;
                    } catch (IOException e) {
                        LOGGER.error("[LinearReader] Could not delete {}: {}",
                                fileName, e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.error("[LinearReader] Error scanning startup temp files: {}", e.getMessage(), e);
        }

        if (recovered > 0 || deleted > 0) {
            LOGGER.info("[LinearReader] .wip recovery: {} recovered, {} deleted.",
                    recovered, deleted);
        }
    }

    void migrateLegacyBackups() {
        Path root = worldRoot;
        if (root == null) return;

        LegacyBackupMigrationResult result = migrateLegacyBackups(root);
        if (result.moved() > 0 || result.deduped() > 0 || result.conflicts() > 0) {
            LOGGER.info("[LinearReader] Legacy backup migration: {} moved, {} deduped, {} conflicts.",
                    result.moved(), result.deduped(), result.conflicts());
        }
    }

    static LegacyBackupMigrationResult migrateLegacyBackups(Path root) {
        int moved = 0;
        int deduped = 0;
        int conflicts = 0;

        try (Stream<Path> stream = Files.walk(root)) {
            Iterable<Path> paths = () -> stream
                    .filter(Files::isRegularFile)
                    .filter(LinearRuntime::isLegacyBackupFile)
                    .iterator();
            for (Path legacyPath : paths) {
                Path canonicalPath = canonicalBackupPathForLegacy(legacyPath);
                try {
                    Path parent = canonicalPath.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }

                    if (!Files.exists(canonicalPath)) {
                        Files.move(legacyPath, canonicalPath);
                        moved++;
                        continue;
                    }

                    if (Files.mismatch(legacyPath, canonicalPath) == -1L) {
                        Files.delete(legacyPath);
                        deduped++;
                        continue;
                    }

                    Path conflictPath = canonicalPath.resolveSibling(
                            canonicalPath.getFileName().toString() + ".legacy-conflict");
                    Files.move(legacyPath, conflictPath, StandardCopyOption.REPLACE_EXISTING);
                    conflicts++;
                    LOGGER.warn("[LinearReader] Legacy backup conflict moved to {}",
                            root.relativize(conflictPath));
                } catch (IOException e) {
                    LOGGER.warn("[LinearReader] Could not migrate legacy backup {}: {}",
                            root.relativize(legacyPath), e.getMessage());
                }
            }
        } catch (IOException e) {
            LOGGER.warn("[LinearReader] Could not scan for legacy backups: {}", e.getMessage());
        }

        return new LegacyBackupMigrationResult(moved, deduped, conflicts);
    }

    private static boolean isLegacyBackupFile(Path path) {
        String fileName = path.getFileName().toString();
        if (!fileName.endsWith(".linear.bak")) return false;

        Path parent = path.getParent();
        if (parent == null || parent.getFileName() == null) return true;

        String parentName = parent.getFileName().toString();
        return !"backups".equals(parentName) && !"corrupted".equals(parentName);
    }

    private static Path canonicalBackupPathForLegacy(Path legacyPath) {
        String fileName = legacyPath.getFileName().toString();
        String liveName = fileName.substring(0, fileName.length() - 4);
        Path parent = legacyPath.getParent();
        if (parent == null) {
            return Path.of("backups").resolve(fileName);
        }
        return LinearRegionFile.backupPathFor(parent.resolve(liveName));
    }

    private static List<LinearRegionFile> dirtyRegionsSnapshot() {
        List<LinearRegionFile> dirty = new ArrayList<>();
        for (LinearRegionFile region : LinearRegionFile.ALL_OPEN) {
            if (region.isDirty()) dirty.add(region);
        }
        return dirty;
    }

    private static boolean isValidLinearFile(Path file) {
        return LinearRegionFile.verifyOnDisk(file).ok;
    }

    private static WorldPathResolver worldPathResolver() {
        WorldPathResolver resolver = WORLD_PATH_RESOLVER;
        if (resolver == null) {
            throw new IllegalStateException("WorldPathResolver was not installed before LinearRuntime use.");
        }
        return resolver;
    }

    private static MinecraftFamily minecraftFamily() {
        MinecraftFamily family = MINECRAFT_FAMILY;
        if (family == null) {
            throw new IllegalStateException("MinecraftFamily was not installed before LinearRuntime use.");
        }
        return family;
    }

    public static boolean hasOperatorCommandPermission(CommandSourceStack source) {
        return minecraftFamily().hasOperatorCommandPermission(source);
    }

    /**
     * Returns true if {@code source} may run LinearReader commands.
     *
     * On a dedicated server this is identical to {@link #hasOperatorCommandPermission}.
     * On an integrated (singleplayer/LAN-hosted) server, the world owner is also
     * allowed even if "Allow Cheats" is off - vanilla only grants the owner
     * operator level when cheats are enabled, which would otherwise block every
     * LinearReader command on a cheats-off singleplayer world for no real
     * security benefit. Anyone else connecting via LAN still needs real
     * operator permission, same as a dedicated server.
     */
    public static boolean hasLinearReaderCommandPermission(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        if (server == null) {
            // CommandSourceStack.getServer() can be null very early during a client's
            // join sequence (Minecraft building the command tree before spawn) - fall
            // back to the server LinearRuntime itself already knows is running, rather
            // than silently denying the singleplayer-owner special case at exactly that
            // moment.
            server = CURRENT_SERVER;
        }
        if (server != null
                && !server.isDedicatedServer()
                && source.getEntity() instanceof ServerPlayer player
                && minecraftFamily().isSingleplayerOwner(server, player)) {
            return true;
        }
        return hasOperatorCommandPermission(source);
    }

    static record LegacyBackupMigrationResult(int moved, int deduped, int conflicts) {}
}
