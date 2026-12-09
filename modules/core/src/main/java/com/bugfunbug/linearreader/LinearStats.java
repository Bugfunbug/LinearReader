package com.bugfunbug.linearreader;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lightweight, always-on statistics collector for LinearReader.
 *
 * Design choices:
 *   - LongAdder  for counters and sums: lower contention than AtomicLong when
 *     multiple chunk-worker threads write simultaneously (each thread has its
 *     own cell; values are summed only at read-time).
 *   - AtomicLong + CAS for min/max: lock-free, no object allocation.
 *   - All fields public so the bench command (a different package) can read
 *     them directly without wrapper allocations.
 */
public final class LinearStats {

    // Singleton — one stats object for the whole mod.
    public static final LinearStats INSTANCE = new LinearStats();
    private static volatile boolean enabled = false;

    // ------------------------------------------------------------------
    // Chunk-level I/O  (timed at the NBT read/write layer in the mixin)
    // ------------------------------------------------------------------
    public final LongAdder  chunkReads      = new LongAdder();
    public final LongAdder  chunkReadNs     = new LongAdder();
    public final AtomicLong minChunkReadNs  = new AtomicLong(Long.MAX_VALUE);
    public final AtomicLong maxChunkReadNs  = new AtomicLong(0);

    // End-to-end chunk deserialize (NbtIo.read), separate from the
    // in-memory byte-array wrap timed above. This is what actually reflects
    // perceived chunk-read latency from the caller's perspective.
    public final LongAdder  chunkDeserializes      = new LongAdder();
    public final LongAdder  chunkDeserializeNs     = new LongAdder();
    public final AtomicLong minChunkDeserializeNs  = new AtomicLong(Long.MAX_VALUE);
    public final AtomicLong maxChunkDeserializeNs  = new AtomicLong(0);

    public final LongAdder  chunkWrites     = new LongAdder();
    public final LongAdder  chunkWriteNs    = new LongAdder();
    public final AtomicLong minChunkWriteNs = new AtomicLong(Long.MAX_VALUE);
    public final AtomicLong maxChunkWriteNs = new AtomicLong(0);

    // ------------------------------------------------------------------
    // Region-level I/O  (timed inside LinearRegionFile disk methods)
    // ------------------------------------------------------------------
    public final LongAdder  regionLoads      = new LongAdder();
    public final LongAdder  regionLoadNs     = new LongAdder();
    public final AtomicLong minRegionLoadNs  = new AtomicLong(Long.MAX_VALUE);
    public final AtomicLong maxRegionLoadNs  = new AtomicLong(0);
    public final LongAdder  regionLoadReadNs = new LongAdder();
    public final LongAdder  regionLoadVerifyNs = new LongAdder();
    public final LongAdder  regionLoadDecompressNs = new LongAdder();
    public final LongAdder  regionLoadParseNs = new LongAdder();

    public final LongAdder  regionFlushes    = new LongAdder();
    public final LongAdder  regionFlushNs    = new LongAdder();
    public final AtomicLong minRegionFlushNs = new AtomicLong(Long.MAX_VALUE);
    public final AtomicLong maxRegionFlushNs = new AtomicLong(0);
    public final LongAdder  regionFlushSnapshotNs = new LongAdder();
    public final LongAdder  regionFlushBuildNs = new LongAdder();
    public final LongAdder  regionFlushCompressNs = new LongAdder();
    public final LongAdder  regionFlushChecksumNs = new LongAdder();
    public final LongAdder  regionFlushWriteNs = new LongAdder();
    public final LongAdder  regionFlushSyncNs = new LongAdder();
    public final LongAdder  regionFlushRenameNs = new LongAdder();

    // ------------------------------------------------------------------
    // Compression  (recorded once per flush)
    // ------------------------------------------------------------------
    public final LongAdder bytesUncompressed = new LongAdder(); // body before zstd
    public final LongAdder bytesCompressed   = new LongAdder(); // body after  zstd

    // ------------------------------------------------------------------
    // Cache  (hits = region already in cache; misses = had to open file)
    // ------------------------------------------------------------------
    public final LongAdder cacheHits   = new LongAdder();
    public final LongAdder cacheMisses = new LongAdder();
    public final LongAdder wrapperCacheHits   = new LongAdder();
    public final LongAdder wrapperCacheMisses = new LongAdder();
    public final LongAdder residentReloads    = new LongAdder();
    public final LongAdder residentEvictions  = new LongAdder();

    // ------------------------------------------------------------------
    // Backups (one backup thread; recorded per finished backup)
    // ------------------------------------------------------------------
    public final LongAdder backupsCreated   = new LongAdder();
    public final LongAdder backupsRefreshed = new LongAdder();
    public final LongAdder backupNs         = new LongAdder();

    // ------------------------------------------------------------------
    // Idle recompression (in-place upgrades of live files only)
    // ------------------------------------------------------------------
    public final LongAdder recompressJobs         = new LongAdder();
    public final LongAdder recompressNs           = new LongAdder();
    public final LongAdder recompressBytesSaved   = new LongAdder();
    public final LongAdder recompressDiscarded    = new LongAdder();
    public final LongAdder recompressDiscardedNs  = new LongAdder();

    // ------------------------------------------------------------------
    // Blocking flush/close waits (the caller thread is stuck until done)
    // ------------------------------------------------------------------
    public final LongAdder  barrierCount         = new LongAdder();
    public final LongAdder  barrierNs            = new LongAdder();
    public final AtomicLong maxBarrierNs         = new AtomicLong(0);
    public final LongAdder  serverBarrierCount   = new LongAdder();
    public final LongAdder  serverBarrierNs      = new LongAdder();
    public final AtomicLong maxServerBarrierNs   = new AtomicLong(0);

    // ------------------------------------------------------------------
    // Java-side reusable buffer growth. ALWAYS on and NEVER reset: these
    // describe memory that exists, not activity in a time window.
    // ------------------------------------------------------------------
    public final LongAdder flushBufferBytes     = new LongAdder();
    public final LongAdder readBufferBytes      = new LongAdder();
    public final LongAdder recompressBufferBytes = new LongAdder();

    // Wall-clock time of the last reset (or mod init).
    public volatile long resetTimeMs = System.currentTimeMillis();

    private LinearStats() {}

    // ------------------------------------------------------------------
    // Record helpers — called from LinearRegionFile and the mixin.
    // ------------------------------------------------------------------

    public static void recordChunkRead(long elapsedNs) {
        if (!enabled) return;
        LinearStats s = INSTANCE;
        s.chunkReads.increment();
        s.chunkReadNs.add(elapsedNs);
        updateMin(s.minChunkReadNs, elapsedNs);
        updateMax(s.maxChunkReadNs, elapsedNs);
    }

    public static void recordChunkDeserialize(long elapsedNs) {
        if (!enabled) return;
        LinearStats s = INSTANCE;
        s.chunkDeserializes.increment();
        s.chunkDeserializeNs.add(elapsedNs);
        updateMin(s.minChunkDeserializeNs, elapsedNs);
        updateMax(s.maxChunkDeserializeNs, elapsedNs);
    }

    public static void recordChunkWrite(long elapsedNs) {
        if (!enabled) return;
        LinearStats s = INSTANCE;
        s.chunkWrites.increment();
        s.chunkWriteNs.add(elapsedNs);
        updateMin(s.minChunkWriteNs, elapsedNs);
        updateMax(s.maxChunkWriteNs, elapsedNs);
    }

    public static void recordRegionLoad(long elapsedNs, long readNs, long verifyNs,
                                        long decompressNs, long parseNs) {
        if (!enabled) return;
        LinearStats s = INSTANCE;
        s.regionLoads.increment();
        s.regionLoadNs.add(elapsedNs);
        s.regionLoadReadNs.add(readNs);
        s.regionLoadVerifyNs.add(verifyNs);
        s.regionLoadDecompressNs.add(decompressNs);
        s.regionLoadParseNs.add(parseNs);
        updateMin(s.minRegionLoadNs, elapsedNs);
        updateMax(s.maxRegionLoadNs, elapsedNs);
    }

    public static void recordRegionFlush(long elapsedNs, long uncompressedBytes, long compressedBytes,
                                         long snapshotNs, long buildNs, long compressNs,
                                         long checksumNs, long writeNs, long syncNs, long renameNs) {
        if (!enabled) return;
        LinearStats s = INSTANCE;
        s.regionFlushes.increment();
        s.regionFlushNs.add(elapsedNs);
        updateMin(s.minRegionFlushNs, elapsedNs);
        updateMax(s.maxRegionFlushNs, elapsedNs);
        s.regionFlushSnapshotNs.add(snapshotNs);
        s.regionFlushBuildNs.add(buildNs);
        s.regionFlushCompressNs.add(compressNs);
        s.regionFlushChecksumNs.add(checksumNs);
        s.regionFlushWriteNs.add(writeNs);
        s.regionFlushSyncNs.add(syncNs);
        s.regionFlushRenameNs.add(renameNs);
        s.bytesUncompressed.add(uncompressedBytes);
        s.bytesCompressed.add(compressedBytes);
    }

    public static void recordCacheHit()  { if (enabled) INSTANCE.cacheHits.increment(); }
    public static void recordCacheMiss() { if (enabled) INSTANCE.cacheMisses.increment(); }
    public static void recordWrapperCacheHit()  { if (enabled) INSTANCE.wrapperCacheHits.increment(); }
    public static void recordWrapperCacheMiss() { if (enabled) INSTANCE.wrapperCacheMisses.increment(); }
    public static void recordResidentReload()   { if (enabled) INSTANCE.residentReloads.increment(); }
    public static void recordResidentEviction() { if (enabled) INSTANCE.residentEvictions.increment(); }

    public static void recordBackup(boolean refresh, long elapsedNs) {
        if (!enabled) return;
        (refresh ? INSTANCE.backupsRefreshed : INSTANCE.backupsCreated).increment();
        INSTANCE.backupNs.add(elapsedNs);
    }

    public static void recordRecompressDone(long elapsedNs, long bytesSaved) {
        if (!enabled) return;
        INSTANCE.recompressJobs.increment();
        INSTANCE.recompressNs.add(elapsedNs);
        INSTANCE.recompressBytesSaved.add(Math.max(0L, bytesSaved));
    }

    public static void recordRecompressDiscarded(long elapsedNs) {
        if (!enabled) return;
        INSTANCE.recompressDiscarded.increment();
        INSTANCE.recompressDiscardedNs.add(elapsedNs);
    }

    public static void recordBlockingBarrier(long elapsedNs, boolean onServerThread) {
        if (!enabled) return;
        LinearStats s = INSTANCE;
        s.barrierCount.increment();
        s.barrierNs.add(elapsedNs);
        updateMax(s.maxBarrierNs, elapsedNs);
        if (onServerThread) {
            s.serverBarrierCount.increment();
            s.serverBarrierNs.add(elapsedNs);
            updateMax(s.maxServerBarrierNs, elapsedNs);
        }
    }

    public static byte[] growFlushBuffer(byte[] current, int needed) {
        return grow(current, needed, INSTANCE.flushBufferBytes);
    }

    public static byte[] growReadBuffer(byte[] current, int needed) {
        return grow(current, needed, INSTANCE.readBufferBytes);
    }

    public static byte[] growRecompressBuffer(byte[] current, int needed) {
        return grow(current, needed, INSTANCE.recompressBufferBytes);
    }

    /** Same behavior as "if null or too small, allocate", but tallies how much memory it added. */
    private static byte[] grow(byte[] current, int needed, LongAdder tally) {
        if (current != null && current.length >= needed) return current;
        tally.add((long) needed - (current == null ? 0 : current.length));
        return new byte[needed];
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void enable() {
        enabled = true;
    }

    public static void enableAndReset() {
        enabled = true;
        reset();
    }

    // ------------------------------------------------------------------
    // Reset
    // ------------------------------------------------------------------

    public static void reset() {
        LinearStats s = INSTANCE;
        s.chunkReads.reset();     s.chunkReadNs.reset();
        s.minChunkReadNs.set(Long.MAX_VALUE); s.maxChunkReadNs.set(0);

        s.chunkDeserializes.reset();  s.chunkDeserializeNs.reset();
        s.minChunkDeserializeNs.set(Long.MAX_VALUE); s.maxChunkDeserializeNs.set(0);

        s.chunkWrites.reset();    s.chunkWriteNs.reset();
        s.minChunkWriteNs.set(Long.MAX_VALUE); s.maxChunkWriteNs.set(0);

        s.regionLoads.reset();    s.regionLoadNs.reset();
        s.minRegionLoadNs.set(Long.MAX_VALUE); s.maxRegionLoadNs.set(0);
        s.regionLoadReadNs.reset();
        s.regionLoadVerifyNs.reset();
        s.regionLoadDecompressNs.reset();
        s.regionLoadParseNs.reset();

        s.regionFlushes.reset();  s.regionFlushNs.reset();
        s.minRegionFlushNs.set(Long.MAX_VALUE); s.maxRegionFlushNs.set(0);
        s.regionFlushSnapshotNs.reset();
        s.regionFlushBuildNs.reset();
        s.regionFlushCompressNs.reset();
        s.regionFlushChecksumNs.reset();
        s.regionFlushWriteNs.reset();
        s.regionFlushSyncNs.reset();
        s.regionFlushRenameNs.reset();

        s.bytesUncompressed.reset();
        s.bytesCompressed.reset();

        s.cacheHits.reset();
        s.cacheMisses.reset();
        s.wrapperCacheHits.reset();
        s.wrapperCacheMisses.reset();
        s.residentReloads.reset();
        s.residentEvictions.reset();

        s.backupsCreated.reset();  s.backupsRefreshed.reset();  s.backupNs.reset();
        s.recompressJobs.reset();  s.recompressNs.reset();  s.recompressBytesSaved.reset();
        s.recompressDiscarded.reset();  s.recompressDiscardedNs.reset();
        s.barrierCount.reset();  s.barrierNs.reset();  s.maxBarrierNs.set(0);
        s.serverBarrierCount.reset();  s.serverBarrierNs.reset();  s.maxServerBarrierNs.set(0);
        // buffer-growth tallies are deliberately NOT reset (see field comment)

        s.resetTimeMs = System.currentTimeMillis();
    }

    // ------------------------------------------------------------------
    // Lock-free min / max helpers
    // ------------------------------------------------------------------

    private static void updateMin(AtomicLong cell, long value) {
        long cur;
        do { cur = cell.get(); } while (value < cur && !cell.compareAndSet(cur, value));
    }

    private static void updateMax(AtomicLong cell, long value) {
        long cur;
        do { cur = cell.get(); } while (value > cur && !cell.compareAndSet(cur, value));
    }

    // ------------------------------------------------------------------
    // Snapshot helpers used by the bench command
    // ------------------------------------------------------------------

    /** Returns ms/op average, or 0.0 if count == 0. */
    public static double avgMs(long totalNs, long count) {
        return count == 0 ? 0.0 : (totalNs / 1_000_000.0) / count;
    }

    /** Returns the raw nanosecond value as milliseconds, clamping Long.MAX_VALUE → 0. */
    public static double toMs(long ns) {
        return (ns == Long.MAX_VALUE || ns == 0) ? 0.0 : ns / 1_000_000.0;
    }

    /** Compression ratio as a percentage saved, e.g. 65.3 means the file is 34.7% of original. */
    public static double compressionPct(long uncompressed, long compressed) {
        if (uncompressed == 0) return 0.0;
        return (1.0 - (double) compressed / uncompressed) * 100.0;
    }

    /** Elapsed seconds since the last reset. */
    public static double uptimeSeconds() {
        return (System.currentTimeMillis() - INSTANCE.resetTimeMs) / 1000.0;
    }
}
