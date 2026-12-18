package com.temog.legendarysurvivallite.index;

import net.minecraft.world.level.block.state.BlockState;

/**
 * A source of "this block state carries temperature data" knowledge. Slot 0 of the index belongs to LSO itself;
 * up to seven providers can register after it (one bit each).
 */
public interface ThermalIndexProvider {
    String id();

    /** Pure function of the state; evaluated once per state per data epoch, never on the write path. */
    boolean candidate(BlockState state);

    /** Changes whenever the provider's own data reloads; the index rebuilds when the combined value moves. */
    int epoch();
}
