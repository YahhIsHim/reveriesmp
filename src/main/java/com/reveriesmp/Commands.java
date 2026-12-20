package com.reveriesmp;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.*;

public final class Commands implements CommandExecutor, TabCompleter {
    private final ReverieSMP plugin;
    private final LoopManager lm;
    private final DataStore store;

    public Commands(ReverieSMP plugin, LoopManager lm, DataStore store) {
        this.plugin = plugin;
        this.lm = lm;
        this.store = store;
    }

    private OfflinePlayer find(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        return Bukkit.getOfflinePlayerIfCached(name);
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        switch (cmd.getName().toLowerCase()) {
            case "trust" -> trust(s, a, true);
            case "untrust" -> trust(s, a, false);
            case "loopability" -> {
                if (!(s instanceof Player p)) {
                    s.sendMessage("Players only.");
                    return true;
                }
                lm.use(p);
            }
            case "loop" -> loop(s, a);
        }
        return true;
    }

    private void trust(CommandSender s, String[] a, boolean add) {
        if (!(s instanceof Player p)) {
            s.sendMessage("Players only.");
            return;
        }
        if (a.length < 1) {
            ReverieSMP.msg(p, "&7Usage: &f/" + (add ? "trust" : "untrust") + " <player>");
            return;
        }
        OfflinePlayer t = find(a[0]);
        if (t == null) {
            ReverieSMP.msg(p, "&cI don't know a player called &f" + a[0] + "&c.");
            return;
        }
        if (t.getUniqueId().equals(p.getUniqueId())) {
            ReverieSMP.msg(p, "&7You already trust yourself.");
            return;
        }
        PlayerData d = store.get(p.getUniqueId());
        String name = t.getName() != null ? t.getName() : a[0];
        if (add) {
            if (!d.trusted.add(t.getUniqueId())) {
                ReverieSMP.msg(p, "&f" + name + " &7is already trusted.");
                return;
            }
            ReverieSMP.msg(p, "&a✦ &fYou now trust &a" + name + "&f. Your loop will ignore them.");
            Fx.soundTo(p, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1f, 1.6f);
        } else {
            if (!d.trusted.remove(t.getUniqueId())) {
                ReverieSMP.msg(p, "&f" + name + " &7wasn't on your trusted list.");
                return;
            }
            ReverieSMP.msg(p, "&c✖ &fYou no longer trust &c" + name + "&f.");
            Fx.soundTo(p, Sound.BLOCK_AMETHYST_BLOCK_BREAK, 1f, 0.8f);
        }
    }

    private void loop(CommandSender s, String[] a) {
        if (a.length == 0 || a[0].equalsIgnoreCase("info")) {
            info(s);
            return;
        }
        if (!s.hasPermission("reverie.admin")) {
            ReverieSMP.msg(s, "&cOnly operators can use that.");
            return;
        }
        String sub = a[0].toLowerCase();
        if (a.length < 2) {
            ReverieSMP.msg(s, "&7Usage: &f/loop " + sub + " <player>" + (sub.equals("set") ? " <loop>" : sub.endsWith("corrupt") ? " <amount>" : ""));
            return;
        }
        OfflinePlayer t = find(a[1]);
        if (t == null) {
            ReverieSMP.msg(s, "&cUnknown player &f" + a[1] + "&c.");
            return;
        }
        PlayerData d = store.get(t.getUniqueId());
        if (t.getName() != null) d.name = t.getName();
        switch (sub) {
            case "remove" -> {
                lm.setLoop(d, null, true);
                ReverieSMP.msg(s, "&7Removed &f" + d.name + "&7's loop.");
            }
            case "reroll" -> {
                LoopType n = lm.roll(d, false);
                lm.setLoop(d, n, true);
                ReverieSMP.msg(s, "&f" + d.name + " &7rerolled into &d" + (n == null ? "no loop" : n.display) + "&7.");
            }
            case "set" -> {
                if (a.length < 3) {
                    ReverieSMP.msg(s, "&7Usage: &f/loop set <player> <loop>");
                    return;
                }
                LoopType n = LoopType.parse(a[2]);
                if (n == null && !a[2].equalsIgnoreCase("none")) {
                    ReverieSMP.msg(s, "&cUnknown loop. Try: &f" + loopNames());
                    return;
                }
                lm.setLoop(d, n, true);
                ReverieSMP.msg(s, "&f" + d.name + " &7now has &d" + (n == null ? "no loop" : n.display) + "&7.");
            }
            case "corrupt", "uncorrupt" -> {
                if (a.length < 3) {
                    ReverieSMP.msg(s, "&7Usage: &f/loop " + sub + " <player> <amount>");
                    return;
                }
                double amt;
                try {
                    amt = Double.parseDouble(a[2].replace("%", ""));
                } catch (NumberFormatException ex) {
                    ReverieSMP.msg(s, "&cThat isn't a number.");
                    return;
                }
                lm.addCorruption(d.uuid, sub.equals("corrupt") ? Math.abs(amt) : -Math.abs(amt));
                ReverieSMP.msg(s, "&f" + d.name + "&7's corruption is now &d" + (int) d.corruption + "% &7(stage " + d.stage() + ").");
            }
            default -> ReverieSMP.msg(s, "&7Unknown subcommand. Try &f/loop info&7.");
        }
    }

    private String loopNames() {
        StringBuilder sb = new StringBuilder();
        for (LoopType t : LoopType.values()) sb.append(t.shortName()).append(", ");
        return sb + "none";
    }

    private void info(CommandSender s) {
        s.sendMessage(ReverieSMP.c("&8&m                                                  "));
        s.sendMessage(ReverieSMP.c("  &5&l✦ &d&lREVERIE LOOPS &5&l✦"));
        s.sendMessage(ReverieSMP.c("&8&m                                                  "));
        for (LoopType t : LoopType.values()) {
            s.sendMessage(ReverieSMP.c(" " + Fx.hex(t) + Fx.sym(t) + " &f&l" + t.display
                    + " &8(" + t.cooldownSec + "s cd, alt " + (t.altCooldownSec / 60) + "m)"));
            s.sendMessage(ReverieSMP.c("   &7" + t.info));
            s.sendMessage(ReverieSMP.c("   &6Alt: &e" + t.altInfo));
        }
        s.sendMessage(ReverieSMP.c(" &7◇ &f&lNo Loop &8(15%)"));
        s.sendMessage(ReverieSMP.c("   &7Shields, slight immunity to loops, but corruption builds faster."));
        s.sendMessage(ReverieSMP.c("&8&m                                                  "));
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        String last = a[a.length - 1].toLowerCase();
        switch (cmd.getName().toLowerCase()) {
            case "trust" -> {
                if (a.length == 1) for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
            }
            case "untrust" -> {
                if (a.length == 1 && s instanceof Player p) {
                    for (UUID u : store.get(p.getUniqueId()).trusted) {
                        OfflinePlayer o = Bukkit.getOfflinePlayer(u);
                        if (o.getName() != null) out.add(o.getName());
                    }
                }
            }
            case "loop" -> {
                if (a.length == 1) {
                    out.add("info");
                    if (s.hasPermission("reverie.admin")) out.addAll(List.of("remove", "reroll", "set", "uncorrupt", "corrupt"));
                } else if (s.hasPermission("reverie.admin")) {
                    if (a.length == 2) for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
                    else if (a.length == 3 && a[0].equalsIgnoreCase("set")) {
                        for (LoopType t : LoopType.values()) out.add(t.shortName());
                        out.add("none");
                    } else if (a.length == 3 && a[0].toLowerCase().endsWith("corrupt")) out.addAll(List.of("25", "50", "100"));
                }
            }
        }
        out.removeIf(x -> !x.toLowerCase().startsWith(last));
        return out;
    }
}
