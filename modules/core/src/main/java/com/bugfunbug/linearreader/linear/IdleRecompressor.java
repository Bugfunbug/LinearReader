package com.bugfunbug.linearreader.linear;

import com.bugfunbug.linearreader.LinearRuntime;
import com.bugfunbug.linearreader.LinearStats;
import com.bugfunbug.linearreader.StoragePolicyManager;
import com.bugfunbug.linearreader.config.LinearConfig;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.*;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Recompresses .linear files at a higher Zstd level when the server has been
 * idle (no chunk I/O) for a configurable period, or on manual command.
 *
 * Two modes:
 *  AUTO   - daemon thread detects idleness; stops immediately if IO resumes.
 *  MANUAL - /linearreader afk-compress start; runs until all files done or stopped.
 *
 * Each recompression is an atomic .recompress.wip -> rename, identical safety
 * guarantees as normal region writes. Leftover .recompress.wip files are
 * cleaned up by LinearRuntime.onServerStarting() — they are never promoted
 * because they use a distinct extension, unlike live .linear.wip files.
 *
 * Only unstable open files are skipped — regions that are dirty or currently
 * flushing may change on disk at any moment. Clean cached regions remain
 * eligible for recompression. The recompressor re-checks region stability
 * immediately before writing to close the window between scan and write.
 */
public final class IdleRecompressor {

    private IdleRecompressor() {}

    private static final long LINEAR_SIGNATURE = 0xc3ff13183cca9d9aL;
    private static final ThreadLocal<CRC32> TL_CRC32 = ThreadLocal.withInitial(CRC32::new);

    /** Zstd level used during idle/AFK recompression. */
    public static final int  TARGET_LEVEL      = 22;
    /**
     * Slice size for ultra-level (backup / idle recompress) zstd compression. One-shot compress pins the
     * source and destination arrays in a JNI critical section for the WHOLE call, which at level 22 is
     * many seconds, and the JVM cannot run a GC while any thread is inside one. Everything that
     * allocates (render thread, server thread) stalls until it returns. Small slices release the
     * critical section about every 40ms and produce the same single zstd frame.
     */
    private static final int ULTRA_COMPRESS_SLICE_BYTES = 128 * 1024;
    /**
     * Per-thread reusable buffers for ultra-level recompression: [0] = decompressed region body,
     * [1] = compressed output. Without them every backup allocates two fresh ~20-46MB arrays, which
     * G1 treats as "humongous" objects and which trigger extra concurrent GC cycles with long pauses.
     * Only used when the caller passes reuseBuffers=true (the dedicated backup thread), so the
     * idle-recompress workers don't each hold ~90MB permanently.
     */
    private static final ThreadLocal<byte[][]> TL_RECOMPRESS_BUFS =
            ThreadLocal.withInitial(() -> new byte[2][]);
    /** Dimension folder this manual run is restricted to, or null for "all dimensions". */
    private static volatile Path MANUAL_DIMENSION_FILTER = null;
    /** Algorithm the currently-running manual recompression targets. */
    private static volatile CompressionAlgorithm.Algorithm MANUAL_ALGORITHM = CompressionAlgorithm.Algorithm.ZSTD;
    private static final long CHECK_INTERVAL_MS = 60L * 1_000L;  // poll every minute
    private static final long IO_NOTIFY_INTERVAL_MS = 250L;
    /** Pause between files - keeps disk load low during recompression. */
    private static final long FILE_DELAY_MS     = 3_000L;
    /** Pause when JVM heap headroom falls below the configured safety threshold. */
    private static final long LOW_RAM_BACKOFF_MS = 3L * 60L * 1_000L;
    private static final long DECISION_LOG_MIN_INTERVAL_MS = 5L * 60L * 1_000L;

    // Region folders registered as each RegionFileStorage opens.
    private static final Set<Path> KNOWN_FOLDERS = ConcurrentHashMap.newKeySet();

    // How many region files may compress concurrently. Kept small and
    // hardcoded rather than config-driven - Brotli quality 11 is CPU-heavy
    // per file, and this pool only ever runs during otherwise-idle periods
    // (gated by StoragePolicyManager.maintenanceBudgetFiles()/quietness)
    // anyway.
    /** Max heaps below this count as "small": one recompress worker and no persistent backup buffers. */
    private static final long SMALL_HEAP_BYTES = 1536L * 1024L * 1024L;
    private static final boolean SMALL_HEAP = Runtime.getRuntime().maxMemory() < SMALL_HEAP_BYTES;
    private static final int PARALLEL_RECOMPRESS_SLOTS = SMALL_HEAP ? 1 : 2;

    private static volatile ExecutorService recompressExecutor = createRecompressExecutor();
    private static final Semaphore RECOMPRESS_SLOTS = new Semaphore(PARALLEL_RECOMPRESS_SLOTS);

    private static ExecutorService createRecompressExecutor() {
        return Executors.newFixedThreadPool(PARALLEL_RECOMPRESS_SLOTS, r -> {
            Thread t = new Thread(r, "lr-recompressor-worker");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
    }

    private static synchronized ExecutorService getRecompressExecutor() {
        if (recompressExecutor == null || recompressExecutor.isShutdown() || recompressExecutor.isTerminated()) {
            recompressExecutor = createRecompressExecutor();
        }
        return recompressExecutor;
    }

    // Idle detection.
    private static final AtomicLong    LAST_IO_MS = new AtomicLong(System.currentTimeMillis());
    private static final AtomicBoolean RUNNING    = new AtomicBoolean(false);
    private static final AtomicBoolean IS_MANUAL  = new AtomicBoolean(false);
    private static volatile Thread     DETECTOR   = null;
    private static volatile Thread     WORKER     = null;

    // Stats - reset at the start of each new run.
    private static final AtomicInteger FILES_SCANNED      = new AtomicInteger(0);
    private static final AtomicInteger FILES_RECOMPRESSED = new AtomicInteger(0);
    private static final AtomicInteger FILES_ALREADY_OPTIMAL = new AtomicInteger(0);
    private static final AtomicInteger FILES_UNSTABLE_SKIPPED = new AtomicInteger(0);
    private static final AtomicInteger FILES_NO_SIZE_GAIN = new AtomicInteger(0);
    private static final AtomicInteger FILES_FAILED = new AtomicInteger(0);
    private static final AtomicInteger LOW_RAM_PAUSES = new AtomicInteger(0);
    private static final AtomicLong    BYTES_SAVED        = new AtomicLong(0);
    private static final AtomicLong    LAST_DECISION_LOG_MS = new AtomicLong(0L);
    private static volatile long       lastDecisionAtMs = 0L;
    private static volatile String     lastDecisionSummary = "none";
    private static volatile String     lastDecisionDetail = "none";

    /** Human-readable description of the current/most recent run's target, e.g. "zstd level 22" or "brotli quality 11". */
    private static volatile String lastTargetDescription = "none";

    public static String lastTargetDescription() { return lastTargetDescription; }

    enum RecompressOutcome {
        UPGRADED,
        ALREADY_OPTIMAL,
        UNSTABLE_SKIPPED,
        NO_SIZE_GAIN
    }

    record RecompressResult(RecompressOutcome outcome, long bytesSaved) {}

    // -------------------------------------------------------------------------
    // Called from RegionFileStorageMixin
    // -------------------------------------------------------------------------

    public static void registerFolder(Path folder) {
        if (folder == null) return;
        KNOWN_FOLDERS.add(folder.toAbsolutePath().normalize());
    }

    /**
     * Must be called on every chunk read and write.
     * Resets the idle timer; stops the auto-mode worker if it is running
     * (manual mode is unaffected — it runs until explicitly stopped).
     */
    public static void notifyIO() {
        long nowMs = System.currentTimeMillis();
        if (RUNNING.get() && !IS_MANUAL.get()) {
            LAST_IO_MS.set(nowMs);
            interruptWorker();
            return;
        }
        long lastIoMs = LAST_IO_MS.get();
        if (nowMs - lastIoMs >= IO_NOTIFY_INTERVAL_MS) {
            LAST_IO_MS.lazySet(nowMs);
            StoragePolicyManager.noteChunkIo();
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /** Starts the daemon thread that watches for idleness. Call once at mod init. */
    public static void startAutoDetector() {
        LAST_IO_MS.set(System.currentTimeMillis());
        if (SMALL_HEAP) {
            LinearRuntime.LOGGER.info("[LinearReader] Small heap detected ({} MB max) - using one recompression worker and no persistent backup buffers.",
                    Runtime.getRuntime().maxMemory() / (1024L * 1024L));
        }
        Thread existing = DETECTOR;
        if (existing != null && existing.isAlive()) return;

        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(CHECK_INTERVAL_MS);
                } catch (InterruptedException e) {
                    break;
                }
                if (!LinearConfig.isAutoRecompressEnabled()) continue;
                if (RUNNING.get()) continue;
                long idleMs = System.currentTimeMillis() - LAST_IO_MS.get();
                if (idleMs >= idleThresholdMs() && StoragePolicyManager.maintenanceBudgetFiles() > 0) {
                    LinearRuntime.LOGGER.info(
                            "[LinearReader] Server idle for {} min - starting background recompression.",
                            idleMs / 60_000L);
                    startWorker(false);
                }
            }
            DETECTOR = null;
        }, "lr-idle-detector");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        DETECTOR = t;
        t.start();
    }

    /**
     * Returns false if already running.
     *
     * @param algorithm       which algorithm this manual run recompresses to.
     * @param dimensionFilter if non-null, only region/poi/entities folders under this
     *                        dimension's storage root are processed; null means every
     *                        registered folder (all dimensions), matching today's behavior.
     */
    public static boolean startManual(CompressionAlgorithm.Algorithm algorithm, Path dimensionFilter) {
        if (RUNNING.get()) return false;
        MANUAL_ALGORITHM = algorithm;
        MANUAL_DIMENSION_FILTER = dimensionFilter;
        startWorker(true);
        return true;
    }

    public static void stopManual() {
        IS_MANUAL.set(false);
        interruptWorker();
    }

    public static void shutdown() {
        Thread detector = DETECTOR;
        if (detector != null) detector.interrupt();
        interruptWorker();
        ExecutorService executor = recompressExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
        KNOWN_FOLDERS.clear();
    }

    public static boolean isRunning()         { return RUNNING.get(); }
    public static boolean isManual()          { return IS_MANUAL.get(); }
    public static boolean isAutoEnabled()     { return LinearConfig.isAutoRecompressEnabled(); }
    public static int     filesScanned()      { return FILES_SCANNED.get(); }
    public static int     filesRecompressed() { return FILES_RECOMPRESSED.get(); }
    public static int     filesAlreadyOptimal() { return FILES_ALREADY_OPTIMAL.get(); }
    public static int     filesUnstableSkipped() { return FILES_UNSTABLE_SKIPPED.get(); }
    public static int     lowRamPauses()      { return LOW_RAM_PAUSES.get(); }
    public static long    idleThresholdMs()   { return LinearConfig.getIdleThresholdMinutes() * 60_000L; }
    public static long    idleRemainingMs() {
        if (!LinearConfig.isAutoRecompressEnabled()) return 0L;
        long remaining = idleThresholdMs() - (System.currentTimeMillis() - LAST_IO_MS.get());
        return Math.max(0L, remaining);
    }
    public static long    bytesSaved()        { return BYTES_SAVED.get(); }
    public static long    lastDecisionAtMs()  { return lastDecisionAtMs; }
    public static String  lastDecisionSummary() { return lastDecisionSummary; }
    public static String  lastDecisionDetail() { return lastDecisionDetail; }

    // -------------------------------------------------------------------------
    // Worker
    // -------------------------------------------------------------------------

    private static void startWorker(boolean manual) {
        if (!RUNNING.compareAndSet(false, true)) return;
        resetStats();
        IS_MANUAL.set(manual);
        Thread t = new Thread(() -> {
            try {
                doRecompression();
            } finally {
                RUNNING.set(false);
                IS_MANUAL.set(false);
                WORKER = null;
                logCompletion();
            }
        }, "lr-recompressor");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        WORKER = t;
        t.start();
    }

    private static void resetStats() {
        FILES_SCANNED.set(0);
        FILES_RECOMPRESSED.set(0);
        FILES_ALREADY_OPTIMAL.set(0);
        FILES_UNSTABLE_SKIPPED.set(0);
        FILES_NO_SIZE_GAIN.set(0);
        FILES_FAILED.set(0);
        LOW_RAM_PAUSES.set(0);
        BYTES_SAVED.set(0);
        LAST_DECISION_LOG_MS.set(0L);
        lastDecisionAtMs = 0L;
        lastDecisionSummary = "none";
        lastDecisionDetail = "none";
    }

    private static void logCompletion() {
        int total = FILES_SCANNED.get();
        if (total == 0) {
            LinearRuntime.LOGGER.info("[LinearReader] Recompression done: no .linear files found.");
            return;
        }

        StringBuilder msg = new StringBuilder("[LinearReader] Recompression done (target: ")
                .append(lastTargetDescription).append("): ")
                .append(FILES_RECOMPRESSED.get()).append(" upgraded, ")
                .append(FILES_ALREADY_OPTIMAL.get()).append(" already optimal, ")
                .append(FILES_UNSTABLE_SKIPPED.get()).append(" skipped (dirty/flushing)");

        int noGain = FILES_NO_SIZE_GAIN.get();
        if (noGain > 0) {
            msg.append(", ").append(noGain).append(" no size gain");
        }

        int failed = FILES_FAILED.get();
        if (failed > 0) {
            msg.append(", ").append(failed).append(" failed");
        }

        int lowRamPauses = LOW_RAM_PAUSES.get();
        if (lowRamPauses > 0) {
            msg.append(", ").append(lowRamPauses).append(" low-RAM pauses");
        }

        msg.append(", ").append(BYTES_SAVED.get()).append(" bytes saved.");
        LinearRuntime.LOGGER.info(msg.toString());
    }

    private static void interruptWorker() {
        Thread w = WORKER;
        if (w != null) w.interrupt();
    }

    private static void doRecompression() {
        boolean manual = IS_MANUAL.get();
        CompressionAlgorithm.Algorithm targetAlgorithm = manual
                ? MANUAL_ALGORITHM
                : algorithmFromConfigValue(LinearConfig.getIdleRecompressAlgorithm());
        int targetLevelOrQuality = targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI
                ? CompressionAlgorithm.BROTLI_QUALITY
                : CompressionAlgorithm.ZSTD_LEVEL;
        Path dimensionFilter = manual ? MANUAL_DIMENSION_FILTER : null;
        lastTargetDescription = targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI
                ? ("brotli quality " + targetLevelOrQuality)
                : ("zstd level " + targetLevelOrQuality);

        int budgetRemaining = manual ? Integer.MAX_VALUE : StoragePolicyManager.maintenanceBudgetFiles();
        if (!manual && budgetRemaining <= 0) {
            noteDecision("maintenance deferred",
                    "budget=0 profile=" + StoragePolicyManager.debugSnapshot().loadProfile(), true);
            return;
        }
        for (Path folder : KNOWN_FOLDERS) {
            if (Thread.currentThread().isInterrupted()) return;
            if (!Files.isDirectory(folder)) continue;
            if (dimensionFilter != null && !folder.toAbsolutePath().normalize()
                    .startsWith(dimensionFilter.toAbsolutePath().normalize())) {
                continue;
            }

            Path[] files;
            try (Stream<Path> s = Files.list(folder)) {
                files = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".linear"))
                        .toArray(Path[]::new);
            } catch (IOException e) {
                LinearRuntime.LOGGER.warn("[LinearReader] Cannot list {}: {}",
                        folder.getFileName(), e.getMessage());
                continue;
            }
            Arrays.sort(files, Comparator.comparingDouble((Path p) -> StoragePolicyManager.recompressPriority(p))
                    .reversed());

            for (Path p : files) {
                if (Thread.currentThread().isInterrupted()) return;
                if (!manual && StoragePolicyManager.maintenanceBudgetFiles() <= 0) {
                    noteDecision("maintenance budget exhausted",
                            "folder=" + folder.getFileName(), true);
                    return;
                }
                if (!manual && StoragePolicyManager.recompressPriority(p) <= 0.0D) {
                    noteDecision("no cold recompress candidates",
                            "folder=" + folder.getFileName(), false);
                    break;
                }
                if (!manual && budgetRemaining <= 0) {
                    noteDecision("maintenance budget exhausted",
                            "folder=" + folder.getFileName(), true);
                    return;
                }
                try {
                    RECOMPRESS_SLOTS.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }

                FILES_SCANNED.incrementAndGet();
                if (!manual) {
                    budgetRemaining--;
                }

                getRecompressExecutor().submit(() -> {
                    try {
                        RecompressResult result = recompressFile(p, targetAlgorithm, targetLevelOrQuality);
                        int encodedTargetLevel = targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI
                                ? (CompressionAlgorithm.encodeBrotli(targetLevelOrQuality) & 0xFF)
                                : (CompressionAlgorithm.encodeZstd(targetLevelOrQuality) & 0xFF);
                        switch (result.outcome()) {
                            case UPGRADED -> {
                                BYTES_SAVED.addAndGet(result.bytesSaved());
                                FILES_RECOMPRESSED.incrementAndGet();
                                StoragePolicyManager.recordRegionRecompressed(p, encodedTargetLevel, result.bytesSaved());
                                LinearRuntime.LOGGER.debug(
                                        "[LinearReader] Recompressed {} - saved {} bytes.",
                                        p.getFileName(), result.bytesSaved());
                            }
                            case ALREADY_OPTIMAL -> {
                                FILES_ALREADY_OPTIMAL.incrementAndGet();
                                StoragePolicyManager.recordRegionRecompressed(p, encodedTargetLevel, 0L);
                            }
                            case UNSTABLE_SKIPPED -> {
                                FILES_UNSTABLE_SKIPPED.incrementAndGet();
                                noteDecision("hot region skipped", "file=" + p.getFileName(), false);
                            }
                            case NO_SIZE_GAIN -> FILES_NO_SIZE_GAIN.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        // awaitHeapHeadroom's Thread.sleep, inside recompressFile, was
                        // interrupted (e.g. server shutdown calling shutdownNow() on the
                        // executor) - restore the flag and stop, same convention every
                        // other interrupt handler in this file already follows.
                        Thread.currentThread().interrupt();
                    } catch (IOException e) {
                        FILES_FAILED.incrementAndGet();
                        LinearRuntime.LOGGER.warn("[LinearReader] Recompression failed for {}: {}",
                                p.getFileName(), e.getMessage());
                    } finally {
                        RECOMPRESS_SLOTS.release();
                    }
                });

                // Small pause between KICKING OFF files (not between completions) -
                // keeps disk/CPU ramp-up gentler even with several files now
                // compressing concurrently.
                try {
                    Thread.sleep(FILE_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        // Wait for all in-flight recompression tasks to finish, so logCompletion()'s
        // final stats reflect everything that actually ran, not just what was
        // submitted. Note: this only runs on the normal "scanned everything"
        // completion path - the various early `return`s above (budget exhausted,
        // interrupted) skip this and may report slightly stale stats, which is fine
        // since those paths mean "stop now", and the counters are cumulative and
        // will read correctly on the next status check regardless.
        try {
            RECOMPRESS_SLOTS.acquire(PARALLEL_RECOMPRESS_SLOTS);
            RECOMPRESS_SLOTS.release(PARALLEL_RECOMPRESS_SLOTS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Test-only: runs after compression finishes and before an in-place commit. */
    private static volatile Runnable testBeforeCommitHook;

    static void setTestBeforeCommitHook(Runnable hook) {
        testBeforeCommitHook = hook;
    }

    /**
     * True if the live file on disk is still exactly the file we read before
     * compressing (same size and same 32-byte header, which includes the CRC32
     * of the compressed body). Must be called while holding the replace lock.
     * Any I/O problem or missing file counts as "changed".
     */
    private static boolean liveFileUnchangedSince(Path path, LinearRegionFile.EncodedLinearFile read) {
        byte[] header = new byte[32];
        try {
            if (Files.size(path) != 40L + read.compressedBodyLength) return false;
            try (java.io.InputStream in = Files.newInputStream(path)) {
                if (in.readNBytes(header, 0, 32) < 32) return false;
            }
        } catch (IOException e) {
            return false;
        }
        ByteBuffer hdr = ByteBuffer.wrap(header);
        return hdr.getLong(0) == read.headerSignature
                && header[8] == read.version
                && hdr.getLong(9) == read.newestTimestamp
                && header[17] == read.compressionLevel
                && hdr.getShort(18) == read.chunkCount
                && hdr.getLong(24) == read.storedCRC;
    }

    private static void moveReplacing(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isRegionUnstable(Path path) {
        Path abs = path.toAbsolutePath().normalize();
        for (LinearRegionFile r : LinearRegionFile.ALL_OPEN) {
            if (r.getNormalizedPath().equals(abs)) {
                return r.isDirty() || r.isFlushing();
            }
        }
        return false;
    }

    private static int availableHeapPercent() {
        Runtime runtime = Runtime.getRuntime();
        long maxMemory = runtime.maxMemory();
        if (maxMemory <= 0L) return 100;

        long usedMemory = runtime.totalMemory() - runtime.freeMemory();
        long availableMemory = Math.max(0L, maxMemory - usedMemory);
        return (int) Math.max(0L, Math.min(100L, (availableMemory * 100L) / maxMemory));
    }

    private static void awaitHeapHeadroom(Path path) throws InterruptedException {
        int thresholdPercent = LinearConfig.getRecompressMinFreeRamPercent();
        while (availableHeapPercent() < thresholdPercent) {
            LOW_RAM_PAUSES.incrementAndGet();
            noteDecision("low RAM pause",
                    "file=" + path.getFileName() + " free=" + availableHeapPercent() + "%", true);
            LinearRuntime.LOGGER.info(
                    "[LinearReader] Pausing recompression for {} because JVM heap headroom is {}% (< {}%).",
                    path.getFileName(), availableHeapPercent(), thresholdPercent);
            Thread.sleep(LOW_RAM_BACKOFF_MS);
        }
    }

    private static void noteDecision(String summary, String detail, boolean infoLevel) {
        long nowMs = System.currentTimeMillis();
        lastDecisionAtMs = nowMs;
        lastDecisionSummary = summary;
        lastDecisionDetail = detail;
        long lastLogMs = LAST_DECISION_LOG_MS.get();
        if (nowMs - lastLogMs < DECISION_LOG_MIN_INTERVAL_MS) {
            return;
        }
        if (!LAST_DECISION_LOG_MS.compareAndSet(lastLogMs, nowMs)) {
            return;
        }
        String message = "[LinearReader] Recompression: " + summary + " (" + detail + ")";
        if (infoLevel) {
            LinearRuntime.LOGGER.info(message);
        } else {
            LinearRuntime.LOGGER.debug(message);
        }
    }

    // -------------------------------------------------------------------------
    // File-level recompression — package-private so backup logic can use it
    // -------------------------------------------------------------------------

    static RecompressResult recompressFile(
            Path path, CompressionAlgorithm.Algorithm targetAlgorithm, int targetLevelOrQuality)
            throws IOException, InterruptedException {
        if (isRegionUnstable(path)) {
            return new RecompressResult(RecompressOutcome.UNSTABLE_SKIPPED, 0L);
        }

        // Read only the outer header (32 bytes) to check compression level.
        // Avoids reading the entire file for the common case of already-maxed files.
        byte[] header = new byte[32];
        try (java.io.InputStream in = Files.newInputStream(path)) {
            if (in.read(header) < 32) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
        }
        ByteBuffer hdr = ByteBuffer.wrap(header);
        if (hdr.getLong(0) != LINEAR_SIGNATURE) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }
        CompressionAlgorithm.Encoded current;
        try {
            current = CompressionAlgorithm.decode(header[17] & 0xFF);
        } catch (IllegalArgumentException e) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }

        if (CompressionAlgorithm.isAlreadyAsGoodAs(current, targetAlgorithm, targetLevelOrQuality)) {
            return new RecompressResult(RecompressOutcome.ALREADY_OPTIMAL, 0L);
        }

        awaitHeapHeadroom(path);

        // Full recompression needed — now read the whole file.
        return recompressFileTo(path, path, targetAlgorithm, targetLevelOrQuality);
    }

    static RecompressResult recompressFileTo(
            Path src, Path dst, CompressionAlgorithm.Algorithm targetAlgorithm, int targetLevelOrQuality)
            throws IOException {
        return recompressFileTo(src, dst, targetAlgorithm, targetLevelOrQuality, false);
    }

    static RecompressResult recompressFileTo(
            Path src, Path dst, CompressionAlgorithm.Algorithm targetAlgorithm, int targetLevelOrQuality,
            boolean reuseBuffers)
            throws IOException {
        reuseBuffers = reuseBuffers && !SMALL_HEAP;
        final long recompressStartNs = System.nanoTime();
        if (targetAlgorithm == CompressionAlgorithm.Algorithm.ZSTD
                && !ZstdSupport.isStreamingSupported()
                && targetLevelOrQuality > ZstdSupport.FALLBACK_ONE_SHOT_MAX_LEVEL) {
            // Streaming is unavailable on this system, so a high-level compress would be one long native call
            // that blocks garbage collection (the freeze this code exists to avoid). In-place idle recompression
            // isn't worth that; backups use a fast level instead (and are labeled with that level honestly).
            if (src.equals(dst)) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            targetLevelOrQuality = ZstdSupport.FALLBACK_ONE_SHOT_MAX_LEVEL;
        }
        LinearRegionFile.EncodedLinearFile encoded = LinearRegionFile.readEncodedLinearFile(src);
        if (encoded.headerSignature != LINEAR_SIGNATURE) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }
        if (encoded.footerSignature != LINEAR_SIGNATURE) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }

        byte version = encoded.version;
        long newestTs = encoded.newestTimestamp;
        short chunkCount = encoded.chunkCount;

        CompressionAlgorithm.Encoded current;
        try {
            current = CompressionAlgorithm.decode(encoded.compressionLevel & 0xFF);
        } catch (IllegalArgumentException e) {
            return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
        }

        if (src.equals(dst) && CompressionAlgorithm.isAlreadyAsGoodAs(current, targetAlgorithm, targetLevelOrQuality)) {
            return new RecompressResult(RecompressOutcome.ALREADY_OPTIMAL, 0L);
        }

        int compBodyLen = encoded.compressedBodyLength;
        if (compBodyLen <= 0) return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);

        // Decompress whatever algorithm this file is CURRENTLY stored as -
        // shares the exact same logic LinearRegionFile's own read path uses,
        // so the two never drift out of sync with each other.
        byte[] body;
        int bodyLen;
        if (reuseBuffers
                && targetAlgorithm == CompressionAlgorithm.Algorithm.ZSTD
                && current.algorithm() == CompressionAlgorithm.Algorithm.ZSTD) {
            // Common backup case (live Zstd file -> Zstd backup): decompress straight into the
            // per-thread reusable buffer instead of allocating a fresh array every time. Same Zstd
            // decode steps as LinearRegionFile.decompressEncodedLinearFile. The array may be larger
            // than the body, so bodyLen (not body.length) is the real size from here on.
            long expected = ZstdSupport.decompressedSize(encoded.compressedBody, 0, encoded.compressedBodyLength);
            if (expected <= 0 || expected > Integer.MAX_VALUE) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            bodyLen = (int) expected;
            byte[][] pool = TL_RECOMPRESS_BUFS.get();
            pool[0] = LinearStats.growRecompressBuffer(pool[0], bodyLen);
            body = pool[0];
            long decoded = ZstdSupport.decompress(body, 0, bodyLen,
                    encoded.compressedBody, 0, encoded.compressedBodyLength);
            if (ZstdSupport.isError(decoded) || decoded != expected) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
        } else {
            try {
                body = LinearRegionFile.decompressEncodedLinearFile(src, encoded).bytes;
            } catch (IOException e) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            bodyLen = body.length;
        }

        // Recompress at the target algorithm/level.
        byte[] out;
        int newLen;
        if (targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI) {
            byte[] compressed;
            try {
                compressed = BrotliSupport.compress(body, targetLevelOrQuality, 24);
            } catch (RuntimeException e) {
                LinearRuntime.LOGGER.warn("[LinearReader] Brotli compression failed for {}: {}",
                        src.getFileName(), e.getMessage(), e);
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            newLen = compressed.length;
            if (src.equals(dst) && newLen >= compBodyLen) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            out = new byte[32 + newLen + 8];
            System.arraycopy(compressed, 0, out, 32, newLen);
        } else {
            int maxCompLen = (int) ZstdSupport.compressBound(bodyLen);
            int outCapacity = 32 + maxCompLen + 8;
            byte[] outBuf;
            if (reuseBuffers) {
                byte[][] outPool = TL_RECOMPRESS_BUFS.get();
                outPool[1] = LinearStats.growRecompressBuffer(outPool[1], outCapacity);
                outBuf = outPool[1];
            } else {
                outBuf = new byte[outCapacity];
            }
            long written = ZstdSupport.compressStream(outBuf, 32, maxCompLen, body, 0, bodyLen,
                    targetLevelOrQuality, ULTRA_COMPRESS_SLICE_BYTES);
            if (ZstdSupport.isError(written)) return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            newLen = (int) written;
            if (src.equals(dst) && newLen >= compBodyLen) {
                return new RecompressResult(RecompressOutcome.NO_SIZE_GAIN, 0L);
            }
            out = outBuf;
        }

        CRC32 crc32 = TL_CRC32.get();
        crc32.reset();
        crc32.update(out, 32, newLen);

        // Lower 32 bits = real CRC32, as always. For Brotli only, upper 32 bits
        // store the decompressed body length, since (unlike Zstd) Brotli has no
        // equivalent embedded content-size the read path can recover on its own.
        long checksumField = crc32.getValue() & 0xFFFFFFFFL;
        if (targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI) {
            checksumField |= ((long) body.length) << 32;
        }

        byte algorithmByte = targetAlgorithm == CompressionAlgorithm.Algorithm.BROTLI
                ? CompressionAlgorithm.encodeBrotli(targetLevelOrQuality)
                : CompressionAlgorithm.encodeZstd(targetLevelOrQuality);

        ByteBuffer outBuf = ByteBuffer.wrap(out);
        outBuf.putLong(LINEAR_SIGNATURE);
        outBuf.put(version);
        outBuf.putLong(newestTs);
        outBuf.put(algorithmByte);
        outBuf.putShort(chunkCount);
        outBuf.putInt(newLen);
        outBuf.putLong(checksumField);
        outBuf.position(32 + newLen);
        outBuf.putLong(LINEAR_SIGNATURE);

        // In-place recompression replaces the LIVE file, so it must be protected
        // against a newer flush that landed while we were compressing (see the
        // locked commit below). Backup creation (src != dst) never touches the
        // live file and needs no such protection.
        boolean inPlace = src.toAbsolutePath().normalize().equals(dst.toAbsolutePath().normalize());

        if (inPlace) {
            Runnable hook = testBeforeCommitHook;
            if (hook != null) hook.run();
            // Cheap early exit; the authoritative check is the locked one below.
            if (isRegionUnstable(src)) {
                LinearStats.recordRecompressDiscarded(System.nanoTime() - recompressStartNs);
                return new RecompressResult(RecompressOutcome.UNSTABLE_SKIPPED, 0L);
            }
        }

        Path dstParent = dst.getParent();
        if (dstParent != null) {
            Files.createDirectories(dstParent);
        }

        // Atomic rename. Use .recompress.wip so startup recovery ignores/deletes it
        // rather than treating it as a live .linear.wip to promote.
        Path wip = dst.resolveSibling(dst.getFileName() + ".recompress.wip");
        try (java.io.OutputStream os = Files.newOutputStream(wip)) {
            os.write(out, 0, 32 + newLen + 8);
        }

        if (inPlace) {
            // Compare-and-swap: only replace the live file if it is still exactly
            // what we read. The same lock is taken by LinearRegionFile's flush
            // rename, so a flush cannot slip in between this check and the move.
            java.util.concurrent.locks.ReentrantLock replaceLock = LinearRegionFile.replaceLockFor(dst);
            replaceLock.lock();
            try {
                if (isRegionUnstable(src) || !liveFileUnchangedSince(src, encoded)) {
                    try {
                        Files.deleteIfExists(wip);
                    } catch (IOException ignored) {
                    }
                    LinearStats.recordRecompressDiscarded(System.nanoTime() - recompressStartNs);
                    return new RecompressResult(RecompressOutcome.UNSTABLE_SKIPPED, 0L);
                }
                moveReplacing(wip, dst);
            } finally {
                replaceLock.unlock();
            }
            // Only after a successful commit: if a backup already exists, reuse the
            // freshly committed (verified) live file as the backup. Doing this before
            // the commit could copy stale data into the backup.
            tryReuseAsBackup(dst, dst, targetAlgorithm);
        } else {
            moveReplacing(wip, dst);
        }

        if (inPlace) {
            LinearStats.recordRecompressDone(System.nanoTime() - recompressStartNs, compBodyLen - (long) newLen);
        }
        return new RecompressResult(RecompressOutcome.UPGRADED, compBodyLen - (long) newLen);
    }

    /**
     * Reuses a freshly written, already-compressed recompress .wip file as the backup,
     * so no second compression is needed. Never throws and never blocks the live
     * upgrade: any problem just leaves the existing backup untouched.
     *
     * Rules (kept deliberately simple):
     *  - backups must be enabled (this also covers pregen suppression)
     *  - the configured backup algorithm must equal the algorithm just written
     *  - a backup must already exist (first-time backups still use the normal path)
     *  - the wip file must pass verifyOnDisk before it can replace anything
     *  - the old backup is replaced atomically, never deleted first
     */
    private static void tryReuseAsBackup(Path livePath, Path wip,
                                         CompressionAlgorithm.Algorithm writtenAlgorithm) {
        if (!DHPregenMonitor.isBackupEnabled()) return;
        if (algorithmFromConfigValue(LinearConfig.getBackupCompressionAlgorithm()) != writtenAlgorithm) return;

        Path backup = LinearRegionFile.backupPathFor(livePath);
        if (!Files.exists(backup)) return;

        // Ends in ".recompress.wip" so startup cleanup deletes it if we crash mid-copy.
        Path backupTmp = backup.resolveSibling(backup.getFileName() + ".copy.recompress.wip");
        try {
            if (!LinearRegionFile.verifyOnDisk(wip).ok) {
                LinearRuntime.LOGGER.warn(
                        "[LinearReader] Not reusing recompressed {} as backup: it failed verification.",
                        livePath.getFileName());
                return;
            }
            Files.copy(wip, backupTmp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(backupTmp, backup,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(backupTmp, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            LinearRuntime.LOGGER.debug("[LinearReader] Reused recompressed {} as its backup.",
                    livePath.getFileName());
        } catch (IOException | RuntimeException e) {
            LinearRuntime.LOGGER.warn("[LinearReader] Could not reuse recompressed {} as backup: {}",
                    livePath.getFileName(), e.getMessage());
            try {
                Files.deleteIfExists(backupTmp);
            } catch (IOException ignored) {}
        }
    }

    private static CompressionAlgorithm.Algorithm algorithmFromConfigValue(String configValue) {
        return LinearConfig.BROTLI.equalsIgnoreCase(configValue)
                ? CompressionAlgorithm.Algorithm.BROTLI
                : CompressionAlgorithm.Algorithm.ZSTD;
    }
}
