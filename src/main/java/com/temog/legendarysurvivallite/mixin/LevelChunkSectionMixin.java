package com.temog.legendarysurvivallite.mixin;

import com.temog.legendarysurvivallite.index.ThermalSectionData;
import com.temog.legendarysurvivallite.index.ThermalSectionHolder;
import com.temog.legendarysurvivallite.index.ThermalSectionHooks;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Gives every section one slot for its thermal index data and keeps that data in step with the section's writes. A section
 * with no data (the normal case while the index is off) pays one field read per write. The 4-argument setBlockState calls
 * the 5-argument one, so only that one is hooked.
 */
@Mixin(LevelChunkSection.class)
public abstract class LevelChunkSectionMixin implements ThermalSectionHolder {
    @Unique
    private volatile ThermalSectionData lsoLite$thermal;

    @Override
    public ThermalSectionData lsoLite$data() {
        return this.lsoLite$thermal;
    }

    @Override
    public void lsoLite$setData(ThermalSectionData data) {
        this.lsoLite$thermal = data;
    }

    @Inject(method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("RETURN"), require = 0)
    private void lsoLite$afterSet(int x, int y, int z, BlockState state, boolean lock, CallbackInfoReturnable<BlockState> cir) {
        ThermalSectionData d = this.lsoLite$thermal;
        if (d != null) {
            ThermalSectionHooks.afterSet(d, x, y, z, cir.getReturnValue(), state);
        }
    }

    @Inject(method = "read(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("TAIL"), require = 0)
    private void lsoLite$afterRead(FriendlyByteBuf buf, CallbackInfo ci) {
        ThermalSectionData d = this.lsoLite$thermal;
        if (d != null) {
            this.lsoLite$thermal = null;
            ThermalSectionHooks.afterRead(d);
        }
    }
}
