package com.temog.legendarysurvivallite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;

import com.temog.legendarysurvivallite.config.LsoLiteConfig;
import com.temog.legendarysurvivallite.index.IndexQuery;
import com.temog.legendarysurvivallite.index.IndexQuery.Decision;
import com.temog.legendarysurvivallite.index.IndexSide;
import com.temog.legendarysurvivallite.index.ReuseCache;
import com.temog.legendarysurvivallite.index.ThermalIndex;
import com.temog.legendarysurvivallite.scan.BlockScanEngine;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

import sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier;
import sfiomn.legendarysurvivaloverhaul.config.Config;

/**
 * Client proof (LSO_LITE_SELFTEST=indextest-client), real game client, client class only. Creates a flat single-player
 * world, builds a scene of temperature sources and walls next to the player on the integrated server and keeps editing it
 * (single edits, bulk edits that travel as section updates, small fills, explosions, whole-chunk resends over the player's
 * connection, a trip far away and back so the client drops and reloads its chunks). Every 20 client ticks it asks the
 * CLIENT level, on the client thread, for the block heat/cold influence at a set of positions and compares the answers of
 * the index path (twice: first call and a warm call that may be a skip), Lite's own scan, and LSO's own scan (Lite's hook
 * bypassed) bit for bit. Positions are re-asked after the world changed, so a stale remembered answer cannot hide.
 * The result goes to {@code <gameDir>/lsolite-client.log} and the game then closes itself.
 */
final class IndexClientTest {
    private IndexClientTest() {}

    private static final int CHECK_EVERY = 20;
    private static final int RUN_TICKS = 20 * 120;
    private static final int HALF = 40;
    private static final int HEIGHT = 24;
    private static final long WALL_DEADLINE_NS = 14L * 60L * 1_000_000_000L;

    private static String mode;
    private static Path logFile;
    private static long startedNs;
    private static boolean armed;
    private static int tick;
    private static int worldTicks;
    private static int state;
    private static boolean worldRequested;
    private static int phaseTick;

    // scene, written by the server thread, read by the client thread
    private static volatile boolean sceneReady;
    private static volatile int cx;
    private static volatile int cy;
    private static volatile int cz;
    private static volatile int[] serverStates;
    private static volatile boolean snapshotRequested;

    private static BlockModifier modifier;
    private static List<BlockPos> standing = new ArrayList<>();
    private static final Random RND = new Random(20261216L);

    private static int checks;
    private static long probes;
    private static long mismatches;
    private static long nonZero;
    private static long warmHits;
    private static long warmCalls;
    private static long unknownCalls;
    private static long awayChecks;
    private static int churns;
    private static int resendsSent;
    private static int trips;
    private static int rejectsSeen;
    private static String firstBad = "";
    private static final StringBuilder LOG = new StringBuilder();
    private static boolean away;
    private static int awayUntil;
    private static boolean churnStopped;
    private static int quiesceUntil;
    private static int quiesceTries;
    private static int diffsLogged;
    private static int minDiff = Integer.MAX_VALUE;
    private static long servedCalls;

    static void arm(String testMode) {
        if (armed) {
            return;
        }
        armed = true;
        mode = testMode;
        startedNs = System.nanoTime();
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> {
            if (e.phase == TickEvent.Phase.END) {
                try {
                    step(Minecraft.getInstance());
                } catch (Throwable t) {
                    LsoLiteMod.LOGGER.error("[LSO Lite] client test crashed", t);
                    log("FAIL exception " + t);
                    finish(Minecraft.getInstance(), "FAIL exception " + t);
                }
            }
        });
        LsoLiteMod.LOGGER.warn("[LSO Lite] CLIENT SELF-TEST ARMED: {}", testMode);
    }

    private static void log(String line) {
        LsoLiteMod.LOGGER.warn("[LSO Lite] {}", line);
        if (logFile == null) {
            return;
        }
        try {
            Files.writeString(logFile, line + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // the log is a convenience; the result line is also in the game log
        }
    }

    private static boolean done;

    private static void finish(Minecraft mc, String result) {
        if (done) {
            return;
        }
        done = true;
        String line = "LSOLITE-RESULT " + mode + " " + result;
        log(line);
        LsoLiteMod.LOGGER.warn(line);
        ThermalIndex.setOverride(-1);
        mc.stop();
    }

    // ---------------------------------------------------------------- state machine

    private static void step(Minecraft mc) {
        if (done) {
            return;
        }
        if (logFile == null) {
            logFile = mc.gameDirectory.toPath().resolve("lsolite-client.log");
            try {
                Files.deleteIfExists(logFile);
            } catch (IOException ignored) {
                // fine
            }
            log("INFO client proof armed, mode=" + mode);
        }
        tick++;
        mc.options.pauseOnLostFocus = false;
        if (mc.screen instanceof PauseScreen) {
            mc.setScreen(null);
        }
        if (System.nanoTime() - startedNs > WALL_DEADLINE_NS) {
            finish(mc, "FAIL wall-clock deadline " + status());
            return;
        }
        MinecraftServer server = mc.getSingleplayerServer();
        if (mc.level == null || mc.player == null || server == null) {
            if (!worldRequested && (mc.screen instanceof TitleScreen && tick > 60 || tick > 20 * 60)) {
                worldRequested = true;
                log("INFO creating flat world from screen " + (mc.screen == null ? "none" : mc.screen.getClass().getSimpleName()));
                LevelSettings ls = new LevelSettings("lsoliteclient" + System.currentTimeMillis() % 100000, GameType.CREATIVE, false,
                        Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
                mc.createWorldOpenFlows().createFreshLevel(ls.levelName(), ls, new WorldOptions(20261216L, false, false),
                        access -> access.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.FLAT).value().createWorldDimensions());
            }
            if (tick > 20 * 60 * 6 && state == 0) {
                finish(mc, "FAIL no world after 6 minutes");
            }
            return;
        }
        worldTicks++;
        switch (state) {
            case 0 -> {
                if (worldTicks < 100) {
                    return;
                }
                mc.options.renderDistance().set(8);
                ThermalIndex.setOverride(1);
                LsoLiteConfig.indexVerifyEvery = 9;
                LsoLiteConfig.indexBuildBudget = 256;
                modifier = new BlockModifier();
                if (!ThermalIndex.active()) {
                    finish(mc, "FAIL thermal index is not active (mixinOk=" + LsoLiteState.indexMixinOk + ")");
                    return;
                }
                if (!BlockScanEngine.takesOver()) {
                    finish(mc, "FAIL scan hook is not active");
                    return;
                }
                log("INFO joined; reach=" + Config.Baked.tempInfluenceMaximumDist + " multipliers=" + Config.Baked.tempInfluenceUpDistMultiplier
                        + "/" + Config.Baked.tempInfluenceOutsideDistMultiplier + "/" + Config.Baked.tempInfluenceInWaterDistMultiplier
                        + " dim=" + mc.level.dimension().location());
                server.execute(() -> buildScene(server));
                state = 1;
            }
            case 1 -> {
                if (sceneReady && ThermalIndex.client().snapshot().ready) {
                    log("INFO scene ready at " + cx + "," + cy + "," + cz + " standingProbes=" + standing.size());
                    state = 2;
                    phaseTick = 0;
                }
            }
            case 2 -> run(mc, server);
            case 3 -> quiesce(mc, server);
            default -> {
            }
        }
    }

    // ---------------------------------------------------------------- scene (server thread)

    private static void buildScene(MinecraftServer server) {
        try {
            ServerLevel level = server.overworld();
            ServerPlayer player = server.getPlayerList().getPlayers().get(0);
            cx = player.blockPosition().getX();
            cy = player.blockPosition().getY();
            cz = player.blockPosition().getZ();
            List<BlockState> sources = IndexOracleTest.sourceStates();
            List<BlockState> walls = IndexOracleTest.wallStates();
            Random rnd = new Random(77);
            // loose blocks
            for (int i = 0; i < 700; i++) {
                int x = cx - HALF + rnd.nextInt(2 * HALF + 1);
                int z = cz - HALF + rnd.nextInt(2 * HALF + 1);
                int y = cy + rnd.nextInt(HEIGHT);
                BlockState s = rnd.nextInt(100) < 30 ? IndexOracleTest.pick(sources, rnd) : IndexOracleTest.pick(walls, rnd);
                level.setBlock(new BlockPos(x, y, z), s, 3);
            }
            // rooms of walls with a source inside
            for (int r = 0; r < 12; r++) {
                int x0 = cx - HALF + rnd.nextInt(2 * HALF - 8);
                int z0 = cz - HALF + rnd.nextInt(2 * HALF - 8);
                int y0 = cy + rnd.nextInt(HEIGHT - 6);
                BlockState wall = IndexOracleTest.pick(walls, rnd);
                for (int dx = 0; dx < 8; dx++) {
                    for (int dz = 0; dz < 8; dz++) {
                        for (int dy = 0; dy < 5; dy++) {
                            boolean shell = dx == 0 || dz == 0 || dx == 7 || dz == 7 || dy == 0 || dy == 4;
                            level.setBlock(new BlockPos(x0 + dx, y0 + dy, z0 + dz), shell ? wall : Blocks.AIR.defaultBlockState(), 2);
                        }
                    }
                }
                level.setBlock(new BlockPos(x0 + 3, y0 + 1, z0 + 3), IndexOracleTest.pick(sources, rnd), 3);
            }
            // standing probes: next to sources and in open air, kept for the whole run
            List<BlockPos> list = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                list.add(new BlockPos(cx - 30 + rnd.nextInt(61), cy + rnd.nextInt(HEIGHT), cz - 30 + rnd.nextInt(61)));
            }
            list.add(new BlockPos(cx + 70, cy + 4, cz - 55));
            standing = list;
            sceneReady = true;
        } catch (Throwable t) {
            LsoLiteMod.LOGGER.error("[LSO Lite] client test scene failed", t);
            log("FAIL scene " + t);
        }
    }

    // ---------------------------------------------------------------- churn (server thread)

    private static void churn(MinecraftServer server, int n) {
        try {
            ServerLevel level = server.overworld();
            List<BlockState> sources = IndexOracleTest.sourceStates();
            List<BlockState> walls = IndexOracleTest.wallStates();
            Random rnd = new Random(1000 + n);
            BlockState air = Blocks.AIR.defaultBlockState();
            for (int i = 0; i < 14; i++) {
                BlockState s = rnd.nextInt(4) == 0 ? air : rnd.nextInt(3) == 0 ? IndexOracleTest.pick(sources, rnd) : IndexOracleTest.pick(walls, rnd);
                level.setBlock(randomPos(rnd, 1.0), s, 3);
            }
            if (n % 3 == 0) {
                BlockPos base = randomPos(rnd, 1.0);
                int bx = base.getX() & ~15;
                int by = base.getY() & ~15;
                int bz = base.getZ() & ~15;
                for (int i = 0; i < 140; i++) {
                    BlockState s = rnd.nextInt(3) == 0 ? air : rnd.nextBoolean() ? IndexOracleTest.pick(sources, rnd) : IndexOracleTest.pick(walls, rnd);
                    level.setBlock(new BlockPos(bx + rnd.nextInt(16), by + rnd.nextInt(16), bz + rnd.nextInt(16)), s, 3);
                }
            }
            if (n % 5 == 0) {
                BlockPos at = randomPos(rnd, 1.0);
                BlockState s = rnd.nextBoolean() ? air : IndexOracleTest.pick(walls, rnd);
                for (int dx = 0; dx < 4; dx++) {
                    for (int dy = 0; dy < 4; dy++) {
                        for (int dz = 0; dz < 4; dz++) {
                            level.setBlock(at.offset(dx, dy, dz), s, 2);
                        }
                    }
                }
            }
            if (n % 7 == 0) {
                BlockPos at = randomPos(rnd, 0.8);
                level.explode(null, at.getX() + 0.5, at.getY() + 0.5, at.getZ() + 0.5, 3.0F, Level.ExplosionInteraction.TNT);
            }
            if (n % 4 == 2) {
                ServerPlayer player = server.getPlayerList().getPlayers().get(0);
                int chunkX = (cx - HALF + rnd.nextInt(2 * HALF + 1)) >> 4;
                int chunkZ = (cz - HALF + rnd.nextInt(2 * HALF + 1)) >> 4;
                LevelChunk chunk = level.getChunk(chunkX, chunkZ);
                player.connection.send(new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), (BitSet) null, (BitSet) null));
                resendsSent++;
            }
            churns++;
        } catch (Throwable t) {
            LsoLiteMod.LOGGER.error("[LSO Lite] client test churn failed", t);
            log("WARN churn failed " + t);
        }
    }

    private static BlockPos randomPos(Random rnd, double scale) {
        int h = (int) (HALF * scale);
        return new BlockPos(cx - h + rnd.nextInt(2 * h + 1), cy + rnd.nextInt(HEIGHT), cz - h + rnd.nextInt(2 * h + 1));
    }

    private static void snapshotServer(MinecraftServer server) {
        ServerLevel level = server.overworld();
        int side = 2 * HALF + 1;
        int[] out = new int[side * HEIGHT * side];
        int i = 0;
        for (int x = cx - HALF; x <= cx + HALF; x++) {
            for (int y = cy; y < cy + HEIGHT; y++) {
                for (int z = cz - HALF; z <= cz + HALF; z++) {
                    out[i++] = net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(level.getBlockState(new BlockPos(x, y, z)));
                }
            }
        }
        serverStates = out;
    }

    // ---------------------------------------------------------------- the run

    private static void run(Minecraft mc, MinecraftServer server) {
        phaseTick++;
        if (phaseTick > RUN_TICKS) {
            churnStopped = true;
            if (away) {
                server.execute(() -> returnPlayer(server));
                away = false;
            }
            quiesceUntil = phaseTick + 120;
            state = 3;
            snapshotRequested = false;
            serverStates = null;
            log("INFO churn stopped after " + churns + " rounds; waiting for the world to settle");
            return;
        }
        int slot = phaseTick % CHECK_EVERY;
        if (slot == 1) {
            int n = phaseTick / CHECK_EVERY;
            server.execute(() -> churn(server, n));
            // a trip far away and back, so the client drops its chunks and loads them again
            if (n % 30 == 15 && !away) {
                away = true;
                awayUntil = phaseTick + 100;
                trips++;
                server.execute(() -> {
                    ServerPlayer p = server.getPlayerList().getPlayers().get(0);
                    p.teleportTo(cx + 900.5, cy, cz + 0.5);
                });
            }
        }
        if (away && phaseTick >= awayUntil) {
            away = false;
            server.execute(() -> returnPlayer(server));
        }
        if (slot == 11 && !(mc.level == null)) {
            check(mc, (ClientLevel) mc.level, mc.player);
        }
    }

    private static void returnPlayer(MinecraftServer server) {
        ServerPlayer p = server.getPlayerList().getPlayers().get(0);
        p.teleportTo(cx + 0.5, cy, cz + 0.5);
    }

    private static void quiesce(Minecraft mc, MinecraftServer server) {
        phaseTick++;
        if (phaseTick < quiesceUntil) {
            return;
        }
        if (!snapshotRequested) {
            snapshotRequested = true;
            server.execute(() -> snapshotServer(server));
            return;
        }
        int[] expect = serverStates;
        if (expect == null) {
            return;
        }
        ClientLevel level = (ClientLevel) mc.level;
        int diff = 0;
        int unloaded = 0;
        int propertyOnly = 0;
        int i = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = cx - HALF; x <= cx + HALF; x++) {
            for (int y = cy; y < cy + HEIGHT; y++) {
                for (int z = cz - HALF; z <= cz + HALF; z++) {
                    pos.set(x, y, z);
                    int want = expect[i++];
                    if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) {
                        unloaded++;
                        continue;
                    }
                    BlockState have = level.getBlockState(pos);
                    if (net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(have) != want) {
                        BlockState wanted = net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.byId(want);
                        if (wanted != null && autonomous(have, wanted)) {
                            // fire age and leaf distance change on their own with flag 4: no packet by design
                            propertyOnly++;
                        } else {
                            diff++;
                            if (diffsLogged++ < 5) {
                                log("INFO world differs at " + pos + " client=" + have + " server=" + wanted);
                            }
                        }
                    }
                }
            }
        }
        // fire, fluids and the like keep changing on their own; a real packet problem would stay different on every look
        log("INFO settle look " + (quiesceTries + 1) + ": blockDiffs=" + diff + " propertyOnlyDiffs=" + propertyOnly);
        minDiff = Math.min(minDiff, diff);
        if (diff > 0 && ++quiesceTries < 6) {
            snapshotRequested = false;
            serverStates = null;
            quiesceUntil = phaseTick + 40;
            return;
        }
        // one last round of comparisons on the settled world
        check(mc, level, mc.player);
        check(mc, level, mc.player);
        finalVerdict(mc, minDiff, unloaded);
    }

    // ---------------------------------------------------------------- comparisons (client thread)

    private static float lso(BlockModifier m, Level level, Player player, BlockPos p) {
        BlockScanEngine.bypass = true;
        try {
            return m.getWorldInfluence(player, level, p);
        } finally {
            BlockScanEngine.bypass = false;
        }
    }

    private static void check(Minecraft mc, ClientLevel level, Player player) {
        checks++;
        if (away) {
            awayChecks++;
        }
        List<BlockPos> points = new ArrayList<>(standing);
        BlockPos feet = player.blockPosition();
        points.add(feet);
        for (int i = 0; i < 3; i++) {
            points.add(randomPos(RND, 1.0));
        }
        points.add(new BlockPos(cx, cy + 90, cz));
        int reach = modifier.tempInfluenceMaximumDist();
        for (int i = 0; i < points.size(); i++) {
            BlockPos p = points.get(i);
            // the thermometer / breath case has no player; alternate
            Player owner = (i % 2 == 0) ? player : null;
            Decision d = IndexQuery.decide(level, p, reach);
            if (d == Decision.REJECT || d == Decision.CANDIDATE) {
                servedCalls++;
            }
            if (d == Decision.REJECT && p.getY() >= cy + 90) {
                rejectsSeen++;
            } else if (d != Decision.REJECT && d != Decision.CANDIDATE) {
                unknownCalls++;
            }
            float want = lso(modifier, level, owner, p);
            float cold = modifier.getWorldInfluence(owner, level, p);
            long hits0 = IndexQuery.CLIENT_REUSE_HITS.sum();
            float warm = modifier.getWorldInfluence(owner, level, p);
            warmCalls++;
            if (IndexQuery.CLIENT_REUSE_HITS.sum() > hits0) {
                warmHits++;
            }
            float lite = BlockScanEngine.influence(level, p, reach);
            probes++;
            if (want != 0.0F) {
                nonZero++;
            }
            if (Float.compare(want, cold) != 0 || Float.compare(want, warm) != 0 || Float.compare(want, lite) != 0) {
                mismatches++;
                if (firstBad.isEmpty()) {
                    firstBad = " first=" + p + " lso=" + want + " cold=" + cold + " warm=" + warm + " lite=" + lite + " decision=" + d
                            + " check=" + checks + " away=" + away;
                }
                log("MISMATCH at " + p + " lso=" + want + " cold=" + cold + " warm=" + warm + " lite=" + lite + " decision=" + d);
            }
        }
        if (checks % 10 == 0) {
            log("INFO " + status());
        }
    }

    private static String status() {
        return "checks=" + checks + " probes=" + probes + " mismatches=" + mismatches + " nonZero=" + nonZero + " warmHits=" + warmHits + "/" + warmCalls
                + " unknown=" + unknownCalls + " served=" + servedCalls + " churns=" + churns + " resends=" + resendsSent + " trips=" + trips;
    }

    /**
     * The only differences tolerated between the client's and the server's settled state: the same block whose random
     * ticks moved a growth or decay counter without a packet (the {@code age} of fire, cactus, cane and crops, the
     * {@code distance} of leaves). Any other property difference (a lit campfire or furnace, waterlogging, an obstruction
     * property) is a missed server-to-client update.
     */
    static boolean autonomous(BlockState have, BlockState wanted) {
        if (have.getBlock() != wanted.getBlock()) {
            return false;
        }
        for (net.minecraft.world.level.block.state.properties.Property<?> property : have.getProperties()) {
            String name = property.getName();
            if (!name.equals("age") && !name.equals("distance") && !have.getValue(property).equals(wanted.getValue(property))) {
                return false;
            }
        }
        return true;
    }

    /** Negative control: states that differ only in a thermal property must never be tolerated. */
    private static boolean negativeControlHolds() {
        var campfire = net.minecraft.world.level.block.Blocks.CAMPFIRE.defaultBlockState();
        var lit = net.minecraft.world.level.block.state.properties.BlockStateProperties.LIT;
        var water = net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED;
        var slab = net.minecraft.world.level.block.Blocks.OAK_SLAB.defaultBlockState();
        var furnace = net.minecraft.world.level.block.Blocks.FURNACE.defaultBlockState();
        var fire = net.minecraft.world.level.block.Blocks.FIRE.defaultBlockState();
        return !autonomous(campfire.setValue(lit, true), campfire.setValue(lit, false))
                && !autonomous(furnace.setValue(lit, true), furnace.setValue(lit, false))
                && !autonomous(slab.setValue(water, true), slab.setValue(water, false))
                && autonomous(fire, fire.setValue(net.minecraft.world.level.block.FireBlock.AGE, 5))
                && autonomous(net.minecraft.world.level.block.Blocks.CACTUS.defaultBlockState(),
                        net.minecraft.world.level.block.Blocks.CACTUS.defaultBlockState().setValue(net.minecraft.world.level.block.CactusBlock.AGE, 9))
                && !autonomous(campfire, net.minecraft.world.level.block.Blocks.SOUL_CAMPFIRE.defaultBlockState());
    }

    private static void finalVerdict(Minecraft mc, int diff, int unloaded) {
        IndexSide client = ThermalIndex.client();
        boolean ok = mismatches == 0 && IndexQuery.MISMATCHES.sum() == 0 && IndexQuery.REUSE_MISMATCHES.sum() == 0 && IndexQuery.LATCHES.sum() == 0;
        StringBuilder why = new StringBuilder();
        if (!ok) {
            why.append(" !mismatch");
        }
        if (probes < 300) {
            ok = false;
            why.append(" !probes");
        }
        if (!negativeControlHolds()) {
            ok = false;
            why.append(" !negativeControl");
        }
        if (nonZero == 0) {
            ok = false;
            why.append(" !nonZero");
        }
        if (IndexQuery.CLIENT_SERVED.sum() == 0) {
            ok = false;
            why.append(" !clientServed");
        }
        if (client.builds.sum() == 0) {
            ok = false;
            why.append(" !clientBuilds");
        }
        if (client.writesMaintained.sum() == 0) {
            ok = false;
            why.append(" !clientWrites");
        }
        if (client.resets.sum() == 0) {
            ok = false;
            why.append(" !clientResets(no chunk resend reached a built section)");
        }
        if (warmHits == 0 || IndexQuery.CLIENT_REUSE_HITS.sum() == 0) {
            ok = false;
            why.append(" !clientSkips");
        }
        if (rejectsSeen == 0) {
            ok = false;
            why.append(" !clientPreReject");
        }
        if (diff != 0) {
            ok = false;
            why.append(" !clientWorldDiffersFromServer");
        }
        if (unloaded > 0) {
            ok = false;
            why.append(" !sceneChunksNotLoaded");
        }
        if (servedCalls * 10 < probes * 4) {
            ok = false;
            why.append(" !servedShare");
        }
        if (churns < 100 || resendsSent < 10 || trips < 2) {
            ok = false;
            why.append(" !churnCoverage");
        }
        if (!ReuseCache.hasLevel(mc.level)) {
            ok = false;
            why.append(" !noReuseEntries");
        }
        finish(mc, (ok ? "PASS" : "FAIL") + " INDEXTEST-CLIENT " + status() + " awayChecks=" + awayChecks + " rejectsSeen=" + rejectsSeen
                + " worldDiff=" + diff + " unloadedCells=" + unloaded + why + firstBad + " | " + String.join(" | ", ThermalIndex.stats()));
    }
}
