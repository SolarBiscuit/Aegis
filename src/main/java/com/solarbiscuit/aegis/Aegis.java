package com.solarbiscuit.aegis;

import java.util.Collection;
import java.util.List;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.solarbiscuit.aegis.compat.ModCompat;
import com.solarbiscuit.aegis.net.Limits;
import com.solarbiscuit.aegis.net.NativeSupport;
import com.solarbiscuit.aegis.net.security.Security;
import com.solarbiscuit.aegis.net.stats.NetStats;
import com.solarbiscuit.aegis.net.stats.StatsReport;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.fml.common.Mod;

@Mod(Aegis.MOD_ID)
public class Aegis {
    public static final String MOD_ID = "aegis";
    private static final Logger LOGGER = LogManager.getLogger("Aegis");

    public Aegis() {
        Features.init();
        if (Features.COMPRESSION) {
            NativeSupport.warmUpAsync();
        }
        MinecraftForge.EVENT_BUS.addListener(this::registerCommands);
        MinecraftForge.EVENT_BUS.addListener((ServerStoppedEvent event) -> Security.serverStopped());
        if (Features.STATS) {
            MinecraftForge.EVENT_BUS.addListener((ServerAboutToStartEvent event) -> NetStats.reset()); // a game can start several servers in a row
        }
        LOGGER.info("Aegis loaded ({})", Features.describe());
    }

    private void registerCommands(RegisterCommandsEvent event) {
        register(event.getDispatcher());
    }

    private static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal(MOD_ID)
                .requires(source -> source.hasPermission(2))
                .executes(ctx -> {
                    CommandSourceStack source = ctx.getSource();
                    source.sendSuccess(() -> Component.literal("Aegis modules: " + Features.describe()), false);
                    if (Features.COMPRESSION) {
                        source.sendSuccess(() -> Component.literal("Compression: " + NativeSupport.describe()), false);
                        source.sendSuccess(() -> Component.literal("Native contexts: " + NativeSupport.describeContexts()), false);
                    }
                    source.sendSuccess(() -> Component.literal("Limits: clientbound " + Limits.clientbound() + " B, serverbound (play) "
                            + Limits.serverboundPlay() + " B"), false);
                    for (String note : ModCompat.notes()) {
                        source.sendSuccess(() -> Component.literal(note), false);
                    }
                    return 1;
                })
                .then(stats()));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> stats() {
        return report("stats", StatsReport::overview)
                .then(report("sent", players -> StatsReport.packets(true)))
                .then(report("received", players -> StatsReport.packets(false)))
                .then(report("channels", players -> StatsReport.channels()))
                .then(report("blockentities", players -> StatsReport.blockEntities()))
                .then(report("players", StatsReport::players))
                .then(report("reset", players -> {
                    NetStats.reset();
                    return List.of("Network statistics start again at 0");
                }));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> report(String name, Function<Collection<ServerPlayer>, List<String>> lines) {
        return Commands.literal(name).executes(ctx -> {
            CommandSourceStack source = ctx.getSource();
            if (!Features.STATS) {
                source.sendFailure(Component.literal("Statistics are off (diagnostics.stats in config/aegis.properties)"));
                return 0;
            }
            for (String line : lines.apply(source.getServer().getPlayerList().getPlayers())) {
                source.sendSuccess(() -> Component.literal(line), false);
            }
            return 1;
        });
    }
}
