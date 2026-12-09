package com.bugfunbug.linearreader.command;

import com.bugfunbug.linearreader.LinearStats;
import com.bugfunbug.linearreader.linear.IdleRecompressor;
import com.bugfunbug.linearreader.linear.LinearRegionFile;

import java.util.Locale;

/**
 * Builds the activity half of /linearreader storage. Everything here is read from
 * LinearStats counters or cheap snapshots; nothing is computed on hot paths.
 * "~" and "(est.)" mark estimates; everything else is counted directly.
 */
public final class StorageReport {

    private StorageReport() {}

    public static String build(long liveBytes, long backupBytes) {
        StringBuilder sb = new StringBuilder();
        if (!LinearStats.isEnabled()) {
            LinearStats.enableAndReset();
            sb.append("§e  Activity counters were off, so they have just been started. ")
                    .append("Run this command again after the server has been busy for a while.\n");
        }
        LinearStats s = LinearStats.INSTANCE;
        sb.append("§6[LinearReader] Activity Report §8(counted over the last ")
                .append(fmtWindow(LinearStats.uptimeSeconds())).append(")\n");
        appendUsage(sb, liveBytes, backupBytes);
        appendFlushing(sb, s);
        appendBackups(sb, s, liveBytes, backupBytes);
        appendRecompress(sb, s);
        appendLoading(sb, s);
        appendMemory(sb, s);
        appendPerformance(sb, s);
        sb.append("§8  Not measured: native zstd/brotli memory, time chunk threads wait on region locks, ")
                .append("GC pauses caused by storage work, and per-tick time (use a profiler for those).");
        return sb.toString();
    }

    private static void appendUsage(StringBuilder sb, long live, long backup) {
        sb.append("§7§l  ── Storage usage ──§r\n");
        if (live <= 0L && backup <= 0L) {
            sb.append("§8  No .linear files found.\n");
            return;
        }
        sb.append("§7  Live minus backups: §f").append(fmtSize(live - backup));
        if (live > 0L) {
            sb.append("§7  Backups are §f")
                    .append(String.format(Locale.ROOT, "%.0f%%", backup * 100.0 / live))
                    .append("§7 of live size");
        }
        sb.append('\n');
    }

    private static void appendFlushing(StringBuilder sb, LinearStats s) {
        sb.append("§7§l  ── Flushing (saving regions to disk) ──§r\n");
        long n = s.regionFlushes.sum();
        if (n == 0L) {
            sb.append("§8  No flushes recorded yet.\n");
            return;
        }
        long ns = s.regionFlushNs.sum();
        long raw = s.bytesUncompressed.sum();
        long comp = s.bytesCompressed.sum();
        sb.append("§7  Flushes: §f").append(n)
                .append("§7  Total thread time: §f").append(fmtNs(ns))
                .append("§7  Avg: §f").append(fmtMs(LinearStats.avgMs(ns, n)))
                .append("§7  Slowest: §f").append(fmtMs(LinearStats.toMs(s.maxRegionFlushNs.get()))).append('\n');
        sb.append("§7  Raw data: §f").append(fmtSize(raw))
                .append("§7  Written (compressed): §f").append(fmtSize(comp))
                .append("§7  Saved: §a")
                .append(String.format(Locale.ROOT, "%.1f%%", LinearStats.compressionPct(raw, comp))).append('\n');
        sb.append("§8  Thread time is mostly on background threads and can exceed real time. ")
                .append("It only stalls the game when a save waits for it (see Performance impact).\n");
    }

    private static void appendBackups(StringBuilder sb, LinearStats s, long live, long backup) {
        sb.append("§7§l  ── Backups ──§r\n");
        long created = s.backupsCreated.sum();
        long refreshed = s.backupsRefreshed.sum();
        long jobs = created + refreshed;
        if (jobs == 0L) {
            sb.append("§8  No backups written in this window.\n");
        } else {
            long ns = s.backupNs.sum();
            sb.append("§7  Created: §f").append(created)
                    .append("§7  Refreshed: §f").append(refreshed)
                    .append("§7  Total time: §f").append(fmtNs(ns))
                    .append("§7  Avg per backup: §f").append(fmtMs(LinearStats.avgMs(ns, jobs))).append('\n');
            sb.append("§8  Backups use heavy compression on one background thread, so they are slow by design.\n");
        }
        sb.append("§7  Disk use: §f").append(fmtSize(backup));
        if (live > 0L) {
            sb.append("§7 vs live §f").append(fmtSize(live));
        }
        sb.append('\n');
    }

    private static void appendRecompress(StringBuilder sb, LinearStats s) {
        sb.append("§7§l  ── Idle recompression ──§r\n");
        long done = s.recompressJobs.sum();
        long discarded = s.recompressDiscarded.sum();
        if (done == 0L && discarded == 0L) {
            sb.append("§8  None recorded (it only runs while the server is quiet")
                    .append(IdleRecompressor.isRunning() ? "; a run is in progress now" : "").append(").\n");
            return;
        }
        long ns = s.recompressNs.sum();
        sb.append("§7  Completed: §f").append(done)
                .append("§7  Time: §f").append(fmtNs(ns));
        if (done > 0L) {
            sb.append("§7  Avg: §f").append(fmtMs(LinearStats.avgMs(ns, done)))
                    .append("§7  Space saved: §a").append(fmtSize(s.recompressBytesSaved.sum()));
        }
        sb.append('\n');
        sb.append("§7  Discarded (region changed after compressing): §f").append(discarded)
                .append("§7  Wasted time: §f").append(fmtNs(s.recompressDiscardedNs.sum())).append('\n');
        sb.append("§8  Excludes pauses waiting for free RAM, and jobs that found no size gain.\n");
    }

    private static void appendLoading(StringBuilder sb, LinearStats s) {
        sb.append("§7§l  ── Loading regions from disk ──§r\n");
        long loads = s.regionLoads.sum();
        if (loads == 0L) {
            sb.append("§8  No regions loaded from disk in this window.\n");
        } else {
            sb.append("§7  Cold loads: §f").append(loads)
                    .append("§7  Avg: §f").append(fmtMs(LinearStats.avgMs(s.regionLoadNs.sum(), loads)))
                    .append("§7  Slowest: §f").append(fmtMs(LinearStats.toMs(s.maxRegionLoadNs.get()))).append('\n');
            sb.append("§7  Avg split: read §f").append(fmtMs(LinearStats.avgMs(s.regionLoadReadNs.sum(), loads)))
                    .append("§7, verify §f").append(fmtMs(LinearStats.avgMs(s.regionLoadVerifyNs.sum(), loads)))
                    .append("§7, decompress §f").append(fmtMs(LinearStats.avgMs(s.regionLoadDecompressNs.sum(), loads)))
                    .append("§7, parse §f").append(fmtMs(LinearStats.avgMs(s.regionLoadParseNs.sum(), loads))).append('\n');
        }
        long hits = s.cacheHits.sum();
        long total = hits + s.cacheMisses.sum();
        if (total > 0L) {
            sb.append("§7  Region cache hit rate: §f")
                    .append(String.format(Locale.ROOT, "%.1f%%", hits * 100.0 / total)).append('\n');
        }
        sb.append("§7  Regions dropped from RAM to save memory: §f").append(s.residentEvictions.sum()).append('\n');
    }

    private static void appendMemory(StringBuilder sb, LinearStats s) {
        sb.append("§7§l  ── Memory ──§r\n");
        Runtime rt = Runtime.getRuntime();
        sb.append("§7  Java heap in use (measured): §f").append(fmtSize(rt.totalMemory() - rt.freeMemory()))
                .append("§7 of §f").append(fmtSize(rt.maxMemory())).append('\n');

        long resident = 0L;
        int open = 0;
        for (LinearRegionFile region : LinearRegionFile.ALL_OPEN) {
            open++;
            resident += region.estimateRamBytes();
        }
        sb.append("§7  Region chunk data in RAM (est.): §f~").append(fmtSize(resident))
                .append("§7 across §f").append(open).append("§7 open regions\n");

        sb.append("§7  Reusable Java buffers, grown since startup: flush §f")
                .append(fmtSize(s.flushBufferBytes.sum()))
                .append("§7, load §f").append(fmtSize(s.readBufferBytes.sum()))
                .append("§7, backup §f").append(fmtSize(s.recompressBufferBytes.sum())).append('\n');
        sb.append("§8  Buffer figures are summed over threads; threads that have since exited freed theirs, ")
                .append("so this is an upper bound. Temporary per-save/per-load arrays are not included.\n");
    }

    private static void appendPerformance(StringBuilder sb, LinearStats s) {
        sb.append("§7§l  ── Performance impact ──§r\n");
        long all = s.barrierCount.sum();
        if (all == 0L) {
            sb.append("§8  No blocking save/close waits recorded.\n");
            return;
        }
        long server = s.serverBarrierCount.sum();
        sb.append("§7  Blocking save/close waits: §f").append(all)
                .append("§7  Total: §f").append(fmtNs(s.barrierNs.sum()))
                .append("§7  Longest: §f").append(fmtMs(LinearStats.toMs(s.maxBarrierNs.get()))).append('\n');
        if (server == 0L) {
            sb.append("§7  Of those, on the server thread: §anone\n");
        } else {
            sb.append("§7  Of those, on the server thread: §f").append(server)
                    .append("§7  Total stall: §c").append(fmtNs(s.serverBarrierNs.sum()))
                    .append("§7  Longest stall: §c").append(fmtMs(LinearStats.toMs(s.maxServerBarrierNs.get()))).append('\n');
        }
        sb.append("§8  Server-thread time is a direct stall: the game was waiting for regions to finish writing.\n");
    }

    private static String fmtSize(long bytes) {
        if (bytes < 0L) return "-" + fmtSize(-bytes);
        if (bytes >= 1024L * 1024L * 1024L)
            return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        if (bytes >= 1024L * 1024L)
            return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
        if (bytes >= 1024L)
            return String.format(Locale.ROOT, "%.2f KB", bytes / 1024.0);
        return bytes + " B";
    }

    private static String fmtMs(double ms) {
        if (ms >= 60_000.0) return String.format(Locale.ROOT, "%.1f min", ms / 60_000.0);
        if (ms >= 1_000.0) return String.format(Locale.ROOT, "%.2f s", ms / 1_000.0);
        return String.format(Locale.ROOT, "%.1f ms", ms);
    }

    private static String fmtNs(long ns) {
        return fmtMs(ns / 1_000_000.0);
    }

    private static String fmtWindow(double seconds) {
        if (seconds < 60) return String.format(Locale.ROOT, "%.0fs", seconds);
        if (seconds < 3600) return String.format(Locale.ROOT, "%.0fm %.0fs", seconds / 60, seconds % 60);
        return String.format(Locale.ROOT, "%.0fh %.0fm", seconds / 3600, (seconds % 3600) / 60);
    }
}