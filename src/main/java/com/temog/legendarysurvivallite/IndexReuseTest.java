package com.temog.legendarysurvivallite;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import com.mojang.authlib.GameProfile;
import com.temog.legendarysurvivallite.IndexOracleTest.Scene;
import com.temog.legendarysurvivallite.config.LsoLiteConfig;
import com.temog.legendarysurvivallite.index.IndexQuery;
import com.temog.legendarysurvivallite.index.IndexQuery.Decision;
import com.temog.legendarysurvivallite.index.IndexQuery.Survey;
import com.temog.legendarysurvivallite.index.IndexSnapshot;
import com.temog.legendarysurvivallite.index.ReuseCache;
import com.temog.legendarysurvivallite.index.ThermalIndex;
import com.temog.legendarysurvivallite.scan.BlockScanEngine;
import com.temog.legendarysurvivallite.scan.ScanOutcome;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;

import sfiomn.legendarysurvivaloverhaul.api.data.json.JsonTemperatureBlock;
import sfiomn.legendarysurvivaloverhaul.common.listeners.TemperatureBlockListener;
import sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier;
import sfiomn.legendarysurvivaloverhaul.config.Config;

/**
 * Dev self-test (LSO_LITE_SELFTEST=indextest-reuse): exact reuse of block scan results. Every answer given through the
 * reuse path is compared with LSO's own scan (Lite's hook bypassed). Seeded probes edit the world between calls (inside the
 * reach box, a source, outside the box, edit and revert) and assert both the value and whether the call was a skip; then
 * the special cases: owners and the positional cache, the real mixin with a player, the same position after an edit,
 * dimension change, reconnect, level unload, server stop, configuration changes in the middle of a run, the LRU, a capped
 * scan, unsafe states, sampled verification, and a raw write the index cannot see.
 */
final class IndexReuseTest {
    private IndexReuseTest() {}

    private static final int[] SEEDS = {1, 2, 3, 4, 5};
    private static final int Y_LO = -60;

    private record Plan(String name, int reach, int probesPerSeed) {}

    private static final class Totals {
        int probes;
        int mismatches;
        int nonZero;
        int expectedStores;
        int hitsSeen;
        int hitErrors;
        int missErrors;
        int edits;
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
        if (BlockScanEngine.bearingBlocks() == null) {
            BlockScanEngine.dataChanged(lsoKeys());
        }
        if (!ThermalIndex.server().snapshot().ready) {
            return "FAIL index snapshot is not ready";
        }
        List<BlockState> sources = IndexOracleTest.sourceStates();
        List<BlockState> walls = IndexOracleTest.wallStates();
        if (sources.size() < 10 || walls.size() < 10) {
            return "FAIL scene material: sources=" + sources.size() + " walls=" + walls.size();
        }
        BlockModifier modifier = new BlockModifier();

        int savedDist = Config.Baked.tempInfluenceMaximumDist;
        double savedUp = Config.Baked.tempInfluenceUpDistMultiplier;
        double savedOut = Config.Baked.tempInfluenceOutsideDistMultiplier;
        double savedWater = Config.Baked.tempInfluenceInWaterDistMultiplier;
        boolean savedPre = LsoLiteConfig.blockScanPreReject;
        boolean savedIdxPre = LsoLiteConfig.indexPreReject;
        boolean savedReuse = LsoLiteConfig.indexResultReuse;
        int savedEntries = LsoLiteConfig.indexReuseEntries;
        int savedVerify = LsoLiteConfig.indexVerifyEvery;
        int savedBudget = LsoLiteConfig.indexBuildBudget;
        int savedLimit = BlockScanEngine.spreadLimit;
        StringBuilder detail = new StringBuilder();
        boolean ok = true;
        long t0 = System.nanoTime();
        long hits0 = IndexQuery.REUSE_HITS.sum();
        try {
            LsoLiteConfig.blockScanPreReject = false;
            LsoLiteConfig.indexPreReject = true;
            LsoLiteConfig.indexResultReuse = true;
            LsoLiteConfig.indexReuseEntries = 8;
            LsoLiteConfig.indexVerifyEvery = 0;
            LsoLiteConfig.indexBuildBudget = Integer.MAX_VALUE;
            ReuseCache.clear();

            for (Plan plan : new Plan[] {new Plan("m0", 0, 100), new Plan("m19", 19, 60), new Plan("m39", 39, 6)}) {
                Totals t = new Totals();
                plan(level, modifier, plan, sources, walls, t);
                boolean planOk = t.mismatches == 0 && t.hitErrors == 0 && t.missErrors == 0 && t.expectedStores > 0 && t.hitsSeen > 0
                        && t.nonZero > 0 && t.edits > 0;
                ok &= planOk;
                detail.append(String.format(" [%s %s reach=%d seeds=%d probes=%d mismatches=%d stores=%d skips=%d edits=%d hitErrors=%d missErrors=%d nonZero=%d%s]",
                        plan.name(), planOk ? "ok" : "BAD", plan.reach(), SEEDS.length, t.probes, t.mismatches, t.expectedStores, t.hitsSeen,
                        t.edits, t.hitErrors, t.missErrors, t.nonZero, t.firstBad));
            }

            Check special = new Check();
            specials(server, level, modifier, sources, special);
            detail.append(" [specials ").append(special.ok ? "ok" : "BAD").append(special.out).append("]");
            ok &= special.ok;
        } finally {
            Config.Baked.tempInfluenceMaximumDist = savedDist;
            Config.Baked.tempInfluenceUpDistMultiplier = savedUp;
            Config.Baked.tempInfluenceOutsideDistMultiplier = savedOut;
            Config.Baked.tempInfluenceInWaterDistMultiplier = savedWater;
            LsoLiteConfig.blockScanPreReject = savedPre;
            LsoLiteConfig.indexPreReject = savedIdxPre;
            LsoLiteConfig.indexResultReuse = savedReuse;
            LsoLiteConfig.indexReuseEntries = savedEntries;
            LsoLiteConfig.indexVerifyEvery = savedVerify;
            LsoLiteConfig.indexBuildBudget = savedBudget;
            BlockScanEngine.spreadLimit = savedLimit;
            BlockScanEngine.bypass = false;
            BlockScanEngine.probe = null;
            IndexQuery.expectMismatch = false;
            IndexSnapshot.extraUnsafe = null;
            IndexQuery.clearLatches();
            ReuseCache.clear();
            ThermalIndex.setOverride(-1);
        }
        boolean anySkips = IndexQuery.REUSE_HITS.sum() > hits0;
        ok &= anySkips;
        return (ok ? "PASS" : "FAIL") + " INDEXTEST-REUSE seeds=" + SEEDS.length + detail + " " + IndexQuery.describe()
                + String.format(" totalSec=%.1f", (System.nanoTime() - t0) / 1e9);
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private static Map<ResourceLocation, List<JsonTemperatureBlock>> temperatureData() {
        try {
            Field f = TemperatureBlockListener.class.getDeclaredField("TEMPERATURE_BLOCKS");
            f.setAccessible(true);
            return (Map<ResourceLocation, List<JsonTemperatureBlock>>) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Set<ResourceLocation> lsoKeys() {
        return new HashSet<>(temperatureData().keySet());
    }

    private static float lso(BlockModifier modifier, Level level, BlockPos p) {
        BlockScanEngine.bypass = true;
        try {
            return modifier.getWorldInfluence(null, level, p);
        } finally {
            BlockScanEngine.bypass = false;
        }
    }

    private static float call(Level level, UUID owner, BlockPos p, int reach) {
        return IndexQuery.influence(level, p, reach, owner, null);
    }

    private static long hits() {
        return IndexQuery.REUSE_HITS.sum();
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

    private static boolean same(float a, float b) {
        return Float.compare(a, b) == 0;
    }

    private static void put(Scene s, int x, int y, int z, BlockState state) {
        if (y >= Y_LO) {
            s.put(x, y, z, state);
        }
    }

    // ---------------------------------------------------------------- seeded probes

    private static void plan(ServerLevel level, BlockModifier modifier, Plan plan, List<BlockState> sources, List<BlockState> walls, Totals t) {
        int reach = plan.reach();
        int bound = IndexQuery.boundOf(reach);
        int n = (bound + 24 + 15) / 16;
        int height = Math.min(128, 16 * ((bound + 24 + 15) / 16));
        setReach(modifier, reach);
        Scene scene = new Scene(level, n);
        UUID[] owners = {null, UUID.nameUUIDFromBytes("reuse-a".getBytes()), UUID.nameUUIDFromBytes("reuse-b".getBytes())};
        BlockState air = Blocks.AIR.defaultBlockState();
        for (int seed : SEEDS) {
            Random rnd = new Random(seed * 7919L + reach * 104729L + 17);
            for (int i = 0; i < plan.probesPerSeed(); i++) {
                int pr = Math.min(24, n * 16 - bound - 1);
                BlockPos p = new BlockPos(rnd.nextInt(2 * pr + 1) - pr, Y_LO + 2 + rnd.nextInt(Math.min(60, height - 12)), rnd.nextInt(2 * pr + 1) - pr);
                UUID owner = owners[rnd.nextInt(owners.length)];
                IndexOracleTest.setMultipliers(rnd.nextInt(4), rnd, 1.0, 1.0, 1.0);
                int spread = Math.min(bound, reach + 6);
                int walls0 = 6 + rnd.nextInt(30);
                for (int k = 0; k < walls0; k++) {
                    put(scene, p.getX() + rnd.nextInt(2 * spread + 1) - spread, p.getY() + rnd.nextInt(2 * spread + 1) - spread,
                            p.getZ() + rnd.nextInt(2 * spread + 1) - spread, IndexOracleTest.pick(walls, rnd));
                }
                int nearSources = 1 + rnd.nextInt(4);
                int sr = Math.max(1, Math.min(reach + 2, 12));
                for (int k = 0; k < nearSources; k++) {
                    put(scene, p.getX() + rnd.nextInt(2 * sr + 1) - sr, p.getY() + rnd.nextInt(2 * sr + 1) - sr,
                            p.getZ() + rnd.nextInt(2 * sr + 1) - sr, IndexOracleTest.pick(sources, rnd));
                }
                put(scene, p.getX(), p.getY(), p.getZ(), air);
                put(scene, p.getX(), p.getY() + 1, p.getZ(), air);

                t.probes++;
                float base = lso(modifier, level, p);
                if (base != 0.0F) {
                    t.nonZero++;
                }
                Survey sv = new Survey();
                Decision d = IndexQuery.decide(level, p, reach, sv);
                boolean store = d == Decision.CANDIDATE && sv.complete && !sv.unsafe && !sv.retired;
                long h0 = hits();
                float v1 = call(level, owner, p, reach);
                long h1 = hits();
                float v2 = call(level, owner, p, reach);
                long h2 = hits();
                String where = plan.name() + "/seed" + seed + "@" + p;
                if (!same(v1, base) || !same(v2, base)) {
                    t.mismatches++;
                    t.bad("first " + where + " v1=" + v1 + " v2=" + v2 + " base=" + base);
                }
                if (store) {
                    t.expectedStores++;
                    if (h1 != h0 || h2 - h1 != 1) {
                        t.hitErrors++;
                        t.bad("noSkip " + where + " h=" + (h1 - h0) + "," + (h2 - h1));
                    }
                } else if (h2 != h0) {
                    t.missErrors++;
                    t.bad("skipWithoutStore " + where);
                }
                t.hitsSeen += (int) (h2 - h0);
                if (!store) {
                    scene.clear();
                    continue;
                }

                // one edit: in the box (a wall, or a source), outside the box, or an edit that is undone before the next call
                int kind = rnd.nextInt(4);
                BlockPos at;
                BlockState to;
                if (kind == 2) {
                    int cxLo = (p.getX() - bound) >> 4;
                    int cxHi = (p.getX() + bound) >> 4;
                    int ax = ((cxHi + 1) * 16) + rnd.nextInt(16);
                    int bx = ((cxLo - 1) * 16) + rnd.nextInt(16);
                    int x = scene.inside(ax, p.getZ()) ? ax : bx;
                    at = new BlockPos(x, p.getY() + rnd.nextInt(9) - 4, p.getZ());
                    to = IndexOracleTest.pick(rnd.nextBoolean() ? sources : walls, rnd);
                    if (!scene.inside(at.getX(), at.getZ()) || at.getY() < Y_LO) {
                        scene.clear();
                        continue;
                    }
                } else {
                    int r = Math.min(bound - 1, reach + 6);
                    at = new BlockPos(p.getX() + rnd.nextInt(2 * r + 1) - r, p.getY() + rnd.nextInt(2 * r + 1) - r, p.getZ() + rnd.nextInt(2 * r + 1) - r);
                    to = kind == 1 ? IndexOracleTest.pick(sources, rnd) : IndexOracleTest.pick(walls, rnd);
                    if (at.getY() < Y_LO) {
                        scene.clear();
                        continue;
                    }
                }
                BlockState was = level.getBlockState(at);
                boolean expectMiss;
                if (kind == 3) {
                    BlockState other = was.isAir() ? Blocks.STONE.defaultBlockState() : air;
                    put(scene, at.getX(), at.getY(), at.getZ(), other);
                    put(scene, at.getX(), at.getY(), at.getZ(), was);
                    expectMiss = true;
                } else {
                    put(scene, at.getX(), at.getY(), at.getZ(), to);
                    expectMiss = kind != 2 && level.getBlockState(at) != was;
                }
                t.edits++;
                float base2 = lso(modifier, level, p);
                Survey sv2 = new Survey();
                Decision d2 = IndexQuery.decide(level, p, reach, sv2);
                boolean store2 = d2 == Decision.CANDIDATE && sv2.complete && !sv2.unsafe && !sv2.retired;
                long h3 = hits();
                float w1 = call(level, owner, p, reach);
                long h4 = hits();
                if (!same(w1, base2)) {
                    t.mismatches++;
                    t.bad("afterEdit kind" + kind + " " + where + " got=" + w1 + " base=" + base2 + " at=" + at);
                }
                if (!store2) {
                    if (h4 != h3) {
                        t.missErrors++;
                        t.bad("skipWithoutStoreAfterEdit kind" + kind + " " + where);
                    }
                } else if (expectMiss && h4 != h3) {
                    t.missErrors++;
                    t.bad("staleSkip kind" + kind + " " + where + " at=" + at);
                } else if (!expectMiss && h4 - h3 != 1) {
                    t.hitErrors++;
                    t.bad("noSkipUnchanged kind" + kind + " " + where + " at=" + at);
                }
                float w2 = call(level, owner, p, reach);
                if (!same(w2, base2) || hits() - h4 != (store2 ? 1 : 0)) {
                    t.mismatches++;
                    t.bad("afterEditSecond " + where);
                }
                scene.clear();
            }
        }
    }

    // ---------------------------------------------------------------- special cases

    /** Places the first source state that makes the real scan non-zero (and different from {@code not}); null if none does. */
    private static BlockState visibleSource(Level level, BlockModifier modifier, Scene scene, BlockPos p, BlockPos spot, List<BlockState> sources, float not) {
        for (int i = 0; i < sources.size() && i < 600; i++) {
            BlockState s = sources.get(i);
            scene.put(spot.getX(), spot.getY(), spot.getZ(), s);
            float v = lso(modifier, level, p);
            if (v != 0.0F && (not == 0.0F || v != not)) {
                return s;
            }
        }
        return null;
    }

    private static ServerPlayer fake(ServerLevel level, String name) {
        return FakePlayerFactory.get(level, new GameProfile(UUID.nameUUIDFromBytes(name.getBytes()), name));
    }

    private static void specials(MinecraftServer server, ServerLevel level, BlockModifier modifier, List<BlockState> sources, Check c) {
        setReach(modifier, 19);
        defaultMultipliers(1.0);
        int reach = 19;
        BlockPos p = new BlockPos(0, Y_LO + 20, 0);
        BlockPos spot = p.east(2);
        Scene scene = new Scene(level, 6);
        BlockState air = Blocks.AIR.defaultBlockState();
        scene.put(p.getX(), p.getY(), p.getZ(), air);
        scene.put(p.getX(), p.getY() + 1, p.getZ(), air);
        BlockState src = visibleSource(level, modifier, scene, p, spot, sources, 0.0F);
        c.expect(src != null, "foundVisibleSource");
        if (src == null) {
            return;
        }
        float base = lso(modifier, level, p);
        UUID a = UUID.nameUUIDFromBytes("reuse-owner-a".getBytes());
        UUID b = UUID.nameUUIDFromBytes("reuse-owner-b".getBytes());

        // 1. first call computes, second is a skip; another owner has its own entries; the positional cache is separate
        ReuseCache.clear();
        long h = hits();
        c.expect(same(call(level, a, p, reach), base) && hits() == h, "firstIsMiss");
        c.expect(same(call(level, a, p, reach), base) && hits() == h + 1, "secondIsSkip");
        c.expect(same(call(level, b, p, reach), base) && hits() == h + 1, "otherOwnerMisses");
        c.expect(same(call(level, b, p, reach), base) && hits() == h + 2, "otherOwnerSkips");
        c.expect(same(call(level, null, p, reach), base) && hits() == h + 2, "positionalMisses");
        c.expect(same(call(level, null, p, reach), base) && hits() == h + 3, "positionalSkips");
        c.expect(ReuseCache.owners(level) == 2 && ReuseCache.entries() == 3, "entriesPerOwner(" + ReuseCache.owners(level) + "," + ReuseCache.entries() + ")");

        // 1b. thermometers and item frames: many distinct positions stay within the positional capacity
        boolean positionalValues = true;
        for (int i = 0; i < ReuseCache.POSITIONAL + 20; i++) {
            BlockPos q = p.north(i + 8);
            scene.put(q.getX(), q.getY(), q.getZ(), air);
            scene.put(q.getX(), q.getY() + 1, q.getZ(), air);
            positionalValues &= same(call(level, null, q, reach), lso(modifier, level, q));
        }
        c.expect(positionalValues, "positionalValues");
        c.expect(ReuseCache.entries() <= 2 + ReuseCache.POSITIONAL, "positionalBounded(" + ReuseCache.entries() + ")");
        ReuseCache.clear();

        // 2. the real mixin path with a player keeps its entries under the player's id
        ServerPlayer fp = fake(level, "reuse-fake");
        long mixinHits = hits();
        int ownersBefore = ReuseCache.owners(level);
        float m1 = modifier.getWorldInfluence(fp, level, p);
        float m2 = modifier.getWorldInfluence(fp, level, p);
        c.expect(same(m1, base) && same(m2, base) && hits() == mixinHits + 1, "mixinSkip");
        c.expect(ReuseCache.owners(level) == ownersBefore + 1, "mixinOwner(" + ReuseCache.owners(level) + ")");
        float mn1 = modifier.getWorldInfluence(null, level, p);
        float mn2 = modifier.getWorldInfluence(null, level, p);
        c.expect(same(mn1, base) && same(mn2, base) && hits() == mixinHits + 2, "mixinNullPlayerSkip");

        // 3. same position after an edit, then after the edit is undone
        ReuseCache.clear();
        call(level, a, p, reach);
        long hw = hits();
        c.expect(same(call(level, a, p, reach), base) && hits() == hw + 1, "warm");
        BlockPos wall = p.north(4);
        scene.put(wall.getX(), wall.getY(), wall.getZ(), Blocks.STONE.defaultBlockState());
        scene.put(wall.getX(), wall.getY() + 1, wall.getZ(), Blocks.STONE.defaultBlockState());
        float afterWall = lso(modifier, level, p);
        long hh = hits();
        c.expect(same(call(level, a, p, reach), afterWall) && hits() == hh, "editMisses");
        c.expect(same(call(level, a, p, reach), afterWall) && hits() == hh + 1, "editedThenSkips");
        scene.put(wall.getX(), wall.getY(), wall.getZ(), air);
        scene.put(wall.getX(), wall.getY() + 1, wall.getZ(), air);
        c.expect(same(call(level, a, p, reach), base) && hits() == hh + 1, "undoMissesAgain");
        c.expect(same(call(level, a, p, reach), base) && hits() == hh + 2, "undoneThenSkips");
        long hn = hits();
        BlockPos q = p.west();
        scene.put(q.getX(), q.getY(), q.getZ(), air);
        scene.put(q.getX(), q.getY() + 1, q.getZ(), air);
        c.expect(same(call(level, a, q, reach), lso(modifier, level, q)) && hits() == hn, "neighbourMisses");
        c.expect(same(call(level, a, p, reach), base) && hits() == hn + 1, "firstSurvivesNeighbour");

        // 4. reconnect, dimension change, level unload, server stop: every one is posted on the Forge event bus, so removing a
        // registration from ThermalIndex.init() makes these assertions fail (a direct handler call would not)
        call(level, fp.getUUID(), p, reach);
        c.expect(ReuseCache.owners(level) == 2, "playerHasEntries(" + ReuseCache.owners(level) + ")");
        MinecraftForge.EVENT_BUS.post(new PlayerEvent.PlayerLoggedOutEvent(fp));
        c.expect(ReuseCache.owners(level) == 1, "logoutDropsPlayer(" + ReuseCache.owners(level) + ")");
        long hl = hits();
        c.expect(same(call(level, fp.getUUID(), p, reach), base) && hits() == hl, "reconnectStartsCold");
        c.expect(same(call(level, fp.getUUID(), p, reach), base) && hits() == hl + 1, "reconnectThenSkips");
        int ownersWith = ReuseCache.owners(level);
        MinecraftForge.EVENT_BUS.post(new PlayerEvent.PlayerChangedDimensionEvent(fp, Level.OVERWORLD, Level.NETHER));
        c.expect(ReuseCache.owners(level) == ownersWith - 1, "dimensionChangeDropsPlayer");
        long hd = hits();
        c.expect(same(call(level, fp.getUUID(), p, reach), base) && hits() == hd, "dimensionChangeStartsCold");
        c.expect(same(call(level, fp.getUUID(), p, reach), base) && hits() == hd + 1, "dimensionChangeThenSkips");
        c.expect(ReuseCache.hasLevel(level), "levelCached");
        MinecraftForge.EVENT_BUS.post(new LevelEvent.Unload(level));
        c.expect(!ReuseCache.hasLevel(level) && ReuseCache.entries() == 0, "unloadDropsLevel");
        long hu = hits();
        c.expect(same(call(level, a, p, reach), base) && hits() == hu, "afterUnloadMisses");
        c.expect(same(call(level, a, p, reach), base) && hits() == hu + 1, "afterUnloadSkips");
        MinecraftForge.EVENT_BUS.post(new ServerStoppingEvent(server));
        c.expect(ReuseCache.entries() == 0 && ReuseCache.levels() == 0, "serverStopDrops");

        // 5. another dimension: same coordinates, own entries (and its own sky rule)
        nether(server, modifier, sources, c);
        setReach(modifier, reach);
        defaultMultipliers(1.0);

        // 6. configuration changes in the middle of a run
        ReuseCache.clear();
        call(level, a, p, reach);
        long hc = hits();
        c.expect(same(call(level, a, p, reach), base) && hits() == hc + 1, "cfgWarm");
        Config.Baked.tempInfluenceOutsideDistMultiplier = 0.5;
        float halfBase = lso(modifier, level, p);
        c.expect(same(call(level, a, p, reach), halfBase) && hits() == hc + 1, "multiplierChangeMisses");
        c.expect(same(call(level, a, p, reach), halfBase) && hits() == hc + 2, "multiplierChangeThenSkips");
        defaultMultipliers(1.0);
        c.expect(same(call(level, a, p, reach), base) && hits() == hc + 3, "multiplierBackSkipsOldEntry");
        setReach(modifier, 18);
        float reach18 = lso(modifier, level, p);
        c.expect(same(call(level, a, p, 18), reach18) && hits() == hc + 3, "reachChangeMisses");
        c.expect(same(call(level, a, p, 18), reach18) && hits() == hc + 4, "reachChangeThenSkips");
        setReach(modifier, 19);
        long hg = hits();
        ThermalIndex.onConfigChanged();
        c.expect(same(call(level, a, p, reach), base) && hits() == hg, "configGenerationMisses");
        c.expect(same(call(level, a, p, reach), base) && hits() == hg + 1, "configGenerationThenSkips");
        long lookups = IndexQuery.REUSE_LOOKUPS.sum();
        LsoLiteConfig.indexResultReuse = false;
        c.expect(same(call(level, a, p, reach), base) && same(call(level, a, p, reach), base)
                && hits() == hg + 1 && IndexQuery.REUSE_LOOKUPS.sum() == lookups, "reuseSwitchedOff");
        LsoLiteConfig.indexResultReuse = true;
        c.expect(same(call(level, a, p, reach), base) && hits() == hg + 2, "reuseSwitchedBackOnSkips");
        LsoLiteConfig.indexReuseEntries = 3;
        long he = hits();
        c.expect(same(call(level, a, p, reach), base) && hits() == he, "entryLimitChangeStartsCold");
        c.expect(same(call(level, a, p, reach), base) && hits() == he + 1, "entryLimitThenSkips");
        LsoLiteConfig.indexReuseEntries = 8;
        call(level, a, p, reach);
        ThermalIndex.setOverride(0);
        long hs = hits();
        c.expect(same(call(level, a, p, reach), base) && hits() == hs, "indexOffNoSkip");
        ThermalIndex.setOverride(1);
        c.expect(ReuseCache.entries() == 0, "overrideClears");
        c.expect(same(call(level, a, p, reach), base) && hits() == hs, "indexBackOnMisses");
        c.expect(same(call(level, a, p, reach), base) && hits() == hs + 1, "indexBackOnSkips");
        long hr = hits();
        ThermalIndex.requestAll();
        c.expect(same(call(level, a, p, reach), base) && hits() == hr, "reloadMisses");
        c.expect(same(call(level, a, p, reach), base) && hits() == hr + 1, "reloadThenSkips");

        // 7. LRU
        LsoLiteConfig.indexReuseEntries = 2;
        ReuseCache.clear();
        UUID d = UUID.nameUUIDFromBytes("reuse-lru".getBytes());
        BlockPos[] ps = {p, p.south(), p.south(2)};
        for (BlockPos pos : ps) {
            scene.put(pos.getX(), pos.getY(), pos.getZ(), air);
            scene.put(pos.getX(), pos.getY() + 1, pos.getZ(), air);
        }
        float[] expect = {lso(modifier, level, ps[0]), lso(modifier, level, ps[1]), lso(modifier, level, ps[2])};
        long hlru = hits();
        boolean lruOk = true;
        int[] order = {0, 1, 2, 2, 0, 2, 1};
        boolean[] skip = {false, false, false, true, false, true, false};
        for (int i = 0; i < order.length; i++) {
            long before = hits();
            float v = call(level, d, ps[order[i]], reach);
            boolean hit = hits() > before;
            lruOk &= same(v, expect[order[i]]) && hit == skip[i];
        }
        c.expect(lruOk && hits() == hlru + 2, "lruEvictsOldest(" + (hits() - hlru) + ")");
        c.expect(ReuseCache.entries() <= 2, "lruBounded(" + ReuseCache.entries() + ")");
        LsoLiteConfig.indexReuseEntries = 8;
        ReuseCache.clear();

        // 8. a scan that reaches the visited-position backstop is redone without it; its answer is LSO's own and is remembered
        BlockScanEngine.spreadLimit = 30;
        ReuseCache.clear();
        ScanOutcome o1 = new ScanOutcome();
        long hcap = hits();
        long storedCap = IndexQuery.REUSE_CAPPED_STORED.sum();
        float cap1 = IndexQuery.influence(level, p, reach, a, o1);
        ScanOutcome o2 = new ScanOutcome();
        float cap2 = IndexQuery.influence(level, p, reach, a, o2);
        BlockScanEngine.spreadLimit = 20000;
        c.expect(same(cap1, base) && same(cap2, base) && o1.capped && o1.uncacheable() && !o2.capped && hits() == hcap + 1
                        && IndexQuery.REUSE_CAPPED_STORED.sum() == storedCap + 1,
                "cappedAnswerRemembered(" + o1.capped + "," + o2.capped + "," + (hits() - hcap) + ")");
        ReuseCache.clear();

        // 8b. an area that is not loaded is never remembered
        BlockPos far = new BlockPos(16 * 4000 + 5, Y_LO + 8, 16 * 4000 + 5);
        long hf = hits();
        float f1 = call(level, a, far, reach);
        float f2 = call(level, a, far, reach);
        c.expect(same(f1, lso(modifier, level, far)) && same(f2, f1) && hits() == hf && ReuseCache.entries() == 0, "unloadedAreaNotRemembered");
        ScanOutcome fo = new ScanOutcome();
        IndexQuery.influence(level, far, reach, a, fo);
        c.expect(fo.fallback && fo.uncacheable(), "unloadedAreaUncacheable");

        // 8c. LSO data reloaded with the same block ids but other numbers (a datapack /reload): the answer must be recomputed
        {
            Map<ResourceLocation, List<JsonTemperatureBlock>> data = temperatureData();
            ResourceLocation id = net.minecraftforge.registries.ForgeRegistries.BLOCKS.getKey(src.getBlock());
            List<JsonTemperatureBlock> entries = id == null ? null : data.get(id);
            c.expect(entries != null && !entries.isEmpty(), "sourceDataFound");
            if (entries != null && !entries.isEmpty()) {
                ReuseCache.clear();
                call(level, a, p, reach);
                long hd2 = hits();
                c.expect(same(call(level, a, p, reach), base) && hits() == hd2 + 1, "reloadWarm");
                float[] saved = new float[entries.size()];
                for (int i = 0; i < saved.length; i++) {
                    saved[i] = entries.get(i).temperature;
                    entries.get(i).temperature = saved[i] * 2.0F + 3.0F;
                }
                try {
                    Set<ResourceLocation> keys = new HashSet<>(data.keySet());
                    float changed = lso(modifier, level, p);
                    c.expect(changed != base, "reloadChangesValue(" + changed + "," + base + ")");
                    BlockScanEngine.dataChanged(keys);
                    long hq = hits();
                    c.expect(same(call(level, a, p, reach), changed) && hits() == hq, "sameIdsNewNumbersMisses");
                    c.expect(same(call(level, a, p, reach), changed) && hits() == hq + 1, "sameIdsNewNumbersThenSkips");
                } finally {
                    for (int i = 0; i < saved.length; i++) {
                        entries.get(i).temperature = saved[i];
                    }
                }
                BlockScanEngine.dataChanged(new HashSet<>(data.keySet()));
                long hb = hits();
                c.expect(same(call(level, a, p, reach), base) && hits() == hb, "numbersRestoredMisses");
                c.expect(same(call(level, a, p, reach), base) && hits() == hb + 1, "numbersRestoredThenSkips");
                ReuseCache.clear();
            }
        }

        // 9. unsafe states in the box turn reuse off for that call
        IndexSnapshot.extraUnsafe = st -> st.is(Blocks.GLASS);
        ThermalIndex.requestAll();
        BlockPos glass = p.north(6);
        scene.put(glass.getX(), glass.getY(), glass.getZ(), Blocks.GLASS.defaultBlockState());
        float glassBase = lso(modifier, level, p);
        long unsafe = IndexQuery.REUSE_UNSAFE.sum();
        long hx = hits();
        c.expect(same(call(level, a, p, reach), glassBase) && same(call(level, a, p, reach), glassBase), "unsafeValue");
        c.expect(IndexQuery.REUSE_UNSAFE.sum() == unsafe + 2 && hits() == hx && ReuseCache.entries() == 0, "unsafeNoReuse");
        IndexSnapshot.extraUnsafe = null;
        ThermalIndex.requestAll();
        scene.put(glass.getX(), glass.getY(), glass.getZ(), air);
        c.expect(same(call(level, a, p, reach), base) && same(call(level, a, p, reach), base) && hits() == hx + 1, "safeAgainReuses");

        // 10. sampled verification of skips
        LsoLiteConfig.indexVerifyEvery = 1;
        long verified = IndexQuery.REUSE_VERIFIED.sum();
        long hv = hits();
        c.expect(same(call(level, a, p, reach), base) && same(call(level, a, p, reach), base) && same(call(level, a, p, reach), base), "verifiedValue");
        c.expect(IndexQuery.REUSE_VERIFIED.sum() >= verified + 2 && hits() >= hv + 2 && IndexQuery.REUSE_MISMATCHES.sum() == 0, "verifiedSkips");

        // 11. a raw palette write the index cannot see: the sampled check catches the stale skip and latches
        IndexQuery.expectMismatch = true;
        LevelChunk chunk = level.getChunk(spot.getX() >> 4, spot.getZ() >> 4);
        LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(p.getY()));
        BlockPos raw = p.east(3);
        call(level, a, p, reach);
        BlockState chosen = null;
        float rawBase = base;
        for (int i = 0; i < sources.size() && i < 600; i++) {
            section.getStates().set(raw.getX() & 15, raw.getY() & 15, raw.getZ() & 15, sources.get(i));
            float v = lso(modifier, level, p);
            if (v != base) {
                chosen = sources.get(i);
                rawBase = v;
                break;
            }
            section.getStates().set(raw.getX() & 15, raw.getY() & 15, raw.getZ() & 15, air);
        }
        c.expect(chosen != null, "rawSourceFound");
        if (chosen != null) {
            long mm = IndexQuery.REUSE_MISMATCHES.sum();
            ScanOutcome ro = new ScanOutcome();
            float got = IndexQuery.influence(level, p, reach, a, ro);
            c.expect(same(got, rawBase) && IndexQuery.REUSE_MISMATCHES.sum() == mm + 1 && ro.uncacheable(), "rawWriteCaught(" + got + "," + rawBase + ")");
            c.expect(IndexQuery.isLatched(level) && ReuseCache.entries() == 0, "rawWriteLatched");
            long hk = hits();
            c.expect(same(call(level, a, p, reach), rawBase) && hits() == hk, "latchedNoReuse");
            section.getStates().set(raw.getX() & 15, raw.getY() & 15, raw.getZ() & 15, air);
        }
        IndexQuery.clearLatches();
        IndexQuery.expectMismatch = false;
        LsoLiteConfig.indexVerifyEvery = 0;
        ThermalIndex.requestAll();
        c.expect(same(call(level, a, p, reach), base), "afterCleanupValue");
        c.expect(same(call(level, a, p, reach), base), "afterCleanupValue2");
        scene.clear();
        ReuseCache.clear();

        // 12. retained memory: at the largest reach the remembered vectors stay inside the byte budget
        budget(level, modifier, src, c);
    }

    /**
     * M=39 has the largest box (about 2,500 sections, 40 KB of vector per remembered answer). Many owners with many origins
     * each must never hold more than the budget, older answers must be forgotten (values stay exact when asked again), and a
     * budget smaller than one vector must decline instead of storing.
     */
    private static void budget(ServerLevel level, BlockModifier modifier, BlockState src, Check c) {
        int savedMb = LsoLiteConfig.indexReuseBudgetMb;
        int savedEntries = LsoLiteConfig.indexReuseEntries;
        Scene big = null;
        try {
            setReach(modifier, 39);
            defaultMultipliers(0.05);
            big = new Scene(level, 9);
            BlockPos p0 = new BlockPos(0, Y_LO + 20, 0);
            BlockState air = Blocks.AIR.defaultBlockState();
            big.put(p0.getX() + 2, p0.getY(), p0.getZ(), src);
            LsoLiteConfig.indexReuseBudgetMb = 1;
            LsoLiteConfig.indexReuseEntries = 8;
            long budgetBytes = 1L << 20;
            ReuseCache.clear();
            long evicted0 = ReuseCache.EVICTED;
            long declined0 = ReuseCache.DECLINED;
            long maxBytes = 0;
            long maxPerEntry = 0;
            int peakEntries = 0;
            boolean values = true;
            int checked = 0;
            for (int o = 0; o < 60; o++) {
                UUID owner = UUID.nameUUIDFromBytes(("budget-" + o).getBytes());
                for (int k = 0; k < 8; k++) {
                    BlockPos q = p0.offset(k - 4, 0, 4 + o % 5);
                    float v = call(level, owner, q, 39);
                    if ((o * 8 + k) % 41 == 0) {
                        values &= same(v, lso(modifier, level, q));
                        checked++;
                    }
                    long bytes = ReuseCache.vectorBytes();
                    maxBytes = Math.max(maxBytes, bytes);
                    int entries = ReuseCache.entries();
                    peakEntries = Math.max(peakEntries, entries);
                    if (entries > 0) {
                        maxPerEntry = Math.max(maxPerEntry, bytes / entries);
                    }
                }
            }
            c.expect(values && checked > 5, "budgetValuesExact(" + checked + ")");
            c.expect(maxBytes <= budgetBytes, "budgetHeld(" + maxBytes + ">" + budgetBytes + ")");
            c.expect(maxPerEntry >= 8 * 1024, "budgetVectorsAreLarge(" + maxPerEntry + ")");
            c.expect(ReuseCache.EVICTED > evicted0, "budgetEvicted(" + (ReuseCache.EVICTED - evicted0) + ")");
            c.expect(peakEntries > 0 && peakEntries < 60 * 8, "budgetKeptSome(" + peakEntries + ")");
            // an answer that was forgotten is recomputed exactly
            UUID first = UUID.nameUUIDFromBytes("budget-0".getBytes());
            BlockPos q0 = p0.offset(-4, 0, 4);
            c.expect(same(call(level, first, q0, 39), lso(modifier, level, q0)), "budgetForgottenRecomputed");
            // smaller than one vector: declined, nothing kept
            LsoLiteConfig.indexReuseBudgetMb = 0;
            ReuseCache.clear();
            long declinedBefore = ReuseCache.DECLINED;
            float d1 = call(level, first, q0, 39);
            c.expect(same(d1, lso(modifier, level, q0)) && ReuseCache.DECLINED > declinedBefore && ReuseCache.vectorBytes() == 0
                    && ReuseCache.entries() == 0, "budgetDeclines(" + (ReuseCache.DECLINED - declinedBefore) + "," + ReuseCache.vectorBytes() + ")");
            big.put(p0.getX() + 2, p0.getY(), p0.getZ(), air);
        } finally {
            LsoLiteConfig.indexReuseBudgetMb = savedMb;
            LsoLiteConfig.indexReuseEntries = savedEntries;
            if (big != null) {
                big.clear();
            }
            defaultMultipliers(1.0);
            setReach(modifier, 19);
            ReuseCache.clear();
        }
    }

    /** Same coordinates in the Nether: its own entries, own sky rule, values equal to LSO's. */
    private static void nether(MinecraftServer server, BlockModifier modifier, List<BlockState> sources, Check c) {
        ServerLevel nether = server.getLevel(Level.NETHER);
        ServerLevel over = server.overworld();
        if (nether == null) {
            c.expect(false, "netherLoaded");
            return;
        }
        setReach(modifier, 19);
        defaultMultipliers(1.0);
        BlockPos p = new BlockPos(0, 70, 0);
        BlockPos spot = p.east(2);
        BlockState air = Blocks.AIR.defaultBlockState();
        Scene sn = new Scene(nether, 2);
        Scene so = new Scene(over, 2);
        UUID a = UUID.nameUUIDFromBytes("reuse-owner-a".getBytes());
        try {
            for (Scene s : new Scene[] {sn, so}) {
                for (int dx = -2; dx <= 3; dx++) {
                    for (int dy = 0; dy <= 2; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            s.put(p.getX() + dx, p.getY() + dy, p.getZ() + dz, air);
                        }
                    }
                }
            }
            BlockState nSrc = visibleSource(nether, modifier, sn, p, spot, sources, 0.0F);
            float nBase = lso(modifier, nether, p);
            BlockState oSrc = visibleSource(over, modifier, so, p, spot, sources, nBase);
            float oBase = lso(modifier, over, p);
            c.expect(nSrc != null && oSrc != null && nBase != oBase, "netherSceneDiffers(" + nBase + "," + oBase + ")");
            if (nSrc == null || oSrc == null) {
                return;
            }
            ReuseCache.clear();
            Survey sv = new Survey();
            Decision dn = IndexQuery.decide(nether, p, 19, sv);
            boolean store = dn == Decision.CANDIDATE && sv.complete && !sv.unsafe && !sv.retired;
            long h = hits();
            float n1 = call(nether, a, p, 19);
            float n2 = call(nether, a, p, 19);
            c.expect(same(n1, nBase) && same(n2, nBase), "netherValue(" + n1 + "," + n2 + "," + nBase + ")");
            c.expect(hits() == h + (store ? 1 : 0), "netherSkip(" + dn + "," + store + "," + (hits() - h) + ")");
            long h2 = hits();
            float o1 = call(over, a, p, 19);
            float o2 = call(over, a, p, 19);
            c.expect(same(o1, oBase) && same(o2, oBase), "overworldNotAliased(" + o1 + "," + o2 + "," + oBase + ")");
            c.expect(hits() == h2 + 1, "overworldOwnEntry");
            float n3 = call(nether, a, p, 19);
            c.expect(same(n3, nBase), "netherStillOwnValue");
        } finally {
            sn.clear();
            so.clear();
        }
    }
}
