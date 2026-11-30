package com.bugfunbug.linearreader.mixin;

import com.bugfunbug.linearreader.LinearRuntime;
import com.bugfunbug.linearreader.LinearStats;
import com.bugfunbug.linearreader.linear.DHPregenMonitor;
import com.bugfunbug.linearreader.linear.IdleRecompressor;
import com.bugfunbug.linearreader.linear.LinearBackedRegionFile;
import com.bugfunbug.linearreader.linear.LinearRegionFile;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Mixin(RegionFileStorage.class)
public abstract class RegionFileStorageMixin {

    @Shadow @Final
    Path folder;

    @Shadow @Final
    private boolean sync;

    @Shadow @Final
    private Long2ObjectLinkedOpenHashMap<RegionFile> regionCache;

    @Unique
    private Long2ObjectLinkedOpenHashMap<LinearRegionFile> linearCache;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void initLinearCache(CallbackInfo ci) {
        linearCache = new Long2ObjectLinkedOpenHashMap<>();
        LinearRuntime.onRegionStorageOpened(folder);
        LinearRuntime.registerStorageCache(this::evictAllCached);
    }

    /**
     * The ONLY method that needs the coarse RegionFileStorage lock.
     * It protects the linearCache map (Long2ObjectLinkedOpenHashMap is not thread-safe).
     *
     * With lazy loading, this method never touches disk - it just does map operations
     * and creates a LinearRegionFile shell. Disk I/O happens lazily under the
     * per-region ReentrantReadWriteLock, completely outside this lock.
     *
     * Before lazy loading was added, this method called new LinearRegionFile() which
     * called loadFromDisk() (5-300 ms) while holding this lock, serializing ALL
     * chunk I/O for the dimension behind a single disk read. That was the root cause
     * of 11000 ms read max times and chunk holes.
     */
    @Unique
    private synchronized LinearRegionFile linearGetOrCreate(ChunkPos pos, boolean existingOnly) throws IOException {
        if (folder == null) return null;

        long key = ChunkPos.asLong(pos.getRegionX(), pos.getRegionZ());

        LinearRegionFile cached = linearCache.getAndMoveToFirst(key);
        if (cached != null) {
            LinearStats.recordCacheHit();
            return cached;
        }
        LinearStats.recordCacheMiss();

        if (linearCache.size() >= DHPregenMonitor.effectiveCacheSize()) {
            long evictKey = LinearRuntime.chooseEvictionKey(folder, linearCache);
            if (evictKey != Long.MIN_VALUE) {
                LinearRegionFile evicted = linearCache.remove(evictKey);
                RegionFile staleWrapper = regionCache.remove(evictKey);
                if (staleWrapper != null) {
                    staleWrapper.close();
                }
                LinearRuntime.submitFlush(evicted);
            } else {
                // Cache is full and every entry is dirty/flushing right now - nothing
                // can be safely evicted. Priority-flush the worst offender instead of
                // silently growing past the configured cap.
                LinearRuntime.maybePanicFlush(linearCache.values());
            }
        }

        Path linearPath = LinearRuntime.resolveLinearRegionPath(folder, pos);
        LinearRuntime.convertLegacyRegionIfNeeded(folder, pos);

        // Always cache a cheap shell, even for read-only probes on absent regions.
        // That keeps Files.exists/load checks off the coarse storage lock and avoids
        // repeated synchronized misses while generating into brand-new terrain.
        LinearRegionFile region = new LinearRegionFile(linearPath, sync);
        linearCache.putAndMoveToFirst(key, region);
        return region;
    }


    @Unique
    private int evictAllCached() {
        List<Long> keys;
        synchronized (this) {
            keys = new ArrayList<>(linearCache.keySet());
        }

        int evicted = 0;
        for (long key : keys) {
            LinearRegionFile region;
            synchronized (this) {
                region = linearCache.get(key);
                if (region == null
                        || !region.canEvictFromCache()
                        || LinearRuntime.isPinnedNormalized(region.getNormalizedPath())) {
                    continue;
                }
                linearCache.remove(key);
                RegionFile staleWrapper = regionCache.remove(key);
                if (staleWrapper != null) {
                    try {
                        staleWrapper.close();
                    } catch (IOException ignored) {}
                }
            }
            LinearRuntime.submitFlush(region);
            evicted++;
        }
        return evicted;
    }

    /**
     * Replaces Anvil (.mca) chunk reading with Linear (.linear) format.
     * Uses a cancellable HEAD inject instead of @Overwrite so other mods can
     * still inject into vanilla's read(ChunkPos) body without a Mixin conflict.
     */
    @Inject(
            method = "read(Lnet/minecraft/world/level/ChunkPos;)Lnet/minecraft/nbt/CompoundTag;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void interceptLinearRead(ChunkPos pos, CallbackInfoReturnable<CompoundTag> cir) throws IOException {
        IdleRecompressor.notifyIO();
        LinearRegionFile region = linearGetOrCreate(pos, true);
        if (region == null) {
            cir.setReturnValue(null);
            return;
        }
        try (DataInputStream dis = region.read(pos)) {
            if (dis == null) {
                cir.setReturnValue(null);
                return;
            }
            boolean statsEnabled = LinearStats.isEnabled();
            long t = statsEnabled ? System.nanoTime() : 0L;
            CompoundTag tag = NbtIo.read(dis);
            if (statsEnabled) {
                LinearStats.recordChunkDeserialize(System.nanoTime() - t);
            }
            cir.setReturnValue(tag);
        } catch (IOException e) {
            LinearRuntime.LOGGER.error("[LinearReader] Failed to read chunk {}: {}",
                    pos, e.getMessage(), e);
            throw e;
        }
    }

    /**
     * @author LinearReader
     * @reason Replace Anvil (.mca) chunk writing with Linear (.linear) format.
     *         Not synchronized - see read() javadoc.
     */
    @Overwrite
    protected void write(ChunkPos pos, CompoundTag tag) throws IOException {
        IdleRecompressor.notifyIO();
        if (tag == null) return;
        LinearRegionFile region = linearGetOrCreate(pos, false);
        if (region == null)
            throw new IOException("[LinearReader] Could not open region for " + pos);
        try (DataOutputStream dos = region.write(pos)) {
            boolean statsEnabled = LinearStats.isEnabled();
            long t = statsEnabled ? System.nanoTime() : 0L;
            NbtIo.write(tag, dos);
            if (statsEnabled) {
                LinearStats.recordChunkWrite(System.nanoTime() - t);
            }
        } catch (IOException e) {
            LinearRuntime.LOGGER.error("[LinearReader] Failed to write chunk {}: {}",
                    pos, e.getMessage(), e);
            throw e;
        }
    }

    /**
     * @author LinearReader
     * @reason Return a LinearBackedRegionFile for c2me's direct RegionFile access path.
     *         Synchronized because it accesses both regionCache and linearCache.
     */
    @Overwrite
    private synchronized RegionFile getRegionFile(ChunkPos pos) throws IOException {
        long key = ChunkPos.asLong(pos.getRegionX(), pos.getRegionZ());

        RegionFile cached = regionCache.getAndMoveToFirst(key);
        if (cached != null) {
            LinearStats.recordWrapperCacheHit();
            if (cached instanceof LinearBackedRegionFile) {
                linearCache.getAndMoveToFirst(key);
            }
            return cached;
        }
        LinearStats.recordWrapperCacheMiss();

        if (regionCache.size() >= DHPregenMonitor.effectiveCacheSize()) {
            regionCache.removeLast().close();
        }

        LinearRegionFile linear = linearGetOrCreate(pos, false);
        LinearBackedRegionFile backed = LinearBackedRegionFile.create(linear);
        regionCache.putAndMoveToFirst(key, backed);
        return backed;
    }

    /**
     * @author LinearReader
     * @reason Flush Linear region files.
     *         Snapshots the region list under lock, then flushes outside the lock so
     *         flush I/O (which can take 100-5000ms) never blocks concurrent reads/writes.
     */
    @Overwrite
    public void flush() throws IOException {
        final List<LinearRegionFile> toFlush;
        synchronized (this) {
            toFlush = new ArrayList<>();
            for (LinearRegionFile region : linearCache.values()) {
                if (region.isDirty()) {
                    toFlush.add(region);
                }
            }
        }
        try {
            LinearRuntime.flushRegionsBlocking(toFlush);
        } catch (IOException e) {
            LinearRuntime.LOGGER.error("[LinearReader] Flush error: {}", e.getMessage(), e);
            throw e;
        }
    }

    /**
     * @author LinearReader
     * @reason Close Linear region files.
     *         Clears caches atomically under lock, then closes outside the lock.
     */
    @Overwrite
    public void close() throws IOException {
        final List<LinearRegionFile> toClose;
        synchronized (this) {
            toClose = new ArrayList<>(linearCache.values());
            linearCache.clear();
            regionCache.clear();
        }
        try {
            LinearRuntime.closeRegionsBlocking(toClose);
        } catch (IOException e) {
            LinearRuntime.LOGGER.error("[LinearReader] Close error: {}", e.getMessage(), e);
            throw e;
        }
    }

    /**
     * @author LinearReader
     * @reason Replace Anvil scanChunk (used by POI system) with Linear format.
     *         Not synchronized - region.read() handles lazy loading and its own locking.
     */
    @Overwrite
    public void scanChunk(ChunkPos pos, StreamTagVisitor visitor) throws IOException {
        IdleRecompressor.notifyIO();
        LinearRegionFile region = linearGetOrCreate(pos, true);
        if (region == null) return;
        try (DataInputStream dis = region.read(pos)) {
            if (dis != null) NbtIo.parse(dis, visitor);
        } catch (IOException e) {
            LinearRuntime.LOGGER.error("[LinearReader] Failed to scan chunk {}: {}",
                    pos, e.getMessage(), e);
            throw e;
        }
    }
}
