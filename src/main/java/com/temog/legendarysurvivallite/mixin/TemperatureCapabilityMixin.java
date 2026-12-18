package com.temog.legendarysurvivallite.mixin;

import com.temog.legendarysurvivallite.config.LsoLiteConfig;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraftforge.event.TickEvent;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import sfiomn.legendarysurvivaloverhaul.common.capabilities.temperature.TemperatureCapability;
import sfiomn.legendarysurvivaloverhaul.config.Config;

/**
 * Spreads the temperature recalculations of different players over the tempTickTime interval. LSO starts every
 * player's timer at 0, so on a busy server they all do the expensive recalculation on the same tick. Each player's
 * timer is given a starting offset taken from their UUID instead; the interval itself does not change.
 *
 * The offset is only applied to a timer that was not loaded from saved data (a loaded timer already has its own
 * phase). LSO also loses the timer on every save, because it writes the key "ticktimer" and reads "tickTimer";
 * the timer is written under the camel-case key here and the old key is read as a fallback.
 */
@Mixin(value = TemperatureCapability.class, remap = false)
public abstract class TemperatureCapabilityMixin {
    @Unique private static final String lsoLite$KEY = "tickTimer";
    @Unique private static final String lsoLite$LEGACY_KEY = "ticktimer";

    @Unique private boolean lsoLite$restored;
    @Unique private boolean lsoLite$seeded;

    @Inject(method = "tickUpdate(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;Lnet/minecraftforge/event/TickEvent$Phase;)V",
            at = @At("HEAD"), remap = false, require = 0)
    private void lsoLite$seedPhase(Player player, Level level, TickEvent.Phase phase, CallbackInfo ci) {
        if (lsoLite$seeded) {
            return;
        }
        lsoLite$seeded = true;
        if (lsoLite$restored || !LsoLiteConfig.tickStaggering) {
            return;
        }
        int interval = Math.max(1, Config.Baked.tempTickTime);
        ((TemperatureCapability) (Object) this).setTemperatureTickTimer(Math.floorMod(player.getUUID().hashCode(), interval));
    }

    @Inject(method = "init()V", at = @At("RETURN"), remap = false, require = 0)
    private void lsoLite$clearRestored(CallbackInfo ci) {
        lsoLite$restored = false;
    }

    @Inject(method = "writeNBT()Lnet/minecraft/nbt/CompoundTag;", at = @At("RETURN"), remap = false, require = 0)
    private void lsoLite$writeKey(CallbackInfoReturnable<CompoundTag> cir) {
        CompoundTag tag = cir.getReturnValue();
        if (!LsoLiteConfig.tickStaggering || tag == null) {
            return;
        }
        tag.putInt(lsoLite$KEY, ((TemperatureCapability) (Object) this).getTemperatureTickTimer());
        tag.remove(lsoLite$LEGACY_KEY);
    }

    @Inject(method = "readNBT(Lnet/minecraft/nbt/CompoundTag;)V", at = @At("RETURN"), remap = false, require = 0)
    private void lsoLite$readKey(CompoundTag tag, CallbackInfo ci) {
        if (tag == null || !LsoLiteConfig.tickStaggering) {
            return;
        }
        if (tag.contains(lsoLite$KEY)) {
            lsoLite$restored = true;
        } else if (tag.contains(lsoLite$LEGACY_KEY)) {
            ((TemperatureCapability) (Object) this).setTemperatureTickTimer(tag.getInt(lsoLite$LEGACY_KEY));
            lsoLite$restored = true;
        }
    }
}
