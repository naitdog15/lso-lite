package com.temog.legendarysurvivallite.scan;

import net.minecraft.world.level.block.state.BlockState;

/** Mixed into LSO's SpreadPoint so the scan can reuse the block state the point already read. */
public interface SpreadPointBlockState {
    /** The state captured when the point was constructed. */
    BlockState scanState();
}
