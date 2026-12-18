package com.temog.legendarysurvivallite.mixin;

import java.util.List;
import java.util.Set;

import com.mojang.logging.LogUtils;
import com.temog.legendarysurvivallite.LsoLiteState;

import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Checks every expected LSO target before its mixin is applied and logs a warning for anything missing,
 * so an LSO update that moves a method makes a feature inert instead of crashing the game. The mixin
 * config itself is not required and every injector is require = 0.
 */
public final class LsoLiteMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String PKG = "com.temog.legendarysurvivallite.mixin.";

    /** {mixin simple name, method name, method descriptor or null, invoked name (alternatives, '|') or null} */
    private static final String[][] EXPECTED = {
            {"BodyDamageCapabilityMixin", "tickUpdate", "(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;Lnet/minecraftforge/event/TickEvent$Phase;)V", null},
            {"BodyDamageCapabilityMixin", "tickUpdate", null, "addEffect|m_7292_"},
            {"BodyDamageCapabilityMixin", "tickUpdate", null, "round"},
            {"BodyDamageCapabilityMixin", "updateBrokenHearts", "(Lnet/minecraft/world/entity/player/Player;)V", "updatePlayerBrokenHeartAttribute"},
            {"BodyDamageCapabilityMixin", "updateBodyPartDynamicMaxHealth", "(F)V", null},
            {"CommonForgeEventsMixin", "onEntityHurtDamage", "(Lnet/minecraftforge/event/entity/living/LivingDamageEvent;)V", "shouldApplyLocalizedBodyDamage"},
            {"CommonForgeEventsMixin", "shouldApplyLocalizedBodyDamage", "(Lnet/minecraft/world/entity/player/Player;)Z", null},
            {"WorldUtilMixin", "getUndergroundEffectAtPos", "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)F", null},
            {"TemperatureCapabilityMixin", "tickUpdate", "(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;Lnet/minecraftforge/event/TickEvent$Phase;)V", null},
            {"TemperatureCapabilityMixin", "init", "()V", null},
            {"TemperatureCapabilityMixin", "writeNBT", "()Lnet/minecraft/nbt/CompoundTag;", null},
            {"TemperatureCapabilityMixin", "readNBT", "(Lnet/minecraft/nbt/CompoundTag;)V", null},
            {"BlockModifierMixin", "getWorldInfluence", "(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)F", null},
            {"TemperatureBlockListenerMixin", "sendDataToClient", null, null},
            {"TemperatureBlockListenerMixin", "acceptServerTemperatureBlocks", null, null},
            {"MissingTargetTestMixin", "lsoLiteNoSuchMethod", null, null},
    };

    @Override public void onLoad(String mixinPackage) { }
    @Override public String getRefMapperConfig() { return null; }
    /** Dev self-test hooks, inert unless their env vars are set: a deliberately missing target, and no mixins at all. */
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (System.getenv("LSO_LITE_SELFTEST_NOMIXIN") != null) {
            return false;
        }
        if (mixinClassName.endsWith("MissingTargetTestMixin")) {
            return System.getenv("LSO_LITE_SELFTEST_BADTARGET") != null;
        }
        return true;
    }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) { }
    @Override public List<String> getMixins() { return null; }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (!mixinClassName.startsWith(PKG)) {
            return;
        }
        String simple = mixinClassName.substring(PKG.length());
        int checked = 0;
        for (String[] row : EXPECTED) {
            if (!row[0].equals(simple)) {
                continue;
            }
            checked++;
            MethodNode found = null;
            for (MethodNode m : targetClass.methods) {
                if (m.name.equals(row[1]) && (row[2] == null || m.desc.equals(row[2]))) {
                    found = m;
                    break;
                }
            }
            if (found == null) {
                LOGGER.warn("[LSO Lite] {}: LSO target {}.{}{} not found; the matching feature stays off (LSO changed?)",
                        simple, targetClassName, row[1], row[2] == null ? "" : row[2]);
                continue;
            }
            if (row[3] != null && !invokes(found, row[3].split("\\|"))) {
                LOGGER.warn("[LSO Lite] {}: LSO method {} no longer calls {}; the matching feature stays off (LSO changed?)",
                        simple, row[1], row[3]);
            }
        }
        if (simple.equals("BodyDamageCapabilityMixin")) {
            checkTimerShape(targetClass);
        }
        if (simple.equals("TemperatureBlockListenerMixin") && !hasField(targetClass, "TEMPERATURE_BLOCKS")) {
            LsoLiteState.scanOk = false;
            LOGGER.warn("[LSO Lite] TemperatureBlockListenerMixin: LSO field TEMPERATURE_BLOCKS not found; the block scan replacement is off (LSO changed?)");
        }
        if (simple.equals("SpreadPointMixin") && !hasField(targetClass, "blockState")) {
            LsoLiteState.scanOk = false;
            LOGGER.warn("[LSO Lite] SpreadPointMixin: LSO field blockState not found; the block scan replacement is off (LSO changed?)");
        }
        LOGGER.debug("[LSO Lite] {} checked against {} ({} expectations)", simple, targetClassName, checked);
    }

    /**
     * The throttle scales the four per-tick "+1.0f" timer steps in tickUpdate and replaces one MathUtil.round call.
     * If either count changed, scaling could hit unrelated constants, so the throttle is switched off instead.
     */
    private static void checkTimerShape(ClassNode targetClass) {
        for (MethodNode m : targetClass.methods) {
            if (!m.name.equals("tickUpdate")) {
                continue;
            }
            int ones = 0;
            int rounds = 0;
            for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == org.objectweb.asm.Opcodes.FCONST_1) {
                    ones++;
                } else if (insn instanceof MethodInsnNode call && call.name.equals("round") && call.owner.endsWith("/MathUtil")) {
                    rounds++;
                }
            }
            if (ones != 4 || rounds != 1) {
                LsoLiteState.timerShapeOk = false;
                LOGGER.warn("[LSO Lite] tickUpdate timer shape changed (fconst_1 x{}, MathUtil.round x{}; expected 4 and 1); limb tick throttling is off",
                        ones, rounds);
            }
            return;
        }
    }

    private static boolean hasField(ClassNode targetClass, String name) {
        for (org.objectweb.asm.tree.FieldNode f : targetClass.fields) {
            if (f.name.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean invokes(MethodNode method, String[] names) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call) {
                for (String name : names) {
                    if (call.name.equals(name)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * LevelChunkSection is a vanilla class, so its injectors are matched by call site, not by name (names differ between
     * the dev and production mappings): the index is on only if the target now really calls both injected handlers.
     */
    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (!mixinClassName.equals(PKG + "LevelChunkSectionMixin")) {
            return;
        }
        boolean set = false;
        boolean read = false;
        for (MethodNode m : targetClass.methods) {
            for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call && call.owner.equals(targetClass.name)) {
                    if (call.name.contains("lsoLite$afterSet")) {
                        set = true;
                    } else if (call.name.contains("lsoLite$afterRead")) {
                        read = true;
                    }
                }
            }
        }
        LsoLiteState.indexMixinOk = set && read;
        if (!(set && read)) {
            LOGGER.warn("[LSO Lite] LevelChunkSectionMixin: the section write hook did not land (set={}, read={}); the thermal index stays off", set, read);
        }
    }
}
