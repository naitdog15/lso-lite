package com.temog.legendarysurvivallite.config;

import java.util.ArrayList;
import java.util.List;

import com.temog.legendarysurvivallite.index.ThermalIndex;

import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.event.config.ModConfigEvent;

/**
 * Common config. Values are baked into volatile fields on load/reload so the mixins never touch
 * the spec on the hot path (and never throw if they run before the config has loaded).
 */
public final class LsoLiteConfig {
    public static final ForgeConfigSpec SPEC;

    private static final ForgeConfigSpec.IntValue LIMB_TICK_INTERVAL;
    private static final ForgeConfigSpec.DoubleValue PASS_THROUGH_CHANCE;
    private static final ForgeConfigSpec.DoubleValue PASS_THROUGH_MAX_HIT_FRACTION;
    private static final ForgeConfigSpec.IntValue MALUS_MAX_AMPLIFIER;
    private static final ForgeConfigSpec.BooleanValue TICK_STAGGERING;
    private static final ForgeConfigSpec.BooleanValue BLOCK_SCAN_CACHE;
    private static final ForgeConfigSpec.BooleanValue BLOCK_SCAN_PRE_REJECT;
    private static final ForgeConfigSpec.BooleanValue INDEX_ENABLED;
    private static final ForgeConfigSpec.BooleanValue INDEX_CLIENT_ENABLED;
    private static final ForgeConfigSpec.IntValue INDEX_BUILD_BUDGET;
    private static final ForgeConfigSpec.BooleanValue INDEX_PRE_REJECT;
    private static final ForgeConfigSpec.IntValue INDEX_VERIFY_EVERY;
    private static final ForgeConfigSpec.BooleanValue INDEX_RESULT_REUSE;
    private static final ForgeConfigSpec.IntValue INDEX_REUSE_ENTRIES;
    private static final ForgeConfigSpec.IntValue INDEX_REUSE_BUDGET_MB;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> INDEX_INCOMPATIBLE_MODS;

    /** Defaults are the shipped values; 1 / 0 / 255 reproduce upstream behaviour. */
    public static volatile int limbTickInterval = 10;
    public static volatile double passThroughChance = 0.35;
    public static volatile double passThroughMaxHitFraction = 0.5;
    public static volatile int malusMaxAmplifier = 0;
    public static volatile boolean tickStaggering = true;
    public static volatile boolean blockScanCache = true;
    public static volatile boolean blockScanPreReject = false;
    public static volatile boolean indexEnabled = false;
    public static volatile boolean indexClientEnabled = true;
    public static volatile int indexBuildBudget = 64;
    public static volatile boolean indexPreReject = true;
    public static volatile int indexVerifyEvery = 0;
    public static volatile boolean indexResultReuse = true;
    public static volatile int indexReuseEntries = 8;
    public static volatile int indexReuseBudgetMb = 8;
    public static volatile List<String> indexIncompatibleMods = List.of("axiom", "fastasyncworldedit", "fawe");

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        b.push("Limb Gate");
        LIMB_TICK_INTERVAL = b
                .comment("How often (in ticks) the body damage capability runs per player. 1 = upstream (every tick).",
                        "Rounded down to a divisor of 20 (1, 2, 4, 5, 10, 20) so the once-per-second work keeps its exact period.",
                        "Regeneration timers are scaled so regen speed does not change.")
                .defineInRange("Limb Tick Interval", 10, 1, 20);
        PASS_THROUGH_CHANCE = b
                .comment("Chance (0.0-1.0) that a hit to a player skips limb assignment and deals plain vanilla damage. 0 = upstream.")
                .defineInRange("Vanilla Pass Through Chance", 0.35, 0.0, 1.0);
        PASS_THROUGH_MAX_HIT_FRACTION = b
                .comment("Hits of at least this fraction of the player's max health never pass through (always wound limbs).",
                        "Sources with a damage_sources datapack entry never pass through either.")
                .defineInRange("Vanilla Pass Through Max Hit Fraction", 0.5, 0.0, 1.0);
        MALUS_MAX_AMPLIFIER = b
                .comment("Highest amplifier a limb malus effect can be applied at. 255 = upstream (no cap).")
                .defineInRange("Malus Max Amplifier", 0, 0, 255);
        b.pop();
        b.push("Temperature");
        TICK_STAGGERING = b
                .comment("Give each player a different starting phase for the temperature recalculation so they do not all run on the same tick.",
                        "The interval is unchanged. Also saves the timer under the key LSO reads back (LSO writes 'ticktimer' but reads 'tickTimer').")
                .define("Tick Staggering", true);
        b.pop();
        b.push("Block Scan");
        BLOCK_SCAN_CACHE = b
                .comment("Cache per-Block temperature data (identity-keyed) instead of re-resolving a registry key for every block the heat/cold scan visits.",
                        "Cleared whenever LSO's temperature block data is reloaded. Same results as LSO.")
                .define("Cache", true);
        BLOCK_SCAN_PRE_REJECT = b
                .comment("Skip the whole block heat/cold scan up front when no temperature-bearing block exists in the scan area.",
                        "OFF by default: LSO's scan can reach a few blocks past its nominal range, so this trades a small chance of",
                        "missing a real heat or cold source for the saved scan.")
                .define("Pre Reject", false);
        b.pop();
        b.push("Index");
        INDEX_ENABLED = b
                .comment("Keep a per-chunk-section index of blocks that carry temperature data. OFF until the index is signed off:",
                        "while off, no section is ever indexed and block writes pay a single field read.")
                .define("Enabled", false);
        INDEX_CLIENT_ENABLED = b
                .comment("Also index the client level (only used when the index is enabled).")
                .define("Client Enabled", true);
        INDEX_BUILD_BUDGET = b
                .comment("Most sections indexed per side per tick; a reload or a fresh world therefore spreads its builds over ticks.")
                .defineInRange("Build Budget", 64, 1, 4096);
        INDEX_PRE_REJECT = b
                .comment("With the index on, answer the block heat/cold scan with exactly 0.0 when no block with temperature data lies in the area the scan can read.",
                        "Exact: any doubt (chunk not loaded, unbuilt section, unusual reach or distance multipliers, other thread) runs the ordinary scan.")
                .define("Pre Reject", true);
        INDEX_VERIFY_EVERY = b
                .comment("Check every Nth pre-reject answer against the real scan. 0 = never. A difference returns the scan's answer and turns pre-reject off for that level.")
                .defineInRange("Verify Every", 0, 0, 1_000_000);
        INDEX_RESULT_REUSE = b
                .comment("With the index on, give a scan the answer it already computed when nothing it could read has changed:",
                        "same call position, same distance settings, and every index section in the scan area unchanged since.",
                        "Exact: any change to a block anywhere in the area, a world reload or a settings change makes the next call scan again.")
                .define("Result Reuse", true);
        INDEX_REUSE_ENTRIES = b
                .comment("Remembered answers kept per player (calls without a player share 64 per dimension).")
                .defineInRange("Reuse Entries Per Player", 8, 1, 64);
        INDEX_REUSE_BUDGET_MB = b
                .comment("Most memory, in MiB, all remembered answers together may hold (each one keeps a list of the sections it was computed from).",
                        "Over the budget the least recently used answers are forgotten; an answer larger than the whole budget is not remembered.")
                .defineInRange("Reuse Memory Budget Mb", 8, 1, 512);
        INDEX_INCOMPATIBLE_MODS = b
                .comment("Mod ids that edit chunk sections without going through the section's setBlockState. If any is loaded the index stays off.")
                .defineListAllowEmpty("Incompatible Mods", List.of("axiom", "fastasyncworldedit", "fawe"), o -> o instanceof String);
        b.pop();
        SPEC = b.build();
    }

    private LsoLiteConfig() {}

    public static void onConfigEvent(ModConfigEvent event) {
        if (event.getConfig().getSpec() == SPEC) {
            bake();
        }
    }

    private static void bake() {
        limbTickInterval = LIMB_TICK_INTERVAL.get();
        passThroughChance = PASS_THROUGH_CHANCE.get();
        passThroughMaxHitFraction = PASS_THROUGH_MAX_HIT_FRACTION.get();
        malusMaxAmplifier = MALUS_MAX_AMPLIFIER.get();
        tickStaggering = TICK_STAGGERING.get();
        blockScanCache = BLOCK_SCAN_CACHE.get();
        blockScanPreReject = BLOCK_SCAN_PRE_REJECT.get();
        indexEnabled = INDEX_ENABLED.get();
        indexClientEnabled = INDEX_CLIENT_ENABLED.get();
        indexBuildBudget = INDEX_BUILD_BUDGET.get();
        indexPreReject = INDEX_PRE_REJECT.get();
        indexVerifyEvery = INDEX_VERIFY_EVERY.get();
        indexResultReuse = INDEX_RESULT_REUSE.get();
        indexReuseEntries = INDEX_REUSE_ENTRIES.get();
        indexReuseBudgetMb = INDEX_REUSE_BUDGET_MB.get();
        List<String> mods = new ArrayList<>();
        for (Object o : INDEX_INCOMPATIBLE_MODS.get()) {
            mods.add(String.valueOf(o));
        }
        indexIncompatibleMods = List.copyOf(mods);
        ThermalIndex.onConfigChanged();
    }
}
