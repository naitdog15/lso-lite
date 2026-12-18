package com.temog.legendarysurvivallite;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;

import sfiomn.legendarysurvivaloverhaul.config.Config;

/**
 * Replacement for LSO's "how far below the surface is this position" factor (0 at the surface, 1 when deep
 * underground), which temperature modifiers use to blend surface and cave temperatures.
 *
 * The factor is the average over nine surface samples (the position and eight spots 7 to 10 blocks around it)
 * of how far each sample lies below the world-surface height, scaled between the configured start and end
 * distances: closer than start counts 0, at or past end counts 1, in between a linear fraction. Samples are
 * summed in a fixed order so the result is bit-identical to what LSO returns.
 *
 * Two differences from LSO's own memo, both fixes: the memo is kept per thread (the client and server threads
 * both call this in single player) and it is keyed by dimension as well as position. It also does not build
 * strings or pairs on each call.
 */
public final class UndergroundEffect {
    private static final int[] DX = {0, 10, -10, 0, 0, 7, 7, -7, -7};
    private static final int[] DZ = {0, 0, 0, 10, -10, 7, -7, 7, -7};

    /** Set once if LSO's config fields are not what this expects; the mixin then leaves LSO's own method alone. */
    public static volatile boolean broken;

    private static final class Memo {
        boolean present;
        ResourceKey<Level> dimension;
        int x;
        int y;
        int z;
        float value;
    }

    private static final ThreadLocal<Memo> MEMO = ThreadLocal.withInitial(Memo::new);

    private UndergroundEffect() {}

    public static float at(Level level, BlockPos pos) {
        ResourceKey<Level> dimension = level.dimension();
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        Memo memo = MEMO.get();
        if (memo.present && memo.x == x && memo.y == y && memo.z == z && memo.dimension == dimension) {
            return memo.value;
        }
        LsoLiteState.undergroundMisses++;
        int start = Config.Baked.undergroundEffectStartDistanceToWS;
        int end = Config.Baked.undergroundEffectEndDistanceToWS;
        float sum = 0.0F;
        for (int i = 0; i < DX.length; i++) {
            int sx = x + DX[i];
            int sz = z + DZ[i];
            int depth = level.getHeight(Heightmap.Types.WORLD_SURFACE_WG, sx, sz) - y;
            if (depth < start) {
                continue;
            }
            if (depth >= end) {
                sum += 1.0F;
            } else {
                sum += (depth - start) / (float) (end - start);
            }
        }
        float value = sum / DX.length;
        memo.dimension = dimension;
        memo.x = x;
        memo.y = y;
        memo.z = z;
        memo.value = value;
        memo.present = true;
        return value;
    }
}
