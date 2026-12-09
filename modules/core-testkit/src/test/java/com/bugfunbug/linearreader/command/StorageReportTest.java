package com.bugfunbug.linearreader.command;

import com.bugfunbug.linearreader.LinearStats;
import com.bugfunbug.linearreader.LinearTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageReportTest {

    @BeforeEach
    void setUp() {
        LinearTestSupport.resetState();
        LinearStats.enableAndReset();
    }

    @AfterEach
    void tearDown() {
        LinearTestSupport.resetState();
    }

    @Test
    void emptyCountersProduceReadableReport() {
        String report = StorageReport.build(0L, 0L);
        assertTrue(report.contains("No flushes recorded yet"));
        assertTrue(report.contains("No backups written"));
        assertFalse(report.contains("NaN"));
        assertFalse(report.contains("Infinity"));
    }

    @Test
    void recordedActivityAppearsInReport() {
        LinearStats.recordBackup(false, 2_000_000L);
        LinearStats.recordBackup(true, 4_000_000L);
        LinearStats.recordRecompressDone(10_000_000L, 4096L);
        LinearStats.recordRecompressDiscarded(5_000_000L);
        LinearStats.recordBlockingBarrier(30_000_000L, true);

        assertEquals(1L, LinearStats.INSTANCE.backupsCreated.sum());
        assertEquals(1L, LinearStats.INSTANCE.backupsRefreshed.sum());
        assertEquals(1L, LinearStats.INSTANCE.recompressDiscarded.sum());
        assertEquals(1L, LinearStats.INSTANCE.serverBarrierCount.sum());

        String report = StorageReport.build(10_000L, 4_000L);
        assertFalse(report.contains("No backups written"));
        assertFalse(report.contains("None recorded"));
        assertFalse(report.contains("NaN"));
    }

    @Test
    void bufferTallyOnlyGrowsWhenArrayActuallyGrows() {
        long before = LinearStats.INSTANCE.flushBufferBytes.sum();
        byte[] first = LinearStats.growFlushBuffer(null, 100);
        assertEquals(before + 100L, LinearStats.INSTANCE.flushBufferBytes.sum());

        assertSame(first, LinearStats.growFlushBuffer(first, 50));
        assertEquals(before + 100L, LinearStats.INSTANCE.flushBufferBytes.sum());

        LinearStats.growFlushBuffer(first, 300);
        assertEquals(before + 300L, LinearStats.INSTANCE.flushBufferBytes.sum());
    }
}