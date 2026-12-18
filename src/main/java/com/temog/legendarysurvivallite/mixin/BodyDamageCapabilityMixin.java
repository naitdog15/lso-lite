package com.temog.legendarysurvivallite.mixin;

import java.util.Map;

import com.temog.legendarysurvivallite.LimbGate;
import com.temog.legendarysurvivallite.LsoLiteState;

import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraftforge.event.TickEvent;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import sfiomn.legendarysurvivaloverhaul.api.bodydamage.BodyDamageUtil;
import sfiomn.legendarysurvivaloverhaul.api.bodydamage.BodyPartEnum;
import sfiomn.legendarysurvivaloverhaul.api.health.HealthUtil;
import sfiomn.legendarysurvivaloverhaul.common.capabilities.bodydamage.BodyDamageCapability;
import sfiomn.legendarysurvivaloverhaul.common.capabilities.bodydamage.BodyPart;
import sfiomn.legendarysurvivaloverhaul.config.Config;
import sfiomn.legendarysurvivaloverhaul.util.EnumUtil;
import sfiomn.legendarysurvivaloverhaul.util.MathUtil;

/**
 * Limb tick throttling for LSO's body damage capability.
 *
 * <ul>
 *   <li>{@code tickUpdate} (END phase) runs only every N ticks per player, staggered by entity id.
 *       The per-tick timers (1 Hz block, first-aid / passive / proportional / custom regen, headache) are
 *       advanced by N on each run instead of 1, so rates are unchanged.</li>
 *   <li>A player with nothing to do (all limbs full, no malus, no headache, full health, no pending healing)
 *       skips the run entirely; only the dynamic max-health check still happens once per second.</li>
 *   <li>Active malus effects are only re-added when they would change; amplifiers are capped.</li>
 *   <li>The broken-heart attribute pair is only rewritten when the heart count or max health changed.</li>
 * </ul>
 *
 * Every selector targets LSO's own members, which keep their source names in the shipped jar, hence
 * remap = false everywhere except the one Minecraft invoke. All injectors are require = 0.
 */
@Mixin(value = BodyDamageCapability.class, remap = false)
public abstract class BodyDamageCapabilityMixin {

    @Shadow private int updateTickTimer;
    @Shadow private int headacheTimer;
    @Shadow private int expectedBrokenHearts;
    @Shadow private float playerMaxHealth;
    @Shadow private MobEffectInstance headacheEffect;
    @Shadow private Map<BodyPartEnum, BodyPart> bodyParts;
    @Shadow private Map<MobEffect, Integer> malus;

    @Shadow private float healingTickTimer;
    @Shadow private float proportionalRegenTimer;
    @Shadow private float customHealthRegenTimer;
    @Shadow private int healthBlinkTimer;
    @Shadow private boolean hasFirstAidSupplies;
    @Shadow private boolean hasFirstAidSuppliesBoosted;
    @Shadow private boolean passiveLimbRegenerationEnabled;
    @Shadow private MobEffectInstance passiveLimbRegenerationEffects;

    @Shadow private void updateBodyPartDynamicMaxHealth(float maxHealth) { }

    /** Tick scale of the run in progress; 1 outside a throttled run. */
    @Unique private static final int LSO_SECOND_TICKS = 20;
    @Unique private int lsoLite$scale = 1;
    @Unique private boolean lsoLite$heartsApplied;
    @Unique private int lsoLite$lastHearts;
    @Unique private float lsoLite$lastMaxHealth;
    @Unique private int lsoLite$heartSkips;
    @Unique private float lsoLite$snapHeal;
    @Unique private float lsoLite$snapProportional;
    @Unique private float lsoLite$snapCustom;

    @Inject(method = "tickUpdate", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void lsoLite$gate(Player player, Level level, TickEvent.Phase phase, CallbackInfo ci) {
        this.lsoLite$scale = 1;
        if (phase != TickEvent.Phase.END) {
            return;
        }
        int n = LimbGate.interval();
        if (n <= 1 || !LsoLiteState.timerShapeOk) {
            LsoLiteState.fullRuns++;
            return;
        }
        if (!LimbGate.isDue(player, n)) {
            LsoLiteState.intervalSkips++;
            ci.cancel();
            return;
        }
        if (lsoLite$nothingToDo(player)) {
            LsoLiteState.idleSkips++;
            lsoLite$idleAdvance(player, n);
            ci.cancel();
            return;
        }
        LsoLiteState.fullRuns++;
        // The body adds 1 to updateTickTimer itself; add the remaining n - 1 so a run accounts for n ticks.
        this.updateTickTimer += n - 1;
        this.lsoLite$snapHeal = this.healingTickTimer;
        this.lsoLite$snapProportional = this.proportionalRegenTimer;
        this.lsoLite$snapCustom = this.customHealthRegenTimer;
        this.lsoLite$scale = n;
    }

    @Inject(method = "tickUpdate", at = @At("RETURN"), remap = false, require = 0)
    private void lsoLite$finish(Player player, Level level, TickEvent.Phase phase, CallbackInfo ci) {
        int scale = this.lsoLite$scale;
        this.lsoLite$scale = 1;
        if (scale <= 1) {
            return;
        }
        // Upstream's regen timers are "old >= rate, then reset to 0", i.e. a period of rate + 1 ticks. A throttled run
        // that fires would throw away its overshoot with the reset, so carry it over instead.
        if (Config.Baked.proportionalLimbRegenTickRate > 0 && !this.hasFirstAidSupplies) {
            int rate = Config.Baked.proportionalLimbRegenTickRate;
            if (this.lsoLite$snapProportional >= rate) {
                this.proportionalRegenTimer = Math.max(0.0F, this.lsoLite$snapProportional + scale - (rate + 1));
            }
        }
        if (!Config.Baked.naturalRegenerationEnabled && Config.Baked.customHealthRegenEnabled) {
            int rate = Config.Baked.customHealthRegenTickRate;
            if (this.lsoLite$snapCustom >= rate) {
                this.customHealthRegenTimer = Math.max(0.0F, this.lsoLite$snapCustom + scale - (rate + 1));
            }
        }
        if (this.hasFirstAidSupplies) {
            // First aid compares the already incremented value.
            float step = 1.0F;
            if (Config.Baked.firstAidSuppliesBoostedTickTimerMultiplier < 1.0 && this.hasFirstAidSuppliesBoosted) {
                step = MathUtil.round((float) (1.0 / Config.Baked.firstAidSuppliesBoostedTickTimerMultiplier), 2);
            }
            float next = this.lsoLite$snapHeal + step * scale;
            int limit = Config.Baked.firstAidSuppliesTickTimer;
            if (next >= limit) {
                this.healingTickTimer = Math.max(0.0F, next - limit);
            }
        } else if (this.passiveLimbRegenerationEnabled) {
            int rate = Config.Baked.passiveLimbRegenerationTickTimer;
            if (this.passiveLimbRegenerationEffects != null && Config.Baked.passiveLimbRegenerationAmplificationEnabled) {
                rate >>= this.passiveLimbRegenerationEffects.getAmplifier();
            }
            if (this.lsoLite$snapHeal >= rate) {
                this.healingTickTimer = Math.max(0.0F, this.lsoLite$snapHeal + scale - (rate + 1));
            }
        }
        if (this.headacheEffect != null) {
            this.headacheTimer -= scale - 1;
        }
        if (this.healthBlinkTimer > 0) {
            this.healthBlinkTimer = Math.max(0, this.healthBlinkTimer - (scale - 1));
        }
    }

    /** The four per-tick "+1" timer increments (first aid, passive regen, proportional, custom regen). */
    @ModifyConstant(method = "tickUpdate", constant = @Constant(floatValue = 1.0F), remap = false, require = 0)
    private float lsoLite$scaleTimerStep(float original) {
        return original * this.lsoLite$scale;
    }

    /** The boosted first-aid step (1 / multiplier, rounded) is the same increment, computed. */
    @Redirect(method = "tickUpdate",
            at = @At(value = "INVOKE", target = "Lsfiomn/legendarysurvivaloverhaul/util/MathUtil;round(FI)F", remap = false),
            remap = false, require = 0)
    private float lsoLite$scaleBoostedStep(float value, int places) {
        return MathUtil.round(value, places) * this.lsoLite$scale;
    }

    /** Skip re-adding an infinite malus effect the player already has at the same strength; cap amplifiers. */
    @Redirect(method = "tickUpdate",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Player;addEffect(Lnet/minecraft/world/effect/MobEffectInstance;)Z"),
            remap = true, require = 0)
    private boolean lsoLite$addMalus(Player player, MobEffectInstance instance) {
        int amplifier = instance.getAmplifier();
        int capped = LimbGate.capAmplifier(amplifier);
        if (capped != amplifier) {
            instance = new MobEffectInstance(instance.getEffect(), instance.getDuration(), capped,
                    instance.isAmbient(), instance.isVisible(), instance.showIcon());
        }
        MobEffectInstance current = player.getEffect(instance.getEffect());
        if (current != null
                && current.getAmplifier() == instance.getAmplifier()
                && current.getDuration() == instance.getDuration()
                && current.isAmbient() == instance.isAmbient()
                && current.isVisible() == instance.isVisible()
                && current.showIcon() == instance.showIcon()) {
            return false;
        }
        return player.addEffect(instance);
    }

    /** Only rewrite the broken-heart / max-health modifiers when something they depend on changed. */
    @Redirect(method = "updateBrokenHearts",
            at = @At(value = "INVOKE",
                    target = "Lsfiomn/legendarysurvivaloverhaul/api/bodydamage/BodyDamageUtil;updatePlayerBrokenHeartAttribute(Lnet/minecraft/world/entity/player/Player;)V",
                    remap = false),
            remap = false, require = 0)
    private void lsoLite$updateHearts(Player player) {
        if (LimbGate.interval() > 1
                && this.lsoLite$heartsApplied
                && this.lsoLite$lastHearts == this.expectedBrokenHearts
                && this.lsoLite$lastMaxHealth == player.getMaxHealth()
                && ++this.lsoLite$heartSkips < 60) {
            return;
        }
        BodyDamageUtil.updatePlayerBrokenHeartAttribute(player);
        this.lsoLite$heartsApplied = true;
        this.lsoLite$lastHearts = this.expectedBrokenHearts;
        this.lsoLite$lastMaxHealth = player.getMaxHealth();
        this.lsoLite$heartSkips = 0;
    }

    /** Cheap scalar checks first, the per-limb scan last. True means LSO's limb tick would be a no-op. */
    @Unique
    private boolean lsoLite$nothingToDo(Player player) {
        if (!this.lsoLite$heartsApplied
                || this.expectedBrokenHearts != 0
                || this.headacheEffect != null
                || !this.malus.isEmpty()) {
            return false;
        }
        float max = player.getMaxHealth();
        if (player.getHealth() < max || max != this.lsoLite$lastMaxHealth) {
            return false;
        }
        for (BodyPart part : this.bodyParts.values()) {
            if (part.getDamage() != 0.0F || part.getRemainingHealingTicks() > 0) {
                return false;
            }
        }
        return true;
    }

    /** Idle skip: keep LSO's once-per-second counter moving and keep dynamic limb max health current. */
    @Unique
    private void lsoLite$idleAdvance(Player player, int n) {
        this.updateTickTimer += n;
        if (this.updateTickTimer < LSO_SECOND_TICKS) {
            return;
        }
        this.updateTickTimer = 0;
        if (Config.Baked.bodyPartHealthMode != EnumUtil.bodyPartHealthMode.DYNAMIC) {
            return;
        }
        float stable = (float) HealthUtil.getPlayerStableMaxHealth(player);
        if (stable != this.playerMaxHealth) {
            this.playerMaxHealth = stable;
            this.updateBodyPartDynamicMaxHealth(stable);
        }
    }
}
