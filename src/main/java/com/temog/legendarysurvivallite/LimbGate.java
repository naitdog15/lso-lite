package com.temog.legendarysurvivallite;

import com.temog.legendarysurvivallite.config.LsoLiteConfig;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.player.Player;

import sfiomn.legendarysurvivaloverhaul.api.data.manager.BodyDamageDataManager;

/** Pure decision helpers used by the mixins. No state, no LSO internals beyond public API. */
public final class LimbGate {
    private static final int[] DIVISORS_OF_20 = {1, 2, 4, 5, 10, 20};

    private LimbGate() {}

    /** Effective tick interval, rounded down to a divisor of 20 so the 1 Hz block keeps an exact period. */
    public static int interval() {
        return normalizeInterval(LsoLiteConfig.limbTickInterval);
    }

    public static int normalizeInterval(int configured) {
        int result = 1;
        for (int d : DIVISORS_OF_20) {
            if (d <= configured) {
                result = d;
            }
        }
        return result;
    }

    /** True on the ticks this player is allowed to run the limb tick; staggered by entity id. */
    public static boolean isDue(Player player, int interval) {
        return (player.tickCount + player.getId()) % interval == 0;
    }

    /** Caps a malus amplifier. 255 (or anything above) means no cap. */
    public static int capAmplifier(int amplifier) {
        int cap = LsoLiteConfig.malusMaxAmplifier;
        return cap >= 255 ? amplifier : Math.min(amplifier, cap);
    }

    /**
     * Roll for the vanilla pass-through. The roll is only made after the cheap, deterministic exclusions:
     * hits of at least the max-hit fraction of max health, and sources LSO has a datapack entry for.
     */
    public static boolean shouldPassThrough(Player player, DamageSource source, float amount) {
        double chance = LsoLiteConfig.passThroughChance;
        if (chance <= 0.0) {
            return false;
        }
        if (amount >= LsoLiteConfig.passThroughMaxHitFraction * player.getMaxHealth()) {
            return false;
        }
        if (BodyDamageDataManager.getBodyParts(source.getMsgId()) != null) {
            return false;
        }
        return chance >= 1.0 || player.getRandom().nextDouble() < chance;
    }
}
