package com.temog.legendarysurvivallite.index;

import java.util.Set;
import java.util.function.Predicate;

import com.temog.legendarysurvivallite.scan.BlockScanEngine;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * Immutable per-side view of the data an index section is built against: which states are candidates (one bit per
 * provider) and which are "unsafe" for later reuse. Published by a volatile write on the owning thread.
 */
public final class IndexSnapshot {
    /** Test hook: extra states to treat as unsafe (null in production). */
    public static volatile Predicate<BlockState> extraUnsafe;

    public final int dataEpoch;
    public final int configGen;
    /** Exact ordered provider identities and epochs this snapshot was built from (null before the first build). */
    public final String providerKey;
    /** False until LSO's temperature block data has been seen; sections are not built against an unready snapshot. */
    public final boolean ready;
    final byte[] mask;
    final boolean[] unsafe;

    private IndexSnapshot(int dataEpoch, int configGen, String providerKey, boolean ready, byte[] mask, boolean[] unsafe) {
        this.dataEpoch = dataEpoch;
        this.configGen = configGen;
        this.providerKey = providerKey;
        this.ready = ready;
        this.mask = mask;
        this.unsafe = unsafe;
    }

    static IndexSnapshot empty() {
        return new IndexSnapshot(0, 0, null, false, new byte[0], new boolean[0]);
    }

    /** Same masks, new config generation. */
    IndexSnapshot withConfig(int newConfigGen) {
        return new IndexSnapshot(dataEpoch, newConfigGen, providerKey, ready, mask, unsafe);
    }

    static IndexSnapshot compute(int epoch, int configGen, String providerKey, ThermalIndexProvider[] providers) {
        Set<Block> bearing = BlockScanEngine.bearingBlocks();
        int n = Block.BLOCK_STATE_REGISTRY.size();
        byte[] mask = new byte[n];
        boolean[] unsafe = new boolean[n];
        Predicate<BlockState> extra = extraUnsafe;
        for (Block block : ForgeRegistries.BLOCKS) {
            ResourceLocation key = ForgeRegistries.BLOCKS.getKey(block);
            boolean safeBlock = !block.hasDynamicShape();
            boolean lso = bearing != null && bearing.contains(block);
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                int id = Block.BLOCK_STATE_REGISTRY.getId(state);
                if (id < 0 || id >= n) {
                    continue;
                }
                int m = lso ? 1 : 0;
                for (int slot = 1; slot < providers.length; slot++) {
                    if (providers[slot] != null && providers[slot].candidate(state)) {
                        m |= 1 << slot;
                    }
                }
                mask[id] = (byte) m;
                unsafe[id] = !safeBlock || (extra != null && extra.test(state));
            }
        }
        return new IndexSnapshot(epoch, configGen, providerKey, bearing != null, mask, unsafe);
    }

    /** Provider bits of a state; a state id outside the table (registry grew) counts as no candidate. */
    public byte maskAt(int id) {
        return id >= 0 && id < mask.length ? mask[id] : 0;
    }

    /** A state id outside the table is unsafe by definition. */
    public boolean unsafeAt(int id) {
        return id < 0 || id >= unsafe.length || unsafe[id];
    }

    public byte maskOf(BlockState state) {
        return maskAt(Block.BLOCK_STATE_REGISTRY.getId(state));
    }

    public boolean unsafeOf(BlockState state) {
        return unsafeAt(Block.BLOCK_STATE_REGISTRY.getId(state));
    }
}
