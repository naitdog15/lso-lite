package com.temog.legendarysurvivallite.index;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import com.mojang.logging.LogUtils;
import com.temog.legendarysurvivallite.config.LsoLiteConfig;
import com.temog.legendarysurvivallite.scan.BlockScanEngine;
import com.temog.legendarysurvivallite.scan.ScanOutcome;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import org.slf4j.Logger;

import sfiomn.legendarysurvivaloverhaul.config.Config;

/**
 * Exact pre-reject for LSO's block heat/cold scan. If no section the scan can possibly read holds a block that carries LSO
 * temperature data, the scan's answer is exactly 0.0f and the walk is skipped. Anything that is not certain (index off,
 * wrong thread, a chunk or section that is not available, a configuration outside the proven range, a latched level, a
 * candidate in the box) leaves the call to the ordinary scan; "unknown" never means "empty".
 *
 * <p>The bound on what the scan can read is R = 3 * max(1, M) + 2 sideways and below, one more above (the origin's head
 * seed sits one block up), proven for integer M in 0..39 with every distance multiplier in [0, 1].
 *
 * <p>A sample of the answers given here can be checked against the real scan ({@code Verify Every}); a difference returns
 * the scan's answer, latches the pre-reject off for that level for the session and invalidates every section.
 */
public final class IndexQuery {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final int MAX_REACH = 39;
    /** Provider bit of LSO's own temperature blocks. */
    private static final int LSO_BIT = 1;

    public enum Decision {
        /** Pre-reject (or index) switched off: the ordinary scan runs, nothing is counted. */
        DISABLED,
        /** Client levels are served only when {@code Client Enabled} is on; this is that switch being off. */
        CLIENT,
        OFF_THREAD,
        OUT_OF_DOMAIN,
        LATCHED,
        /** Index not ready, a chunk or section missing, or the build budget is spent. */
        UNKNOWN,
        /** A candidate lies in the reach box: the ordinary scan decides. */
        CANDIDATE,
        /** No candidate can be read: the answer is exactly 0.0f. */
        REJECT,
        ERROR
    }

    public static final LongAdder CALLS = new LongAdder();
    public static final LongAdder REJECTS = new LongAdder();
    public static final LongAdder CANDIDATES = new LongAdder();
    public static final LongAdder UNKNOWNS = new LongAdder();
    public static final LongAdder OUT_OF_DOMAIN = new LongAdder();
    public static final LongAdder OFF_THREAD = new LongAdder();
    public static final LongAdder LATCHED_CALLS = new LongAdder();
    /** Calls on a client level (whatever their outcome). */
    public static final LongAdder CLIENT_CALLS = new LongAdder();
    /** Client-level calls the index answered or vouched for (pre-reject or candidate with a known area). */
    public static final LongAdder CLIENT_SERVED = new LongAdder();
    public static final LongAdder CLIENT_REUSE_HITS = new LongAdder();
    public static final LongAdder ERRORS = new LongAdder();
    public static final LongAdder VERIFIED = new LongAdder();
    public static final LongAdder MISMATCHES = new LongAdder();
    public static final LongAdder LATCHES = new LongAdder();

    public static final LongAdder REUSE_LOOKUPS = new LongAdder();
    /** Calls answered from a remembered result (the scan was skipped). */
    public static final LongAdder REUSE_HITS = new LongAdder();
    public static final LongAdder REUSE_MISSES = new LongAdder();
    /** Candidate calls that could not be remembered: an unsafe state or a retired section in the box. */
    public static final LongAdder REUSE_UNSAFE = new LongAdder();
    /** Remembered answers that came from a scan which had to be redone without the visited-position backstop. */
    public static final LongAdder REUSE_CAPPED_STORED = new LongAdder();
    public static final LongAdder REUSE_VERIFIED = new LongAdder();
    public static final LongAdder REUSE_MISMATCHES = new LongAdder();

    /** What one pass over the sections of the reach box saw. Owner-thread scratch, reused by every call. */
    public static final class Survey {
        /** (id, rev) of each section of the box, in the box's fixed iteration order. */
        public long[] vec = new long[512];
        public int len;
        /** The pass reached the end of the box (no missing chunk, section or build budget). */
        public boolean complete;
        public boolean candidate;
        /** Some section holds a state whose face shape is not a function of the state alone. */
        public boolean unsafe;
        public boolean retired;

        void reset() {
            len = 0;
            complete = false;
            candidate = false;
            unsafe = false;
            retired = false;
        }

        void add(ThermalSectionData d) {
            if (len + 2 > vec.length) {
                vec = java.util.Arrays.copyOf(vec, vec.length * 2);
            }
            vec[len++] = d.id;
            vec[len++] = d.rev;
            if (d.unsafeCount > 0) {
                unsafe = true;
            }
            if (d.retired) {
                retired = true;
            }
        }
    }

    /** One scratch survey per logical side: in single-player the server thread and the client thread query at once. */
    private static final Survey SURVEY_SERVER = new Survey();
    private static final Survey SURVEY_CLIENT = new Survey();
    private static final AtomicLong REUSE_SEQ = new AtomicLong();
    private static final AtomicLong REJECT_SEQ = new AtomicLong();
    private static final Set<Level> LATCHED = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static volatile boolean anyLatched;
    private static volatile boolean errorLogged;
    /** Dev self-test: the mismatch it provokes on purpose is logged at INFO instead of WARN. */
    public static volatile boolean expectMismatch;

    private IndexQuery() {}

    /** The hook's entry: the same float as LSO's scan, without the walk when it can be proven to be 0.0f. */
    public static float influence(Level level, BlockPos origin, int reach) {
        return influence(level, origin, reach, null, null);
    }

    public static float influence(Level level, BlockPos origin, int reach, ScanOutcome outcome) {
        return influence(level, origin, reach, null, outcome);
    }

    /**
     * Same, and {@code outcome} (when given) says whether the answer may be remembered: not after a scan that reached the
     * visited-position backstop, and not when the index declined to vouch for the area (every decision but REJECT and
     * CANDIDATE) or a sampled check caught a wrong answer. A capped scan is flagged but its (exact) answer is still reused. {@code owner} is the calling player's id (null for a thermometer,
     * item frame or other call without a player); it only decides which small LRU a remembered answer lives in.
     */
    public static float influence(Level level, BlockPos origin, int reach, UUID owner, ScanOutcome outcome) {
        Survey survey = LsoLiteConfig.indexResultReuse ? (level.isClientSide ? SURVEY_CLIENT : SURVEY_SERVER) : null;
        Decision d = decide(level, origin, reach, survey);
        if (outcome != null) {
            outcome.fallback = d != Decision.REJECT && d != Decision.CANDIDATE;
        }
        if (d == Decision.CANDIDATE && survey != null && survey.complete) {
            return reusable(level, origin, reach, owner, survey, outcome);
        }
        if (d != Decision.REJECT) {
            return BlockScanEngine.influence(level, origin, reach, outcome);
        }
        if (outcome != null) {
            outcome.capped = false;
        }
        int every = LsoLiteConfig.indexVerifyEvery;
        if (every > 0 && REJECT_SEQ.get() % every == 0) {
            float real = BlockScanEngine.influence(level, origin, reach, outcome);
            VERIFIED.increment();
            if (Float.compare(real, 0.0F) != 0) {
                mismatch(level, origin, reach, real, "pre-reject answered 0.0");
                if (outcome != null) {
                    outcome.fallback = true;
                }
                return real;
            }
            if (outcome != null) {
                // the walk was only a check; the answer given is the proven 0.0
                outcome.capped = false;
            }
        }
        return 0.0F;
    }

    /** A candidate sits in the box and the whole box was surveyed: answer from a remembered result or scan and remember. */
    private static float reusable(Level level, BlockPos origin, int reach, UUID owner, Survey sv, ScanOutcome outcome) {
        if (sv.unsafe || sv.retired) {
            REUSE_UNSAFE.increment();
            return BlockScanEngine.influence(level, origin, reach, outcome);
        }
        IndexSnapshot snap = ThermalIndex.sideOf(level).published();
        boolean sky = !level.dimensionType().hasCeiling() || level.canSeeSky(origin);
        // every load of LSO's temperature data counts, even one that keeps the same block ids but changes the numbers
        long flags = (LsoLiteConfig.blockScanPreReject ? 1L : 0L) | (LsoLiteConfig.blockScanCache ? 2L : 0L)
                | ((long) BlockScanEngine.invalidations << 8);
        ReuseCache.Entry e = ReuseCache.slot(level, owner, LsoLiteConfig.indexReuseEntries, origin.asLong(), reach, sky,
                Double.doubleToRawLongBits(Config.Baked.tempInfluenceUpDistMultiplier),
                Double.doubleToRawLongBits(Config.Baked.tempInfluenceOutsideDistMultiplier),
                Double.doubleToRawLongBits(Config.Baked.tempInfluenceInWaterDistMultiplier),
                snap.dataEpoch, snap.configGen, flags);
        REUSE_LOOKUPS.increment();
        if (e.matches(sv)) {
            float cached = e.result();
            int every = LsoLiteConfig.indexVerifyEvery;
            if (every > 0 && REUSE_SEQ.incrementAndGet() % every == 0) {
                float real = BlockScanEngine.influence(level, origin, reach, outcome);
                REUSE_VERIFIED.increment();
                if (Float.compare(real, cached) != 0) {
                    REUSE_MISMATCHES.increment();
                    e.invalidate();
                    mismatch(level, origin, reach, real, "a remembered result said " + cached + " and");
                    if (outcome != null) {
                        outcome.fallback = true;
                    }
                    return real;
                }
                if (outcome != null) {
                    outcome.capped = false;
                }
            }
            if (outcome != null) {
                outcome.capped = false;
            }
            REUSE_HITS.increment();
            if (level.isClientSide) {
                CLIENT_REUSE_HITS.increment();
            }
            return cached;
        }
        REUSE_MISSES.increment();
        ScanOutcome local = outcome != null ? outcome : new ScanOutcome();
        float value = BlockScanEngine.influence(level, origin, reach, local);
        // A scan that reached the visited-position backstop was redone without it, so its value is LSO's own answer and
        // depends on exactly the same box: it is remembered too (those are the scans most worth skipping).
        if (local.capped) {
            REUSE_CAPPED_STORED.increment();
        }
        e.store(sv, value);
        return value;
    }

    /** Decides how a call is answered and counts it. Touches no block; safe to call from any thread. */
    public static Decision decide(Level level, BlockPos origin, int reach) {
        return decide(level, origin, reach, null);
    }

    /** Same; with a survey the whole box is walked and its section vector recorded (no early exit on a candidate). */
    public static Decision decide(Level level, BlockPos origin, int reach, Survey survey) {
        if (!LsoLiteConfig.indexPreReject || !ThermalIndex.active()) {
            return Decision.DISABLED;
        }
        CALLS.increment();
        boolean client = level.isClientSide;
        if (client) {
            CLIENT_CALLS.increment();
            if (!LsoLiteConfig.indexClientEnabled) {
                return Decision.CLIENT;
            }
        }
        if (!ThermalIndex.isOwnerThread(level)) {
            OFF_THREAD.increment();
            ThermalIndex.sideOf(level).offThreadQueries.increment();
            return Decision.OFF_THREAD;
        }
        if (!inDomain(reach)) {
            OUT_OF_DOMAIN.increment();
            return Decision.OUT_OF_DOMAIN;
        }
        if (anyLatched && LATCHED.contains(level)) {
            LATCHED_CALLS.increment();
            return Decision.LATCHED;
        }
        try {
            Decision d = query(level, origin, reach, survey);
            switch (d) {
                case REJECT -> {
                    REJECTS.increment();
                    REJECT_SEQ.incrementAndGet();
                    if (client) {
                        CLIENT_SERVED.increment();
                    }
                }
                case CANDIDATE -> {
                    CANDIDATES.increment();
                    if (client) {
                        CLIENT_SERVED.increment();
                    }
                }
                default -> UNKNOWNS.increment();
            }
            return d;
        } catch (RuntimeException e) {
            ERRORS.increment();
            if (!errorLogged) {
                errorLogged = true;
                LOGGER.warn("[LSO Lite] thermal index pre-reject failed once; that call used the ordinary scan", e);
            }
            return Decision.ERROR;
        }
    }

    /** Proven domain: integer M 0..39 and every distance multiplier a finite number in [0, 1] (NaN and infinities fail). */
    public static boolean inDomain(int reach) {
        if (reach < 0 || reach > MAX_REACH) {
            return false;
        }
        return unit(Config.Baked.tempInfluenceUpDistMultiplier)
                && unit(Config.Baked.tempInfluenceOutsideDistMultiplier)
                && unit(Config.Baked.tempInfluenceInWaterDistMultiplier);
    }

    private static boolean unit(double m) {
        return m >= 0.0 && m <= 1.0;
    }

    /** Half-size of the box the scan can read around its origin (sideways and below; one more above). */
    public static int boundOf(int reach) {
        return 3 * Math.max(1, reach) + 2;
    }

    private static Decision query(Level level, BlockPos origin, int reach, Survey survey) {
        if (survey != null) {
            survey.reset();
        }
        IndexSide side = ThermalIndex.sideOf(level);
        IndexSnapshot snap = side.snapshot();
        if (!snap.ready) {
            side.notReady.increment();
            return Decision.UNKNOWN;
        }
        int r = boundOf(reach);
        int x0 = origin.getX() - r;
        int x1 = origin.getX() + r;
        int z0 = origin.getZ() - r;
        int z1 = origin.getZ() + r;
        int y0 = Math.max(origin.getY() - r, level.getMinBuildHeight());
        int y1 = Math.min(origin.getY() + r + 1, level.getMaxBuildHeight() - 1);
        if (y0 > y1) {
            return Decision.UNKNOWN;
        }
        boolean found = false;
        var source = level.getChunkSource();
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) {
            for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                LevelChunk chunk = source.getChunkNow(cx, cz);
                if (chunk == null) {
                    return Decision.UNKNOWN;
                }
                LevelChunkSection[] sections = chunk.getSections();
                int lo = Math.max(chunk.getSectionIndex(y0), 0);
                int hi = Math.min(chunk.getSectionIndex(y1), sections.length - 1);
                if (lo > hi) {
                    return Decision.UNKNOWN;
                }
                for (int s = lo; s <= hi; s++) {
                    ThermalSectionData d = side.sectionData(level, sections[s], snap);
                    if (d == null) {
                        return Decision.UNKNOWN;
                    }
                    if (survey != null) {
                        survey.add(d);
                    }
                    if (!found && (d.providerMask & LSO_BIT) != 0
                            && candidateInBox(d, cx << 4, chunk.getSectionYFromSectionIndex(s) << 4, cz << 4, x0, x1, y0, y1, z0, z1)) {
                        if (survey == null) {
                            return Decision.CANDIDATE;
                        }
                        found = true;
                    }
                }
            }
        }
        if (survey != null) {
            survey.complete = true;
            survey.candidate = found;
        }
        return found ? Decision.CANDIDATE : Decision.REJECT;
    }

    private static boolean candidateInBox(ThermalSectionData d, int bx, int by, int bz, int x0, int x1, int y0, int y1, int z0, int z1) {
        if (bx >= x0 && bx + 15 <= x1 && by >= y0 && by + 15 <= y1 && bz >= z0 && bz + 15 <= z1) {
            return true;
        }
        for (int i = 0; i < d.count; i++) {
            if ((d.bitsAtSlot(i) & LSO_BIT) == 0) {
                continue;
            }
            int local = d.positionAt(i);
            int x = bx + (local & 15);
            int z = bz + ((local >> 4) & 15);
            int y = by + ((local >> 8) & 15);
            if (x >= x0 && x <= x1 && y >= y0 && y <= y1 && z >= z0 && z <= z1) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- mismatch / latch

    private static void mismatch(Level level, BlockPos origin, int reach, float real, String what) {
        MISMATCHES.increment();
        boolean first = latch(level);
        if (first) {
            String message = String.format("[LSO Lite] thermal index %s but the scan answered %s at %s (reach %d) in %s; "
                    + "pre-reject and reuse are latched off for this level until /lsolite index rebuild", what, real, origin, reach, level.dimension().location());
            if (expectMismatch) {
                LOGGER.info(message);
            } else {
                LOGGER.warn(message);
            }
        }
    }

    /** Latches pre-reject off for a level and drops every section of its side. True if it was not latched before. */
    private static boolean latch(Level level) {
        boolean added = LATCHED.add(level);
        anyLatched = true;
        if (added) {
            LATCHES.increment();
        }
        ThermalIndex.sideOf(level).requestData();
        ReuseCache.dropLevel(level);
        return added;
    }

    public static boolean isLatched(Level level) {
        return anyLatched && LATCHED.contains(level);
    }

    /** Deliberate re-enable: forget every latch. Sections were already invalidated when each latch was set. */
    public static void clearLatches() {
        LATCHED.clear();
        anyLatched = false;
    }

    /** One line for /lsolite index stats. */
    public static String describe() {
        return String.format("preReject: calls=%d rejects=%d candidates=%d unknown=%d outOfDomain=%d offThread=%d latchedCalls=%d clientCalls=%d clientServed=%d clientSkips=%d"
                        + " errors=%d verified=%d mismatches=%d latches=%d",
                CALLS.sum(), REJECTS.sum(), CANDIDATES.sum(), UNKNOWNS.sum(), OUT_OF_DOMAIN.sum(), OFF_THREAD.sum(), LATCHED_CALLS.sum(),
                CLIENT_CALLS.sum(), CLIENT_SERVED.sum(), CLIENT_REUSE_HITS.sum(), ERRORS.sum(), VERIFIED.sum(), MISMATCHES.sum(), LATCHES.sum())
                + String.format(" | reuse: lookups=%d skips=%d misses=%d unsafe=%d verified=%d mismatches=%d entries=%d vectorKB=%d cappedStored=%d",
                REUSE_LOOKUPS.sum(), REUSE_HITS.sum(), REUSE_MISSES.sum(), REUSE_UNSAFE.sum(), REUSE_VERIFIED.sum(),
                REUSE_MISMATCHES.sum(), ReuseCache.entries(), ReuseCache.vectorBytes() / 1024, REUSE_CAPPED_STORED.sum());
    }
}
