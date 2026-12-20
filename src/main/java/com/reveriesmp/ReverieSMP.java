package com.reveriesmp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

public final class ReverieSMP extends JavaPlugin {
    public static final String PREFIX = "&5&l[Reverie] &r&d";

    private DataStore store;
    private LoopManager loops;

    private static final LegacyComponentSerializer SER =
            LegacyComponentSerializer.builder().character('&').hexColors().build();
    private static ReverieSMP instance;

    public static ReverieSMP get() {
        return instance;
    }

    public static Component c(String s) {
        return SER.deserialize(s);
    }

    public static void msg(CommandSender to, String s) {
        to.sendMessage(c(PREFIX + s));
    }

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();
        store = new DataStore(this);
        store.load();
        loops = new LoopManager(this, store);

        getServer().getPluginManager().registerEvents(new Listeners(this, loops, store), this);

        Commands cmds = new Commands(this, loops, store);
        for (String name : new String[]{"trust", "untrust", "loopability", "loop"}) {
            PluginCommand pc = getCommand(name);
            if (pc != null) {
                pc.setExecutor(cmds);
                pc.setTabCompleter(cmds);
            }
        }

        loops.start();
        getServer().getScheduler().runTaskTimer(this, store::save, 20L * 300, 20L * 300);
        getLogger().info("ReverieSMP enabled.");
    }

    @Override
    public void onDisable() {
        if (loops != null) loops.shutdown();
        if (store != null) store.save();
    }
}
