package com.temog.legendarysurvivallite.mixin;

import com.mojang.logging.LogUtils;
import com.temog.legendarysurvivallite.UndergroundEffect;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import sfiomn.legendarysurvivaloverhaul.util.WorldUtil;

/**
 * Underground depth factor: answered by {@link UndergroundEffect} (thread-confined, dimension-keyed memo, no
 * per-call allocation) instead of LSO's single shared static memo. Every temperature modifier with an
 * underground variant goes through this one method.
 */
@Mixin(value = WorldUtil.class, remap = false)
public abstract class WorldUtilMixin {
    private static final Logger LOGGER = LogUtils.getLogger();

    @Inject(method = "getUndergroundEffectAtPos(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)F",
            at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void lsoLite$underground(Level level, BlockPos pos, CallbackInfoReturnable<Float> cir) {
        if (UndergroundEffect.broken) {
            return;
        }
        try {
            cir.setReturnValue(UndergroundEffect.at(level, pos));
        } catch (LinkageError e) {
            UndergroundEffect.broken = true;
            LOGGER.warn("[LSO Lite] underground depth replacement is off: LSO's config fields changed ({})", e.toString());
        }
    }
}
