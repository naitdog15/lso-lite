package com.temog.legendarysurvivallite.mixin;

import com.temog.legendarysurvivallite.LimbGate;

import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.entity.living.LivingDamageEvent;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import sfiomn.legendarysurvivaloverhaul.common.events.CommonForgeEvents;

/**
 * Vanilla pass-through. LSO's LivingDamageEvent handler asks {@code shouldApplyLocalizedBodyDamage} once,
 * after the health-overhaul shield step; returning false there leaves the (already shielded) damage amount
 * untouched and skips limb assignment, resistances and the head-shot multiplier. The roll is only made for
 * hits below the max-hit fraction and for sources without a damage_sources datapack entry.
 */
@Mixin(value = CommonForgeEvents.class, remap = false)
public abstract class CommonForgeEventsMixin {

    /** The event being handled. Damage events are handled one at a time on the server thread. */
    @Unique private static LivingDamageEvent lsoLite$current;

    @Shadow private static boolean shouldApplyLocalizedBodyDamage(Player player) { return false; }

    @Inject(method = "onEntityHurtDamage", at = @At("HEAD"), remap = false, require = 0)
    private static void lsoLite$begin(LivingDamageEvent event, CallbackInfo ci) {
        lsoLite$current = event;
    }

    @Inject(method = "onEntityHurtDamage", at = @At("RETURN"), remap = false, require = 0)
    private static void lsoLite$end(LivingDamageEvent event, CallbackInfo ci) {
        lsoLite$current = null;
    }

    @Redirect(method = "onEntityHurtDamage",
            at = @At(value = "INVOKE",
                    target = "Lsfiomn/legendarysurvivaloverhaul/common/events/CommonForgeEvents;shouldApplyLocalizedBodyDamage(Lnet/minecraft/world/entity/player/Player;)Z",
                    remap = false),
            remap = false, require = 0)
    private static boolean lsoLite$roll(Player player) {
        if (!shouldApplyLocalizedBodyDamage(player)) {
            return false;
        }
        LivingDamageEvent event = lsoLite$current;
        if (event != null && LimbGate.shouldPassThrough(player, event.getSource(), event.getAmount())) {
            return false;
        }
        return true;
    }
}
