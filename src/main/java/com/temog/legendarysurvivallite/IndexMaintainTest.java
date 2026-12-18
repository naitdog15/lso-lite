package com.temog.legendarysurvivallite;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.BiConsumer;

import com.temog.legendarysurvivallite.config.LsoLiteConfig;
import com.temog.legendarysurvivallite.index.IndexSide;
import com.temog.legendarysurvivallite.index.IndexSnapshot;
import com.temog.legendarysurvivallite.index.ThermalIndex;
import com.temog.legendarysurvivallite.index.ThermalIndexProvider;
import com.temog.legendarysurvivallite.index.ThermalSectionData;
import com.temog.legendarysurvivallite.index.ThermalSectionHolder;
import com.temog.legendarysurvivallite.scan.BlockScanEngine;

import io.netty.buffer.Unpooled;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DirectionalBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.material.PushReaction;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.registries.ForgeRegistries;

import sfiomn.legendarysurvivaloverhaul.api.data.json.JsonTemperatureBlock;
import sfiomn.legendarysurvivaloverhaul.common.listeners.TemperatureBlockListener;
import sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier;

/**
 * Dev self-test (LSO_LITE_SELFTEST=indextest-index): the thermal index's maintenance proof. A state machine on the server
 * tick (builds and writes happen across real ticks, so pistons, fluids, /reload and chunk unloading really run) churns a
 * loaded area through every write path and, after each round, rebuilds every section from scratch and compares it with the
 * maintained index and with an independent brute-force scan of the section. A pass that never exercised a path fails.
 */
final class IndexMaintainTest {
    private static final int CX0 = 60;
    private static final int CZ0 = 60;
    private static final int CN = 4;
    private static final int UCX = 250;
    private static final int UCZ = 250;
    private static final int BUDGET_SECTIONS_LO = 1;
    private static final int BUDGET_SECTIONS_HI = 6;

    private interface Step {
        boolean run() throws Exception;
    }

    private interface Action {
        void run() throws Exception;
    }

    private record Named(String name, int delay, int timeout, Step step) {}

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndexSide side = ThermalIndex.server();
    private final Random rnd = new Random(20261216L);
    private final List<Named> plan = new ArrayList<>();
    private final List<int[]> activeChunks = new ArrayList<>();
    private final IdentityHashMap<LevelChunkSection, long[]> history = new IdentityHashMap<>();
    private final StringBuilder roundLog = new StringBuilder();
    private final Map<String, long[]> uRecord = new HashMap<>();
    private List<BlockState> sources;
    private List<BlockState> walls;
    private int stepIndex;
    private int age;
    private int totalTicks;
    private boolean finished;
    private long roundBase;

    // evidence counters; each must be non-zero for a pass
    private long verifiedSections;
    private int rounds;
    private int unsafeSections;
    private int budgetBuilt1;
    private int budgetDenied1;
    private int budgetBuilt2;
    private boolean disabledPathOk;
    private boolean notReadyPathSeen;
    private boolean sameSetNoBump;
    private boolean changedSetBump;
    private boolean reloadEpochBumped;
    private int unloadEvents;
    private boolean unloadObserved;
    private boolean reloadedFresh;
    private boolean readReset;
    private boolean offThreadStale;
    private boolean offThreadUnbuiltNoop;
    private boolean negativeControl;
    private int denseMax;
    private boolean denseSeen;
    private int pistonsExtended;
    private int pistonsRetracted;
    private int providersExercised;
    private boolean providerRejects;
    private boolean toggleOk;
    private boolean commandsOk;
    private int scanCompares;
    private int scanNonZero;
    private int scanMismatches;
    private int dualBitSections;

    private IndexMaintainTest(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
    }

    static void start(MinecraftServer server) {
        IndexMaintainTest t = new IndexMaintainTest(server);
        try {
            t.build();
        } catch (Throwable e) {
            LsoLiteMod.LOGGER.error("[LSO Lite] index test setup failed", e);
            t.finish("FAIL setup " + e);
            return;
        }
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent e) -> {
            if (e.phase == TickEvent.Phase.END && !t.finished) {
                t.advance();
            }
        });
        MinecraftForge.EVENT_BUS.addListener((ChunkEvent.Unload e) -> {
            if (e.getLevel() == t.level && e.getChunk().getPos().x >= UCX && e.getChunk().getPos().x < UCX + 2) {
                t.unloadEvents++;
            }
        });
    }

    // ---------------------------------------------------------------- driver

    private void advance() {
        totalTicks++;
        try {
            if (stepIndex >= plan.size()) {
                finish(conclude());
                return;
            }
            Named n = plan.get(stepIndex);
            age++;
            if (age <= n.delay()) {
                return;
            }
            boolean done;
            try {
                done = n.step().run();
            } catch (Throwable e) {
                LsoLiteMod.LOGGER.error("[LSO Lite] index test step '{}' failed", n.name(), e);
                finish("FAIL step '" + n.name() + "' " + e);
                return;
            }
            if (done) {
                stepIndex++;
                age = 0;
            } else if (age > n.timeout()) {
                finish("FAIL step '" + n.name() + "' timed out after " + age + " ticks");
            }
        } catch (Throwable e) {
            finish("FAIL driver " + e);
        }
    }

    private void finish(String result) {
        if (finished) {
            return;
        }
        finished = true;
        LsoLiteMod.LOGGER.warn("LSOLITE-RESULT indextest-index {}", result);
        server.halt(false);
    }

    private void act(String name, Action a) {
        plan.add(new Named(name, 0, 1, () -> {
            a.run();
            return true;
        }));
    }

    private void settle(String name, int ticks) {
        plan.add(new Named(name, ticks, ticks + 5, () -> true));
    }

    private void until(String name, int timeout, Step cond) {
        plan.add(new Named(name, 0, timeout, cond));
    }

    private static void need(boolean cond, String message) {
        if (!cond) {
            throw new IllegalStateException(message);
        }
    }

    // ---------------------------------------------------------------- helpers

    private LevelChunk chunk(int cx, int cz) {
        return level.getChunk(cx, cz);
    }

    private LevelChunkSection sec(int cx, int cz, int idx) {
        return chunk(cx, cz).getSection(idx);
    }

    private static ThermalSectionHolder holder(LevelChunkSection s) {
        return (ThermalSectionHolder) s;
    }

    private BlockPos randPos() {
        return new BlockPos(CX0 * 16 + rnd.nextInt(CN * 16), -47 + rnd.nextInt(60), CZ0 * 16 + rnd.nextInt(CN * 16));
    }

    private BlockState pick(List<BlockState> list) {
        return list.get(rnd.nextInt(list.size()));
    }

    private BlockState mix() {
        int r = rnd.nextInt(100);
        if (r < 55) {
            return pick(sources);
        }
        if (r < 85) {
            return pick(walls);
        }
        return Blocks.AIR.defaultBlockState();
    }

    private void scatter(int n, int flags) {
        for (int i = 0; i < n; i++) {
            level.setBlock(randPos(), mix(), flags);
        }
    }

    private void scatterOf(Block block, int n) {
        for (int i = 0; i < n; i++) {
            level.setBlock(randPos(), block.defaultBlockState(), 3);
        }
    }

    private CommandSourceStack source() {
        return server.createCommandSourceStack().withLevel(level).withSuppressedOutput();
    }

    private void command(String cmd) {
        server.getCommands().performPrefixedCommand(source(), cmd);
    }

    private static String ser(BlockState s) {
        return BlockStateParser.serialize(s);
    }

    private IndexSnapshot snap() {
        return side.snapshot();
    }

    private void forceChunks(int cx0, int cz0, int n, boolean on) {
        for (int cx = cx0; cx < cx0 + n; cx++) {
            for (int cz = cz0; cz < cz0 + n; cz++) {
                level.setChunkForced(cx, cz, on);
                if (on) {
                    chunk(cx, cz);
                }
            }
        }
    }

    private void addActive(int cx0, int cz0, int n) {
        for (int cx = cx0; cx < cx0 + n; cx++) {
            for (int cz = cz0; cz < cz0 + n; cz++) {
                activeChunks.add(new int[] {cx, cz});
            }
        }
    }

    private void dropActive(int cx0, int n) {
        activeChunks.removeIf(c -> c[0] >= cx0 && c[0] < cx0 + n);
    }

    private static long contentHash(LevelChunkSection s) {
        long h = 1125899906842597L;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    h = 31 * h + Block.BLOCK_STATE_REGISTRY.getId(s.getBlockState(x, y, z));
                }
            }
        }
        return h;
    }

    private static boolean referenceUnsafe(BlockState st) {
        boolean safe = !st.getBlock().hasDynamicShape();
        var extra = IndexSnapshot.extraUnsafe;
        return !safe || (extra != null && extra.test(st));
    }

    /** Null if the section's index (building it if needed) matches a fresh rebuild and a brute-force scan. */
    private String verifyOne(LevelChunkSection s) {
        ThermalSectionData d = side.sectionData(level, s);
        if (d == null) {
            return "no index data available";
        }
        IndexSnapshot sn = side.published();
        ThermalSectionData fresh = side.buildFresh(s, sn);
        String diff = d.differences(fresh);
        if (diff != null) {
            return "maintained vs fresh rebuild: " + diff;
        }
        String self = d.selfCheck();
        if (self != null) {
            return "selfCheck: " + self;
        }
        Set<Block> bearing = BlockScanEngine.bearingBlocks();
        int[] have = new int[4096];
        for (int i = 0; i < d.count; i++) {
            have[d.positionAt(i)] = d.bitsAtSlot(i);
        }
        int unsafe = 0;
        int expectedCount = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState st = s.getBlockState(x, y, z);
                    int local = ThermalSectionData.pack(x, y, z);
                    int exp = ThermalIndex.referenceBits(st, bearing);
                    if (exp != 0) {
                        expectedCount++;
                    }
                    if (have[local] != exp) {
                        return "brute-force scan: cell " + x + "," + y + "," + z + " " + st + " expects bits " + exp + " index has " + have[local];
                    }
                    if (referenceUnsafe(st)) {
                        unsafe++;
                    }
                }
            }
        }
        if (expectedCount != d.count) {
            return "brute-force count " + expectedCount + " vs index " + d.count;
        }
        if (unsafe != d.unsafeCount) {
            return "brute-force unsafe " + unsafe + " vs index " + d.unsafeCount;
        }
        if (d.unsafeCount > 0) {
            unsafeSections++;
        }
        if (Integer.bitCount(d.providerMask & 0xFF) > 1) {
            dualBitSections++;
        }
        long hash = contentHash(s);
        long[] prev = history.get(s);
        if (prev != null && prev[0] == d.id) {
            if (d.rev < prev[1]) {
                return "rev went backwards " + prev[1] + " -> " + d.rev;
            }
            if (hash != prev[2] && d.rev == prev[1]) {
                return "content changed but rev did not (id " + d.id + ")";
            }
        }
        history.put(s, new long[] {d.id, d.rev, hash});
        if (d.count > denseMax) {
            denseMax = d.count;
        }
        if (d.isDense()) {
            denseSeen = true;
        }
        verifiedSections++;
        return null;
    }

    private void verifyAll(String label) {
        for (int[] c : activeChunks) {
            LevelChunk chunk = chunk(c[0], c[1]);
            for (int idx = 0; idx < chunk.getSectionsCount(); idx++) {
                String bad = verifyOne(chunk.getSection(idx));
                need(bad == null, label + ": chunk " + c[0] + "," + c[1] + " section " + idx + " " + bad);
            }
        }
    }

    private void round(String name, long writesBefore, boolean mustWrite) {
        long delta = side.writesMaintained.sum() - writesBefore;
        if (mustWrite) {
            need(delta > 0, name + ": no write reached an indexed section (vacuous round)");
        }
        rounds++;
        roundLog.append(' ').append(name).append('=').append(delta);
    }

    private void churn(String name, int wait, Action apply) {
        act(name + "-apply", () -> {
            roundBase = side.writesMaintained.sum();
            apply.run();
        });
        settle(name + "-wait", wait);
        act(name + "-verify", () -> {
            verifyAll(name);
            round(name, roundBase, true);
        });
    }

    private void forEachSection(BiConsumer<LevelChunkSection, int[]> f) {
        for (int[] c : activeChunks) {
            LevelChunk chunk = chunk(c[0], c[1]);
            for (int idx = 0; idx < chunk.getSectionsCount(); idx++) {
                f.accept(chunk.getSection(idx), new int[] {c[0], c[1], idx});
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Set<ResourceLocation> lsoKeys() throws Exception {
        Field f = TemperatureBlockListener.class.getDeclaredField("TEMPERATURE_BLOCKS");
        f.setAccessible(true);
        return new HashSet<>(((Map<ResourceLocation, List<JsonTemperatureBlock>>) f.get(null)).keySet());
    }

    private int minSection() {
        return level.getMinBuildHeight() >> 4;
    }

    // ---------------------------------------------------------------- plan

    private void build() throws Exception {
        sources = IndexOracleTest.sourceStates();
        walls = IndexOracleTest.wallStates();
        need(sources.size() >= 10, "only " + sources.size() + " temperature states");
        List<BlockState> pushable = new ArrayList<>();
        for (BlockState s : sources) {
            if (!s.isAir() && !s.hasBlockEntity() && s.getPistonPushReaction() == PushReaction.NORMAL) {
                pushable.add(s);
            }
        }
        List<BlockState> pushList = pushable.isEmpty() ? List.of(Blocks.STONE.defaultBlockState()) : pushable;

        act("setup", () -> {
            need(LsoLiteState.indexMixinOk, "section mixin did not land (indexMixinOk=false)");
            LevelChunkSection probe = level.getChunk(0, 0).getSection(2);
            need(probe instanceof ThermalSectionHolder, "LevelChunkSection is not a ThermalSectionHolder");
            // disabled path: with the index off nothing is ever built and writes leave the section untouched
            need(ThermalIndex.override() == -1 && !LsoLiteConfig.indexEnabled, "index not default-off");
            need(!ThermalIndex.active(), "index active while config says off");
            long builds0 = side.builds.sum();
            need(side.sectionData(level, probe) == null, "sectionData returned data while off");
            BlockState before = probe.getBlockState(1, 1, 1);
            probe.setBlockState(1, 1, 1, Blocks.MAGMA_BLOCK.defaultBlockState(), false);
            probe.setBlockState(1, 1, 1, before, false);
            disabledPathOk = holder(probe).lsoLite$data() == null && side.builds.sum() == builds0 && side.writesMaintained.sum() == 0;
            need(disabledPathOk, "disabled path built or maintained something");
            LsoLiteConfig.indexEnabled = true;
            need(ThermalIndex.active(), "config enabled but index not active");
            LsoLiteConfig.indexEnabled = false;
            ThermalIndex.setOverride(1);
            need(ThermalIndex.active(), "override on but index not active");
            ThermalIndex.forceIncompatible(true);
            need(!ThermalIndex.active(), "incompatible-mod flag did not turn the index off");
            ThermalIndex.forceIncompatible(null);
            need(ThermalIndex.active(), "incompatible-mod flag stuck");
            IndexSnapshot.extraUnsafe = st -> st.is(Blocks.OAK_LEAVES) || st.is(Blocks.GLASS) || st.is(Blocks.COBBLESTONE);
            if (BlockScanEngine.bearingBlocks() == null) {
                need(side.sectionData(level, probe) == null && side.notReady.sum() > 0, "unready snapshot still produced data");
                notReadyPathSeen = true;
                BlockScanEngine.dataChanged(lsoKeys());
            }
            LsoLiteConfig.indexBuildBudget = 64;
            forceChunks(CX0, CZ0, CN, true);
            addActive(CX0, CZ0, CN);
            scatter(3500, 3);
        });
        settle("populate-settle", 2);
        // budget: 96 sections in one tick, 64 allowed
        act("budget-1", () -> {
            long b0 = side.builds.sum();
            long d0 = side.budgetDenied.sum();
            int nulls = 0;
            for (int cx = CX0; cx < CX0 + CN; cx++) {
                for (int cz = CZ0; cz < CZ0 + CN; cz++) {
                    for (int idx = BUDGET_SECTIONS_LO; idx <= BUDGET_SECTIONS_HI; idx++) {
                        if (side.sectionData(level, sec(cx, cz, idx)) == null) {
                            nulls++;
                        }
                    }
                }
            }
            budgetBuilt1 = (int) (side.builds.sum() - b0);
            budgetDenied1 = (int) (side.budgetDenied.sum() - d0);
            need(budgetBuilt1 == 64 && budgetDenied1 == 32 && nulls == 32, "budget tick 1 built " + budgetBuilt1 + " denied " + budgetDenied1 + " nulls " + nulls);
        });
        act("budget-2", () -> {
            long b0 = side.builds.sum();
            for (int cx = CX0; cx < CX0 + CN; cx++) {
                for (int cz = CZ0; cz < CZ0 + CN; cz++) {
                    for (int idx = BUDGET_SECTIONS_LO; idx <= BUDGET_SECTIONS_HI; idx++) {
                        need(side.sectionData(level, sec(cx, cz, idx)) != null, "budget tick 2 left a section unbuilt");
                    }
                }
            }
            budgetBuilt2 = (int) (side.builds.sum() - b0);
            need(budgetBuilt2 == 32, "budget tick 2 built " + budgetBuilt2 + " (the allowance did not reset at tick start, or built twice)");
        });
        act("budget-lift", () -> {
            LsoLiteConfig.indexBuildBudget = 1_000_000;
            verifyAll("post-build");
        });

        churn("setBlock3", 2, () -> scatter(700, 3));
        churn("setBlock2", 2, () -> scatter(700, 2));
        churn("setBlock18", 2, () -> scatter(700, 18));
        churn("commands", 3, () -> {
            for (int i = 0; i < 60; i++) {
                BlockPos p = randPos();
                command("setblock " + p.getX() + " " + p.getY() + " " + p.getZ() + " " + ser(mix()));
            }
            for (int i = 0; i < 6; i++) {
                BlockPos p = randPos();
                BlockState s = pick(i % 2 == 0 ? sources : walls);
                String mode = i % 3 == 0 ? "" : i % 3 == 1 ? " hollow" : " outline";
                command("fill " + p.getX() + " " + p.getY() + " " + p.getZ() + " " + (p.getX() + 10) + " " + (p.getY() + 6) + " " + (p.getZ() + 10) + " " + ser(s) + mode);
            }
            command("fill " + (CX0 * 16 + 5) + " -20 " + (CZ0 * 16 + 5) + " " + (CX0 * 16 + 30) + " -10 " + (CZ0 * 16 + 30) + " minecraft:air replace #minecraft:logs");
        });
        churn("template", 3, () -> {
            BlockPos from = new BlockPos(CX0 * 16, -40, CZ0 * 16);
            BlockPos to = new BlockPos(CX0 * 16 + 30, -40, CZ0 * 16 + 20);
            StructureTemplate t = new StructureTemplate();
            t.fillFromWorld(level, from, new Vec3i(24, 24, 24), false, Blocks.STRUCTURE_VOID);
            t.placeInWorld(level, to, to, new StructurePlaceSettings().setRotation(Rotation.CLOCKWISE_90).setMirror(Mirror.LEFT_RIGHT),
                    RandomSource.create(7), 2);
        });
        // pistons: clear a lane, place piston + pushed source + redstone block, let it run, then retract
        final List<BlockPos> pistons = new ArrayList<>();
        act("piston-apply", () -> {
            roundBase = side.writesMaintained.sum();
            for (int i = 0; i < 8; i++) {
                BlockPos p = new BlockPos(CX0 * 16 + 4 + (i % 4) * 8, -42 + (i / 4) * 5, CZ0 * 16 + 40);
                for (int dx = 0; dx <= 4; dx++) {
                    for (int dy = 0; dy <= 1; dy++) {
                        level.setBlock(p.offset(dx, dy, 0), Blocks.AIR.defaultBlockState(), 3);
                    }
                }
                level.setBlock(p, (i % 2 == 0 ? Blocks.STICKY_PISTON : Blocks.PISTON).defaultBlockState().setValue(DirectionalBlock.FACING, Direction.EAST), 3);
                level.setBlock(p.east(), pushList.get(rnd.nextInt(pushList.size())), 3);
                level.setBlock(p.above(), Blocks.REDSTONE_BLOCK.defaultBlockState(), 3);
                pistons.add(p);
            }
        });
        settle("piston-run", 30);
        act("piston-extended", () -> {
            for (BlockPos p : pistons) {
                BlockState st = level.getBlockState(p);
                if (st.getBlock() instanceof PistonBaseBlock && st.getValue(PistonBaseBlock.EXTENDED)) {
                    pistonsExtended++;
                }
            }
            verifyAll("piston-extend");
            round("pistonExtend", roundBase, true);
            need(pistonsExtended > 0, "no piston extended");
            roundBase = side.writesMaintained.sum();
            for (BlockPos p : pistons) {
                level.setBlock(p.above(), Blocks.AIR.defaultBlockState(), 3);
            }
        });
        settle("piston-retract", 30);
        act("piston-retracted", () -> {
            for (BlockPos p : pistons) {
                BlockState st = level.getBlockState(p);
                if (st.getBlock() instanceof PistonBaseBlock && !st.getValue(PistonBaseBlock.EXTENDED)) {
                    pistonsRetracted++;
                }
            }
            verifyAll("piston-retract");
            round("pistonRetract", roundBase, true);
        });
        churn("explosions", 3, () -> {
            for (int i = 0; i < 6; i++) {
                BlockPos p = randPos();
                level.explode(null, p.getX(), p.getY(), p.getZ(), 6.0F, Level.ExplosionInteraction.TNT);
            }
        });
        churn("fluids", 70, () -> {
            for (int i = 0; i < 30; i++) {
                BlockPos p = randPos();
                level.setBlock(p, (i % 3 == 0 ? Blocks.LAVA : Blocks.WATER).defaultBlockState(), 3);
            }
        });
        churn("state-only", 2, () -> {
            int changed = 0;
            for (int[] c : activeChunks) {
                LevelChunk ch = chunk(c[0], c[1]);
                for (int idx = 1; idx <= 5 && changed < 400; idx++) {
                    ThermalSectionData d = holder(ch.getSection(idx)).lsoLite$data();
                    if (d == null || d.count == 0) {
                        continue;
                    }
                    for (int k = 0; k < Math.min(d.count, 4) && changed < 400; k++) {
                        int local = d.positionAt(rnd.nextInt(d.count));
                        BlockPos p = IndexSide.localToPos(c[0], idx + minSection(), c[1], local);
                        BlockState st = level.getBlockState(p);
                        if (st.getProperties().isEmpty()) {
                            continue;
                        }
                        List<Property<?>> props = new ArrayList<>(st.getProperties());
                        level.setBlock(p, st.cycle(props.get(rnd.nextInt(props.size()))), 3);
                        changed++;
                    }
                }
            }
            need(changed > 20, "state-only edits reached only " + changed + " candidates");
        });
        churn("raw-section", 1, () -> {
            for (int i = 0; i < 900; i++) {
                BlockPos p = randPos();
                LevelChunkSection s = level.getChunk(p).getSection(level.getSectionIndex(p.getY()));
                BlockState st = mix();
                if (i % 2 == 0) {
                    s.setBlockState(p.getX() & 15, p.getY() & 15, p.getZ() & 15, st, i % 4 == 0);
                } else {
                    s.setBlockState(p.getX() & 15, p.getY() & 15, p.getZ() & 15, st);
                }
            }
        });

        // dense section: fill with one candidate (4096 > 255, so a byte slot table would overflow), thin it out, refill, clear
        act("dense", () -> {
            roundBase = side.writesMaintained.sum();
            LevelChunkSection s = sec(CX0 + 1, CZ0 + 1, 2);
            ThermalSectionData d0 = side.sectionData(level, s);
            need(d0 != null, "no data for the dense section");
            BlockState cand = pick(sources);
            need(snap().maskOf(cand) != 0, "dense candidate has no mask");
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        s.setBlockState(x, y, z, cand, false);
                    }
                }
            }
            ThermalSectionData d = holder(s).lsoLite$data();
            need(d == d0, "dense fill dropped the section data");
            need(d.count == 4096 && d.maxCount == 4096 && d.isDense(), "dense fill reached count " + d.count + " dense=" + d.isDense());
            String bad = verifyOne(s);
            need(bad == null, "dense full: " + bad);
            int[] order = new int[4096];
            for (int i = 0; i < 4096; i++) {
                order[i] = i;
            }
            for (int i = 4095; i > 0; i--) {
                int j = rnd.nextInt(i + 1);
                int t = order[i];
                order[i] = order[j];
                order[j] = t;
            }
            for (int i = 0; i < 3000; i++) {
                int l = order[i];
                s.setBlockState(l & 15, (l >> 8) & 15, (l >> 4) & 15, i % 5 == 0 ? Blocks.AIR.defaultBlockState() : Blocks.STONE.defaultBlockState(), false);
                if (i % 750 == 749) {
                    bad = verifyOne(s);
                    need(bad == null, "dense thin " + i + ": " + bad);
                }
            }
            for (int i = 0; i < 2000; i++) {
                int l = order[rnd.nextInt(3000)];
                s.setBlockState(l & 15, (l >> 8) & 15, (l >> 4) & 15, pick(sources), false);
            }
            bad = verifyOne(s);
            need(bad == null, "dense refill: " + bad);
            for (int i = 0; i < 4096; i++) {
                s.setBlockState(i & 15, (i >> 8) & 15, (i >> 4) & 15, Blocks.AIR.defaultBlockState(), false);
            }
            need(holder(s).lsoLite$data() == d0 && d0.count == 0, "dense clear left " + d0.count);
            bad = verifyOne(s);
            need(bad == null, "dense cleared: " + bad);
            need(d0.maxCount == 4096 && side.maxCandidates >= 4096, "dense peak not recorded");
            verifyAll("dense");
            round("dense", roundBase, true);
        });

        // whole-section read (the client packet path): data must go UNBUILT and rebuild equal
        act("read", () -> {
            LevelChunkSection s = sec(CX0, CZ0 + 2, 2);
            for (int i = 0; i < 6; i++) {
                s.setBlockState(i, 3, 3, pick(sources), false);
            }
            ThermalSectionData d = side.sectionData(level, s);
            need(d != null && d.count >= 6, "read test section has no candidates");
            long oldId = d.id;
            long hash = contentHash(s);
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            s.write(buf);
            s.read(buf);
            need(holder(s).lsoLite$data() == null, "read left index data in place");
            need(d.stale, "read did not mark the old data stale");
            ThermalSectionData d2 = side.sectionData(level, s);
            need(d2 != null && d2 != d && d2.id > oldId, "no rebuilt data after read");
            need(contentHash(s) == hash, "read changed the contents");
            String bad = verifyOne(s);
            need(bad == null, "after read: " + bad);
            readReset = true;
            verifyAll("read");
        });

        // a write from another thread cannot be applied safely: stale, rebuilt by the owner
        act("off-thread", () -> {
            LevelChunkSection s = sec(CX0 + 2, CZ0, 2);
            ThermalSectionData d = side.sectionData(level, s);
            need(d != null, "no data for the off-thread section");
            long rev = d.rev;
            long offBefore = side.offThreadWrites.sum();
            BlockState cand = pick(sources);
            Thread t = new Thread(() -> s.setBlockState(9, 9, 9, cand, false), "lsolite-offthread-writer");
            t.start();
            t.join();
            need(d.stale && side.offThreadWrites.sum() == offBefore + 1 && d.rev == rev, "off-thread write was applied or not flagged");
            offThreadStale = true;
            ThermalSectionData d2 = side.sectionData(level, s);
            need(d2 != null && d2 != d && d2.id > d.id, "no rebuild after an off-thread write");
            need(d2.bitsAt(ThermalSectionData.pack(9, 9, 9)) != 0, "rebuilt data misses the off-thread write");
            String bad = verifyOne(s);
            need(bad == null, "after off-thread write: " + bad);
            // an unbuilt section ignores off-thread writes completely (worldgen workers)
            LevelChunkSection fresh = sec(CX0 + 2, CZ0, 8);
            holder(fresh).lsoLite$setData(null);
            Thread t2 = new Thread(() -> fresh.setBlockState(1, 1, 1, cand, false), "lsolite-offthread-writer-2");
            t2.start();
            t2.join();
            offThreadUnbuiltNoop = holder(fresh).lsoLite$data() == null;
            need(offThreadUnbuiltNoop, "off-thread write created data on an unbuilt section");
            fresh.setBlockState(1, 1, 1, Blocks.AIR.defaultBlockState(), false);
        });

        // negative control: a write straight into the palette container bypasses the section and must be caught
        act("negative-control", () -> {
            LevelChunkSection s = sec(CX0 + 3, CZ0, 2);
            ThermalSectionData d = side.sectionData(level, s);
            need(d != null, "no data for negative control");
            int cell = -1;
            for (int l = 0; l < 4096 && cell < 0; l++) {
                if (s.getBlockState(l & 15, (l >> 8) & 15, (l >> 4) & 15).isAir()) {
                    cell = l;
                }
            }
            need(cell >= 0, "no air cell for negative control");
            int x = cell & 15;
            int y = (cell >> 8) & 15;
            int z = (cell >> 4) & 15;
            BlockState old = s.getBlockState(x, y, z);
            need(verifyOne(s) == null, "section not clean before negative control");
            s.getStates().getAndSet(x, y, z, pick(sources));
            String bad = verifyOne(s);
            negativeControl = bad != null;
            s.getStates().getAndSet(x, y, z, old);
            need(negativeControl, "a raw palette write went unnoticed by the consistency check (checker is vacuous)");
            need(verifyOne(s) == null, "section not clean after reverting the negative control");
        });

        // LSO data events: an unchanged id set must not invalidate; a changed one must
        act("lso-data", () -> {
            Set<ResourceLocation> keys = lsoKeys();
            BlockScanEngine.dataChanged(keys);
            IndexSnapshot a = snap();
            BlockScanEngine.dataChanged(new HashSet<>(keys));
            IndexSnapshot b = snap();
            sameSetNoBump = a.dataEpoch == b.dataEpoch;
            need(sameSetNoBump, "an unchanged LSO data set bumped the epoch");
            // drop the block id with the most indexed cells
            Map<Block, Integer> tally = new HashMap<>();
            forEachSection((s, at) -> {
                ThermalSectionData d = holder(s).lsoLite$data();
                if (d == null) {
                    return;
                }
                for (int i = 0; i < d.count; i++) {
                    int l = d.positionAt(i);
                    BlockState st = s.getBlockState(l & 15, (l >> 8) & 15, (l >> 4) & 15);
                    tally.merge(st.getBlock(), 1, Integer::sum);
                }
            });
            Block most = tally.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
            Set<ResourceLocation> reduced = new HashSet<>(keys);
            reduced.remove(ForgeRegistries.BLOCKS.getKey(most));
            BlockScanEngine.dataChanged(reduced);
            IndexSnapshot c = snap();
            changedSetBump = c.dataEpoch == b.dataEpoch + 1;
            need(changedSetBump, "a changed LSO data set did not bump the epoch exactly once");
            long builds0 = side.builds.sum();
            verifyAll("lso-data-reduced");
            need(side.builds.sum() > builds0, "no section was rebuilt after the data epoch changed");
            BlockScanEngine.dataChanged(keys);
            snap();
            verifyAll("lso-data-restored");
        });

        // provider registry: bits, dual-bit sections, epoch change, slot limits
        final String[] provBlock = {"magma_block"};
        final int[] provEpoch = {0};
        act("providers", () -> {
            BlockState first = sources.get(0);
            ThermalIndexProvider a = new ThermalIndexProvider() {
                public String id() {
                    return "test-a";
                }

                public boolean candidate(BlockState s) {
                    return s.is(ForgeRegistries.BLOCKS.getValue(new ResourceLocation("minecraft", provBlock[0])));
                }

                public int epoch() {
                    return provEpoch[0];
                }
            };
            ThermalIndexProvider b = new ThermalIndexProvider() {
                public String id() {
                    return "test-b";
                }

                public boolean candidate(BlockState s) {
                    return s.is(Blocks.OAK_PLANKS) || first == s;
                }

                public int epoch() {
                    return 0;
                }
            };
            need(ThermalIndex.registerProvider(a) && ThermalIndex.registerProvider(b), "provider registration failed");
            need(!ThermalIndex.registerProvider(a), "duplicate provider id accepted");
            for (int i = 0; i < 5; i++) {
                final int n = i;
                need(ThermalIndex.registerProvider(new ThermalIndexProvider() {
                    public String id() {
                        return "test-dummy-" + n;
                    }

                    public boolean candidate(BlockState s) {
                        return false;
                    }

                    public int epoch() {
                        return 0;
                    }
                }), "dummy provider " + i + " rejected");
            }
            providerRejects = !ThermalIndex.registerProvider(new ThermalIndexProvider() {
                public String id() {
                    return "test-ninth";
                }

                public boolean candidate(BlockState s) {
                    return true;
                }

                public int epoch() {
                    return 0;
                }
            });
            need(providerRejects, "a provider past the 8-slot table was accepted");
            snap();
            verifyAll("providers-registered");
            roundBase = side.writesMaintained.sum();
            for (int i = 0; i < 500; i++) {
                BlockPos p = randPos();
                level.setBlock(p, i % 3 == 0 ? Blocks.MAGMA_BLOCK.defaultBlockState() : i % 3 == 1 ? Blocks.OAK_PLANKS.defaultBlockState() : i % 3 == 2 && i % 2 == 0 ? first : mix(), 3);
            }
        });
        act("providers-verify", () -> {
            verifyAll("providers");
            round("providers", roundBase, true);
            int slotA = ThermalIndex.slotOf("test-a");
            long cells = 0;
            for (int[] c : activeChunks) {
                LevelChunk ch = chunk(c[0], c[1]);
                for (int idx = 0; idx < ch.getSectionsCount(); idx++) {
                    ThermalSectionData d = holder(ch.getSection(idx)).lsoLite$data();
                    cells += d == null ? 0 : d.countFor(slotA);
                }
            }
            need(cells > 0, "provider A bits never appeared");
            providersExercised++;
            // provider data reload: epoch moves, predicate changes, index follows
            provBlock[0] = "soul_sand";
            provEpoch[0]++;
            IndexSnapshot before = side.published();
            IndexSnapshot after = snap();
            need(after.dataEpoch == before.dataEpoch + 1, "a provider epoch change did not rebuild the snapshot");
            scatterOf(Blocks.SOUL_SAND, 200);
            verifyAll("provider-epoch");
            providersExercised++;
            for (String id : new String[] {"test-a", "test-b", "test-dummy-0", "test-dummy-1", "test-dummy-2", "test-dummy-3", "test-dummy-4"}) {
                need(ThermalIndex.unregisterProvider(id), "unregister " + id);
            }
            snap();
            verifyAll("providers-gone");
        });

        // unsafe-state table changes: counts follow
        act("unsafe-toggle", () -> {
            IndexSnapshot.extraUnsafe = null;
            ThermalIndex.requestAll();
            snap();
            int before = unsafeSections;
            verifyAll("unsafe-off");
            need(unsafeSections == before, "unsafe sections reported with the table switched off");
            IndexSnapshot.extraUnsafe = st -> st.is(Blocks.OAK_LEAVES) || st.is(Blocks.GLASS) || st.is(Blocks.COBBLESTONE) || st.is(Blocks.STONE);
            ThermalIndex.requestAll();
            snap();
            verifyAll("unsafe-on");
            need(unsafeSections > before, "no section ever held unsafe states");
        });

        // runtime switches while running
        act("switch-off", () -> {
            ThermalIndex.setOverride(0);
            need(!ThermalIndex.active(), "override off still active");
            long b0 = side.builds.sum();
            need(side.sectionData(level, sec(CX0, CZ0, 2)) == null, "sectionData answered while off");
            scatter(200, 3);
            need(side.builds.sum() == b0, "built while off");
        });
        settle("switch-off-wait", 2);
        act("switch-on", () -> {
            ThermalIndex.setOverride(1);
            snap();
            verifyAll("switch-on");
            toggleOk = side.published().ready;
            need(toggleOk, "snapshot not ready after switch on");
        });

        // /lsolite index commands
        act("index-commands", () -> {
            int stats = server.getCommands().performPrefixedCommand(source(), "lsolite index stats");
            need(stats == 1, "lsolite index stats returned " + stats);
            need(server.getCommands().performPrefixedCommand(source(), "lsolite index off") == 1 && !ThermalIndex.active(), "lsolite index off");
            need(server.getCommands().performPrefixedCommand(source(), "lsolite index follow") == 1 && ThermalIndex.override() == -1 && !ThermalIndex.active(), "lsolite index follow");
            need(server.getCommands().performPrefixedCommand(source(), "lsolite index on") == 1 && ThermalIndex.active(), "lsolite index on");
            IndexSnapshot b = snap();
            need(server.getCommands().performPrefixedCommand(source(), "lsolite index rebuild") == 1, "lsolite index rebuild");
            IndexSnapshot a = snap();
            need(a.dataEpoch == b.dataEpoch + 1, "lsolite index rebuild did not invalidate");
            need(server.getCommands().performPrefixedCommand(source(), "lsolite index") == 1, "lsolite index");
            verifyAll("after-commands");
            commandsOk = true;
        });

        // real /reload: the tags update must bump the epoch on a playerless server
        final long[] reloadMark = new long[2];
        act("reload-apply", () -> {
            reloadMark[0] = side.published().dataEpoch;
            reloadMark[1] = ThermalIndex.tagsEvents();
            command("reload");
        });
        until("reload-wait", 1200, () -> ThermalIndex.tagsEvents() > reloadMark[1] && side.published().dataEpoch > reloadMark[0]);
        settle("reload-settle", 5);
        act("reload-verify", () -> {
            reloadEpochBumped = side.published().dataEpoch > reloadMark[0];
            need(BlockScanEngine.bearingBlocks() != null, "no LSO data after reload");
            long b0 = side.builds.sum();
            verifyAll("reload");
            need(side.builds.sum() > b0, "no section rebuilt after /reload");
            // writes after the reload are maintained against the new epoch
            roundBase = side.writesMaintained.sum();
            scatter(300, 3);
            verifyAll("reload-writes");
            round("reload-writes", roundBase, true);
        });

        // real chunk unload and reload, far from spawn
        act("unload-setup", () -> {
            forceChunks(UCX, UCZ, 2, true);
            for (int i = 0; i < 700; i++) {
                BlockPos p = new BlockPos(UCX * 16 + rnd.nextInt(32), -47 + rnd.nextInt(40), UCZ * 16 + rnd.nextInt(32));
                level.setBlock(p, mix(), 3);
            }
            addActive(UCX, UCZ, 2);
            uRecord.clear();
            for (int cx = UCX; cx < UCX + 2; cx++) {
                for (int cz = UCZ; cz < UCZ + 2; cz++) {
                    LevelChunk ch = chunk(cx, cz);
                    for (int idx = 0; idx < ch.getSectionsCount(); idx++) {
                        LevelChunkSection s = ch.getSection(idx);
                        String bad = verifyOne(s);
                        need(bad == null, "unload-setup: " + bad);
                        ThermalSectionData d = holder(s).lsoLite$data();
                        uRecord.put(cx + "," + cz + "," + idx, new long[] {contentHash(s), d.id, d.count});
                    }
                }
            }
            dropActive(UCX, 2);
            unloadEvents = 0;
            forceChunks(UCX, UCZ, 2, false);
        });
        until("unload-wait", 600, () -> {
            boolean gone = true;
            for (int cx = UCX; cx < UCX + 2; cx++) {
                for (int cz = UCZ; cz < UCZ + 2; cz++) {
                    gone &= level.getChunkSource().getChunkNow(cx, cz) == null;
                }
            }
            return gone && unloadEvents >= 4;
        });
        act("unload-reload", () -> {
            unloadObserved = unloadEvents >= 4;
            need(unloadObserved, "chunks left memory but only " + unloadEvents + " unload events fired");
            forceChunks(UCX, UCZ, 2, true);
            addActive(UCX, UCZ, 2);
            for (int cx = UCX; cx < UCX + 2; cx++) {
                for (int cz = UCZ; cz < UCZ + 2; cz++) {
                    LevelChunk ch = chunk(cx, cz);
                    for (int idx = 0; idx < ch.getSectionsCount(); idx++) {
                        LevelChunkSection s = ch.getSection(idx);
                        need(holder(s).lsoLite$data() == null, "reloaded section " + idx + " arrived with index data");
                        long[] rec = uRecord.get(cx + "," + cz + "," + idx);
                        need(rec != null && contentHash(s) == rec[0], "reloaded contents differ at " + cx + "," + cz + "," + idx);
                        String bad = verifyOne(s);
                        need(bad == null, "after reload: " + bad);
                        ThermalSectionData d = holder(s).lsoLite$data();
                        need(d.id > rec[1] && d.count == (int) rec[2], "reloaded index id/count " + d.id + "/" + d.count + " vs " + rec[1] + "/" + rec[2]);
                    }
                }
            }
            reloadedFresh = true;
            dropActive(UCX, 2);
            forceChunks(UCX, UCZ, 2, false);
        });

        // finally, LSO's own scan against Lite's with the index machinery on (it must not move a single bit)
        act("scan-compare", () -> {
            verifyAll("final");
            BlockModifier modifier = new BlockModifier();
            List<BlockPos> probes = new ArrayList<>();
            forEachSection((s, at) -> {
                ThermalSectionData d = holder(s).lsoLite$data();
                if (d != null && d.count > 0 && probes.size() < 80 && rnd.nextInt(3) == 0) {
                    int l = d.positionAt(rnd.nextInt(d.count));
                    probes.add(IndexSide.localToPos(at[0], at[2] + minSection(), at[1], l).offset(rnd.nextInt(5) - 2, rnd.nextInt(5) - 2, rnd.nextInt(5) - 2));
                }
            });
            need(!probes.isEmpty(), "no scan probes");
            try {
                for (BlockPos p : probes) {
                    BlockScanEngine.bypass = true;
                    float base = modifier.getWorldInfluence(null, level, p);
                    BlockScanEngine.bypass = false;
                    float lite = modifier.getWorldInfluence(null, level, p);
                    scanCompares++;
                    if (base != 0.0F) {
                        scanNonZero++;
                    }
                    if (Float.compare(base, lite) != 0) {
                        scanMismatches++;
                    }
                }
            } finally {
                BlockScanEngine.bypass = false;
            }
            need(scanMismatches == 0, scanMismatches + " scan mismatches against LSO");
            forceChunks(CX0, CZ0, CN, false);
        });
    }

    // ---------------------------------------------------------------- verdict

    private String conclude() {
        List<String> vacuous = new ArrayList<>();
        check(vacuous, verifiedSections > 500, "verifiedSections");
        check(vacuous, side.builds.sum() > 200, "builds");
        check(vacuous, side.writesMaintained.sum() > 1000, "writesMaintained");
        check(vacuous, side.budgetDenied.sum() >= 32 && budgetBuilt1 == 64 && budgetBuilt2 == 32, "budget");
        check(vacuous, disabledPathOk, "disabledPath");
        check(vacuous, denseMax == 4096 && denseSeen, "dense");
        check(vacuous, unsafeSections > 0, "unsafeCounts");
        check(vacuous, sameSetNoBump && changedSetBump, "lsoDataEvents");
        check(vacuous, reloadEpochBumped, "reloadEpoch");
        check(vacuous, unloadObserved && reloadedFresh, "unloadReload");
        check(vacuous, readReset, "read");
        check(vacuous, offThreadStale && offThreadUnbuiltNoop && side.offThreadWrites.sum() >= 1, "offThread");
        check(vacuous, negativeControl, "negativeControl");
        check(vacuous, pistonsExtended > 0 && pistonsRetracted > 0, "pistons");
        check(vacuous, providersExercised == 2 && providerRejects && dualBitSections > 0, "providers");
        check(vacuous, toggleOk && commandsOk, "switches");
        check(vacuous, scanCompares > 20 && scanNonZero > 0, "scanCompare");
        check(vacuous, side.snapshots.sum() >= 6, "snapshots");
        String line = String.format("INDEXTEST-INDEX rounds=%d verifiedSections=%d mismatches=0 builds=%d writesMaintained=%d writesDropped=%d offThreadWrites=%d"
                        + " budgetBuilt=%d/%d budgetDenied=%d maxCandidates=%d denseMax=%d unsafeSections=%d dualBitSections=%d snapshots=%d"
                        + " resets=%d pistonsExtended=%d pistonsRetracted=%d unloadEvents=%d scanCompares=%d scanNonZero=%d scanMismatches=%d"
                        + " notReadySeen=%b ticks=%d rounds[%s ]",
                rounds, verifiedSections, side.builds.sum(), side.writesMaintained.sum(), side.writesDropped.sum(), side.offThreadWrites.sum(),
                budgetBuilt1, budgetBuilt2, side.budgetDenied.sum(), side.maxCandidates, denseMax, unsafeSections, dualBitSections,
                side.snapshots.sum(), side.resets.sum(), pistonsExtended, pistonsRetracted, unloadEvents, scanCompares, scanNonZero, scanMismatches,
                notReadyPathSeen, totalTicks, roundLog.toString().trim());
        ThermalIndex.setOverride(-1);
        IndexSnapshot.extraUnsafe = null;
        if (!vacuous.isEmpty()) {
            return "FAIL vacuous or unexercised: " + vacuous + " " + line;
        }
        return "PASS " + line;
    }

    private static void check(List<String> bad, boolean ok, String what) {
        if (!ok) {
            bad.add(what);
        }
    }
}
