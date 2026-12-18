package com.temog.legendarysurvivallite.mixin;

import com.temog.legendarysurvivallite.index.IndexQuery;
import com.temog.legendarysurvivallite.scan.BlockScanEngine;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import sfiomn.legendarysurvivaloverhaul.common.temperature.BlockModifier;

/** Routes LSO's block heat/cold influence through {@link BlockScanEngine}. */
@Mixin(value = BlockModifier.class, remap = false)
public abstract class BlockModifierMixin {
    @Inject(method = "getWorldInfluence(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)F",
            at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void lsoLite$blockScan(Player player, Level level, BlockPos pos, CallbackInfoReturnable<Float> cir) {
        if (!BlockScanEngine.takesOver()) {
            return;
        }
        try {
            int reach = ((BlockModifier) (Object) this).tempInfluenceMaximumDist();
            cir.setReturnValue(IndexQuery.influence(level, pos, reach, player == null ? null : player.getUUID(), null));
        } catch (LinkageError e) {
            BlockScanEngine.giveUp(e);
        }
    }
}
