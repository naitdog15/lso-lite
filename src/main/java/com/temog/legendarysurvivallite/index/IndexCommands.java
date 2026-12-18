package com.temog.legendarysurvivallite.index;

import com.mojang.brigadier.CommandDispatcher;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraftforge.event.RegisterCommandsEvent;

/** /lsolite index [stats|rebuild|on|off|follow]. Operators only. */
public final class IndexCommands {
    private IndexCommands() {}

    public static void register(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> d = event.getDispatcher();
        d.register(Commands.literal("lsolite").requires(s -> s.hasPermission(2))
                .then(Commands.literal("index")
                        .executes(c -> stats(c.getSource()))
                        .then(Commands.literal("stats").executes(c -> stats(c.getSource())))
                        .then(Commands.literal("rebuild").executes(c -> {
                            ThermalIndex.requestAll();
                            ReuseCache.clear();
                            IndexQuery.clearLatches();
                            c.getSource().sendSuccess(() -> Component.literal("[LSO Lite] thermal index: every section is rebuilt on next use"), true);
                            return 1;
                        }))
                        .then(Commands.literal("on").executes(c -> set(c.getSource(), 1, "on")))
                        .then(Commands.literal("off").executes(c -> set(c.getSource(), 0, "off")))
                        .then(Commands.literal("follow").executes(c -> set(c.getSource(), -1, "following the config")))));
    }

    private static int set(CommandSourceStack source, int value, String word) {
        ThermalIndex.setOverride(value);
        if (value != 0) {
            IndexQuery.clearLatches();
        }
        source.sendSuccess(() -> Component.literal("[LSO Lite] thermal index: " + word + " (active=" + ThermalIndex.active() + ")"), true);
        return 1;
    }

    private static int stats(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal("[LSO Lite] thermal index active=" + ThermalIndex.active() + " override=" + ThermalIndex.override()
                + " mixin=" + com.temog.legendarysurvivallite.LsoLiteState.indexMixinOk), false);
        for (String line : ThermalIndex.stats()) {
            source.sendSuccess(() -> Component.literal("  " + line), false);
        }
        return 1;
    }
}
