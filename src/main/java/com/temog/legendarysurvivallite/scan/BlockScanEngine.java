package com.temog.legendarysurvivallite.scan;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.mojang.logging.LogUtils;
import com.temog.legendarysurvivallite.LsoLiteState;
import com.temog.legendarysurvivallite.config.LsoLiteConfig;
import com.temog.legendarysurvivallite.index.ThermalIndex;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraftforge.registries.ForgeRegistries;

import org.slf4j.Logger;

import sfiomn.legendarysurvivaloverhaul.api.data.json.JsonTemperatureBlock;
import sfiomn.legendarysurvivaloverhaul.api.data.manager.TemperatureDataManager;
import sfiomn.legendarysurvivaloverhaul.config.Config;
import sfiomn.legendarysurvivaloverhaul.util.MathUtil;
import sfiomn.legendarysurvivaloverhaul.util.SpreadPoint;

/**
 * Computes the heat/cold that nearby blocks put on a player, giving the same float as LSO's own block
 * modifier. The spread is a first-in-first-out walk over LSO's SpreadPoint objects; every point's
 * temperature is folded into a per-call tally as the point is created, so nothing is stored on the shared
 * modifier and client and server threads can scan at once.
 *
 * Two optional speed-ups: a per-Block cache of LSO's temperature entries, and an area pre-check that
 * answers 0 when no loaded section near the player can hold a block with temperature data.
 */
public final class BlockScanEngine {
    private static final Logger LOGGER = LogUtils.getLogger();

    /** Dev self-test switch: while true the hook leaves the call to LSO. */
    public static volatile boolean bypass;
    /** Counts data reloads; the dev self-test reads it. */
    public static volatile int invalidations;

    /** Set once if LSO's classes are not shaped as expected. */
    private static volatile boolean broken;

    private static final Direction[] DIRS = Direction.values();
    private static final int DEFAULT_SPREAD_LIMIT = 20_000;
    /** Visited-position backstop. Dev self-test only: the test lifts it to compare against LSO's uncapped walk. */
    public static volatile int spreadLimit = DEFAULT_SPREAD_LIMIT;
    /** Number of scans that reached the backstop with work still queued; each was rerun without the cap, so its result is LSO's. */
    private static final AtomicInteger CAP_HITS = new AtomicInteger();
    /** Dev self-test: when set, the next scans record how far from the origin they scored, and their raw sums. */
    public static volatile ScanProbe probe;
    private static final List<JsonTemperatureBlock> NO_DATA = List.of();

    private static volatile ConcurrentHashMap<Block, List<JsonTemperatureBlock>> blockData = new ConcurrentHashMap<>();
    /** Ids that have temperature data; null until a load has been seen. */
    private static volatile Set<ResourceLocation> dataIds;
    /** Blocks resolved from dataIds; null means rebuild on next use. */
    private static volatile Set<Block> bearingBlocks;

    private BlockScanEngine() {}

    /** Same float arithmetic as LSO: the max is narrowed to float, then divided by the float reach. */
    public static float usedFraction(int reach, double capacity) {
        return MathUtil.round(((float) Math.max(reach - capacity - 1.0, 0)) / (float) reach, 2);
    }

    // ---------------------------------------------------------------- hooks

    public static boolean takesOver() {
        return LsoLiteState.scanOk && !broken && !bypass;
    }

    public static void giveUp(LinkageError e) {
        if (!broken) {
            broken = true;
            LOGGER.warn("[LSO Lite] block scan replacement is off: LSO's classes changed ({})", e.toString());
        }
    }

    public static synchronized void dataChanged(Set<ResourceLocation> ids) {
        invalidations++;
        blockData = new ConcurrentHashMap<>();
        bearingBlocks = null;
        dataIds = ids == null ? null : Set.copyOf(ids);
        ThermalIndex.onLsoData(ids);
    }

    /** Blocks that have LSO temperature data, or null before any data was seen. Shared with the thermal index. */
    public static Set<Block> bearingBlocks() {
        return bearing();
    }

    public static int capHits() {
        return CAP_HITS.get();
    }

    // ---------------------------------------------------------------- entry

    public static float influence(Level level, BlockPos origin, int reach) {
        return influence(level, origin, reach, null);
    }

    /**
     * Same as above; when {@code outcome} is given it says whether the answer may be remembered for reuse. A scan that
     * reached the visited-position backstop is abandoned and redone without it (LSO's own walk has no limit), and that
     * answer is marked uncacheable because it came from the slow path.
     */
    public static float influence(Level level, BlockPos origin, int reach, ScanOutcome outcome) {
        if (outcome != null) {
            outcome.capped = false;
        }
        ScanProbe watch = probe;
        if (watch != null) {
            watch.begin(origin);
        }
        if (LsoLiteConfig.blockScanPreReject && nothingInReach(level, origin, reach)) {
            if (watch != null) {
                watch.rejected = true;
            }
            return 0.0F;
        }
        Tally tally = new Tally(level, reach, LsoLiteConfig.blockScanCache ? blockData : null);
        int limit = spreadLimit;
        if (spread(level, origin, reach, tally, watch, limit)) {
            CAP_HITS.incrementAndGet();
            if (outcome != null) {
                outcome.capped = true;
            }
            int stoppedAt = 0;
            if (watch != null) {
                stoppedAt = watch.abortVisited;
                watch.begin(origin);
            }
            tally = new Tally(level, reach, LsoLiteConfig.blockScanCache ? blockData : null);
            spread(level, origin, reach, tally, watch, Integer.MAX_VALUE);
            if (watch != null) {
                watch.capHit = true;
                watch.abortVisited = stoppedAt;
            }
        }
        if (watch != null) {
            watch.finish(tally.hottest, tally.coldest, tally.hotSum, tally.coldSum);
        }
        return tally.result();
    }

    // ---------------------------------------------------------------- spread

    /**
     * Returns true if the walk stopped because it would have visited more than {@code limit} distinct positions (the
     * tally is then incomplete). The stop is exact: the walk leaves every loop as soon as the position past the limit is
     * met, so it never creates or scores anything beyond {@code limit} visited positions.
     */
    private static boolean spread(Level level, BlockPos origin, int reach, Tally tally, ScanProbe watch, int limit) {
        boolean sky = !level.dimensionType().hasCeiling() || level.canSeeSky(origin);
        PosSet seen = new PosSet();
        ArrayDeque<SpreadPoint> pending = new ArrayDeque<>();

        BlockPos head = origin.above();
        SpreadPoint low = new SpreadPoint(origin, Direction.DOWN, reach, 0.0, level);
        SpreadPoint high = new SpreadPoint(head, Direction.UP, reach, 0.0, level);
        seen.add(origin.asLong());
        seen.add(head.asLong());
        tally.take(low);
        tally.take(high);
        if (watch != null) {
            watch.note(origin.getX(), origin.getY(), origin.getZ());
            watch.note(head.getX(), head.getY(), head.getZ());
        }
        pending.add(low);
        pending.add(high);

        while (!pending.isEmpty()) {
            SpreadPoint from = pending.poll();
            from.setCanSeeSky(sky);
            Direction back = from.originalDirection().getOpposite();
            BlockPos at = from.position();
            int bx = at.getX();
            int by = at.getY();
            int bz = at.getZ();

            for (Direction first : DIRS) {
                if (first == back || !from.isValidSpreadDirection(first)) {
                    continue;
                }
                int dx = first.getStepX();
                int dy = first.getStepY();
                int dz = first.getStepZ();
                SpreadPoint face = visit(from, seen, pending, tally, watch, limit, bx + dx, by + dy, bz + dz, first, 1.0F);
                if (tally.overflow) {
                    return abort(seen, watch);
                }
                if (face == null) {
                    continue;
                }
                for (Direction second : DIRS) {
                    if (second.getAxis() == first.getAxis() || second == back || !face.isValidSpreadDirection(first)) {
                        continue;
                    }
                    dx += second.getStepX();
                    dy += second.getStepY();
                    dz += second.getStepZ();
                    SpreadPoint edge = visit(from, seen, pending, tally, watch, limit, bx + dx, by + dy, bz + dz, second, 1.414F);
                    if (tally.overflow) {
                        return abort(seen, watch);
                    }
                    if (edge == null) {
                        continue;
                    }
                    for (Direction third : DIRS) {
                        if (third.getAxis() == first.getAxis() || third.getAxis() == second.getAxis()
                                || third == back || !edge.isValidSpreadDirection(first)) {
                            continue;
                        }
                        dx += third.getStepX();
                        dy += third.getStepY();
                        dz += third.getStepZ();
                        visit(from, seen, pending, tally, watch, limit, bx + dx, by + dy, bz + dz, third, 1.732F);
                        if (tally.overflow) {
                            return abort(seen, watch);
                        }
                    }
                }
            }
        }
        if (watch != null) {
            watch.visited = seen.size();
        }
        return false;
    }

    private static boolean abort(PosSet seen, ScanProbe watch) {
        if (watch != null) {
            watch.visited = seen.size();
            watch.abortVisited = seen.size();
        }
        return true;
    }

    /** Creates the child at the given spot unless that spot was seen already; returns it only if it may spread on. */
    private static SpreadPoint visit(SpreadPoint from, PosSet seen, ArrayDeque<SpreadPoint> pending, Tally tally, ScanProbe watch, int limit,
                                     int x, int y, int z, Direction heading, float step) {
        long key = BlockPos.asLong(x, y, z);
        if (seen.size() >= limit && !seen.contains(key)) {
            tally.overflow = true;
            return null;
        }
        if (!seen.add(key)) {
            return null;
        }
        SpreadPoint child = from.spreadTo(new BlockPos(x, y, z), heading, step);
        tally.take(child);
        if (watch != null) {
            watch.note(x, y, z);
        }
        if (child.isValidSpreadPoint(heading)) {
            pending.add(child);
            return child;
        }
        return null;
    }

    // ---------------------------------------------------------------- per-call temperature tally

    private static final class Tally {
        private final Level level;
        private final int reach;
        private final ConcurrentHashMap<Block, List<JsonTemperatureBlock>> shared;
        private IdentityHashMap<Block, List<JsonTemperatureBlock>> local;
        private float hottest;
        private float coldest;
        private float hotSum;
        private float coldSum;
        /** Set when the walk met a new position past its visit limit. */
        boolean overflow;

        Tally(Level level, int reach, ConcurrentHashMap<Block, List<JsonTemperatureBlock>> shared) {
            this.level = level;
            this.reach = reach;
            this.shared = shared;
        }

        void take(SpreadPoint point) {
            float t = temperatureOf(point);
            if (t > 0.0F) {
                hotSum += t;
                if (t > hottest) {
                    hottest = t;
                }
            } else if (t < 0.0F) {
                coldSum += t;
                if (t < coldest) {
                    coldest = t;
                }
            }
        }

        private float temperatureOf(SpreadPoint point) {
            BlockState state = point instanceof SpreadPointBlockState held
                    ? held.scanState()
                    : level.getBlockState(point.position());
            if (state.isAir()) {
                return 0.0F;
            }
            float raw = 0.0F;
            for (JsonTemperatureBlock entry : entriesFor(state.getBlock())) {
                if (entry != null && entry.matchesState(state)) {
                    raw = entry.temperature;
                    break;
                }
            }
            if (raw == 0.0F) {
                return 0.0F;
            }
            float used = usedFraction(reach, point.spreadCapacity());
            return MathUtil.round((float) Math.sqrt(1 - used) * raw, 2);
        }

        private List<JsonTemperatureBlock> entriesFor(Block block) {
            if (shared != null) {
                List<JsonTemperatureBlock> hit = shared.get(block);
                if (hit == null) {
                    hit = lookUp(block);
                    shared.put(block, hit);
                }
                return hit;
            }
            if (local == null) {
                local = new IdentityHashMap<>();
            }
            List<JsonTemperatureBlock> hit = local.get(block);
            if (hit == null) {
                hit = lookUp(block);
                local.put(block, hit);
            }
            return hit;
        }

        private static List<JsonTemperatureBlock> lookUp(Block block) {
            ResourceLocation id = ForgeRegistries.BLOCKS.getKey(block);
            List<JsonTemperatureBlock> found = id == null ? null : TemperatureDataManager.getBlock(id);
            return found == null ? NO_DATA : found;
        }

        float result() {
            float heat = hotSum - hottest;
            float cold = coldSum - coldest;
            float r = hottest * (float) Math.sqrt(damp(heat)) + coldest * (float) Math.sqrt(damp(cold));
            if (r > hottest) {
                return Math.min(hottest + 2.5F, r);
            }
            if (r < coldest) {
                return Math.max(coldest - 2.5F, r);
            }
            return r;
        }

        private static float damp(float x) {
            return (float) Math.log10(Math.abs(x) + 10);
        }
    }

    // ---------------------------------------------------------------- visited positions

    /** Minimal open-addressing set of packed block positions. */
    private static final class PosSet {
        private long[] slots = new long[512];
        private boolean[] used = new boolean[512];
        private int count;

        int size() {
            return count;
        }

        boolean contains(long value) {
            int mask = slots.length - 1;
            int i = mix(value) & mask;
            while (used[i]) {
                if (slots[i] == value) {
                    return true;
                }
                i = (i + 1) & mask;
            }
            return false;
        }

        /** Returns true if the value was not present before. */
        boolean add(long value) {
            if ((count + 1) * 2 > slots.length) {
                grow();
            }
            int mask = slots.length - 1;
            int i = mix(value) & mask;
            while (used[i]) {
                if (slots[i] == value) {
                    return false;
                }
                i = (i + 1) & mask;
            }
            used[i] = true;
            slots[i] = value;
            count++;
            return true;
        }

        private void grow() {
            long[] oldSlots = slots;
            boolean[] oldUsed = used;
            slots = new long[oldSlots.length * 2];
            used = new boolean[oldSlots.length * 2];
            int mask = slots.length - 1;
            for (int k = 0; k < oldSlots.length; k++) {
                if (oldUsed[k]) {
                    int i = mix(oldSlots[k]) & mask;
                    while (used[i]) {
                        i = (i + 1) & mask;
                    }
                    used[i] = true;
                    slots[i] = oldSlots[k];
                }
            }
        }

        private static int mix(long v) {
            v *= 0x9E3779B97F4A7C15L;
            return (int) (v ^ (v >>> 32));
        }
    }

    // ---------------------------------------------------------------- pre-reject

    private static Set<Block> bearing() {
        Set<Block> built = bearingBlocks;
        if (built != null) {
            return built;
        }
        Set<ResourceLocation> ids = dataIds;
        if (ids == null) {
            return null;
        }
        Set<Block> blocks = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ResourceLocation id : ids) {
            if (!ForgeRegistries.BLOCKS.containsKey(id)) {
                continue;
            }
            Block block = ForgeRegistries.BLOCKS.getValue(id);
            if (block != null && !block.defaultBlockState().isAir()) {
                blocks.add(block);
            }
        }
        synchronized (BlockScanEngine.class) {
            // dataChanged holds this lock while it swaps dataIds, so a set built from superseded ids is never published
            if (dataIds == ids) {
                bearingBlocks = blocks;
                LOGGER.debug("[LSO Lite] block scan pre-reject set built: {} blocks from {} data ids", blocks.size(), ids.size());
            }
        }
        return blocks;
    }

    /** True only when it is certain that no block with temperature data can be in the scan area. */
    private static boolean nothingInReach(Level level, BlockPos origin, int reach) {
        Set<Block> wanted = bearing();
        if (wanted == null) {
            return false;
        }
        if (wanted.isEmpty()) {
            return true;
        }
        double lateral = Math.max(1.0, Math.max(Config.Baked.tempInfluenceInWaterDistMultiplier, Config.Baked.tempInfluenceOutsideDistMultiplier));
        double vertical = Math.max(1.0, Config.Baked.tempInfluenceUpDistMultiplier);
        long radius = (long) Math.ceil(Math.max(1, reach) * lateral * vertical * 3.0) + 2;
        if (radius > 128) {
            return false;
        }
        int r = (int) radius;
        int minY = Math.max(origin.getY() - r, level.getMinBuildHeight());
        int maxY = Math.min(origin.getY() + r + 1, level.getMaxBuildHeight() - 1);
        if (minY > maxY) {
            return false;
        }
        int minChunkX = (origin.getX() - r) >> 4;
        int maxChunkX = (origin.getX() + r) >> 4;
        int minChunkZ = (origin.getZ() - r) >> 4;
        int maxChunkZ = (origin.getZ() + r) >> 4;
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                ChunkAccess chunk = level.getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) {
                    return false;
                }
                LevelChunkSection[] sections = chunk.getSections();
                int lo = Math.max(chunk.getSectionIndex(minY), 0);
                int hi = Math.min(chunk.getSectionIndex(maxY), sections.length - 1);
                if (lo > hi) {
                    return false;
                }
                for (int s = lo; s <= hi; s++) {
                    LevelChunkSection section = sections[s];
                    if (!section.hasOnlyAir() && section.maybeHas(st -> wanted.contains(st.getBlock()))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
}
