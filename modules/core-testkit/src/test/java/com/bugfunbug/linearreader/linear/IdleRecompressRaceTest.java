package com.bugfunbug.linearreader.linear;

import com.bugfunbug.linearreader.LinearTestSupport;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the idle-recompression stale-overwrite race: recompression
 * reads an old region, a newer write is flushed while it compresses, and it must
 * NOT replace the newer file with its stale result.
 */
class IdleRecompressRaceTest {

    enum Lifecycle {
        /** Region not open when recompression starts; opened, written and flushed during the pause, left open. */
        OPENED_DURING_PAUSE,
        /** Region already open (clean) when recompression starts; written and flushed during the pause. */
        OPEN_BEFORE_START,
        /** Written and flushed during the pause, then evicted (removed from ALL_OPEN) before recompression resumes. */
        EVICTED_BEFORE_RESUME
    }

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        LinearTestSupport.resetState();
    }

    @AfterEach
    void tearDown() {
        IdleRecompressor.setTestBeforeCommitHook(null);
        LinearTestSupport.resetState();
    }

    static Stream<Arguments> raceCases() {
        return Stream.of(CompressionAlgorithm.Algorithm.values())
                .flatMap(a -> Stream.of(Lifecycle.values()).map(l -> Arguments.of(a, l)));
    }

    @ParameterizedTest
    @MethodSource("raceCases")
    void newerFlushIsNeverOverwrittenByStaleRecompression(
            CompressionAlgorithm.Algorithm algorithm, Lifecycle lifecycle) throws Exception {
        Path file = tempDir.resolve("region/r.0.0.linear");
        ChunkPos pos = new ChunkPos(0, 0);
        CompoundTag oldChunk = compressibleChunk("old");
        CompoundTag newChunk = compressibleChunk("new");
        LinearTestData.writeRegion(file, Map.of(pos, oldChunk));

        LinearRegionFile region = null;
        if (lifecycle == Lifecycle.OPEN_BEFORE_START) {
            region = new LinearRegionFile(file, false);
            assertTrue(region.hasChunk(pos));
        }

        CountDownLatch reachedCommit = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        IdleRecompressor.setTestBeforeCommitHook(() -> {
            reachedCommit.countDown();
            try {
                if (!resume.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test never resumed the recompressor");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });

        AtomicReference<IdleRecompressor.RecompressResult> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                result.set(IdleRecompressor.recompressFile(file, algorithm, targetLevel(algorithm)));
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "test-idle-recompress");
        worker.start();

        assertTrue(reachedCommit.await(30, TimeUnit.SECONDS),
                "recompression never reached the commit step (failure=" + failure.get()
                        + ", result=" + result.get() + ") - payload may not be compressible enough to upgrade");

        // Recompressor now holds the OLD data. Write + flush newer data underneath it.
        if (region == null) {
            region = new LinearRegionFile(file, false);
        }
        try (DataOutputStream out = region.write(pos)) {
            NbtIo.write(newChunk, out);
        }
        region.flush(false);
        assertFalse(region.isDirty());
        assertFalse(region.isFlushing());

        if (lifecycle == Lifecycle.EVICTED_BEFORE_RESUME) {
            LinearRegionFile.ALL_OPEN.remove(region);
            region.releaseChunkData();
        }

        resume.countDown();
        worker.join(30_000L);
        assertFalse(worker.isAlive(), "recompression thread did not finish");
        assertNull(failure.get(), "recompression threw: " + failure.get());
        assertEquals(IdleRecompressor.RecompressOutcome.UNSTABLE_SKIPPED, result.get().outcome(),
                "stale recompression must be refused");

        // The newer data must still be on disk, still written by the live (Zstd) flush.
        assertTrue(LinearRegionFile.verifyOnDisk(file).ok);
        CompressionAlgorithm.Encoded onDisk = CompressionAlgorithm.decode(
                LinearRegionFile.readEncodedLinearFile(file).compressionLevel & 0xFF);
        assertEquals(CompressionAlgorithm.Algorithm.ZSTD, onDisk.algorithm(),
                "file must still be the newer live flush, not the stale recompressed copy");
        assertEquals(newChunk, readChunkFromDisk(file, pos));
        assertFalse(Files.exists(file.resolveSibling("r.0.0.linear.recompress.wip")),
                "refused recompression must clean up its temp file");
    }

    @ParameterizedTest
    @EnumSource(CompressionAlgorithm.Algorithm.class)
    void recompressionStillUpgradesWhenNothingChanged(CompressionAlgorithm.Algorithm algorithm) throws Exception {
        Path file = tempDir.resolve("region/r.0.0.linear");
        ChunkPos pos = new ChunkPos(0, 0);
        CompoundTag chunk = compressibleChunk("steady");
        LinearTestData.writeRegion(file, Map.of(pos, chunk));

        IdleRecompressor.RecompressResult result =
                IdleRecompressor.recompressFile(file, algorithm, targetLevel(algorithm));

        assertEquals(IdleRecompressor.RecompressOutcome.UPGRADED, result.outcome());
        CompressionAlgorithm.Encoded onDisk = CompressionAlgorithm.decode(
                LinearRegionFile.readEncodedLinearFile(file).compressionLevel & 0xFF);
        assertEquals(algorithm, onDisk.algorithm());
        assertTrue(LinearRegionFile.verifyOnDisk(file).ok);
        assertEquals(chunk, readChunkFromDisk(file, pos));
        assertFalse(Files.exists(file.resolveSibling("r.0.0.linear.recompress.wip")));
    }

    // ---------------------------------------------------------------- helpers

    private static int targetLevel(CompressionAlgorithm.Algorithm algorithm) {
        return algorithm == CompressionAlgorithm.Algorithm.BROTLI
                ? CompressionAlgorithm.BROTLI_QUALITY
                : CompressionAlgorithm.ZSTD_LEVEL;
    }

    /** Word-soup payload: compresses much better at high zstd levels / Brotli 11 than at live levels. */
    private static CompoundTag compressibleChunk(String kind) {
        CompoundTag tag = LinearTestData.simpleChunk(kind, 0, 0);
        Random random = new Random(1234L);
        StringBuilder sb = new StringBuilder(80_000);
        for (int i = 0; i < 12_000; i++) {
            sb.append('w').append(random.nextInt(200)).append(' ');
        }
        tag.putString("payload", sb.toString());
        return tag;
    }

    private static CompoundTag readChunkFromDisk(Path file, ChunkPos pos) throws IOException {
        LinearRegionFile reader = new LinearRegionFile(file, false);
        try (DataInputStream in = reader.read(pos)) {
            assertNotNull(in);
            CompoundTag tag = NbtIo.read(in);
            assertNotNull(tag);
            return tag;
        } finally {
            LinearRegionFile.ALL_OPEN.remove(reader);
            reader.releaseChunkData();
        }
    }
}