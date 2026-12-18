package com.temog.legendarysurvivallite;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import com.temog.legendarysurvivallite.config.LsoLiteConfig;
import com.temog.legendarysurvivallite.scan.BlockScanEngine;
import com.temog.legendarysurvivallite.scan.ScanOutcome;
import com.temog.legendarysurvivallite.scan.ScanProbe;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.registries.ForgeRegistries;

import sfiomn.legendarysurvivaloverhaul.api.data.json.JsonTemperatureBlock;
import sfiomn.legendarysurvivaloverhaul.common.listeners.TemperatureBlockListener;
import sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier;
import sfiomn.legendarysurvivaloverhaul.config.Config;

/**
 * Dev self-test (armed only by LSO_LITE_SELFTEST=indextest-m0|m19|m39|cap): the oracle and reach proof that any
 * temperature index has to stand on. Builds seeded scenes sized for the reach under test (up to 288x288x128 for
 * reach 39), then for random probe points compares LSO's own block scan (Lite's hook bypassed) against Lite's scan,
 * with and without the pre-reject, on the final float and on LSO's four raw sums. It also records how far from the
 * probe the scan scored anything and asserts that it stays inside the proven bound R = 3 * max(1, reach) + 2
 * (one more above the probe).
 */
final class IndexOracleTest {
    private IndexOracleTest() {}

    private static final int[] SEEDS = {1, 2, 3, 4, 5};
    static final String[] WALLS = {"stone", "cobblestone", "glass", "glass_pane", "oak_slab", "oak_stairs",
            "oak_trapdoor", "oak_door", "oak_leaves", "ice", "iron_bars", "cobblestone_wall", "oak_fence", "oak_fence_gate",
            "snow", "water", "hopper", "soul_sand", "honey_block", "cactus", "chest", "anvil", "lantern", "ladder", "cobweb",
            "farmland", "dirt_path", "stone_slab", "brick_stairs", "spruce_trapdoor", "packed_ice", "obsidian", "bookshelf",
            "white_carpet", "flower_pot", "end_rod", "campfire", "composter", "cauldron"};

    /** One scene/probe setup. LSO leaves its two totals as (sum - extreme) after a call, so Lite's are compared in that form. */
    private record Plan(String name, int reach, int probesPerSeed, int[] configs, boolean needOverCap) {}

    private static final class Totals {
        int compares;
        int nonZero;
        int mismatches;
        int sumMismatches;
        int preRejectMismatches;
        int rejected;
        int overCap;
        int shippedCapDiffers;
        int capSemanticsBad;
        int cappedRuns;
        int shippedCapChecked;
        int boundaryChecked;
        int boundViolations;
        int maxLateral;
        int maxBelow;
        int maxAbove;
        int maxVisited;
        long liteNs;
        long baseNs;
        String firstDiff = "";
    }

    static final class Scene {
        final ServerLevel level;
        final int n;
        final LevelChunk[][] chunks;
        final LongArrayList touched = new LongArrayList();

        Scene(ServerLevel level, int n) {
            this.level = level;
            this.n = n;
            this.chunks = new LevelChunk[2 * n][2 * n];
            for (int cx = -n; cx < n; cx++) {
                for (int cz = -n; cz < n; cz++) {
                    chunks[cx + n][cz + n] = level.getChunk(cx, cz);
                }
            }
        }

        boolean inside(int x, int z) {
            int lim = n * 16;
            return x >= -lim && x < lim && z >= -lim && z < lim;
        }

        void put(int x, int y, int z, BlockState state) {
            if (!inside(x, z) || y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) {
                return;
            }
            LevelChunk chunk = chunks[(x >> 4) + n][(z >> 4) + n];
            chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x & 15, y & 15, z & 15, state, false);
            touched.add(BlockPos.asLong(x, y, z));
        }

        void clear() {
            BlockState air = Blocks.AIR.defaultBlockState();
            for (int i = 0; i < touched.size(); i++) {
                long p = touched.getLong(i);
                int x = BlockPos.getX(p);
                int y = BlockPos.getY(p);
                int z = BlockPos.getZ(p);
                LevelChunk chunk = chunks[(x >> 4) + n][(z >> 4) + n];
                chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x & 15, y & 15, z & 15, air, false);
            }
            touched.clear();
        }
    }

    static String run(MinecraftServer server, String mode) throws Exception {
        if (!BlockScanEngine.takesOver()) {
            return "FAIL scan hook is not active (LsoLiteState.scanOk=" + LsoLiteState.scanOk + ")";
        }
        List<Plan> plans = new ArrayList<>();
        switch (mode) {
            case "indextest-m0" -> plans.add(new Plan("m0", 0, 300, new int[] {0, 1, 2, 3}, false));
            case "indextest-m19" -> plans.add(new Plan("m19", 19, 48, new int[] {0, 1, 2, 3}, false));
            case "indextest-m39" -> plans.add(new Plan("m39", 39, 8, new int[] {0, 1, 2, 3}, false));
            case "indextest-cap" -> {
                plans.add(new Plan("cap19", 19, 6, new int[] {1}, true));
                plans.add(new Plan("cap39", 39, 2, new int[] {1}, true));
            }
            default -> {
                return "FAIL unknown index test " + mode;
            }
        }
        ServerLevel level = server.overworld();
        BlockModifier modifier = new BlockModifier();
        Field[] sums = new Field[4];
        String[] names = {"hottestValue", "coldestValue", "hotTotal", "coldTotal"};
        for (int i = 0; i < 4; i++) {
            sums[i] = BlockModifier.class.getDeclaredField(names[i]);
            sums[i].setAccessible(true);
        }
        List<BlockState> sources = sourceStates();
        if (sources.size() < 10) {
            return "FAIL only " + sources.size() + " temperature-bearing states found";
        }
        List<BlockState> walls = wallStates();

        int savedDist = Config.Baked.tempInfluenceMaximumDist;
        double savedUp = Config.Baked.tempInfluenceUpDistMultiplier;
        double savedOut = Config.Baked.tempInfluenceOutsideDistMultiplier;
        double savedWater = Config.Baked.tempInfluenceInWaterDistMultiplier;
        boolean savedPre = LsoLiteConfig.blockScanPreReject;
        int savedLimit = BlockScanEngine.spreadLimit;
        ScanProbe probe = new ScanProbe();
        StringBuilder detail = new StringBuilder();
        boolean ok = true;
        long t0 = System.nanoTime();
        try {
            for (Plan plan : plans) {
                Totals t = new Totals();
                int reach = plan.reach();
                int bound = 3 * Math.max(1, reach) + 2;
                int n = (bound + 24 + 15) / 16;
                int yLo = -60;
                int height = Math.min(128, 16 * ((bound + 24 + 15) / 16));
                Scene scene = new Scene(level, n);
                Config.Baked.tempInfluenceMaximumDist = reach + 1;
                int overCapSeeds = 0;
                for (int seed : SEEDS) {
                    Random rnd = new Random(seed * 7919L + reach * 104729L + (plan.needOverCap() ? 17 : 0));
                    int pr = Math.min(24, n * 16 - bound - 1);
                    List<BlockPos> probes = new ArrayList<>();
                    for (int i = 0; i < plan.probesPerSeed(); i++) {
                        int px = rnd.nextInt(2 * pr + 1) - pr;
                        int pz = rnd.nextInt(2 * pr + 1) - pr;
                        int pick = rnd.nextInt(8);
                        if (pick == 0) {
                            px = (px & ~15) + (rnd.nextBoolean() ? 0 : 15);
                        } else if (pick == 1) {
                            pz = (pz & ~15) + (rnd.nextBoolean() ? 0 : 15);
                        }
                        int py = yLo + 2 + rnd.nextInt(Math.min(60, height - 12));
                        if (rnd.nextInt(8) == 0) {
                            py = (((py - yLo) & ~15) + yLo) + (rnd.nextBoolean() ? 0 : 15);
                        }
                        probes.add(new BlockPos(px, py, pz));
                    }
                    build(scene, rnd, probes, sources, walls, reach, bound, yLo, height, plan.needOverCap());
                    int seedOverCap = 0;
                    int probeIndex = 0;
                    for (BlockPos p : probes) {
                        for (int cfg : plan.configs()) {
                            setMultipliers(cfg, rnd, savedUp, savedOut, savedWater);
                            seedOverCap += compareOne(modifier, level, p, sums, probe, t, bound, probeIndex, cfg, plan, seed);
                        }
                        probeIndex++;
                    }
                    if (seedOverCap > 0) {
                        overCapSeeds++;
                    }
                    scene.clear();
                }
                boolean planOk = t.mismatches == 0 && t.sumMismatches == 0 && t.preRejectMismatches == 0 && t.boundViolations == 0 && t.shippedCapDiffers == 0 && t.capSemanticsBad == 0
                        && (reach == 0 || t.boundaryChecked > 0) && t.nonZero * 5 >= t.compares / 4 && t.compares > 0;
                if (plan.needOverCap()) {
                    planOk &= overCapSeeds == SEEDS.length && t.cappedRuns > 0;
                }
                ok &= planOk;
                detail.append(String.format(" [%s %s reach=%d R=%d seeds=%d compares=%d nonZero=%d mismatches=%d sumMismatches=%d"
                                + " preRejectMismatches=%d rejected=%d observedLateral=%d observedBelow=%d observedAbove=%d boundViolations=%d"
                                + " maxVisited=%d overCap=%d overCapSeeds=%d shippedCapChecked=%d shippedCapDiffers=%d capSemanticsBad=%d cappedRuns=%d boundaryChecked=%d"
                                + " liteMs=%.0f upstreamMs=%.0f%s]",
                        plan.name(), planOk ? "ok" : "BAD", reach, bound, SEEDS.length, t.compares, t.nonZero, t.mismatches,
                        t.sumMismatches, t.preRejectMismatches, t.rejected, t.maxLateral, t.maxBelow, t.maxAbove, t.boundViolations,
                        t.maxVisited, t.overCap, overCapSeeds, t.shippedCapChecked, t.shippedCapDiffers, t.capSemanticsBad, t.cappedRuns, t.boundaryChecked, t.liteNs / 1e6,
                        t.baseNs / 1e6, t.firstDiff));
            }
        } finally {
            Config.Baked.tempInfluenceMaximumDist = savedDist;
            Config.Baked.tempInfluenceUpDistMultiplier = savedUp;
            Config.Baked.tempInfluenceOutsideDistMultiplier = savedOut;
            Config.Baked.tempInfluenceInWaterDistMultiplier = savedWater;
            LsoLiteConfig.blockScanPreReject = savedPre;
            BlockScanEngine.spreadLimit = savedLimit;
            BlockScanEngine.probe = null;
            BlockScanEngine.bypass = false;
        }
        return (ok ? "PASS" : "FAIL") + " INDEXTEST " + mode + " seeds=" + SEEDS.length + detail
                + String.format(" totalSec=%.1f", (System.nanoTime() - t0) / 1e9);
    }

    /** Returns 1 if the uncapped walk went over Lite's shipped backstop, else 0. */
    private static int compareOne(BlockModifier modifier, ServerLevel level, BlockPos p, Field[] sums, ScanProbe probe, Totals t,
                                  int bound, int probeIndex, int cfg, Plan plan, int seed) throws Exception {
        BlockScanEngine.probe = null;
        BlockScanEngine.bypass = true;
        long a = System.nanoTime();
        float base = modifier.getWorldInfluence(null, level, p);
        t.baseNs += System.nanoTime() - a;
        BlockScanEngine.bypass = false;
        float[] upstream = new float[4];
        for (int i = 0; i < 4; i++) {
            upstream[i] = sums[i].getFloat(modifier);
        }

        BlockScanEngine.spreadLimit = Integer.MAX_VALUE;
        LsoLiteConfig.blockScanPreReject = false;
        BlockScanEngine.probe = probe;
        a = System.nanoTime();
        float lite = modifier.getWorldInfluence(null, level, p);
        t.liteNs += System.nanoTime() - a;
        BlockScanEngine.probe = null;
        t.compares++;
        if (base != 0.0F) {
            t.nonZero++;
        }
        boolean diff = Float.compare(lite, base) != 0;
        if (diff) {
            t.mismatches++;
        }
        boolean sumDiff = !probe.finished
                || Float.floatToRawIntBits(probe.hottest) != Float.floatToRawIntBits(upstream[0])
                || Float.floatToRawIntBits(probe.coldest) != Float.floatToRawIntBits(upstream[1])
                || Float.floatToRawIntBits(probe.hotSum - probe.hottest) != Float.floatToRawIntBits(upstream[2])
                || Float.floatToRawIntBits(probe.coldSum - probe.coldest) != Float.floatToRawIntBits(upstream[3]);
        if (sumDiff) {
            t.sumMismatches++;
        }
        if (probe.maxLateral > bound || probe.maxBelow > bound || probe.maxAbove > bound + 1) {
            t.boundViolations++;
            if (t.firstDiff.isEmpty()) {
                t.firstDiff = " firstBound=seed" + seed + "@" + p + " lat=" + probe.maxLateral + " below=" + probe.maxBelow
                        + " above=" + probe.maxAbove + " R=" + bound;
            }
        }
        t.maxLateral = Math.max(t.maxLateral, probe.maxLateral);
        t.maxBelow = Math.max(t.maxBelow, probe.maxBelow);
        t.maxAbove = Math.max(t.maxAbove, probe.maxAbove);
        t.maxVisited = Math.max(t.maxVisited, probe.visited);
        int visited = probe.visited;
        if ((diff || sumDiff) && t.firstDiff.isEmpty()) {
            t.firstDiff = " firstDiff=" + plan.name() + "/seed" + seed + "/cfg" + cfg + "@" + p + " lite=" + lite + " base=" + base
                    + " sums=" + probe.hottest + "," + probe.coldest + "," + probe.hotSum + "," + probe.coldSum
                    + " upstream=" + upstream[0] + "," + upstream[1] + "," + upstream[2] + "," + upstream[3];
        }

        // Same probe with the area pre-reject on: it may only ever answer exactly what the full walk answers.
        LsoLiteConfig.blockScanPreReject = true;
        BlockScanEngine.probe = probe;
        float pre = modifier.getWorldInfluence(null, level, p);
        BlockScanEngine.probe = null;
        LsoLiteConfig.blockScanPreReject = false;
        if (probe.rejected) {
            t.rejected++;
        }
        if (Float.compare(pre, base) != 0) {
            t.preRejectMismatches++;
            if (t.firstDiff.isEmpty()) {
                t.firstDiff = " firstPreReject=" + plan.name() + "/seed" + seed + "/cfg" + cfg + "@" + p + " pre=" + pre + " base=" + base;
            }
        }

        // Shipped backstop (P2): a scan that reaches 20,000 visited positions is redone without the limit, so it must
        // still equal LSO's uncapped walk, count one cap hit, and be marked uncacheable. Scans under the limit must not.
        BlockScanEngine.spreadLimit = 20_000;
        int hitsBefore = BlockScanEngine.capHits();
        ScanOutcome outcome = new ScanOutcome();
        BlockScanEngine.probe = probe;
        float shipped = BlockScanEngine.influence(level, p, modifier.tempInfluenceMaximumDist(), outcome);
        BlockScanEngine.probe = null;
        BlockScanEngine.spreadLimit = Integer.MAX_VALUE;
        int hitDelta = BlockScanEngine.capHits() - hitsBefore;
        boolean over = visited > 20_000;
        t.shippedCapChecked++;
        if (Float.compare(shipped, base) != 0) {
            t.shippedCapDiffers++;
            if (t.firstDiff.isEmpty()) {
                t.firstDiff = " firstShipped=" + plan.name() + "/seed" + seed + "/cfg" + cfg + "@" + p + " shipped=" + shipped + " base=" + base;
            }
        }
        // The stop is exact: capped if and only if the walk has more than 20,000 distinct positions, and the stopped attempt
        // visited exactly 20,000 (no overshoot inside an expansion).
        boolean semanticsBad = over != outcome.uncacheable() || hitDelta != (over ? 1 : 0) || probe.capHit != over
                || probe.abortVisited != (over ? 20_000 : 0);
        // Boundary: a limit equal to the walk's size does not cap; one less does and stops at exactly that many.
        if (visited >= 3 && t.shippedCapChecked % 4 == 0 && !semanticsBad) {
            for (int delta = 0; delta <= 1; delta++) {
                int lim = visited - delta;
                BlockScanEngine.spreadLimit = lim;
                int before = BlockScanEngine.capHits();
                ScanOutcome o2 = new ScanOutcome();
                BlockScanEngine.probe = probe;
                float edge = BlockScanEngine.influence(level, p, modifier.tempInfluenceMaximumDist(), o2);
                BlockScanEngine.probe = null;
                BlockScanEngine.spreadLimit = Integer.MAX_VALUE;
                boolean capped = delta == 1;
                t.boundaryChecked++;
                if (Float.compare(edge, base) != 0 || o2.uncacheable() != capped || BlockScanEngine.capHits() - before != (capped ? 1 : 0)
                        || probe.abortVisited != (capped ? lim : 0)) {
                    semanticsBad = true;
                    if (t.firstDiff.isEmpty()) {
                        t.firstDiff = " firstBoundary=" + plan.name() + "/seed" + seed + "@" + p + " visited=" + visited + " limit=" + lim
                                + " capped=" + o2.uncacheable() + " abortVisited=" + probe.abortVisited;
                    }
                }
            }
        }
        if (semanticsBad) {
            t.capSemanticsBad++;
            if (t.firstDiff.isEmpty()) {
                t.firstDiff = " firstCapSemantics=" + plan.name() + "/seed" + seed + "@" + p + " visited=" + visited + " uncacheable="
                        + outcome.uncacheable() + " hitDelta=" + hitDelta;
            }
        }
        if (outcome.uncacheable()) {
            t.cappedRuns++;
        }
        if (over) {
            t.overCap++;
            return 1;
        }
        return 0;
    }

    static void setMultipliers(int cfg, Random rnd, double up, double out, double water) {
        switch (cfg) {
            case 0 -> {
                Config.Baked.tempInfluenceUpDistMultiplier = up;
                Config.Baked.tempInfluenceOutsideDistMultiplier = out;
                Config.Baked.tempInfluenceInWaterDistMultiplier = water;
            }
            case 1 -> {
                Config.Baked.tempInfluenceUpDistMultiplier = 1.0;
                Config.Baked.tempInfluenceOutsideDistMultiplier = 1.0;
                Config.Baked.tempInfluenceInWaterDistMultiplier = 1.0;
            }
            case 2 -> {
                Config.Baked.tempInfluenceUpDistMultiplier = (1 + rnd.nextInt(20)) / 20.0;
                Config.Baked.tempInfluenceOutsideDistMultiplier = (1 + rnd.nextInt(20)) / 20.0;
                Config.Baked.tempInfluenceInWaterDistMultiplier = (1 + rnd.nextInt(20)) / 20.0;
            }
            default -> {
                // one multiplier at the config minimum of 0 (infinite cost): the child is scored but never queued
                double[] m = {(1 + rnd.nextInt(20)) / 20.0, (1 + rnd.nextInt(20)) / 20.0, (1 + rnd.nextInt(20)) / 20.0};
                m[rnd.nextInt(3)] = 0.0;
                Config.Baked.tempInfluenceUpDistMultiplier = m[0];
                Config.Baked.tempInfluenceOutsideDistMultiplier = m[1];
                Config.Baked.tempInfluenceInWaterDistMultiplier = m[2];
            }
        }
    }

    // ---------------------------------------------------------------- scene

    @SuppressWarnings("unchecked")
    static List<BlockState> sourceStates() throws Exception {
        Field f = TemperatureBlockListener.class.getDeclaredField("TEMPERATURE_BLOCKS");
        f.setAccessible(true);
        Map<ResourceLocation, List<JsonTemperatureBlock>> data = (Map<ResourceLocation, List<JsonTemperatureBlock>>) f.get(null);
        List<ResourceLocation> ids = new ArrayList<>(data.keySet());
        ids.sort(null);
        List<BlockState> out = new ArrayList<>();
        for (ResourceLocation id : ids) {
            if (!ForgeRegistries.BLOCKS.containsKey(id)) {
                continue;
            }
            Block block = ForgeRegistries.BLOCKS.getValue(id);
            if (block == null || block.defaultBlockState().isAir()) {
                continue;
            }
            for (BlockState s : block.getStateDefinition().getPossibleStates()) {
                out.add(s);
            }
        }
        return out;
    }

    static List<BlockState> wallStates() {
        List<BlockState> out = new ArrayList<>();
        for (String name : WALLS) {
            ResourceLocation id = new ResourceLocation("minecraft", name);
            if (!ForgeRegistries.BLOCKS.containsKey(id)) {
                continue;
            }
            Block block = ForgeRegistries.BLOCKS.getValue(id);
            if (block != null && !block.defaultBlockState().isAir()) {
                out.addAll(block.getStateDefinition().getPossibleStates());
            }
        }
        return out;
    }

    static BlockState pick(List<BlockState> list, Random rnd) {
        return list.get(rnd.nextInt(list.size()));
    }

    private static void build(Scene s, Random rnd, List<BlockPos> probes, List<BlockState> sources, List<BlockState> walls,
                              int reach, int bound, int yLo, int height, boolean open) {
        int lim = s.n * 16 - 2;
        int yHi = yLo + height - 1;
        BlockState water = Blocks.WATER.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        int rooms = open ? 3 : 6 + bound / 6;
        for (int r = 0; r < rooms; r++) {
            int w = 3 + rnd.nextInt(12);
            int h = 3 + rnd.nextInt(8);
            int d = 3 + rnd.nextInt(12);
            BlockPos near = probes.get(rnd.nextInt(probes.size()));
            int x0 = clamp(near.getX() + rnd.nextInt(2 * Math.min(bound, 40) + 1) - Math.min(bound, 40), -lim, lim - w);
            int z0 = clamp(near.getZ() + rnd.nextInt(2 * Math.min(bound, 40) + 1) - Math.min(bound, 40), -lim, lim - d);
            int y0 = clamp(near.getY() + rnd.nextInt(17) - 8, yLo, yHi - h);
            BlockState m1 = pick(walls, rnd);
            BlockState m2 = rnd.nextBoolean() ? stone : pick(walls, rnd);
            boolean flood = rnd.nextInt(3) == 0;
            for (int x = 0; x < w; x++) {
                for (int y = 0; y < h; y++) {
                    for (int z = 0; z < d; z++) {
                        boolean shell = x == 0 || y == 0 || z == 0 || x == w - 1 || y == h - 1 || z == d - 1;
                        if (shell) {
                            if (rnd.nextInt(100) < 88) {
                                s.put(x0 + x, y0 + y, z0 + z, rnd.nextInt(4) == 0 ? m2 : m1);
                            }
                        } else if (flood && rnd.nextInt(100) < 70) {
                            s.put(x0 + x, y0 + y, z0 + z, rnd.nextInt(5) == 0 ? pick(walls, rnd) : water);
                        }
                    }
                }
            }
            int inside = rnd.nextInt(4);
            for (int i = 0; i < inside; i++) {
                s.put(x0 + 1 + rnd.nextInt(Math.max(1, w - 2)), y0 + 1 + rnd.nextInt(Math.max(1, h - 2)),
                        z0 + 1 + rnd.nextInt(Math.max(1, d - 2)), pick(sources, rnd));
            }
        }
        // free-standing walls, leaf clouds and water pockets
        int blobs = open ? 4 : 10 + bound / 8;
        for (int b = 0; b < blobs; b++) {
            BlockPos near = probes.get(rnd.nextInt(probes.size()));
            int cx = clamp(near.getX() + rnd.nextInt(41) - 20, -lim, lim);
            int cz = clamp(near.getZ() + rnd.nextInt(41) - 20, -lim, lim);
            int cy = clamp(near.getY() + rnd.nextInt(21) - 10, yLo, yHi);
            int size = 2 + rnd.nextInt(7);
            BlockState material = rnd.nextInt(3) == 0 ? water : pick(walls, rnd);
            int shape = rnd.nextInt(3);
            for (int a = 0; a < size; a++) {
                for (int c = 0; c < size; c++) {
                    switch (shape) {
                        case 0 -> s.put(cx + a, cy, cz + c, material);
                        case 1 -> s.put(cx + a, cy + c, cz, material);
                        default -> {
                            for (int e = 0; e < size; e++) {
                                if (rnd.nextInt(100) < 60) {
                                    s.put(cx + a, cy + c, cz + e, material);
                                }
                            }
                        }
                    }
                }
            }
        }
        // sources: a handful close to every probe, the rest anywhere in the reach box
        for (BlockPos p : probes) {
            int near = open ? 2 : (reach <= 1 ? 4 + rnd.nextInt(8) : 1 + rnd.nextInt(4));
            for (int i = 0; i < near; i++) {
                int radius = reach <= 1 ? 2 : rnd.nextBoolean() ? Math.max(3, reach + 3) : Math.max(3, Math.min(bound, 3 * Math.max(1, reach)));
                s.put(p.getX() + rnd.nextInt(2 * radius + 1) - radius, p.getY() + rnd.nextInt(2 * radius + 1) - radius,
                        p.getZ() + rnd.nextInt(2 * radius + 1) - radius, pick(sources, rnd));
            }
            if (rnd.nextInt(6) == 0) {
                // one at the very edge of the bound, along a random axis
                int sign = rnd.nextBoolean() ? 1 : -1;
                int off = bound - rnd.nextInt(3);
                switch (rnd.nextInt(3)) {
                    case 0 -> s.put(p.getX() + sign * off, p.getY(), p.getZ(), pick(sources, rnd));
                    case 1 -> s.put(p.getX(), p.getY(), p.getZ() + sign * off, pick(sources, rnd));
                    default -> s.put(p.getX(), p.getY() + sign * off, p.getZ(), pick(sources, rnd));
                }
            }
        }
        int scatter = open ? 60 : 40 + bound * 2;
        for (int i = 0; i < scatter; i++) {
            BlockPos near = probes.get(rnd.nextInt(probes.size()));
            s.put(near.getX() + rnd.nextInt(2 * bound + 1) - bound, near.getY() + rnd.nextInt(2 * bound + 1) - bound,
                    near.getZ() + rnd.nextInt(2 * bound + 1) - bound, pick(sources, rnd));
        }
        // the probe cell and the one above it stay air most of the time, as a player's would be
        for (BlockPos p : probes) {
            if (rnd.nextInt(5) != 0) {
                s.put(p.getX(), p.getY(), p.getZ(), Blocks.AIR.defaultBlockState());
                s.put(p.getX(), p.getY() + 1, p.getZ(), Blocks.AIR.defaultBlockState());
            }
        }
    }

    static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
