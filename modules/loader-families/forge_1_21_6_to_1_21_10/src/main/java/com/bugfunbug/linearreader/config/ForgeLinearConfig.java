package com.bugfunbug.linearreader.config;

import com.bugfunbug.linearreader.LinearRuntime;
import net.minecraftforge.common.ForgeConfigSpec;

/**
 * Shared Forge/NeoForge config registration for LinearRuntime.
 *
 * Owns the ForgeConfigSpec-backed config and pushes current values into
 * LinearConfig on load and on change so all mod logic stays loader-agnostic.
 */
public final class ForgeLinearConfig {

    private ForgeLinearConfig() {}

    public static final ForgeConfigSpec SPEC;

    private static final ForgeConfigSpec.IntValue     COMPRESSION_LEVEL;
    private static final ForgeConfigSpec.IntValue     REGION_CACHE_SIZE;
    private static final ForgeConfigSpec.BooleanValue BACKUP_ENABLED;
    private static final ForgeConfigSpec.IntValue     BACKUP_MIN_CHANGED_CHUNKS;
    private static final ForgeConfigSpec.IntValue     BACKUP_MIN_CHANGED_KB;
    private static final ForgeConfigSpec.IntValue     BACKUP_MAX_AGE_MINUTES;
    private static final ForgeConfigSpec.IntValue     BACKUP_QUIET_SECONDS;
    private static final ForgeConfigSpec.IntValue     REGIONS_PER_SAVE_TICK;
    private static final ForgeConfigSpec.IntValue     CONFIRM_WINDOW_SECONDS;
    private static final ForgeConfigSpec.IntValue     PRESSURE_FLUSH_MIN_DIRTY_REGIONS;
    private static final ForgeConfigSpec.IntValue     PRESSURE_FLUSH_MAX_DIRTY_REGIONS;
    private static final ForgeConfigSpec.IntValue     SLOW_IO_THRESHOLD_MS;
    private static final ForgeConfigSpec.IntValue     DISK_SPACE_WARN_GB;
    private static final ForgeConfigSpec.BooleanValue AUTO_RECOMPRESS_ENABLED;
    private static final ForgeConfigSpec.IntValue     IDLE_THRESHOLD_MINUTES;
    private static final ForgeConfigSpec.IntValue     RECOMPRESS_MIN_FREE_RAM_PERCENT;
    private static final ForgeConfigSpec.BooleanValue BULK_CONVERT_ON_LOAD;
    private static final ForgeConfigSpec.IntValue     PRUNE_MAX_INHABITED_TIME_TICKS;
    private static final ForgeConfigSpec.IntValue     PRUNE_MIN_REGION_QUIET_HOURS;
    private static final ForgeConfigSpec.ConfigValue<String> IDLE_RECOMPRESS_ALGORITHM;
    private static final ForgeConfigSpec.ConfigValue<String> BACKUP_COMPRESSION_ALGORITHM;
    private static final ForgeConfigSpec.BooleanValue BACKUP_ON_CONVERT;
    private static final ForgeConfigSpec.BooleanValue REQUIRE_BENCH_RESET;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        builder.comment("LinearReader - server-side settings");

        COMPRESSION_LEVEL = builder
                .comment(
                        "Zstd level used for normal .linear writes. Range: 1-22.",
                        "4-6 = recommended for normal server use.",
                        "22 = slowest, smallest output.",
                        "Default = 4"
                )
                .defineInRange("compressionLevel", 4, 1, 22);

        REGION_CACHE_SIZE = builder
                .comment(
                        "Maximum number of region files kept open in the cache.",
                        "Higher = faster repeated access across many regions.",
                        "Lower = less RAM use, but more cache misses and disk reads.",
                        "Default = 128"
                )
                .defineInRange("regionCacheSize", 128, 8, 1024);

        BACKUP_ENABLED = builder
                .comment(
                        "Keep a .linear.bak in a backups/ folder next to each region file."
                )
                .define("backupEnabled", true);

        BACKUP_MIN_CHANGED_CHUNKS = builder
                .comment(
                        "Minimum unique chunk changes since the last completed backup",
                        "before a refresh is allowed.",
                        "Default = 32"
                )
                .defineInRange("backupMinChangedChunks", 32, 1, 1024);

        BACKUP_MIN_CHANGED_KB = builder
                .comment(
                        "Minimum changed payload volume (KB) since the last completed",
                        "backup before a refresh is allowed.",
                        "Default = 2048"
                )
                .defineInRange("backupMinChangedKb", 2048, 64, 262144);

        BACKUP_MAX_AGE_MINUTES = builder
                .comment(
                        "Maximum age of a changed backup before it must be refreshed.",
                        "Only applies when backupEnabled = true.",
                        "Default = 30"
                )
                .defineInRange("backupMaxAgeMinutes", 30, 1, 10080);

        BACKUP_QUIET_SECONDS = builder
                .comment(
                        "Region quiet time required before a backup refresh is allowed.",
                        "Set to 0 to disable the quiet-time check.",
                        "Default = 60"
                )
                .defineInRange("backupQuietSeconds", 60, 0, 3600);

        REGIONS_PER_SAVE_TICK = builder
                .comment(
                        "Maximum dirty regions submitted to the background flush executor",
                        "per server tick during a world save.",
                        "Higher drains backlog faster, but increases save-time work.",
                        "Default = 4"
                )
                .defineInRange("regionsPerSaveTick", 4, 1, 64);

        CONFIRM_WINDOW_SECONDS = builder
                .comment(
                        "Confirmation window shared by prune-chunks and sync-backups.",
                        "Commands must be confirmed again after this many seconds.",
                        "Default = 60"
                )
                .defineInRange("confirmWindowSeconds", 60, 10, 3600);

        PRESSURE_FLUSH_MIN_DIRTY_REGIONS = builder
                .comment(
                        "Lower bound for the dynamic pressure-flush dirty-region target.",
                        "Smaller values make pressure flushing kick in more aggressively.",
                        "Default = 4"
                )
                .defineInRange("pressureFlushMinDirtyRegions", 4, 1, 64);

        PRESSURE_FLUSH_MAX_DIRTY_REGIONS = builder
                .comment(
                        "Upper bound for the dynamic pressure-flush dirty-region target.",
                        "Larger values allow more backlog before pressure flushing ramps up.",
                        "Default = 16"
                )
                .defineInRange("pressureFlushMaxDirtyRegions", 16, 1, 128);

        SLOW_IO_THRESHOLD_MS = builder
                .comment(
                        "Warn in the log if a region read or write takes longer than",
                        "this many milliseconds. Set to -1 to disable.",
                        "Default = 500"
                )
                .defineInRange("slowIoThresholdMs", 500, -1, 30000);

        DISK_SPACE_WARN_GB = builder
                .comment(
                        "Warn before writing if free disk space falls below this value (GB).",
                        "Set to -1 to disable.",
                        "Default = 1"
                )
                .defineInRange("diskSpaceWarnGb", 1, -1, 1000);

        AUTO_RECOMPRESS_ENABLED = builder
                .comment(
                        "Enable automatic idle recompression after the server has had",
                        "no chunk I/O for the configured threshold.",
                        "Manual /linearreader afk-compress still works when this is false.",
                        "Default = true"
                )
                .define("autoRecompressEnabled", true);

        IDLE_THRESHOLD_MINUTES = builder
                .comment(
                        "Minutes with no chunk I/O before automatic recompression may start.",
                        "Only applies when autoRecompressEnabled = true.",
                        "Default = 20"
                )
                .defineInRange("idleThresholdMinutes", 20, 5, 1440);

        RECOMPRESS_MIN_FREE_RAM_PERCENT = builder
                .comment(
                        "Minimum available JVM heap headroom required during recompression.",
                        "If the worker drops below this percent it pauses for a few minutes",
                        "before trying again.",
                        "Default = 15"
                )
                .defineInRange("recompressMinFreeRamPercent", 15, 5, 50);

        BULK_CONVERT_ON_LOAD = builder
                .comment(
                        "If true, converts every legacy .mca file in the world to .linear",
                        "immediately on startup, before the world becomes joinable.",
                        "If false, conversion still happens automatically for the whole world,",
                        "but runs in the background after the server has finished starting,",
                        "so players can join immediately.",
                        "Default = true"
                )
                .define("bulkConvertOnLoad", true);
        PRUNE_MAX_INHABITED_TIME_TICKS = builder
                .comment(
                        "Maximum cumulative InhabitedTime (in ticks) a chunk can have and",
                        "still be eligible for /linearreader prune-chunks.",
                        "A single flythrough is roughly 20-100 ticks; a repeatedly-visited",
                        "chunk accumulates well past this.",
                        "Default = 1200 (about 1 minute of cumulative loaded time)"
                )
                .defineInRange("pruneMaxInhabitedTimeTicks", 1200, 0, 1_000_000);

        PRUNE_MIN_REGION_QUIET_HOURS = builder
                .comment(
                        "Hours a region file must have no writes before its chunks become",
                        "eligible for pruning. Protects areas someone is actively playing near.",
                        "Set to 0 to disable this check.",
                        "Default = 12"
                )
                .defineInRange("pruneMinRegionQuietHours", 12, 0, 8760);
        IDLE_RECOMPRESS_ALGORITHM = builder
                .comment(
                        "Which algorithm the idle/AFK recompressor uses for cold storage: \"zstd\" or \"brotli\".",
                        "Brotli produces smaller files but is much slower - only used for the",
                        "background/manual recompress pass, never live writes.",
                        "Default = zstd"
                )
                .define("idleRecompressAlgorithm", "zstd");

        BACKUP_COMPRESSION_ALGORITHM = builder
                .comment(
                        "Which algorithm backups (.linear.bak files) use for cold storage: \"zstd\" or \"brotli\".",
                        "Default = zstd"
                )
                .define("backupCompressionAlgorithm", "zstd");
        BACKUP_ON_CONVERT = builder
                .comment(
                        "If true, a .linear.bak backup is queued for each region right after it",
                        "is converted from .mca. If false, conversion skips backups (less CPU and",
                        "disk work); the backup is created the next time that region is saved after a change.",
                        "Only applies when backupEnabled = true.",
                        "Default = true"
                )
                .define("backupOnConvert", true);
        REQUIRE_BENCH_RESET = builder
                .comment(
                        "Controls statistic collection (/linearreader bench, graph and the storage report).",
                        "If true, statistics stay off until /linearreader bench reset is run.",
                        "If false, statistics are collected automatically from startup.",
                        "Default = true"
                )
                .define("requireBenchReset", true);

        SPEC = builder.build();
    }

    /**
     * Call this from the ModConfigEvent.Loading and ModConfigEvent.Reloading
     * handlers in LinearReader so values stay current across /reload.
     */
    public static void pushToLinearConfig() {
        int pressureFlushMin = PRESSURE_FLUSH_MIN_DIRTY_REGIONS.get();
        int pressureFlushMax = Math.max(pressureFlushMin, PRESSURE_FLUSH_MAX_DIRTY_REGIONS.get());
        LinearConfig.update(
                COMPRESSION_LEVEL.get(),
                REGION_CACHE_SIZE.get(),
                BACKUP_ENABLED.get(),
                BACKUP_MIN_CHANGED_CHUNKS.get(),
                BACKUP_MIN_CHANGED_KB.get(),
                BACKUP_MAX_AGE_MINUTES.get(),
                BACKUP_QUIET_SECONDS.get(),
                REGIONS_PER_SAVE_TICK.get(),
                CONFIRM_WINDOW_SECONDS.get(),
                pressureFlushMin,
                pressureFlushMax,
                SLOW_IO_THRESHOLD_MS.get(),
                DISK_SPACE_WARN_GB.get(),
                AUTO_RECOMPRESS_ENABLED.get(),
                IDLE_THRESHOLD_MINUTES.get(),
                RECOMPRESS_MIN_FREE_RAM_PERCENT.get(),
                BULK_CONVERT_ON_LOAD.get(),
                PRUNE_MAX_INHABITED_TIME_TICKS.get(),
                PRUNE_MIN_REGION_QUIET_HOURS.get(),
                IDLE_RECOMPRESS_ALGORITHM.get(),
                BACKUP_COMPRESSION_ALGORITHM.get()
        );
        LinearConfig.setBackupOnConvert(BACKUP_ON_CONVERT.get());
        LinearConfig.setRequireBenchReset(REQUIRE_BENCH_RESET.get());
    }
}
