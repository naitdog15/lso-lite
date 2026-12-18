package com.temog.legendarysurvivallite.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import sfiomn.legendarysurvivaloverhaul.common.capabilities.bodydamage.BodyDamageCapability;

/** Dev self-test only: aims at a method LSO does not have. Applied only when LSO_LITE_SELFTEST_BADTARGET is set. */
@Mixin(value = BodyDamageCapability.class, remap = false)
public abstract class MissingTargetTestMixin {
    @Inject(method = "lsoLiteNoSuchMethod", at = @At("HEAD"), remap = false, require = 0)
    private void lsoLite$never(CallbackInfo ci) { }
}
