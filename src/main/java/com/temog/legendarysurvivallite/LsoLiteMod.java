package com.temog.legendarysurvivallite;

import com.mojang.logging.LogUtils;
import com.temog.legendarysurvivallite.config.LsoLiteConfig;

import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.eventbus.api.IEventBus;

import org.slf4j.Logger;

@Mod(LsoLiteMod.MOD_ID)
public final class LsoLiteMod {
    public static final String MOD_ID = "legendarysurvivallite";
    public static final Logger LOGGER = LogUtils.getLogger();

    public LsoLiteMod() {
        IEventBus modBus = FMLJavaModLoadingContext.get().getModEventBus();
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, LsoLiteConfig.SPEC, "legendarysurvivallite-common.toml");
        modBus.addListener(LsoLiteConfig::onConfigEvent);
        com.temog.legendarysurvivallite.index.ThermalIndex.init();
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener(com.temog.legendarysurvivallite.index.IndexCommands::register);
        LsoLiteSelfTest.register();
    }
}
