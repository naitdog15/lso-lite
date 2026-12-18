package com.temog.legendarysurvivallite;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Random;
import java.util.Set;

import com.temog.legendarysurvivallite.IndexOracleTest.Scene;
import com.temog.legendarysurvivallite.config.LsoLiteConfig;
import com.temog.legendarysurvivallite.index.IndexQuery;
import com.temog.legendarysurvivallite.index.IndexQuery.Decision;
import com.temog.legendarysurvivallite.index.IndexSide;
import com.temog.legendarysurvivallite.index.ThermalIndex;
import com.temog.legendarysurvivallite.scan.BlockScanEngine;
import com.temog.legendarysurvivallite.scan.ScanOutcome;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import sfiomn.legendarysurvivaloverhaul.api.data.json.JsonTemperatureBlock;
import sfiomn.legendarysurvivaloverhaul.common.listeners.TemperatureBlockListener;
import sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier;
import sfiomn.legendarysurvivaloverhaul.config.Config;

/**
 * Dev self-test (LSO_LITE_SELFTEST=indextest-prereject): the exact pre-reject of the thermal index. Every probe goes through
 * the real hook (BlockModifier.getWorldInfluence) and is compared with LSO's own scan (Lite's hook bypassed): the float must
 * be identical, probes with no candidate in the reach box must be pre-rejected and probes with one must not be. Then the
 * edge cases: chunks that are not loaded, configuration outside the proven range, a call from another thread, a spent
 * build budget, the switches, sampled verification, and the latch after a deliberate stale index (a raw palette write).
 */
final class IndexPreRejectTest {
    private IndexPreRejectTest() {}

    private static final int[] SEEDS = {1, 2, 3, 4, 5};
    private static final int Y_LO = -60;

    private record Plan(String name, int reach, int probesPerSeed) {}

    private static final class Totals {
        int probes;
        int mismatches;
        int negProbes;
        int negMissed;
        int posProbes;
        int falseRejects;
        int nonZero;
        int rejected;
        int verifyMismatches;
        int contractBad;
        String firstBad = "";

        void bad(String what) {
            if (firstBad.isEmpty()) {
                firstBad = " first=" + what;
            }
        }
    }

    private static final class Check {
        final StringBuilder out = new StringBuilder();
        boolean ok = true;

        void expect(boolean cond, String name) {
            if (!cond) {
                ok = false;
                out.append(" !").append(name);
            }
        }
    }

    static String run(MinecraftServer server) throws Exception {
        if (!BlockScanEngine.takesOver()) {
            return "FAIL scan hook is not active";
        }
        ServerLevel level = server.overworld();
        ThermalIndex.setOverride(1);
        if (!ThermalIndex.active()) {
            return "FAIL thermal index is not active (mixinOk=" + LsoLiteState.indexMixinOk + ")";
        }
        IndexSide side = ThermalIndex.server();
        BlockModifier modifier = new BlockModifier();
        Check early = new Check();
        if (BlockScanEngine.bearingBlocks() == null) {
            // no player has logged in yet, so LSO's data has not been announced: unknown, never "empty"
            early.expect(!side.snapshot().ready, "notReadyBeforeData");
            long unknown = IndexQuery.UNKNOWNS.sum();
            Decision d = IndexQuery.decide(level, new BlockPos(0, Y_LO + 10, 0), 19);
            early.expect(d == Decision.UNKNOWN && IndexQuery.UNKNOWNS.sum() == unknown + 1 && IndexQuery.REJECTS.sum() == 0, "notReadyUnknown(" + d + ")");
            BlockScanEngine.dataChanged(lsoKeys());
        }
        if (!side.snapshot().ready) {
            return "FAIL index snapshot is not ready";
        }
        List<BlockState> sources = IndexOracleTest.sourceStates();
        List<BlockState> walls = IndexOracleTest.wallStates();
        Set<Block> bearing = BlockScanEngine.bearingBlocks();
        List<BlockState> quiet = new ArrayList<>();
        for (BlockState w : walls) {
            if (!bearing.contains(w.getBlock())) {
                quiet.add(w);
            }
        }
        if (sources.size() < 10 || quiet.size() < 10) {
            return "FAIL scene material: sources=" + sources.size() + " quietWalls=" + quiet.size();
        }

        int savedDist = Config.Baked.tempInfluenceMaximumDist;
        double savedUp = Config.Baked.tempInfluenceUpDistMultiplier;
        double savedOut = Config.Baked.tempInfluenceOutsideDistMultiplier;
        double savedWater = Config.Baked.tempInfluenceInWaterDistMultiplier;
        boolean savedPre = LsoLiteConfig.blockScanPreReject;
        boolean savedIdxPre = LsoLiteConfig.indexPreReject;
        int savedVerify = LsoLiteConfig.indexVerifyEvery;
        int savedBudget = LsoLiteConfig.indexBuildBudget;
        StringBuilder detail = new StringBuilder();
        boolean ok = true;
        long t0 = System.nanoTime();
        try {
            LsoLiteConfig.blockScanPreReject = false;
            LsoLiteConfig.indexPreReject = true;
            LsoLiteConfig.indexVerifyEvery = 1;
            LsoLiteConfig.indexBuildBudget = Integer.MAX_VALUE;

            Check special = new Check();
            missingChunks(level, modifier, special);
            outOfDomain(level, modifier, special);
            offThread(level, special);
            detail.append(" [early ").append(early.ok ? "ok" : "BAD").append(early.out).append("]");
            ok &= early.ok;
            detail.append(" [special ").append(special.ok ? "ok" : "BAD").append(special.out).append("]");
            ok &= special.ok;

            for (Plan plan : new Plan[] {new Plan("m0", 0, 200), new Plan("m19", 19, 200), new Plan("m39", 39, 40)}) {
                Totals t = new Totals();
                plan(level, modifier, plan, sources, walls, quiet, t);
                boolean planOk = t.mismatches == 0 && t.negMissed == 0 && t.falseRejects == 0 && t.verifyMismatches == 0 && t.contractBad == 0
                        && t.rejected > 0 && t.negProbes > 0 && t.posProbes > 0 && t.nonZero > 0;
                ok &= planOk;
                detail.append(String.format(" [%s %s reach=%d seeds=%d probes=%d mismatches=%d neg=%d negMissed=%d pos=%d falseRejects=%d"
                                + " rejected=%d nonZero=%d verifyMismatches=%d contractBad=%d%s]", plan.name(), planOk ? "ok" : "BAD", plan.reach(), SEEDS.length,
                        t.probes, t.mismatches, t.negProbes, t.negMissed, t.posProbes, t.falseRejects, t.rejected, t.nonZero,
                        t.verifyMismatches, t.contractBad, t.firstBad));
            }

            Check later = new Check();
            budgetAndSwitches(level, modifier, later);
            sampling(level, modifier, later);
            latch(level, modifier, sources, later);
            detail.append(" [switches+latch ").append(later.ok ? "ok" : "BAD").append(later.out).append("]");
            ok &= later.ok;
        } finally {
            Config.Baked.tempInfluenceMaximumDist = savedDist;
            Config.Baked.tempInfluenceUpDistMultiplier = savedUp;
            Config.Baked.tempInfluenceOutsideDistMultiplier = savedOut;
            Config.Baked.tempInfluenceInWaterDistMultiplier = savedWater;
            LsoLiteConfig.blockScanPreReject = savedPre;
            LsoLiteConfig.indexPreReject = savedIdxPre;
            LsoLiteConfig.indexVerifyEvery = savedVerify;
            LsoLiteConfig.indexBuildBudget = savedBudget;
            BlockScanEngine.bypass = false;
            BlockScanEngine.probe = null;
            IndexQuery.expectMismatch = false;
            IndexQuery.clearLatches();
            ThermalIndex.setOverride(-1);
        }
        return (ok ? "PASS" : "FAIL") + " INDEXTEST-PREREJECT seeds=" + SEEDS.length + detail + " " + IndexQuery.describe()
                + String.format(" totalSec=%.1f", (System.nanoTime() - t0) / 1e9);
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private static Set<ResourceLocation> lsoKeys() throws Exception {
        Field f = TemperatureBlockListener.class.getDeclaredField("TEMPERATURE_BLOCKS");
        f.setAccessible(true);
        return new HashSet<>(((Map<ResourceLocation, List<JsonTemperatureBlock>>) f.get(null)).keySet());
    }

    private static float lso(BlockModifier modifier, ServerLevel level, BlockPos p) {
        BlockScanEngine.bypass = true;
        try {
            return modifier.getWorldInfluence(null, level, p);
        } finally {
            BlockScanEngine.bypass = false;
        }
    }

    private static float hook(BlockModifier modifier, ServerLevel level, BlockPos p) {
        return modifier.getWorldInfluence(null, level, p);
    }

    private static void setReach(BlockModifier modifier, int reach) {
        Config.Baked.tempInfluenceMaximumDist = reach + 1;
        if (modifier.tempInfluenceMaximumDist() != reach) {
            throw new IllegalStateException("reach " + reach + " but the modifier says " + modifier.tempInfluenceMaximumDist());
        }
    }

    private static void defaultMultipliers(double v) {
        Config.Baked.tempInfluenceUpDistMultiplier = v;
        Config.Baked.tempInfluenceOutsideDistMultiplier = v;
        Config.Baked.tempInfluenceInWaterDistMultiplier = v;
    }

    private static void put(Scene s, int x, int y, int z, BlockState state) {
        if (y >= Y_LO) {
            s.put(x, y, z, state);
        }
    }

    // ---------------------------------------------------------------- the seeded probes

    private static void plan(ServerLevel level, BlockModifier modifier, Plan plan, List<BlockState> sources, List<BlockState> walls,
                             List<BlockState> quiet, Totals t) {
        int reach = plan.reach();
        int bound = IndexQuery.boundOf(reach);
        int n = (bound + 24 + 15) / 16;
        int height = Math.min(128, 16 * ((bound + 24 + 15) / 16));
        int yHi = Y_LO + height - 1;
        setReach(modifier, reach);
        Scene scene = new Scene(level, n);
        BlockState water = Blocks.WATER.defaultBlockState();
        for (int seed : SEEDS) {
            Random rnd = new Random(seed * 104729L + reach * 7919L + 31);
            for (int i = 0; i < plan.probesPerSeed(); i++) {
                int pr = Math.min(24, n * 16 - bound - 1);
                int px = rnd.nextInt(2 * pr + 1) - pr;
                int pz = rnd.nextInt(2 * pr + 1) - pr;
                int pick = rnd.nextInt(8);
                if (pick == 0) {
                    px = (px & ~15) + (rnd.nextBoolean() ? 0 : 15);
                } else if (pick == 1) {
                    pz = (pz & ~15) + (rnd.nextBoolean() ? 0 : 15);
                }
                int py = Y_LO + 2 + rnd.nextInt(Math.min(60, height - 12));
                if (rnd.nextInt(8) == 0) {
                    py = (((py - Y_LO) & ~15) + Y_LO) + (rnd.nextBoolean() ? 0 : 15);
                }
                BlockPos p = new BlockPos(px, py, pz);
                int type = rnd.nextInt(100);
                boolean quietKind = type < 45;
                int cfg = rnd.nextInt(4);
                IndexOracleTest.setMultipliers(cfg, rnd, 1.0, 1.0, 1.0);

                decor(scene, rnd, p, quietKind ? quiet : walls, water, bound, yHi);
                String kind;
                if (type < 25) {
                    kind = "negEmpty";
                } else if (type < 45) {
                    kind = "negEdge";
                    outsideSources(scene, rnd, p, bound, sources);
                } else if (type < 60) {
                    kind = "posEdge";
                    edgeSources(scene, rnd, p, bound, sources);
                } else if (type < 85) {
                    kind = "posNear";
                    nearSources(scene, rnd, p, reach, sources);
                } else {
                    kind = "posFar";
                    farSources(scene, rnd, p, bound, sources);
                }
                if (rnd.nextInt(5) != 0) {
                    put(scene, px, py, pz, Blocks.AIR.defaultBlockState());
                    put(scene, px, py + 1, pz, Blocks.AIR.defaultBlockState());
                }

                boolean negative = candidatesInBox(level, scene, p, bound) == 0;
                ScanOutcome outcome = new ScanOutcome();
                float base = lso(modifier, level, p);
                long rejectsBefore = IndexQuery.REJECTS.sum();
                long verifyBadBefore = IndexQuery.MISMATCHES.sum();
                float got = hook(modifier, level, p);
                boolean rejected = IndexQuery.REJECTS.sum() > rejectsBefore;
                t.probes++;
                if (base != 0.0F) {
                    t.nonZero++;
                }
                if (Float.compare(got, base) != 0) {
                    t.mismatches++;
                    t.bad(plan.name() + "/seed" + seed + "/" + kind + "/cfg" + cfg + "@" + p + " got=" + got + " base=" + base);
                }
                if (IndexQuery.MISMATCHES.sum() != verifyBadBefore) {
                    t.verifyMismatches++;
                    t.bad("verify " + plan.name() + "/seed" + seed + "/" + kind + "@" + p);
                }
                if (rejected) {
                    t.rejected++;
                }
                float second = IndexQuery.influence(level, p, reach, outcome);
                boolean contract = Float.compare(second, base) == 0
                        && (rejected ? !outcome.uncacheable() : !outcome.fallback && outcome.uncacheable() == outcome.capped);
                if (!contract) {
                    t.contractBad++;
                    t.bad("outcome " + plan.name() + "/seed" + seed + "/" + kind + "@" + p + " second=" + second + " base=" + base
                            + " capped=" + outcome.capped + " fallback=" + outcome.fallback);
                }
                if (negative) {
                    t.negProbes++;
                    if (!rejected) {
                        t.negMissed++;
                        t.bad("notRejected " + plan.name() + "/seed" + seed + "/" + kind + "@" + p);
                    }
                } else {
                    t.posProbes++;
                    if (rejected) {
                        t.falseRejects++;
                        t.bad("falseReject " + plan.name() + "/seed" + seed + "/" + kind + "@" + p);
                    }
                }
                scene.clear();
            }
        }
    }

    /** Rooms, walls and water near the probe; never a block with temperature data when {@code material} is the quiet list. */
    private static void decor(Scene s, Random rnd, BlockPos p, List<BlockState> material, BlockState water, int bound, int yHi) {
        int spread = Math.min(bound, 30);
        int lim = s.n * 16 - 2;
        int rooms = 1 + rnd.nextInt(5);
        for (int r = 0; r < rooms; r++) {
            int w = 3 + rnd.nextInt(10);
            int h = 3 + rnd.nextInt(7);
            int d = 3 + rnd.nextInt(10);
            int x0 = IndexOracleTest.clamp(p.getX() + rnd.nextInt(2 * spread + 1) - spread, -lim, lim - w);
            int z0 = IndexOracleTest.clamp(p.getZ() + rnd.nextInt(2 * spread + 1) - spread, -lim, lim - d);
            int y0 = IndexOracleTest.clamp(p.getY() + rnd.nextInt(17) - 8, Y_LO, yHi - h);
            BlockState m1 = IndexOracleTest.pick(material, rnd);
            boolean flood = rnd.nextInt(3) == 0 && !material.isEmpty();
            for (int x = 0; x < w; x++) {
                for (int y = 0; y < h; y++) {
                    for (int z = 0; z < d; z++) {
                        boolean shell = x == 0 || y == 0 || z == 0 || x == w - 1 || y == h - 1 || z == d - 1;
                        if (shell) {
                            if (rnd.nextInt(100) < 85) {
                                s.put(x0 + x, y0 + y, z0 + z, m1);
                            }
                        } else if (flood && rnd.nextInt(100) < 60 && !waterBearing(water)) {
                            s.put(x0 + x, y0 + y, z0 + z, water);
                        }
                    }
                }
            }
        }
    }

    /** Truth from the world, not the index: how many blocks with LSO temperature data really sit in the probe's reach box. */
    private static int candidatesInBox(ServerLevel level, Scene scene, BlockPos p, int bound) {
        Set<Block> bearing = BlockScanEngine.bearingBlocks();
        int found = 0;
        for (int i = 0; i < scene.touched.size(); i++) {
            long l = scene.touched.getLong(i);
            int x = BlockPos.getX(l);
            int y = BlockPos.getY(l);
            int z = BlockPos.getZ(l);
            if (Math.abs(x - p.getX()) <= bound && Math.abs(z - p.getZ()) <= bound && y >= p.getY() - bound && y <= p.getY() + bound + 1
                    && bearing.contains(level.getBlockState(new BlockPos(x, y, z)).getBlock())) {
                found++;
            }
        }
        return found;
    }

    private static boolean waterBearing(BlockState water) {
        Set<Block> b = BlockScanEngine.bearingBlocks();
        return b != null && b.contains(water.getBlock());
    }

    /** One to four sources just outside the reach box (sideways, below or above), so the box itself holds none. */
    private static void outsideSources(Scene s, Random rnd, BlockPos p, int bound, List<BlockState> sources) {
        int count = 1 + rnd.nextInt(4);
        for (int i = 0; i < count; i++) {
            int gap = 1 + rnd.nextInt(3);
            int span = bound + 3;
            int x = p.getX() + rnd.nextInt(2 * span + 1) - span;
            int y = p.getY() + rnd.nextInt(2 * span + 1) - span;
            int z = p.getZ() + rnd.nextInt(2 * span + 1) - span;
            switch (rnd.nextInt(4)) {
                case 0 -> x = p.getX() + (rnd.nextBoolean() ? bound + gap : -(bound + gap));
                case 1 -> z = p.getZ() + (rnd.nextBoolean() ? bound + gap : -(bound + gap));
                case 2 -> y = p.getY() + bound + 1 + gap;
                default -> y = p.getY() - (bound + gap);
            }
            if (Math.abs(x - p.getX()) > bound || Math.abs(z - p.getZ()) > bound || y < p.getY() - bound || y > p.getY() + bound + 1) {
                put(s, x, y, z, IndexOracleTest.pick(sources, rnd));
            }
        }
    }

    /** Sources exactly on the surface of the box (inside it), so pre-reject must not fire. */
    private static void edgeSources(Scene s, Random rnd, BlockPos p, int bound, List<BlockState> sources) {
        int count = 1 + rnd.nextInt(3);
        for (int i = 0; i < count; i++) {
            int x = p.getX() + rnd.nextInt(2 * bound + 1) - bound;
            int y = p.getY() + rnd.nextInt(2 * bound + 1) - bound;
            int z = p.getZ() + rnd.nextInt(2 * bound + 1) - bound;
            switch (rnd.nextInt(4)) {
                case 0 -> x = p.getX() + (rnd.nextBoolean() ? bound : -bound);
                case 1 -> z = p.getZ() + (rnd.nextBoolean() ? bound : -bound);
                case 2 -> y = p.getY() + bound + 1;
                default -> y = p.getY() - bound;
            }
            put(s, x, y, z, IndexOracleTest.pick(sources, rnd));
        }
    }

    private static void nearSources(Scene s, Random rnd, BlockPos p, int reach, List<BlockState> sources) {
        int count = 1 + rnd.nextInt(5);
        int radius = Math.max(3, reach + 3);
        for (int i = 0; i < count; i++) {
            put(s, p.getX() + rnd.nextInt(2 * radius + 1) - radius, p.getY() + rnd.nextInt(2 * radius + 1) - radius,
                    p.getZ() + rnd.nextInt(2 * radius + 1) - radius, IndexOracleTest.pick(sources, rnd));
        }
        // one right beside the probe, so the value is usually not zero
        put(s, p.getX() + 1 + rnd.nextInt(2), p.getY() + rnd.nextInt(2), p.getZ() + rnd.nextInt(3) - 1, IndexOracleTest.pick(sources, rnd));
    }

    private static void farSources(Scene s, Random rnd, BlockPos p, int bound, List<BlockState> sources) {
        int count = 1 + rnd.nextInt(6);
        for (int i = 0; i < count; i++) {
            put(s, p.getX() + rnd.nextInt(2 * bound + 1) - bound, p.getY() + rnd.nextInt(2 * bound + 1) - bound,
                    p.getZ() + rnd.nextInt(2 * bound + 1) - bound, IndexOracleTest.pick(sources, rnd));
        }
    }

    // ---------------------------------------------------------------- special cases

    private static void missingChunks(ServerLevel level, BlockModifier modifier, Check c) {
        setReach(modifier, 19);
        defaultMultipliers(1.0);
        // a probe a few blocks inside the loaded area, next to the first chunk that is not loaded
        var source = level.getChunkSource();
        int edgeCx = -1;
        for (int cx = 6; cx < 80; cx++) {
            if (source.getChunkNow(cx, 0) == null) {
                edgeCx = cx;
                break;
            }
        }
        c.expect(edgeCx != -1, "edgeChunkFound(" + edgeCx + ")");
        if (edgeCx != -1) {
            BlockPos p = new BlockPos(edgeCx * 16 - 3, Y_LO + 8, 0);
            long unknown = IndexQuery.UNKNOWNS.sum();
            long rejects = IndexQuery.REJECTS.sum();
            Decision d = IndexQuery.decide(level, p, 19);
            c.expect(d == Decision.UNKNOWN, "edgeDecisionUnknown(" + d + ")");
            c.expect(IndexQuery.UNKNOWNS.sum() == unknown + 1 && IndexQuery.REJECTS.sum() == rejects, "edgeCounters");
            float got = hook(modifier, level, p);
            float base = lso(modifier, level, p);
            c.expect(Float.compare(got, base) == 0, "edgeValue(" + got + "," + base + ")");
        }
        // a probe in the middle of nowhere
        BlockPos far = new BlockPos(16 * 4000 + 5, Y_LO + 8, 16 * 4000 + 5);
        c.expect(source.getChunkNow(far.getX() >> 4, far.getZ() >> 4) == null, "farChunkNotLoaded");
        long rejects = IndexQuery.REJECTS.sum();
        Decision d = IndexQuery.decide(level, far, 19);
        c.expect(d == Decision.UNKNOWN, "farDecisionUnknown(" + d + ")");
        float got = hook(modifier, level, far);
        float base = lso(modifier, level, far);
        c.expect(Float.compare(got, base) == 0, "farValue(" + got + "," + base + ")");
        c.expect(IndexQuery.REJECTS.sum() == rejects, "farNoReject");
        ScanOutcome o = new ScanOutcome();
        IndexQuery.influence(level, far, 19, o);
        c.expect(o.fallback && o.uncacheable(), "unknownIsUncacheable");
    }

    private static void outOfDomain(ServerLevel level, BlockModifier modifier, Check c) {
        BlockPos p = new BlockPos(0, Y_LO + 10, 0);
        // run = whether the plain scan may be run with this configuration (a negative or infinite multiplier never ends)
        record Case(String name, int reach, double up, double out, double water, boolean run) {}
        Case[] cases = {
                new Case("reach40", 40, 1.0, 1.0, 1.0, true),
                new Case("reach60", 60, 1.0, 1.0, 1.0, false),
                new Case("reachNeg", -1, 1.0, 1.0, 1.0, false),
                new Case("mult1.5", 19, 1.5, 1.0, 1.0, true),
                new Case("multNeg", 19, 1.0, -0.25, 1.0, false),
                new Case("multNaN", 19, 1.0, 1.0, Double.NaN, true),
                new Case("multInf", 19, Double.POSITIVE_INFINITY, 1.0, 1.0, false),
        };
        for (Case k : cases) {
            setReach(modifier, Math.max(k.reach(), 0));
            Config.Baked.tempInfluenceUpDistMultiplier = k.up();
            Config.Baked.tempInfluenceOutsideDistMultiplier = k.out();
            Config.Baked.tempInfluenceInWaterDistMultiplier = k.water();
            long oob = IndexQuery.OUT_OF_DOMAIN.sum();
            long rejects = IndexQuery.REJECTS.sum();
            Decision d = IndexQuery.decide(level, p, k.reach());
            c.expect(d == Decision.OUT_OF_DOMAIN && IndexQuery.OUT_OF_DOMAIN.sum() == oob + 1, k.name() + "Decision(" + d + ")");
            if (k.run()) {
                float got = hook(modifier, level, p);
                float base = lso(modifier, level, p);
                c.expect(Float.compare(got, base) == 0, k.name() + "Value(" + got + "," + base + ")");
                ScanOutcome o = new ScanOutcome();
                IndexQuery.influence(level, p, k.reach(), o);
                c.expect(o.fallback && o.uncacheable(), k.name() + "Uncacheable");
            }
            c.expect(IndexQuery.REJECTS.sum() == rejects, k.name() + "NoReject");
        }
        // the edges of the domain are in
        setReach(modifier, 39);
        defaultMultipliers(1.0);
        c.expect(IndexQuery.inDomain(39) && !IndexQuery.inDomain(40) && !IndexQuery.inDomain(-1) && IndexQuery.inDomain(0), "domainEdges");
        defaultMultipliers(0.0);
        c.expect(IndexQuery.inDomain(19), "zeroMultiplierIn");
        defaultMultipliers(1.0);
    }

    private static void offThread(ServerLevel level, Check c) throws Exception {
        defaultMultipliers(1.0);
        BlockPos p = new BlockPos(0, Y_LO + 10, 0);
        Decision[] seen = new Decision[1];
        long off = IndexQuery.OFF_THREAD.sum();
        long calls = IndexQuery.CALLS.sum();
        Thread t = new Thread(() -> seen[0] = IndexQuery.decide(level, p, 19), "lsolite-offthread-probe");
        t.start();
        t.join(10_000);
        c.expect(!t.isAlive(), "offThreadFinished");
        c.expect(seen[0] == Decision.OFF_THREAD, "offThreadDecision(" + seen[0] + ")");
        c.expect(IndexQuery.OFF_THREAD.sum() == off + 1 && IndexQuery.CALLS.sum() == calls + 1, "offThreadCounters");
    }

    private static void budgetAndSwitches(ServerLevel level, BlockModifier modifier, Check c) {
        setReach(modifier, 19);
        defaultMultipliers(1.0);
        BlockPos p = new BlockPos(0, Y_LO + 20, 0);
        // warm: every section of the box is built, so this probe (nothing near it) is rejected
        c.expect(IndexQuery.decide(level, p, 19) == Decision.REJECT, "warmReject");
        float base = lso(modifier, level, p);

        // over budget: every section is unbuilt again and none may be built
        ThermalIndex.requestAll();
        LsoLiteConfig.indexBuildBudget = 0;
        long unknown = IndexQuery.UNKNOWNS.sum();
        Decision d = IndexQuery.decide(level, p, 19);
        c.expect(d == Decision.UNKNOWN && IndexQuery.UNKNOWNS.sum() == unknown + 1, "budgetUnknown(" + d + ")");
        c.expect(Float.compare(hook(modifier, level, p), base) == 0, "budgetValue");
        LsoLiteConfig.indexBuildBudget = Integer.MAX_VALUE;
        c.expect(IndexQuery.decide(level, p, 19) == Decision.REJECT, "rebuiltReject");

        // switches
        LsoLiteConfig.indexPreReject = false;
        long rejects = IndexQuery.REJECTS.sum();
        c.expect(IndexQuery.decide(level, p, 19) == Decision.DISABLED, "preRejectOffDecision");
        c.expect(Float.compare(hook(modifier, level, p), base) == 0 && IndexQuery.REJECTS.sum() == rejects, "preRejectOffValue");
        LsoLiteConfig.indexPreReject = true;
        ThermalIndex.setOverride(0);
        c.expect(IndexQuery.decide(level, p, 19) == Decision.DISABLED, "indexOffDecision");
        c.expect(Float.compare(hook(modifier, level, p), base) == 0 && IndexQuery.REJECTS.sum() == rejects, "indexOffValue");
        ThermalIndex.setOverride(1);
        c.expect(IndexQuery.decide(level, p, 19) == Decision.REJECT, "indexBackOn");
    }

    private static void sampling(ServerLevel level, BlockModifier modifier, Check c) {
        setReach(modifier, 19);
        defaultMultipliers(1.0);
        BlockPos p = new BlockPos(0, Y_LO + 20, 0);
        LsoLiteConfig.indexVerifyEvery = 3;
        long seqBefore = IndexQuery.REJECTS.sum();
        long verifiedBefore = IndexQuery.VERIFIED.sum();
        long mismatchBefore = IndexQuery.MISMATCHES.sum();
        for (int i = 0; i < 9; i++) {
            hook(modifier, level, p);
        }
        // the Nth, 2Nth, ... reject (counted since the start of the run) are checked
        long expected = (seqBefore + 9) / 3 - seqBefore / 3;
        c.expect(IndexQuery.VERIFIED.sum() - verifiedBefore == expected && expected >= 2, "sampledVerified(" + (IndexQuery.VERIFIED.sum() - verifiedBefore) + " vs " + expected + ")");
        c.expect(IndexQuery.MISMATCHES.sum() == mismatchBefore, "sampledNoMismatch");
        LsoLiteConfig.indexVerifyEvery = 0;
        long verified = IndexQuery.VERIFIED.sum();
        for (int i = 0; i < 4; i++) {
            hook(modifier, level, p);
        }
        c.expect(IndexQuery.VERIFIED.sum() == verified, "verifyOffNoChecks");
        LsoLiteConfig.indexVerifyEvery = 1;
    }

    /** A raw palette write the index cannot see: pre-reject answers 0.0, the sampled check catches it and latches. */
    private static void latch(ServerLevel level, BlockModifier modifier, List<BlockState> sources, Check c) throws Exception {
        setReach(modifier, 19);
        defaultMultipliers(1.0);
        BlockPos p = new BlockPos(0, Y_LO + 30, 0);
        BlockPos spot = p.east();
        LevelChunk chunk = level.getChunk(spot.getX() >> 4, spot.getZ() >> 4);
        LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(spot.getY()));
        LsoLiteConfig.indexVerifyEvery = 1;
        IndexQuery.expectMismatch = true;
        // a raw write does not count the block, so keep the section non-empty with an ordinary one (the index skips air-only sections)
        section.setBlockState(spot.getX() & 15, (spot.getY() & 15) == 0 ? 2 : 0, spot.getZ() & 15, Blocks.STONE.defaultBlockState(), false);
        c.expect(!IndexQuery.isLatched(level), "notLatchedAtStart");
        c.expect(IndexQuery.decide(level, p, 19) == Decision.REJECT, "latchSetupReject");
        float before = hook(modifier, level, p);
        c.expect(before == 0.0F, "latchSetupZero");

        // find a heat/cold source that the real scan sees next to the probe
        BlockState chosen = null;
        float expected = 0.0F;
        BlockState air = Blocks.AIR.defaultBlockState();
        for (int i = 0; i < sources.size() && i < 400; i++) {
            BlockState s = sources.get(i);
            section.getStates().set(spot.getX() & 15, spot.getY() & 15, spot.getZ() & 15, s);
            BlockScanEngine.bypass = true;
            float v;
            try {
                v = modifier.getWorldInfluence(null, level, p);
            } finally {
                BlockScanEngine.bypass = false;
            }
            if (v != 0.0F) {
                chosen = s;
                expected = v;
                break;
            }
            section.getStates().set(spot.getX() & 15, spot.getY() & 15, spot.getZ() & 15, air);
        }
        c.expect(chosen != null, "foundVisibleSource");
        if (chosen == null) {
            return;
        }
        long mismatches = IndexQuery.MISMATCHES.sum();
        long latches = IndexQuery.LATCHES.sum();
        int epoch = ThermalIndex.server().published().dataEpoch;
        ScanOutcome staleOutcome = new ScanOutcome();
        float got = IndexQuery.influence(level, p, 19, staleOutcome);
        c.expect(Float.compare(got, expected) == 0, "staleCallReturnsRealScan(" + got + "," + expected + ")");
        c.expect(staleOutcome.uncacheable(), "mismatchUncacheable");
        c.expect(IndexQuery.MISMATCHES.sum() == mismatches + 1 && IndexQuery.LATCHES.sum() == latches + 1, "mismatchCounted");
        c.expect(IndexQuery.isLatched(level), "latched");

        long rejects = IndexQuery.REJECTS.sum();
        long latchedCalls = IndexQuery.LATCHED_CALLS.sum();
        c.expect(IndexQuery.decide(level, p, 19) == Decision.LATCHED, "nextCallLatched");
        ScanOutcome latchedOutcome = new ScanOutcome();
        c.expect(Float.compare(IndexQuery.influence(level, p, 19, latchedOutcome), expected) == 0 && IndexQuery.REJECTS.sum() == rejects, "latchedValue");
        c.expect(latchedOutcome.uncacheable(), "latchedUncacheable");
        c.expect(IndexQuery.LATCHED_CALLS.sum() >= latchedCalls + 2, "latchedCounted");
        ThermalIndex.server().snapshot();
        c.expect(ThermalIndex.server().published().dataEpoch > epoch, "sectionsInvalidated");

        // deliberate re-enable: sections are rebuilt from the palette, which now shows the source
        IndexQuery.clearLatches();
        c.expect(!IndexQuery.isLatched(level), "latchCleared");
        Decision d = IndexQuery.decide(level, p, 19);
        c.expect(d == Decision.CANDIDATE, "afterRebuildCandidate(" + d + ")");
        ScanOutcome rebuiltOutcome = new ScanOutcome();
        c.expect(Float.compare(IndexQuery.influence(level, p, 19, rebuiltOutcome), expected) == 0, "afterRebuildValue");
        c.expect(!rebuiltOutcome.fallback, "candidateIsCacheable");
        c.expect(IndexQuery.MISMATCHES.sum() == mismatches + 1, "noFurtherMismatch");

        section.getStates().set(spot.getX() & 15, spot.getY() & 15, spot.getZ() & 15, air);
        section.setBlockState(spot.getX() & 15, (spot.getY() & 15) == 0 ? 2 : 0, spot.getZ() & 15, air, false);
        ThermalIndex.requestAll();
        c.expect(IndexQuery.decide(level, p, 19) == Decision.REJECT, "cleanedUpReject");
    }
}
