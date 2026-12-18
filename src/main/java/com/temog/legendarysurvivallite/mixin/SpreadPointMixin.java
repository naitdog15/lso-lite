package com.temog.legendarysurvivallite.mixin;

import com.temog.legendarysurvivallite.scan.SpreadPointBlockState;

import net.minecraft.world.level.block.state.BlockState;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import sfiomn.legendarysurvivaloverhaul.util.SpreadPoint;

/** Exposes the block state each spread point holds, so the scan does not query the level a second time. */
@Mixin(value = SpreadPoint.class, remap = false)
public abstract class SpreadPointMixin implements SpreadPointBlockState {
    @Shadow @Final private BlockState blockState;

    @Override
    public BlockState scanState() {
        return this.blockState;
    }
}
