package com.temog.legendarysurvivallite.mixin;

import java.util.List;
import java.util.Map;

import com.temog.legendarysurvivallite.scan.BlockScanEngine;

import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.PacketDistributor;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import sfiomn.legendarysurvivaloverhaul.api.data.json.JsonTemperatureBlock;
import sfiomn.legendarysurvivaloverhaul.common.listeners.TemperatureBlockListener;

/** Tells the scan engine whenever LSO's temperature block data is (re)loaded or received. */
@Mixin(value = TemperatureBlockListener.class, remap = false)
public abstract class TemperatureBlockListenerMixin {
    @Shadow @Final private static Map<ResourceLocation, List<JsonTemperatureBlock>> TEMPERATURE_BLOCKS;

    /** Server: runs after each datapack (re)load and on login sync. */
    @Inject(method = "sendDataToClient", at = @At("HEAD"), remap = false, require = 0)
    private static void lsoLite$invalidate(PacketDistributor.PacketTarget target, CallbackInfo ci) {
        BlockScanEngine.dataChanged(TEMPERATURE_BLOCKS.keySet());
    }

    /** Client: runs once LSO has stored the map it received. */
    @Inject(method = "acceptServerTemperatureBlocks", at = @At("TAIL"), remap = false, require = 0)
    private static void lsoLite$invalidateAfterSync(Map<ResourceLocation, List<JsonTemperatureBlock>> received, CallbackInfo ci) {
        BlockScanEngine.dataChanged(TEMPERATURE_BLOCKS.keySet());
    }
}
