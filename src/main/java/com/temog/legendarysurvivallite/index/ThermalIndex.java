package com.temog.legendarysurvivallite.index;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import com.mojang.logging.LogUtils;
import com.temog.legendarysurvivallite.LsoLiteState;
import com.temog.legendarysurvivallite.config.LsoLiteConfig;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.ModList;

import org.slf4j.Logger;

/**
 * Per-section index of blocks that carry temperature data (LSO's own, plus whatever other mods register), kept current on
 * every section write. Off unless the config says otherwise. This class holds the shared switches, the provider registry
 * and the two sides; the per-section work is in {@link ThermalSectionHooks} and {@link IndexSide}.
 */
public final class ThermalIndex {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final int MAX_PROVIDERS = 8;

    private static final IndexSide SERVER = new IndexSide("server", false);
    private static final IndexSide CLIENT = new IndexSide("client", true);

    private static final ThermalIndexProvider[] PROVIDERS = new ThermalIndexProvider[MAX_PROVIDERS];
    private static final AtomicInteger CONFIG_GEN = new AtomicInteger(1);
    private static volatile int override = -1;
    private static volatile Boolean incompatible;
    private static volatile Set<ResourceLocation> lastLsoIds;
    private static volatile int tagsEvents;
    private static boolean wired;

    private ThermalIndex() {}

    /** Registers the Forge-bus listeners. Called once from the mod constructor. */
    public static synchronized void init() {
        if (wired) {
            return;
        }
        wired = true;
        MinecraftForge.EVENT_BUS.addListener(ThermalIndex::onTags);
        MinecraftForge.EVENT_BUS.addListener(ThermalIndex::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(ThermalIndex::onLevelUnload);
        MinecraftForge.EVENT_BUS.addListener(ThermalIndex::onLogout);
        MinecraftForge.EVENT_BUS.addListener(ThermalIndex::onDimensionChange);
        MinecraftForge.EVENT_BUS.addListener(ThermalIndex::onServerStopping);
    }

    public static IndexSide server() {
        return SERVER;
    }

    public static IndexSide client() {
        return CLIENT;
    }

    public static IndexSide sideOf(Level level) {
        return level.isClientSide ? CLIENT : SERVER;
    }

    // ---------------------------------------------------------------- switches

    /** The index does anything only when this is true: config (or the runtime override) on, section mixin applied, no incompatible mod. */
    public static boolean active() {
        if (!LsoLiteState.indexMixinOk) {
            return false;
        }
        int o = override;
        if (o == 0 || (o == -1 && !LsoLiteConfig.indexEnabled)) {
            return false;
        }
        return !incompatibleModPresent();
    }

    /** -1 follow the config, 0 force off, 1 force on. Any change invalidates every section. */
    public static void setOverride(int value) {
        override = value;
        ReuseCache.clear();
        requestAll();
    }

    public static int override() {
        return override;
    }

    public static boolean incompatibleModPresent() {
        Boolean known = incompatible;
        if (known != null) {
            return known;
        }
        boolean found = false;
        try {
            ModList list = ModList.get();
            if (list == null) {
                return false;
            }
            for (String id : LsoLiteConfig.indexIncompatibleMods) {
                if (list.isLoaded(id)) {
                    found = true;
                    LOGGER.warn("[LSO Lite] thermal index stays off: incompatible mod '{}' is loaded (it can edit blocks behind the index)", id);
                    break;
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        incompatible = found;
        return found;
    }

    /** Test hook: pretend the incompatibility check came out as given (null = recompute). */
    public static void forceIncompatible(Boolean value) {
        incompatible = value;
    }

    public static int configGen() {
        return CONFIG_GEN.get();
    }

    /** Config reloaded: the check is redone and every side picks up the new generation. */
    public static void onConfigChanged() {
        incompatible = null;
        CONFIG_GEN.incrementAndGet();
        SERVER.requestConfig();
        CLIENT.requestConfig();
    }

    /** Both sides rebuild lazily: every section is treated as unbuilt from the next snapshot on. */
    public static void requestAll() {
        SERVER.requestData();
        CLIENT.requestData();
    }

    // ---------------------------------------------------------------- providers

    /** Registers a provider into the first free slot (1..7). False if the id is taken or the table is full. */
    public static synchronized boolean registerProvider(ThermalIndexProvider provider) {
        for (int i = 1; i < MAX_PROVIDERS; i++) {
            if (PROVIDERS[i] != null && PROVIDERS[i].id().equals(provider.id())) {
                return false;
            }
        }
        for (int i = 1; i < MAX_PROVIDERS; i++) {
            if (PROVIDERS[i] == null) {
                PROVIDERS[i] = provider;
                requestAll();
                return true;
            }
        }
        return false;
    }

    public static synchronized boolean unregisterProvider(String id) {
        for (int i = 1; i < MAX_PROVIDERS; i++) {
            if (PROVIDERS[i] != null && PROVIDERS[i].id().equals(id)) {
                PROVIDERS[i] = null;
                requestAll();
                return true;
            }
        }
        return false;
    }

    /** The slot a registered provider holds, or -1. */
    public static synchronized int slotOf(String id) {
        for (int i = 1; i < MAX_PROVIDERS; i++) {
            if (PROVIDERS[i] != null && PROVIDERS[i].id().equals(id)) {
                return i;
            }
        }
        return -1;
    }

    static synchronized ThermalIndexProvider[] providerSlots() {
        return PROVIDERS.clone();
    }

    /** Exact ordered list of registered providers (slot, id, data epoch); any change in identity or epoch changes it. */
    static synchronized String providerKey() {
        StringBuilder b = new StringBuilder(64);
        for (int i = 1; i < MAX_PROVIDERS; i++) {
            ThermalIndexProvider p = PROVIDERS[i];
            if (p != null) {
                b.append(i).append('=').append(p.id()).append('@').append(p.epoch()).append(';');
            }
        }
        return b.toString();
    }

    // ---------------------------------------------------------------- reference answers (independent of the mask table)

    /** Provider bits of a state computed straight from the predicates, not from the snapshot table. For tests. */
    public static int referenceBits(BlockState state, Set<net.minecraft.world.level.block.Block> bearing) {
        int m = bearing != null && bearing.contains(state.getBlock()) ? 1 : 0;
        ThermalIndexProvider[] slots = providerSlots();
        for (int i = 1; i < MAX_PROVIDERS; i++) {
            if (slots[i] != null && slots[i].candidate(state)) {
                m |= 1 << i;
            }
        }
        return m;
    }

    // ---------------------------------------------------------------- events

    /** LSO's block data was (re)loaded or received. Only a changed set of block ids changes what is a candidate. */
    public static void onLsoData(Set<ResourceLocation> ids) {
        Set<ResourceLocation> now = ids == null ? null : Set.copyOf(ids);
        Set<ResourceLocation> before = lastLsoIds;
        lastLsoIds = now;
        if (before == null ? now != null : !before.equals(now)) {
            requestAll();
        }
    }

    private static void onTags(TagsUpdatedEvent event) {
        tagsEvents++;
        if (event.getUpdateCause() == TagsUpdatedEvent.UpdateCause.SERVER_DATA_LOAD) {
            SERVER.requestData();
        } else {
            CLIENT.requestData();
        }
    }

    /** Number of tag updates seen (for tests). */
    public static int tagsEvents() {
        return tagsEvents;
    }

    private static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            SERVER.beginTick();
        }
    }

    public static void onLevelUnload(net.minecraftforge.event.level.LevelEvent.Unload event) {
        if (event.getLevel() instanceof Level level) {
            ReuseCache.dropLevel(level);
        }
    }

    public static void onLogout(net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent event) {
        ReuseCache.dropOwner(event.getEntity().getUUID());
    }

    public static void onDimensionChange(net.minecraftforge.event.entity.player.PlayerEvent.PlayerChangedDimensionEvent event) {
        ReuseCache.dropOwner(event.getEntity().getUUID());
    }

    public static void onServerStopping(net.minecraftforge.event.server.ServerStoppingEvent event) {
        ReuseCache.clear();
    }

    // ---------------------------------------------------------------- threads

    /** Only the logical server thread (server levels) and the client main thread (client levels) may build or query. */
    public static boolean isOwnerThread(Level level) {
        if (level instanceof ServerLevel serverLevel) {
            return Thread.currentThread() == serverLevel.getServer().getRunningThread();
        }
        return ClientThread.isClientThread();
    }

    /** Isolated so a dedicated server never loads the client class. */
    private static final class ClientThread {
        static boolean isClientThread() {
            return Minecraft.getInstance().isSameThread();
        }
    }

    /** One line per side for /lsolite index stats. */
    public static List<String> stats() {
        return List.of(describe(SERVER), describe(CLIENT), IndexQuery.describe());
    }

    private static String describe(IndexSide s) {
        IndexSnapshot p = s.published();
        return String.format("%s: epoch=%d configGen=%d ready=%b builds=%d writesMaintained=%d writesDropped=%d offThreadWrites=%d"
                        + " budgetDenied=%d notReady=%d offThreadQueries=%d resets=%d snapshots=%d maxCandidates=%d",
                s.name, p.dataEpoch, p.configGen, p.ready, s.builds.sum(), s.writesMaintained.sum(), s.writesDropped.sum(),
                s.offThreadWrites.sum(), s.budgetDenied.sum(), s.notReady.sum(), s.offThreadQueries.sum(), s.resets.sum(),
                s.snapshots.sum(), s.maxCandidates);
    }
}
