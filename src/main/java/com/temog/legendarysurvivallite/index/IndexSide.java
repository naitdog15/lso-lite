package com.temog.legendarysurvivallite.index;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import com.temog.legendarysurvivallite.config.LsoLiteConfig;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * One logical side (server or client) of the index. Its snapshot is replaced only on the owning thread (server thread /
 * client main thread); any thread may ask for a rebuild, which merely raises a flag.
 */
public final class IndexSide {
    private static final AtomicLong IDS = new AtomicLong();

    public final String name;
    public final boolean client;

    private volatile IndexSnapshot snapshot = IndexSnapshot.empty();
    private volatile boolean dataPending = true;
    private volatile boolean configPending;

    private long budgetStamp = Long.MIN_VALUE;
    private int builtThisTick;

    public final LongAdder builds = new LongAdder();
    public final LongAdder writesMaintained = new LongAdder();
    /** Writes that hit a section built against an older data epoch (the section is dropped). */
    public final LongAdder writesDropped = new LongAdder();
    public final LongAdder offThreadWrites = new LongAdder();
    public final LongAdder budgetDenied = new LongAdder();
    public final LongAdder notReady = new LongAdder();
    public final LongAdder offThreadQueries = new LongAdder();
    public final LongAdder resets = new LongAdder();
    public final LongAdder snapshots = new LongAdder();
    public volatile int maxCandidates;

    IndexSide(String name, boolean client) {
        this.name = name;
        this.client = client;
    }

    /** Any thread: LSO or provider data changed. */
    public void requestData() {
        dataPending = true;
    }

    /** Any thread: a config key the index depends on changed. */
    public void requestConfig() {
        configPending = true;
    }

    /** Last published snapshot, without swapping (safe from any thread). */
    public IndexSnapshot published() {
        return snapshot;
    }

    /** Owner thread: applies pending rebuild requests and returns the current snapshot. */
    public IndexSnapshot snapshot() {
        IndexSnapshot cur = snapshot;
        String providerKey = ThermalIndex.providerKey();
        boolean data = dataPending || !providerKey.equals(cur.providerKey);
        boolean config = configPending || ThermalIndex.configGen() != cur.configGen;
        if (!data && !config) {
            return cur;
        }
        dataPending = false;
        configPending = false;
        IndexSnapshot next;
        if (data) {
            next = IndexSnapshot.compute(cur.dataEpoch + 1, ThermalIndex.configGen(), providerKey, ThermalIndex.providerSlots());
        } else {
            next = cur.withConfig(ThermalIndex.configGen());
        }
        snapshot = next;
        snapshots.increment();
        return next;
    }

    /** Server tick START: new build allowance, and any queued rebuild is applied before this tick's queries. */
    public void beginTick() {
        builtThisTick = 0;
        if (ThermalIndex.active()) {
            snapshot();
        }
    }

    private boolean takeBudget(Level level) {
        if (client) {
            long now = level.getGameTime();
            if (now != budgetStamp) {
                budgetStamp = now;
                builtThisTick = 0;
            }
        }
        if (builtThisTick >= LsoLiteConfig.indexBuildBudget) {
            budgetDenied.increment();
            return false;
        }
        builtThisTick++;
        return true;
    }

    /**
     * Owner thread: the valid index of a section, building it first if there is none and this tick still has build
     * allowance. Null means "not available now" (index off, not ready, wrong thread, over budget); callers must then fall
     * back to the plain scan and must not treat the answer as "empty".
     */
    public ThermalSectionData sectionData(Level level, LevelChunkSection section) {
        if (!ThermalIndex.active()) {
            return null;
        }
        if (!ThermalIndex.isOwnerThread(level)) {
            offThreadQueries.increment();
            return null;
        }
        IndexSnapshot snap = snapshot();
        if (!snap.ready) {
            notReady.increment();
            return null;
        }
        return sectionData(level, section, snap);
    }

    /** Same, for a caller that already checked the index is active, owns the thread and holds a ready snapshot. */
    public ThermalSectionData sectionData(Level level, LevelChunkSection section, IndexSnapshot snap) {
        ThermalSectionHolder holder = (ThermalSectionHolder) section;
        ThermalSectionData d = holder.lsoLite$data();
        if (d != null && !d.stale && d.builtEpoch == snap.dataEpoch && d.side == this && d.owner == Thread.currentThread()) {
            return d;
        }
        if (!takeBudget(level)) {
            return null;
        }
        if (d != null) {
            d.stale = true;
        }
        ThermalSectionData fresh = buildFresh(section, snap);
        holder.lsoLite$setData(fresh);
        builds.increment();
        return fresh;
    }

    /** Builds a section's index from its current contents without storing it anywhere. Owner thread. */
    public ThermalSectionData buildFresh(LevelChunkSection section, IndexSnapshot snap) {
        ThermalSectionData d = new ThermalSectionData(IDS.incrementAndGet(), snap.dataEpoch, this, Thread.currentThread());
        if (section.hasOnlyAir()) {
            return d;
        }
        int[] tally = new int[2];
        section.getStates().count((state, n) -> {
            int id = Block.BLOCK_STATE_REGISTRY.getId(state);
            if (snap.unsafeAt(id)) {
                tally[0] += n;
            }
            if (snap.maskAt(id) != 0) {
                tally[1] += n;
            }
        });
        d.unsafeCount = tally[0];
        if (tally[1] > 0) {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        int m = snap.maskOf(state);
                        if (m != 0) {
                            d.add(ThermalSectionData.pack(x, y, z), m);
                        }
                    }
                }
            }
            d.trim();
        }
        if (d.count > maxCandidates) {
            maxCandidates = d.count;
        }
        return d;
    }

    /** Position helper for tests and later packages. */
    public static BlockPos localToPos(int sectionX, int sectionY, int sectionZ, int local) {
        return new BlockPos((sectionX << 4) | (local & 15), (sectionY << 4) | ((local >> 8) & 15), (sectionZ << 4) | ((local >> 4) & 15));
    }
}
