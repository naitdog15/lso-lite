package com.temog.legendarysurvivallite;

import java.lang.reflect.Method;
import java.util.UUID;

import com.mojang.authlib.GameProfile;
import com.temog.legendarysurvivallite.config.LsoLiteConfig;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.living.LivingDamageEvent;
import net.minecraftforge.event.server.ServerStartedEvent;

import sfiomn.legendarysurvivaloverhaul.api.bodydamage.BodyPartEnum;
import sfiomn.legendarysurvivaloverhaul.common.capabilities.bodydamage.BodyDamageCapability;
import sfiomn.legendarysurvivaloverhaul.common.events.CommonForgeEvents;
import sfiomn.legendarysurvivaloverhaul.util.CapabilityUtil;

/**
 * Dev self-test, inert unless the environment variable LSO_LITE_SELFTEST names a test. Runs once the dedicated
 * server has started, prints one "LSOLITE-RESULT" line and stops the server. Never active in a normal install.
 * Tests: pt-rate, pt-big, pt-datapack, tick-regen, tick-malus, tick-count, idle-wake, cost-lite, cost-base, badtarget, underground, underground-base, stagger, stagger-base, scan.
 */
final class LsoLiteSelfTest {
    private LsoLiteSelfTest() {}

    static void register() {
        String mode = System.getenv("LSO_LITE_SELFTEST");
        if (mode == null || mode.isBlank()) {
            return;
        }
        LsoLiteMod.LOGGER.warn("[LSO Lite] SELF-TEST ACTIVE: {}", mode);
        if (mode.trim().equals("indextest-client")) {
            // runs in a real game client against its own integrated server; a dedicated server has nothing to do
            if (net.minecraftforge.fml.loading.FMLEnvironment.dist.isClient()) {
                IndexClientTest.arm(mode.trim());
            }
            return;
        }
        MinecraftForge.EVENT_BUS.addListener((ServerStartedEvent e) -> run(e.getServer(), mode.trim()));
    }

    private static void run(MinecraftServer server, String mode) {
        // The shield step of the health overhaul would swallow small test hits; it is not what is under test.
        sfiomn.legendarysurvivaloverhaul.config.Config.Baked.healthOverhaulEnabled = false;
        String result;
        if (mode.equals("indextest-index")) {
            // runs across real server ticks and prints its own result line
            IndexMaintainTest.start(server);
            return;
        }
        try {
            result = switch (mode) {
                case "pt-rate" -> ptRate(server);
                case "pt-big" -> ptBig(server);
                case "tick-regen" -> tickRegen(server);
                case "tick-malus" -> tickMalus(server);
                case "pt-datapack" -> ptDatapack(server);
                case "tick-count" -> tickCount(server);
                case "idle-wake" -> idleWake(server);
                case "cost-lite", "cost-base" -> cost(server, mode);
                case "badtarget" -> badTarget(server);
                case "underground", "underground-base" -> underground(server, mode);
                case "stagger", "stagger-base" -> stagger(server, mode);
                case "scan" -> scan(server);
                case "scan-div" -> scanDiv();
                case "indextest-m0", "indextest-m19", "indextest-m39", "indextest-cap" -> IndexOracleTest.run(server, mode);
                case "indextest-prereject" -> IndexPreRejectTest.run(server);
                case "indextest-reuse" -> IndexReuseTest.run(server);
                default -> "FAIL unknown mode";
            };
        } catch (Throwable t) {
            LsoLiteMod.LOGGER.error("[LSO Lite] self-test crashed", t);
            result = "FAIL exception " + t;
        }
        LsoLiteMod.LOGGER.warn("LSOLITE-RESULT {} {}", mode, result);
        server.halt(false);
    }

    private static ServerPlayer fake(MinecraftServer server, String name) {
        ServerLevel level = server.overworld();
        ServerPlayer player = FakePlayerFactory.get(level, new GameProfile(UUID.nameUUIDFromBytes(name.getBytes()), name));
        // Let the capability initialise its limb maximums (dynamic mode sets them on the first one-second block).
        int saved = LsoLiteConfig.limbTickInterval;
        LsoLiteConfig.limbTickInterval = 1;
        tickPlayer(player, CapabilityUtil.getBodyDamageCapability(player), 30);
        LsoLiteConfig.limbTickInterval = saved;
        return player;
    }

    private static boolean hasMethod(Class<?> type, String name) {
        for (Method m : type.getDeclaredMethods()) {
            if (m.getName().contains(name)) {
                return true;
            }
        }
        return false;
    }

    private static float totalDamage(BodyDamageCapability cap) {
        float sum = 0;
        for (BodyPartEnum part : BodyPartEnum.values()) {
            sum += cap.getBodyPartDamage(part);
        }
        return sum;
    }

    private static void clearLimbs(BodyDamageCapability cap) {
        for (BodyPartEnum part : BodyPartEnum.values()) {
            cap.setBodyPartDamage(part, 0.0F);
        }
    }

    /** Number of hits (of 'hits') that wounded a limb. */
    private static int woundedHits(ServerPlayer player, float amount, int hits) {
        BodyDamageCapability cap = CapabilityUtil.getBodyDamageCapability(player);
        DamageSource source = player.damageSources().generic();
        int wounded = 0;
        for (int i = 0; i < hits; i++) {
            clearLimbs(cap);
            MinecraftForge.EVENT_BUS.post(new LivingDamageEvent(player, source, amount));
            if (totalDamage(cap) > 0.0F) {
                wounded++;
            }
        }
        return wounded;
    }

    private static String ptRate(MinecraftServer server) {
        if (!hasMethod(CommonForgeEvents.class, "lsoLite$roll")) {
            return "FAIL mixin not applied (CommonForgeEvents.lsoLite$roll missing)";
        }
        ServerPlayer player = fake(server, "ptrate");
        LsoLiteConfig.passThroughMaxHitFraction = 0.5;
        LsoLiteConfig.passThroughChance = 0.0;
        int baseline = woundedHits(player, 1.0F, 200);
        if (baseline != 200) {
            return "FAIL baseline (chance 0) wounded " + baseline + "/200; limbMax="
                    + CapabilityUtil.getBodyDamageCapability(player).getBodyPartMaxHealth(BodyPartEnum.CHEST) + " healthOverhaul="
                    + sfiomn.legendarysurvivaloverhaul.config.Config.Baked.healthOverhaulEnabled
                    + " multiplier=" + sfiomn.legendarysurvivaloverhaul.config.Config.Baked.bodyDamageMultiplier
                    + " localizedBodyDamageEnabled="
                    + sfiomn.legendarysurvivaloverhaul.config.Config.Baked.localizedBodyDamageEnabled
                    + " creative=" + player.isCreative() + " spectator=" + player.isSpectator();
        }
        LsoLiteConfig.passThroughChance = 0.35;
        int hits = 4000;
        int wounded = woundedHits(player, 1.0F, hits);
        double passed = 1.0 - wounded / (double) hits;
        boolean ok = passed > 0.31 && passed < 0.39;
        return (ok ? "PASS" : "FAIL") + " passthrough=" + String.format("%.4f", passed) + " wounded=" + wounded + "/" + hits
                + " maxHealth=" + player.getMaxHealth();
    }

    private static String ptBig(MinecraftServer server) {
        if (!hasMethod(CommonForgeEvents.class, "lsoLite$roll")) {
            return "FAIL mixin not applied (CommonForgeEvents.lsoLite$roll missing)";
        }
        ServerPlayer player = fake(server, "ptbig");
        LsoLiteConfig.passThroughChance = 1.0;
        LsoLiteConfig.passThroughMaxHitFraction = 0.5;
        float max = player.getMaxHealth();
        int small = woundedHits(player, max * 0.5F - 0.5F, 500);
        int big = woundedHits(player, max * 0.5F, 500);
        int huge = woundedHits(player, max, 500);
        boolean ok = small == 0 && big == 500 && huge == 500;
        return (ok ? "PASS" : "FAIL") + " chance=1.0 maxHealth=" + max + " belowFraction=" + small + "/500 atFraction=" + big
                + "/500 atMaxHealth=" + huge + "/500";
    }

    private static void tickPlayer(ServerPlayer player, BodyDamageCapability cap, int ticks) {
        for (int i = 0; i < ticks; i++) {
            player.tickCount++;
            cap.tickUpdate(player, player.level(), TickEvent.Phase.START);
            cap.tickUpdate(player, player.level(), TickEvent.Phase.END);
        }
    }

    /** How often a half-damaged limb heals over 2020 ticks, re-wounding it after every heal. Pure timer regen. */
    private static int healEvents(ServerPlayer player, BodyPartEnum part, int interval) {
        LsoLiteConfig.limbTickInterval = interval;
        BodyDamageCapability cap = CapabilityUtil.getBodyDamageCapability(player);
        clearLimbs(cap);
        float start = cap.getBodyPartMaxHealth(part) * 0.5F;
        cap.setBodyPartDamage(part, start);
        int events = 0;
        for (int tick = 1; tick <= 2020; tick++) {
            tickPlayer(player, cap, 1);
            if (cap.getBodyPartDamage(part) < start) {
                events++;
                cap.setBodyPartDamage(part, start);
            }
        }
        return events;
    }

    private static String tickRegen(MinecraftServer server) {
        if (!hasMethod(BodyDamageCapability.class, "lsoLite$gate")) {
            return "FAIL mixin not applied (BodyDamageCapability.lsoLite$gate missing)";
        }
        ServerPlayer a = fake(server, "regena");
        ServerPlayer b = fake(server, "regenb");
        int upstream = healEvents(a, BodyPartEnum.LEFT_ARM, 1);
        int gated = healEvents(b, BodyPartEnum.LEFT_ARM, 10);
        // The regen timers fire on a fixed period; the gated run must keep it (+-1 event over 2020 ticks).
        boolean ok = upstream >= 10 && Math.abs(upstream - gated) <= 1;
        return (ok ? "PASS" : "FAIL") + " healEventsUpstream=" + upstream + " healEventsInterval10=" + gated
                + " proportionalRate=" + sfiomn.legendarysurvivaloverhaul.config.Config.Baked.proportionalLimbRegenTickRate;
    }

    private static int maxMalusAmplifier(ServerPlayer player, int interval, int cap) {
        LsoLiteConfig.limbTickInterval = interval;
        LsoLiteConfig.malusMaxAmplifier = cap;
        BodyDamageCapability dmg = CapabilityUtil.getBodyDamageCapability(player);
        clearLimbs(dmg);
        for (BodyPartEnum part : BodyPartEnum.values()) {
            dmg.setBodyPartDamage(part, dmg.getBodyPartMaxHealth(part));
        }
        tickPlayer(player, dmg, 200);
        int max = -1;
        for (MobEffectInstance effect : player.getActiveEffects()) {
            if (effect.getDuration() == -1) {
                max = Math.max(max, effect.getAmplifier());
            }
        }
        return max;
    }

    private static String tickMalus(MinecraftServer server) {
        if (!hasMethod(BodyDamageCapability.class, "lsoLite$addMalus")) {
            return "FAIL mixin not applied (BodyDamageCapability.lsoLite$addMalus missing)";
        }
        int upstream = maxMalusAmplifier(fake(server, "malusa"), 1, 255);
        int capped = maxMalusAmplifier(fake(server, "malusb"), 10, 0);
        boolean ok = upstream >= 1 && capped == 0;
        return (ok ? "PASS" : "FAIL") + " maxAmplifierUpstream=" + upstream + " maxAmplifierCap0Interval10=" + capped;
    }

    private static String ptDatapack(MinecraftServer server) {
        if (!hasMethod(CommonForgeEvents.class, "lsoLite$roll")) {
            return "FAIL mixin not applied (CommonForgeEvents.lsoLite$roll missing)";
        }
        ServerPlayer player = fake(server, "ptdata");
        LsoLiteConfig.passThroughChance = 1.0;
        LsoLiteConfig.passThroughMaxHitFraction = 0.5;
        BodyDamageCapability cap = CapabilityUtil.getBodyDamageCapability(player);
        String id = player.damageSources().cactus().getMsgId();
        boolean listed = sfiomn.legendarysurvivaloverhaul.api.data.manager.BodyDamageDataManager.getBodyParts(id) != null;
        int plain = 0;
        int data = 0;
        for (int i = 0; i < 500; i++) {
            clearLimbs(cap);
            MinecraftForge.EVENT_BUS.post(new LivingDamageEvent(player, player.damageSources().generic(), 1.0F));
            if (totalDamage(cap) > 0.0F) {
                plain++;
            }
            clearLimbs(cap);
            MinecraftForge.EVENT_BUS.post(new LivingDamageEvent(player, player.damageSources().cactus(), 1.0F));
            if (totalDamage(cap) > 0.0F) {
                data++;
            }
        }
        boolean ok = listed && plain == 0 && data == 500;
        return (ok ? "PASS" : "FAIL") + " chance=1.0 datapackListed(" + id + ")=" + listed + " genericWounded=" + plain
                + "/500 datapackSourceWounded=" + data + "/500";
    }

    private static int runsFor(ServerPlayer player, int interval, int ticks) {
        LsoLiteConfig.limbTickInterval = interval;
        BodyDamageCapability cap = CapabilityUtil.getBodyDamageCapability(player);
        clearLimbs(cap);
        cap.setBodyPartDamage(BodyPartEnum.LEFT_ARM, cap.getBodyPartMaxHealth(BodyPartEnum.LEFT_ARM) * 0.5F);
        int before = LsoLiteState.fullRuns;
        LsoLiteState.idleSkips = 0;
        LsoLiteState.intervalSkips = 0;
        // Keep the limb wounded (it heals within ~100 ticks, which would let the player go idle).
        float wound = cap.getBodyPartMaxHealth(BodyPartEnum.LEFT_ARM) * 0.5F;
        for (int t = 0; t < ticks; t++) {
            if (cap.getBodyPartDamage(BodyPartEnum.LEFT_ARM) < wound * 0.5F) {
                cap.setBodyPartDamage(BodyPartEnum.LEFT_ARM, wound);
            }
            tickPlayer(player, cap, 1);
        }
        return LsoLiteState.fullRuns - before;
    }

    private static String tickCount(MinecraftServer server) {
        if (!hasMethod(BodyDamageCapability.class, "lsoLite$gate")) {
            return "FAIL mixin not applied (BodyDamageCapability.lsoLite$gate missing)";
        }
        int r1 = runsFor(fake(server, "count1"), 1, 1000);
        int r10 = runsFor(fake(server, "count10"), 10, 1000);
        int r5 = runsFor(fake(server, "count5"), 5, 1000);
        int r20 = runsFor(fake(server, "count20"), 20, 1000);
        boolean ok = r1 == 1000 && r10 == 100 && r5 == 200 && r20 == 50;
        return (ok ? "PASS" : "FAIL") + " injuredPlayer1000ticks fullRunsInterval1=" + r1 + " interval5=" + r5 + " interval10=" + r10
                + " interval20=" + r20;
    }

    private static String idleWake(MinecraftServer server) {
        if (!hasMethod(BodyDamageCapability.class, "lsoLite$gate")) {
            return "FAIL mixin not applied (BodyDamageCapability.lsoLite$gate missing)";
        }
        ServerPlayer p = fake(server, "idle");
        BodyDamageCapability cap = CapabilityUtil.getBodyDamageCapability(p);
        LsoLiteConfig.limbTickInterval = 10;
        LsoLiteState.fullRuns = 0;
        LsoLiteState.idleSkips = 0;
        tickPlayer(p, cap, 400);
        int idleRuns = LsoLiteState.fullRuns;
        int idleSkips = LsoLiteState.idleSkips;

        // Wake on a wounded limb.
        int before = LsoLiteState.fullRuns;
        cap.setBodyPartDamage(BodyPartEnum.LEFT_LEG, cap.getBodyPartMaxHealth(BodyPartEnum.LEFT_LEG) * 0.5F);
        int woundWake = -1;
        for (int t = 1; t <= 12 && woundWake < 0; t++) {
            tickPlayer(p, cap, 1);
            if (LsoLiteState.fullRuns > before) {
                woundWake = t;
            }
        }
        // Back to idle after the limb is restored.
        clearLimbs(cap);
        tickPlayer(p, cap, 100);
        int settled = LsoLiteState.fullRuns;
        tickPlayer(p, cap, 100);
        int idleAgain = LsoLiteState.fullRuns - settled;

        // Wake on lost health.
        before = LsoLiteState.fullRuns;
        p.setHealth(p.getMaxHealth() - 4.0F);
        int healthWake = -1;
        for (int t = 1; t <= 12 && healthWake < 0; t++) {
            tickPlayer(p, cap, 1);
            if (LsoLiteState.fullRuns > before) {
                healthWake = t;
            }
        }
        p.setHealth(p.getMaxHealth());
        tickPlayer(p, cap, 100);

        // Wake on a max-health change while idle, and the limbs follow it (dynamic mode).
        float limbBefore = cap.getBodyPartMaxHealth(BodyPartEnum.CHEST);
        settled = LsoLiteState.fullRuns;
        p.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH).setBaseValue(40.0);
        p.setHealth(40.0F);
        tickPlayer(p, cap, 60);
        int maxWakeRuns = LsoLiteState.fullRuns - settled;
        float limbAfter = cap.getBodyPartMaxHealth(BodyPartEnum.CHEST);

        // Same change with the add-on interval at 1 (upstream path) for comparison of the limb result.
        ServerPlayer q = fake(server, "idleq");
        BodyDamageCapability qcap = CapabilityUtil.getBodyDamageCapability(q);
        LsoLiteConfig.limbTickInterval = 1;
        tickPlayer(q, qcap, 60);
        q.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH).setBaseValue(40.0);
        q.setHealth(40.0F);
        tickPlayer(q, qcap, 60);
        float upstreamLimbAfter = qcap.getBodyPartMaxHealth(BodyPartEnum.CHEST);
        LsoLiteConfig.limbTickInterval = 10;

        boolean ok = idleRuns <= 1 && idleSkips >= 35 && woundWake > 0 && healthWake > 0 && idleAgain <= 1 && maxWakeRuns >= 1
                && limbAfter == upstreamLimbAfter;
        return (ok ? "PASS" : "FAIL") + " idle400ticks fullRuns=" + idleRuns + " idleSkips=" + idleSkips + " woundWakeTicks=" + woundWake
                + " idleAgainRuns=" + idleAgain + " healthWakeTicks=" + healthWake + " maxHealthChangeRuns=" + maxWakeRuns
                + " limbMaxBefore=" + limbBefore + " limbMaxAfter=" + limbAfter + " upstreamLimbMaxAfter=" + upstreamLimbAfter;
    }

    private static String cost(MinecraftServer server, String mode) {
        boolean lite = mode.equals("cost-lite");
        if (lite && !hasMethod(BodyDamageCapability.class, "lsoLite$gate")) {
            return "FAIL mixin not applied (BodyDamageCapability.lsoLite$gate missing)";
        }
        if (!lite && hasMethod(BodyDamageCapability.class, "lsoLite$gate")) {
            return "FAIL mixins applied but cost-base needs none";
        }
        int count = 20;
        ServerPlayer[] players = new ServerPlayer[count];
        BodyDamageCapability[] caps = new BodyDamageCapability[count];
        for (int i = 0; i < count; i++) {
            players[i] = fake(server, "cost" + i);
            caps[i] = CapabilityUtil.getBodyDamageCapability(players[i]);
        }
        // Same JVM, rotated order per cycle. Warm up until the wounded series settles (at least 20 cycles,
        // 3 in a row within 10%, at most 60), then time 8 cycles and report median + spread of those.
        // In cost-lite the gate-off variant (interval 1) runs alongside, so lite vs no-throttle is a fair same-JVM pair.
        int configs = lite ? 5 : 3; // 0 idle, 1 wounded, 2 bare, 3 idle gate-off, 4 wounded gate-off
        int measured = 8;
        long[][] series = new long[configs][measured];
        int warm = 0;
        long prev = -1;
        int settled = 0;
        while (warm < 60 && !(warm >= 20 && settled >= 3)) {
            long w = costCycle(players, caps, configs, warm, null, 0);
            settled = prev > 0 && Math.abs(w - prev) <= prev / 10 ? settled + 1 : 0;
            prev = w;
            warm++;
        }
        for (int m = 0; m < measured; m++) {
            costCycle(players, caps, configs, warm + m, series, m);
        }
        LsoLiteConfig.limbTickInterval = 10;
        StringBuilder out = new StringBuilder("PASS players=" + count + " ticksPerRound=2000 warmCycles=" + warm + " measured=" + measured);
        String[] names = {"idle", "wounded", "bare", "idleGateOff", "woundedGateOff"};
        for (int c = 0; c < configs; c++) {
            long[] r = series[c].clone();
            java.util.Arrays.sort(r);
            double med = (r[measured / 2 - 1] + r[measured / 2]) / 2.0e6;
            out.append(' ').append(names[c]).append("Ms=").append(String.format("%.2f", med))
                    .append(" (").append(String.format("%.2f", r[0] / 1.0e6)).append('-')
                    .append(String.format("%.2f", r[measured - 1] / 1.0e6)).append(')');
        }
        return out.toString();
    }

    /** Runs every config once, starting at a rotated offset. Returns the wounded (gate-on) round time. */
    private static long costCycle(ServerPlayer[] players, BodyDamageCapability[] caps, int configs, int cycle, long[][] series, int slot) {
        long wounded = 0;
        for (int k = 0; k < configs; k++) {
            int c = (cycle + k) % configs;
            LsoLiteConfig.limbTickInterval = c >= 3 ? 1 : 10;
            long t = timeRound(players, caps, c == 1 || c == 2 || c == 4, c != 2);
            if (c == 1) {
                wounded = t;
            }
            if (series != null) {
                series[c][slot] = t;
            }
        }
        return wounded;
    }

    private static long timeRound(ServerPlayer[] players, BodyDamageCapability[] caps, boolean wounded, boolean call) {
        for (int i = 0; i < caps.length; i++) {
            clearLimbs(caps[i]);
            players[i].setHealth(players[i].getMaxHealth());
        }
        long start = System.nanoTime();
        for (int tick = 0; tick < 2000; tick++) {
            for (int i = 0; i < caps.length; i++) {
                float wound = caps[i].getBodyPartMaxHealth(BodyPartEnum.LEFT_ARM) * 0.5F;
                if (wounded && caps[i].getBodyPartDamage(BodyPartEnum.LEFT_ARM) < wound * 0.5F) {
                    caps[i].setBodyPartDamage(BodyPartEnum.LEFT_ARM, wound);
                }
                players[i].tickCount++;
                if (call) {
                    caps[i].tickUpdate(players[i], players[i].level(), TickEvent.Phase.START);
                    caps[i].tickUpdate(players[i], players[i].level(), TickEvent.Phase.END);
                }
            }
        }
        return System.nanoTime() - start;
    }

    /** Reference answer for the underground depth factor, written from the definition with plain level queries. */
    private static float undergroundReference(net.minecraft.world.level.Level level, net.minecraft.core.BlockPos pos) {
        int[][] offsets = {{0, 0}, {10, 0}, {-10, 0}, {0, 10}, {0, -10}, {7, 7}, {7, -7}, {-7, 7}, {-7, -7}};
        int start = sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectStartDistanceToWS;
        int end = sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectEndDistanceToWS;
        float sum = 0.0F;
        for (int[] o : offsets) {
            net.minecraft.core.BlockPos p = pos.offset(o[0], 0, o[1]);
            int depth = level.getHeightmapPos(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG, p).getY() - p.getY();
            if (depth < start) {
                continue;
            }
            sum += depth >= end ? 1.0F : (depth - start) / (float) (end - start);
        }
        return sum / 9.0F;
    }

    private static String underground(MinecraftServer server, String mode) {
        boolean lite = mode.equals("underground");
        ServerLevel overworld = server.overworld();
        ServerLevel nether = server.getLevel(net.minecraft.world.level.Level.NETHER);
        if (nether == null) {
            return "FAIL no nether level";
        }
        int mismatches = 0;
        int checked = 0;
        int distinct = 0;
        float firstBad = 0;
        // Several start/end settings, so the fraction branch, the zero branch and the one branch all get used.
        int[][] settings = {{1, 4}, {0, 3}, {3, 40}};
        int savedStart = sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectStartDistanceToWS;
        int savedEnd = sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectEndDistanceToWS;
        try {
            for (int[] set : settings) {
                sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectStartDistanceToWS = set[0];
                sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectEndDistanceToWS = set[1];
                for (int x = -48; x <= 48; x += 16) {
                    for (int z = -48; z <= 48; z += 16) {
                        for (int y = -64; y <= -50; y += 3) {
                            net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(x, y, z);
                            float expected = undergroundReference(overworld, pos);
                            float got = sfiomn.legendarysurvivaloverhaul.util.WorldUtil.getUndergroundEffectAtPos(overworld, pos);
                            float again = sfiomn.legendarysurvivaloverhaul.util.WorldUtil.getUndergroundEffectAtPos(overworld, pos);
                            checked += 2;
                            if (expected != got || expected != again) {
                                mismatches++;
                                firstBad = got;
                            }
                            if (expected > 0.0F && expected < 1.0F) {
                                distinct++;
                            }
                        }
                    }
                }
            }
            // Same coordinates in two dimensions, alternating. LSO's own memo is keyed by position alone and mixes them up.
            sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectStartDistanceToWS = 1;
            sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectEndDistanceToWS = 4;
            net.minecraft.core.BlockPos shared = new net.minecraft.core.BlockPos(5, 64, 5);
            float owRef = 0;
            float neRef = 0;
            for (int sy : new int[] {-64, -40, 0, 30, 64, 100, 120}) {
                shared = new net.minecraft.core.BlockPos(5, sy, 5);
                owRef = undergroundReference(overworld, shared);
                neRef = undergroundReference(nether, shared);
                if (owRef != neRef) {
                    break;
                }
            }
            int crossBad = 0;
            for (int i = 0; i < 6; i++) {
                net.minecraft.world.level.Level lv = (i % 2 == 0) ? overworld : nether;
                float want = (i % 2 == 0) ? owRef : neRef;
                if (sfiomn.legendarysurvivaloverhaul.util.WorldUtil.getUndergroundEffectAtPos(lv, shared) != want) {
                    crossBad++;
                }
            }
            boolean dimsDiffer = owRef != neRef;
            // The add-on's replacement counts every sample it computes; LSO's own method never does.
            boolean applied = LsoLiteState.undergroundMisses > 0;
            if (lite && !applied) {
                return "FAIL mixin not applied (replacement never ran)";
            }
            if (!lite && applied) {
                return "FAIL replacement ran but underground-base needs none";
            }
            boolean ok = mismatches == 0 && distinct > 5 && dimsDiffer && (lite ? crossBad == 0 : true);
            return (ok ? "PASS" : "FAIL") + " checked=" + checked + " mismatches=" + mismatches + " fractionSamples=" + distinct
                    + " overworldRef=" + owRef + " netherRef=" + neRef + " dimensionAlternationWrong=" + crossBad
                    + (lite ? "" : " (upstream, the alternation count is informational)") + (mismatches > 0 ? " firstBad=" + firstBad : "");
        } finally {
            sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectStartDistanceToWS = savedStart;
            sfiomn.legendarysurvivaloverhaul.config.Config.Baked.undergroundEffectEndDistanceToWS = savedEnd;
        }
    }

    /** Per-player phase of the temperature timer, and the saved timer key. */
    private static String stagger(MinecraftServer server, String mode) {
        boolean lite = mode.equals("stagger");
        int interval = Math.max(1, sfiomn.legendarysurvivaloverhaul.config.Config.Baked.tempTickTime);
        java.util.Set<Integer> phases = new java.util.TreeSet<>();
        int wrong = 0;
        for (int i = 0; i < 16; i++) {
            ServerPlayer player = FakePlayerFactory.get(server.overworld(), new GameProfile(UUID.nameUUIDFromBytes(("stg" + i).getBytes()), "stg" + i));
            sfiomn.legendarysurvivaloverhaul.common.capabilities.temperature.TemperatureCapability cap = CapabilityUtil.getTempCapability(player);
            cap.setTemperatureTickTimer(0);
            player.tickCount++;
            cap.tickUpdate(player, player.level(), TickEvent.Phase.START);
            int timer = cap.getTemperatureTickTimer();
            int expected = Math.floorMod(player.getUUID().hashCode(), interval);
            phases.add(timer);
            if (lite && timer != expected && timer != expected + 1) {
                wrong++;
            }
        }
        // Saved key: the camel-case key is written, the lowercase one is not, and a loaded timer is not re-seeded.
        net.minecraft.nbt.CompoundTag saved = CapabilityUtil.getTempCapability(FakePlayerFactory.get(server.overworld(),
                new GameProfile(UUID.nameUUIDFromBytes("stg0".getBytes()), "stg0"))).writeNBT();
        boolean camel = saved.contains("tickTimer");
        boolean lower = saved.contains("ticktimer");
        ServerPlayer fresh = FakePlayerFactory.get(server.overworld(), new GameProfile(UUID.nameUUIDFromBytes("stg-load".getBytes()), "stg-load"));
        sfiomn.legendarysurvivaloverhaul.common.capabilities.temperature.TemperatureCapability loaded = CapabilityUtil.getTempCapability(fresh);
        loaded.init();
        net.minecraft.nbt.CompoundTag in = new net.minecraft.nbt.CompoundTag();
        in.putInt("tickTimer", interval > 7 ? 7 : 0);
        loaded.readNBT(in);
        int before = loaded.getTemperatureTickTimer();
        fresh.tickCount++;
        loaded.tickUpdate(fresh, fresh.level(), TickEvent.Phase.START);
        int after = loaded.getTemperatureTickTimer();
        boolean kept = after - before == 0 || after - before == 1;
        boolean ok = lite ? (phases.size() >= 4 && wrong == 0 && camel && !lower && kept) : phases.size() <= 2;
        return (ok ? "PASS" : "FAIL") + " interval=" + interval + " distinctPhases=" + phases.size() + " offsetMismatch=" + wrong
                + " camelKey=" + camel + " lowerKey=" + lower + " loadedTimerKept=" + kept + (lite ? "" : " (upstream baseline)");
    }

    private static String badTarget(MinecraftServer server) {
        boolean gate = hasMethod(BodyDamageCapability.class, "lsoLite$gate");
        boolean malus = hasMethod(BodyDamageCapability.class, "lsoLite$addMalus");
        boolean roll = hasMethod(CommonForgeEvents.class, "lsoLite$roll");
        boolean never = hasMethod(BodyDamageCapability.class, "lsoLite$never");
        boolean scan = hasMethod(sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier.class, "lsoLite$blockScan")
                && hasMethod(sfiomn.legendarysurvivaloverhaul.common.listeners.TemperatureBlockListener.class, "lsoLite$invalidate")
                && com.temog.legendarysurvivallite.scan.SpreadPointBlockState.class.isAssignableFrom(sfiomn.legendarysurvivaloverhaul.util.SpreadPoint.class);
        ServerPlayer player = fake(server, "badtarget");
        LsoLiteConfig.passThroughChance = 0.0;
        int wounded = woundedHits(player, 1.0F, 50);
        boolean ok = gate && malus && roll && scan && wounded == 50;
        return (ok ? "PASS" : "FAIL") + " otherMixinsApplied(gate=" + gate + ",malus=" + malus + ",roll=" + roll + ",scan=" + scan + ") missingTargetMixinApplied="
                + never + " serverBooted=true woundedHits=" + wounded + "/50";
    }

    // ---- block scan replacement: same answers as LSO's own scan, on the same instance and world ----

    private static final String[] SCAN_BLOCKS = {"campfire", "magma_block", "lava", "packed_ice", "blue_ice", "ice", "torch", "fire",
            "stone", "glass", "water", "soul_campfire", "snow_block", "furnace"};

    private static net.minecraft.world.level.block.state.BlockState scanState(String name) {
        return net.minecraftforge.registries.ForgeRegistries.BLOCKS.getValue(new net.minecraft.resources.ResourceLocation("minecraft", name)).defaultBlockState();
    }

    private static String scan(MinecraftServer server) throws Exception {
        sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier modifier = new sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier();
        if (!hasMethod(sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier.class, "lsoLite$blockScan")) {
            return "FAIL mixin not applied (BlockModifier.lsoLite$blockScan missing)";
        }
        ServerLevel level = server.overworld();
        ServerPlayer player = fake(server, "scan");
        net.minecraft.core.BlockPos origin = new net.minecraft.core.BlockPos(8, -60, 8);
        level.getChunk(origin);
        java.util.List<net.minecraft.core.BlockPos> touched = new java.util.ArrayList<>();
        java.util.List<String> names = new java.util.ArrayList<>();
        java.util.List<float[]> results = new java.util.ArrayList<>();
        Runnable clear = () -> {
            for (net.minecraft.core.BlockPos p : touched) {
                level.setBlock(p, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), 18);
            }
            touched.clear();
        };
        java.util.function.BiConsumer<net.minecraft.core.BlockPos, String> put = (p, n) -> {
            level.setBlock(p, scanState(n), 18);
            touched.add(p);
        };
        java.util.List<Runnable> scenes = new java.util.ArrayList<>();
        java.util.List<String> sceneNames = new java.util.ArrayList<>();
        scenes.add(() -> { }); sceneNames.add("empty");
        scenes.add(() -> put.accept(origin.offset(2, 0, 0), "campfire")); sceneNames.add("campfire2");
        scenes.add(() -> { put.accept(origin.offset(3, 0, 1), "magma_block"); put.accept(origin.offset(-2, 0, 2), "lava"); }); sceneNames.add("magmaLava");
        scenes.add(() -> { put.accept(origin.offset(2, 1, 0), "packed_ice"); put.accept(origin.offset(-3, 0, 0), "campfire"); }); sceneNames.add("iceAndFire");
        scenes.add(() -> {
            for (int x = -4; x <= 4; x++) for (int y = 0; y <= 4; y++) for (int z = -4; z <= 4; z++) {
                if (x == 0 && z == 0 && y <= 1) continue;
                put.accept(origin.offset(x, y, z), "water");
            }
            put.accept(origin.offset(1, 0, 1), "magma_block");
        }); sceneNames.add("underwater");
        scenes.add(() -> {
            for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++) put.accept(origin.offset(x, 3, z), "stone");
            for (int y = 0; y <= 2; y++) for (int s = -3; s <= 3; s++) { put.accept(origin.offset(s, y, 3), "stone"); put.accept(origin.offset(3, y, s), "stone"); }
            put.accept(origin.offset(1, 0, -1), "campfire");
        }); sceneNames.add("roofed");
        for (int seed = 1; seed <= 14; seed++) {
            final int sd = seed;
            sceneNames.add("scatter" + seed);
            scenes.add(() -> {
                java.util.Random rnd = new java.util.Random(sd * 7919L);
                for (int i = 0; i < 70; i++) {
                    net.minecraft.core.BlockPos p = origin.offset(rnd.nextInt(15) - 7, rnd.nextInt(7), rnd.nextInt(15) - 7);
                    if (p.equals(origin) || p.equals(origin.above()) || touched.contains(p)) continue;
                    put.accept(p, SCAN_BLOCKS[rnd.nextInt(SCAN_BLOCKS.length)]);
                }
            });
        }
        int equal = 0;
        int nonZero = 0;
        int total = 0;
        String firstDiff = "";
        long liteNs = 0;
        long baseNs = 0;
        for (int phase = 0; phase < 3; phase++) {
            // phase 0 normal, phase 1 after the block data was re-applied (reload path), phase 2 with pre-reject on
            if (phase == 1) {
                int before = com.temog.legendarysurvivallite.scan.BlockScanEngine.invalidations;
                java.lang.reflect.Field f = sfiomn.legendarysurvivaloverhaul.common.listeners.TemperatureBlockListener.class.getDeclaredField("TEMPERATURE_BLOCKS");
                f.setAccessible(true);
                @SuppressWarnings("unchecked")
                java.util.Map<net.minecraft.resources.ResourceLocation, java.util.List<sfiomn.legendarysurvivaloverhaul.api.data.json.JsonTemperatureBlock>> data =
                        new java.util.HashMap<>((java.util.Map<net.minecraft.resources.ResourceLocation, java.util.List<sfiomn.legendarysurvivaloverhaul.api.data.json.JsonTemperatureBlock>>) f.get(null));
                sfiomn.legendarysurvivaloverhaul.common.listeners.TemperatureBlockListener.acceptServerTemperatureBlocks(data);
                if (com.temog.legendarysurvivallite.scan.BlockScanEngine.invalidations <= before) {
                    return "FAIL reload hook did not invalidate the scan cache";
                }
            }
            if (phase == 2) {
                LsoLiteConfig.blockScanPreReject = true;
            }
            for (int i = 0; i < scenes.size(); i++) {
                clear.run();
                scenes.get(i).run();
                com.temog.legendarysurvivallite.scan.BlockScanEngine.bypass = false;
                long t0 = System.nanoTime();
                float lite = modifier.getWorldInfluence(player, level, origin);
                liteNs += System.nanoTime() - t0;
                com.temog.legendarysurvivallite.scan.BlockScanEngine.bypass = true;
                t0 = System.nanoTime();
                float base = modifier.getWorldInfluence(player, level, origin);
                baseNs += System.nanoTime() - t0;
                com.temog.legendarysurvivallite.scan.BlockScanEngine.bypass = false;
                total++;
                if (base != 0.0f) nonZero++;
                if (Float.compare(lite, base) == 0) {
                    equal++;
                } else if (firstDiff.isEmpty()) {
                    firstDiff = " firstDiff=phase" + phase + ":" + sceneNames.get(i) + " lite=" + lite + " base=" + base;
                }
            }
        }
        LsoLiteConfig.blockScanPreReject = false;
        clear.run();
        boolean ok = equal == total && nonZero >= 12;
        return (ok ? "PASS" : "FAIL") + " scansCompared=" + total + " identical=" + equal + " nonZeroUpstream=" + nonZero
                + " reloadHookInvalidated=true liteMsPerScan=" + String.format("%.3f", liteNs / 1e6 / total)
                + " upstreamMsPerScan=" + String.format("%.3f", baseNs / 1e6 / total) + firstDiff;
    }

    /** Exhaustive arithmetic check of the distance-falloff fraction against LSO's own float expression. */
    private static String scanDiv() {
        int checked = 0;
        int mismatch = 0;
        int legacyDiffers = 0;
        String first = "";
        for (int reach = 1; reach <= 120; reach++) {
            for (int q = 0; q <= reach * 8 + 16; q++) {
                double cap = q / 8.0;
                float lso = sfiomn.legendarysurvivaloverhaul.util.MathUtil.round(((float) Math.max(reach - cap - 1.0, 0)) / (float) reach, 2);
                float lite = com.temog.legendarysurvivallite.scan.BlockScanEngine.usedFraction(reach, cap);
                float legacy = sfiomn.legendarysurvivaloverhaul.util.MathUtil.round((float) (Math.max(reach - cap - 1.0, 0) / reach), 2);
                checked++;
                if (Float.compare(lso, lite) != 0) {
                    mismatch++;
                    if (first.isEmpty()) first = " first=M" + reach + "/cap" + cap + " lso=" + lso + " lite=" + lite;
                }
                if (Float.compare(lso, legacy) != 0) legacyDiffers++;
            }
        }
        return (mismatch == 0 ? "PASS" : "FAIL") + " checked=" + checked + " mismatches=" + mismatch + " oldDoubleFormDiffers=" + legacyDiffers + first;
    }
}
