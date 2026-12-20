package com.reveriesmp;

import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.*;

public final class LoopManager {
    private final ReverieSMP plugin;
    private final DataStore store;
    private final Random rng = new Random();

    // ---- runtime state (not persisted)
    private final Map<UUID, Deque<Snapshot>> history = new HashMap<>();
    private final Map<UUID, Long> frozenUntil = new HashMap<>();
    private final Map<UUID, Long> lockedUntil = new HashMap<>();
    private final Map<UUID, Long> pauseWeakUntil = new HashMap<>();
    private final List<Echo> echoList = new ArrayList<>();
    private final Map<UUID, Echo> mainEchoes = new HashMap<>();
    public final Map<UUID, UUID> redirect = new HashMap<>();   // stand -> target
    public final Set<UUID> ghosts = new HashSet<>();           // every stand we spawned
    private final Set<UUID> hidden = new HashSet<>();
    private final Set<UUID> unawareMobs = new HashSet<>();
    private final Map<UUID, BossBar> bars = new HashMap<>();
    private final Set<UUID> rewinding = new HashSet<>();
    public boolean echoDamage = false;
    private long tick = 0;

    private static final Set<String> NEUTRAL = Set.of("WATER", "MUNDANE", "THICK", "AWKWARD", "EMPTY");
    private static final Set<String> TIER2_CAPABLE = Set.of("SWIFTNESS", "HEALING", "HARMING", "POISON",
            "REGENERATION", "STRENGTH", "LEAPING", "TURTLE_MASTER", "SLOWNESS");

    record Snapshot(Location loc, double health, int food, float sat, int fire, List<PotionEffect> effects) {
    }

    private static final class EchoAction {
        final long due;
        final UUID victim;
        final double dmg;

        EchoAction(long due, UUID victim, double dmg) {
            this.due = due;
            this.victim = victim;
            this.dmg = dmg;
        }
    }

    public LoopManager(ReverieSMP plugin, DataStore store) {
        this.plugin = plugin;
        this.store = store;
    }

    // =====================================================================
    // lifecycle
    // =====================================================================
    public void start() {
        if (store.nextCycle <= 0) {
            store.nextCycle = System.currentTimeMillis() + cycleMs();
        }
        new BukkitRunnable() {
            @Override
            public void run() {
                tick++;
                if (tick % 2 == 0) recordSnapshots();
                tickEchoes();
                if (tick % 2 == 0) visualTick();
                if (tick % 5 == 0) updateBars();
                if (tick % 6 == 0) auraTick();
                if (tick % 10 == 0) actionBars();
                if (tick % 20 == 0) cycleCheck();
            }
        }.runTaskTimer(plugin, 1L, 1L);
        for (Player p : Bukkit.getOnlinePlayers()) onJoin(p);
    }

    public void shutdown() {
        for (Echo e : new ArrayList<>(echoList)) e.remove();
        echoList.clear();
        mainEchoes.clear();
        for (UUID id : new ArrayList<>(ghosts)) {
            Entity en = Bukkit.getEntity(id);
            if (en != null) en.remove();
        }
        ghosts.clear();
        redirect.clear();
        for (UUID id : unawareMobs) {
            Entity en = Bukkit.getEntity(id);
            if (en instanceof Mob m) m.setAware(true);
        }
        unawareMobs.clear();
        for (Player p : Bukkit.getOnlinePlayers()) {
            for (Player o : Bukkit.getOnlinePlayers()) p.showPlayer(plugin, o);
            p.removePotionEffect(PotionEffectType.INVISIBILITY);
            p.setInvulnerable(false);
            BossBar b = bars.get(p.getUniqueId());
            if (b != null) p.hideBossBar(b);
        }
        bars.clear();
    }

    private long cycleMs() {
        return (long) (plugin.getConfig().getDouble("cycle-minutes", 120) * 60_000L);
    }

    // =====================================================================
    // join / quit
    // =====================================================================
    public void onJoin(Player p) {
        PlayerData d = store.get(p.getUniqueId());
        d.name = p.getName();
        BossBar bar = BossBar.bossBar(ReverieSMP.c(" "), 1f, BossBar.Color.WHITE, BossBar.Overlay.NOTCHED_10);
        bars.put(p.getUniqueId(), bar);
        p.showBossBar(bar);
        for (UUID h : hidden) {
            Player hp = Bukkit.getPlayer(h);
            if (hp != null) p.hidePlayer(plugin, hp);
        }
    }

    public void onQuit(Player p) {
        UUID id = p.getUniqueId();
        removeEcho(id);
        history.remove(id);
        frozenUntil.remove(id);
        lockedUntil.remove(id);
        pauseWeakUntil.remove(id);
        rewinding.remove(id);
        bars.remove(id);
        if (hidden.remove(id)) {
            for (Player o : Bukkit.getOnlinePlayers()) o.showPlayer(plugin, p);
        }
        p.setInvulnerable(false);
    }

    public void clearStates(Player p) {
        UUID id = p.getUniqueId();
        frozenUntil.remove(id);
        lockedUntil.remove(id);
        pauseWeakUntil.remove(id);
        history.remove(id);
    }

    // =====================================================================
    // loop assignment
    // =====================================================================
    public LoopType roll(PlayerData d, boolean first) {
        double none = plugin.getConfig().getDouble("no-loop-chance", 0.15);
        LoopType[] all = LoopType.values();
        if (first) {
            if (rng.nextDouble() < none) return null;
            return all[rng.nextInt(all.length)];
        }
        LoopType prev = d.loop;
        if (prev == null) { // previous was "no loop" -> must get a real loop
            return all[rng.nextInt(all.length)];
        }
        if (rng.nextDouble() < none) return null;
        List<LoopType> pool = new ArrayList<>(Arrays.asList(all));
        pool.remove(prev);
        return pool.get(rng.nextInt(pool.size()));
    }

    public void setLoop(PlayerData d, LoopType t, boolean reveal) {
        d.loop = t;
        d.charge = 0;
        d.cooldownUntil = 0;
        d.cooldownTotal = 0;
        removeEcho(d.uuid);
        Player p = Bukkit.getPlayer(d.uuid);
        if (p != null && reveal) reveal(p, t);
    }

    public void reveal(Player p, LoopType result) {
        List<LoopType> all = Arrays.asList(LoopType.values());
        new BukkitRunnable() {
            int t = 0;

            @Override
            public void run() {
                if (!p.isOnline()) {
                    cancel();
                    return;
                }
                if (t < 24) {
                    LoopType r = all.get(rng.nextInt(all.size()));
                    Fx.title(p, Fx.hex(r) + Fx.sym(r) + " &f&l" + r.display.toUpperCase(), "&8rolling your loop...", 0, 300, 0);
                    p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 0.7f, 0.8f + t * 0.04f);
                    t += 2;
                    return;
                }
                cancel();
                Location l = p.getLocation();
                if (result == null) {
                    Fx.title(p, "&7◇ &f&lNO LOOP", "&8Shields unlocked  |  loop immunities  |  corruption builds faster", 200, 2600, 600);
                    Fx.sound(l, Sound.BLOCK_BEACON_DEACTIVATE, 1f, 1.2f);
                    p.getWorld().spawnParticle(Particle.CLOUD, l.clone().add(0, 1, 0), 40, 0.4, 0.8, 0.4, 0.05);
                } else {
                    Color c = Fx.color(result);
                    Fx.title(p, Fx.hex(result) + Fx.sym(result) + " &f&l" + result.display.toUpperCase() + " " + Fx.hex(result) + Fx.sym(result),
                            "&7" + result.info, 200, 3200, 700);
                    Fx.sound(l, Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
                    Fx.sound(l, Sound.BLOCK_BEACON_POWER_SELECT, 1f, 1.4f);
                    Fx.shockwave(l, 6, 10, c);
                    Fx.animate(30, 1, i -> {
                        if (!p.isOnline()) return;
                        Fx.helix(Fx.all(p.getWorld()), p.getLocation(), 1.0, 2.4, 2, i * 0.25, Particle.DUST, Fx.dust(c, 1.3f));
                        if (i == 0) p.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, p.getLocation().add(0, 1, 0), 60, 0.4, 0.8, 0.4, 0.3);
                    });
                }
            }
        }.runTaskTimer(plugin, 0L, 2L);
    }

    // =====================================================================
    // cycle
    // =====================================================================
    private void cycleCheck() {
        long now = System.currentTimeMillis();
        if (now < store.nextCycle) return;
        for (PlayerData d : store.all()) {
            setLoop(d, roll(d, false), true);
        }
        long ms = Math.max(60_000L, cycleMs());
        while (store.nextCycle <= now) store.nextCycle += ms;
        Bukkit.broadcast(ReverieSMP.c(ReverieSMP.PREFIX + "&d&lA new cycle begins &7- every loop has been reborn."));
        for (Player p : Bukkit.getOnlinePlayers()) {
            Fx.sound(p.getLocation(), Sound.BLOCK_END_PORTAL_SPAWN, 0.6f, 1.6f);
        }
        store.save();
    }

    // =====================================================================
    // corruption
    // =====================================================================
    public void addCorruption(UUID id, double delta) {
        PlayerData d = store.get(id);
        double max = plugin.getConfig().getDouble("corruption.max", 400);
        int before = d.stage();
        d.corruption = Math.max(0, Math.min(max, d.corruption + delta));
        int after = d.stage();
        double warnAt = plugin.getConfig().getDouble("corruption.warning-at", 360);
        if (d.corruption < warnAt) d.warned = false;
        Player p = Bukkit.getPlayer(id);
        if (p != null) {
            if (after > before && after < 4) {
                String[] cols = {"", "&#C77DFF", "&#9D4EDD", "&#FF3B3B"};
                Fx.title(p, cols[after] + "☠ CORRUPTION STAGE " + after, "&7Your loop grows unstable...", 200, 2600, 600);
                Fx.sound(p.getLocation(), Sound.ENTITY_ELDER_GUARDIAN_CURSE, 0.7f, 0.6f);
                Fx.sound(p.getLocation(), Sound.ENTITY_WARDEN_HEARTBEAT, 1f, 0.8f);
                Location l = p.getLocation();
                Fx.shockwave(l, 5, 12, Color.fromRGB(0x6A0DAD));
                p.getWorld().spawnParticle(Particle.SOUL, l.clone().add(0, 1, 0), 50, 0.5, 0.9, 0.5, 0.05);
                p.getWorld().spawnParticle(Particle.SQUID_INK, l.clone().add(0, 1, 0), 40, 0.5, 0.9, 0.5, 0.08);
            } else if (after < before) {
                Fx.title(p, "&#80DEEA✦ PURIFIED", "&7Corruption eased to stage " + after, 150, 1500, 500);
                Fx.sound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1f, 1.4f);
                p.getWorld().spawnParticle(Particle.END_ROD, p.getLocation().add(0, 1, 0), 40, 0.4, 0.8, 0.4, 0.05);
            }
            if (d.corruption >= warnAt && d.corruption < max && !d.warned) {
                d.warned = true;
                Fx.title(p, "&4&l☠ CORRUPTION CRITICAL ☠", "&c" + (int) d.corruption + "% - one more fall and you are lost", 100, 3000, 800);
                Fx.sound(p.getLocation(), Sound.ENTITY_WITHER_SPAWN, 0.5f, 0.5f);
            }
        }
        if (d.corruption >= max && delta > 0) {
            String cmd = plugin.getConfig().getString("corruption.stage4-command", "ban %player% Your loop has been fully corrupted.")
                    .replace("%player%", d.name);
            if (p != null) {
                Fx.sound(p.getLocation(), Sound.ENTITY_WITHER_DEATH, 0.8f, 0.7f);
                p.getWorld().spawnParticle(Particle.SOUL, p.getLocation().add(0, 1, 0), 120, 0.6, 1.0, 0.6, 0.15);
                p.getWorld().spawnParticle(Particle.SQUID_INK, p.getLocation().add(0, 1, 0), 120, 0.6, 1.0, 0.6, 0.2);
            }
            Bukkit.getScheduler().runTaskLater(plugin, () ->
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd), 20L);
            Bukkit.broadcast(ReverieSMP.c(ReverieSMP.PREFIX + "&4" + d.name + "&c has been consumed by corruption."));
        }
    }

    // =====================================================================
    // tick work
    // =====================================================================
    private void recordSnapshots() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerData d = store.get(p.getUniqueId());
            if (d.loop != LoopType.REVERSE || p.isDead() || rewinding.contains(p.getUniqueId())) continue;
            Deque<Snapshot> q = history.computeIfAbsent(p.getUniqueId(), k -> new ArrayDeque<>());
            q.addLast(new Snapshot(p.getLocation(), p.getHealth(), p.getFoodLevel(), p.getSaturation(),
                    p.getFireTicks(), new ArrayList<>(p.getActivePotionEffects())));
            while (q.size() > 20) q.removeFirst();
        }
    }

    private void tickEchoes() {
        if (echoList.isEmpty()) return;
        Iterator<Echo> it = echoList.iterator();
        while (it.hasNext()) {
            Echo e = it.next();
            if (!e.tickOne()) {
                e.remove();
                it.remove();
            }
        }
    }

    /** Frozen / locked / weakened visuals plus expiry handling. */
    private void visualTick() {
        long now = System.currentTimeMillis();
        double rot = tick * 0.25;
        Iterator<Map.Entry<UUID, Long>> it = frozenUntil.entrySet().iterator();
        while (it.hasNext()) {
            var en = it.next();
            Player p = Bukkit.getPlayer(en.getKey());
            if (en.getValue() <= now || p == null) {
                it.remove();
                if (p != null) {
                    p.sendActionBar(ReverieSMP.c("&a&l✦ &fTime flows again"));
                    Location l = p.getLocation().add(0, 1, 0);
                    p.getWorld().spawnParticle(Particle.END_ROD, l, 30, 0.4, 0.8, 0.4, 0.1);
                    Fx.sound(l, Sound.BLOCK_GLASS_BREAK, 0.8f, 1.6f);
                }
                continue;
            }
            Fx.Emitter e = Fx.all(p.getWorld());
            Location feet = p.getLocation();
            Fx.ring(e, feet.clone().add(0, 0.1, 0), 0.9, 14, rot, Particle.DUST, Fx.dust(Color.fromRGB(0xB3E5FC), 1.1f));
            Fx.ring(e, feet.clone().add(0, 2.3, 0), 0.5, 10, -rot * 1.4, Particle.DUST, Fx.dust(Color.fromRGB(0xB388FF), 1.0f));
            p.getWorld().spawnParticle(Particle.SNOWFLAKE, feet.clone().add(0, 1, 0), 3, 0.35, 0.7, 0.35, 0.0);
        }
        it = lockedUntil.entrySet().iterator();
        while (it.hasNext()) {
            var en = it.next();
            Player p = Bukkit.getPlayer(en.getKey());
            if (en.getValue() <= now || p == null) {
                it.remove();
                if (p != null) {
                    p.sendActionBar(ReverieSMP.c("&a&l✦ &fYou are free"));
                    Fx.sound(p.getLocation(), Sound.BLOCK_CHAIN_BREAK, 1f, 1.2f);
                }
                continue;
            }
            Fx.Emitter e = Fx.all(p.getWorld());
            Location mid = p.getLocation().add(0, 1.0, 0);
            Fx.ring(e, mid, 0.8, 12, rot, Particle.DUST, Fx.dust(Color.fromRGB(0xFF5252), 1.2f));
            Fx.ring(e, mid.clone().add(0, 0.5, 0), 0.8, 12, -rot, Particle.DUST, Fx.dust(Color.fromRGB(0xFF5252), 1.2f));
            p.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, mid, 3, 0.5, 0.7, 0.5, 0.2);
        }
        it = pauseWeakUntil.entrySet().iterator();
        while (it.hasNext()) {
            var en = it.next();
            Player p = Bukkit.getPlayer(en.getKey());
            if (en.getValue() <= now || p == null) {
                it.remove();
                if (p != null) {
                    Fx.sound(p.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, 1f, 1.5f);
                    Fx.shockwave(p.getLocation(), 4, 6, Color.fromRGB(0xB388FF));
                }
                continue;
            }
            Fx.Emitter e = Fx.all(p.getWorld());
            Fx.helix(e, p.getLocation(), 0.8, 2.2, 1.5, rot * 2, Particle.DUST, Fx.dust(Color.fromRGB(0xB388FF), 1.1f));
            p.getWorld().spawnParticle(Particle.ENCHANT, p.getLocation().add(0, 1, 0), 4, 0.5, 0.9, 0.5, 0.5);
        }
    }

    /** Ambient glow: ready loops shimmer, corrupted players leak darkness. */
    private void auraTick() {
        double rot = tick * 0.12;
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.isDead() || hidden.contains(p.getUniqueId())) continue;
            PlayerData d = store.get(p.getUniqueId());
            World w = p.getWorld();
            Location base = p.getLocation();
            if (d.loop != null && d.cooldownUntil <= now) {
                Color c = Fx.color(d.loop);
                for (int k = 0; k < 2; k++) {
                    double a = rot + k * Math.PI;
                    w.spawnParticle(Particle.DUST, base.clone().add(Math.cos(a) * 0.7, 0.1 + 0.05 * k, Math.sin(a) * 0.7), 1, 0, 0, 0, 0, Fx.dust(c, 0.9f));
                }
            }
            int stage = d.stage();
            if (stage >= 1) {
                Location mid = base.clone().add(0, 1, 0);
                w.spawnParticle(Particle.SOUL, mid, stage, 0.3, 0.7, 0.3, 0.01);
                w.spawnParticle(Particle.DUST, mid, stage * 2, 0.35, 0.8, 0.35, 0,
                        Fx.dust(stage >= 3 ? Color.fromRGB(0x8B0000) : Color.fromRGB(0x4A148C), 1.1f));
                if (stage >= 2) w.spawnParticle(Particle.SQUID_INK, mid, 1, 0.3, 0.8, 0.3, 0.01);
                if (stage >= 3) w.spawnParticle(Particle.SCULK_SOUL, mid, 1, 0.3, 0.8, 0.3, 0.02);
            }
        }
    }

    private void updateBars() {
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            BossBar bar = bars.get(p.getUniqueId());
            if (bar == null) continue;
            PlayerData d = store.get(p.getUniqueId());
            if (d.loop == null) {
                bar.name(ReverieSMP.c("&7◇ &fNo Loop &8| &7shields unlocked"));
                bar.progress(1f);
                bar.color(BossBar.Color.WHITE);
                continue;
            }
            String col = Fx.hex(d.loop);
            String head = col + Fx.sym(d.loop) + " &f&l" + d.loop.display.toUpperCase();
            long rem = d.cooldownUntil - now;
            if (rem > 0) {
                long total = Math.max(d.cooldownTotal, rem);
                bar.name(ReverieSMP.c(head + " &8| &c" + fmt(rem)));
                bar.progress((float) Math.max(0, Math.min(1, 1.0 - (double) rem / total)));
            } else {
                boolean alt = altReady(p, d);
                bar.name(ReverieSMP.c(head + " &8| &a&lREADY" + (alt ? " &8| &6&l✦ ALT" : "")));
                bar.progress(1f);
            }
            bar.color(switch (d.loop) {
                case REVERSE -> BossBar.Color.BLUE;
                case FORWARD -> BossBar.Color.YELLOW;
                case PAUSE -> BossBar.Color.PURPLE;
                case REPEAT -> BossBar.Color.GREEN;
                case ALTER -> BossBar.Color.PINK;
                case STOP -> BossBar.Color.RED;
            });
        }
    }

    private void actionBars() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerData d = store.get(p.getUniqueId());
            if (isFrozen(p) || isLocked(p)) continue;
            StringBuilder sb = new StringBuilder();
            if (d.loop != null && d.loop.chargeNeeded() > 0) {
                double f = d.charge / d.loop.chargeNeeded();
                sb.append("&6ALT ").append(Fx.bar(f, 10, "&e", "&8")).append(" &f").append((int) (f * 100)).append("%");
            }
            if (d.corruption > 0) {
                if (sb.length() > 0) sb.append("   ");
                String[] cols = {"&d", "&d", "&5", "&c", "&4"};
                double max = plugin.getConfig().getDouble("corruption.max", 400);
                sb.append(cols[d.stage()]).append("☠ ").append(Fx.bar(d.corruption / max, 8, cols[d.stage()], "&8"))
                        .append(" &f").append((int) d.corruption).append("% &7S").append(d.stage());
            }
            if (sb.length() > 0) p.sendActionBar(ReverieSMP.c(sb.toString()));
        }
    }

    // =====================================================================
    // state queries
    // =====================================================================
    public boolean isFrozen(Player p) {
        Long t = frozenUntil.get(p.getUniqueId());
        return t != null && t > System.currentTimeMillis();
    }

    public boolean isLocked(Player p) {
        Long t = lockedUntil.get(p.getUniqueId());
        return t != null && t > System.currentTimeMillis();
    }

    public boolean isPauseWeak(Player p) {
        Long t = pauseWeakUntil.get(p.getUniqueId());
        return t != null && t > System.currentTimeMillis();
    }

    /** Loopless players below stage 3 have "slight immunity" to loop abilities. */
    public boolean isImmune(Player p) {
        PlayerData d = store.get(p.getUniqueId());
        return d.loop == null && d.stage() < 3;
    }

    private boolean altReady(Player p, PlayerData d) {
        if (d.loop == null) return false;
        return switch (d.loop) {
            case REVERSE -> false;
            case FORWARD, REPEAT, STOP -> d.charge >= d.loop.chargeNeeded();
            case PAUSE -> p.getHealth() <= 4.0;
            case ALTER -> missingArmor(p);
        };
    }

    private boolean missingArmor(Player p) {
        for (ItemStack it : p.getInventory().getArmorContents()) {
            if (it == null || it.getType() == Material.AIR) return true;
        }
        return false;
    }

    public void addCharge(Player p, double amount) {
        PlayerData d = store.get(p.getUniqueId());
        if (d.loop == null || d.loop.chargeNeeded() <= 0) return;
        double need = d.loop.chargeNeeded();
        if (d.charge >= need) return;
        d.charge = Math.min(need, d.charge + amount);
        if (d.charge >= need) {
            Fx.title(p, Fx.hex(d.loop) + "✦ ALT CHARGED", "&7Use &f/loopability &7to unleash it", 100, 1200, 300);
            Fx.sound(p.getLocation(), Sound.BLOCK_BEACON_POWER_SELECT, 1f, 1.6f);
            Fx.sound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.5f);
            Fx.shockwave(p.getLocation(), 3, 8, Fx.color(d.loop));
            p.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, p.getLocation().add(0, 1, 0), 40, 0.4, 0.8, 0.4, 0.25);
        }
    }

    private boolean isTrusted(PlayerData owner, Player o) {
        return owner.trusted.contains(o.getUniqueId());
    }

    private Player nearestTarget(Player p, double range) {
        PlayerData d = store.get(p.getUniqueId());
        Player best = null;
        double bd = range * range;
        for (Player o : p.getWorld().getPlayers()) {
            if (o.equals(p) || o.getGameMode() == GameMode.SPECTATOR || isTrusted(d, o)) continue;
            double dist = o.getLocation().distanceSquared(p.getLocation());
            if (dist < bd) {
                bd = dist;
                best = o;
            }
        }
        return best;
    }

    public static String fmt(long ms) {
        long s = (ms + 999) / 1000;
        return (s / 60) + ":" + String.format("%02d", s % 60);
    }

    private void setCooldown(PlayerData d, int sec) {
        d.cooldownUntil = System.currentTimeMillis() + sec * 1000L;
        d.cooldownTotal = sec * 1000L;
    }

    // =====================================================================
    // using the ability
    // =====================================================================
    public void use(Player p) {
        PlayerData d = store.get(p.getUniqueId());
        if (d.loop == null) {
            ReverieSMP.msg(p, "&7You have no loop this cycle.");
            Fx.soundTo(p, Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 0.6f);
            return;
        }
        if (isFrozen(p) || isLocked(p) || rewinding.contains(p.getUniqueId())) {
            p.sendActionBar(ReverieSMP.c("&c&l✖ &7You cannot act right now"));
            return;
        }
        long now = System.currentTimeMillis();
        if (d.cooldownUntil > now) {
            p.sendActionBar(ReverieSMP.c(Fx.hex(d.loop) + Fx.sym(d.loop) + " &7recharging &8- &f" + fmt(d.cooldownUntil - now)));
            Fx.soundTo(p, Sound.BLOCK_NOTE_BLOCK_BASS, 0.8f, 0.5f);
            return;
        }
        boolean alt = altReady(p, d);
        int stage = d.stage();
        if (stage >= 1 && rng.nextDouble() < stage * 0.25) {
            fizzle(p);
            setCooldown(d, d.loop.cooldownSec);
            return;
        }
        double dur = Math.max(0.5, d.loop.durationSec - 0.5 * stage);
        boolean ok = switch (d.loop) {
            case REVERSE -> reverse(p, d);
            case FORWARD -> alt ? frenzy(p, dur) : forward(p, d, dur);
            case PAUSE -> alt ? absoluteZero(p, d, dur) : pause(p, d, dur);
            case REPEAT -> alt ? mimic(p, d, dur) : repeat(p, d, dur);
            case ALTER -> alt ? vanish(p, dur) : alter(p, d, dur);
            case STOP -> stop(p, d, alt, dur);
        };
        if (!ok) return;
        if (alt) {
            d.charge = 0;
            setCooldown(d, d.loop.altCooldownSec);
        } else {
            setCooldown(d, d.loop.cooldownSec);
        }
    }

    private void fizzle(Player p) {
        Location l = p.getLocation().add(0, 1, 0);
        p.getWorld().spawnParticle(Particle.SQUID_INK, l, 30, 0.4, 0.7, 0.4, 0.03);
        p.getWorld().spawnParticle(Particle.SMOKE, l, 30, 0.4, 0.7, 0.4, 0.03);
        p.getWorld().spawnParticle(Particle.SOUL, l, 10, 0.3, 0.6, 0.3, 0.02);
        Fx.sound(l, Sound.BLOCK_FIRE_EXTINGUISH, 1f, 0.6f);
        Fx.sound(l, Sound.ENTITY_WITHER_AMBIENT, 0.4f, 0.5f);
        p.sendActionBar(ReverieSMP.c("&5&l☠ &dYour loop faltered..."));
    }

    // ------------------------------------------------------------------ REVERSE
    private boolean reverse(Player p, PlayerData d) {
        Deque<Snapshot> q = history.get(p.getUniqueId());
        if (q == null || q.size() < 3) {
            ReverieSMP.msg(p, "&7Not enough time has passed to rewind yet.");
            return false;
        }
        Location start = p.getLocation().clone();
        // loopless immunity: 25% cancel if within 2 blocks
        for (Player o : p.getWorld().getPlayers()) {
            if (o.equals(p) || !isImmune(o) || isTrusted(d, o)) continue;
            if (o.getLocation().distanceSquared(start) <= 4 && rng.nextDouble() < 0.25) {
                fizzle(p);
                o.sendActionBar(ReverieSMP.c("&f&l✦ &7You resisted a Reverse Loop"));
                Fx.sound(o.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1f, 1.4f);
                o.getWorld().spawnParticle(Particle.END_ROD, o.getLocation().add(0, 1, 0), 30, 0.4, 0.8, 0.4, 0.1);
                return true;
            }
        }
        List<Snapshot> list = new ArrayList<>(q);
        Collections.reverse(list); // newest -> oldest
        q.clear();
        UUID id = p.getUniqueId();
        rewinding.add(id);
        boolean wasInv = p.isInvulnerable();
        p.setInvulnerable(true);
        Fx.title(p, "&#00E5FF« REWIND «", "&72 seconds ago...", 0, 700, 300);
        Fx.sound(start, Sound.BLOCK_BEACON_DEACTIVATE, 1.3f, 1.5f);
        Fx.sound(start, Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, 1f, 1.2f);
        Color cyan = Fx.color(LoopType.REVERSE);
        start.getWorld().spawnParticle(Particle.REVERSE_PORTAL, start.clone().add(0, 1, 0), 80, 0.4, 0.9, 0.4, 0.4);
        Fx.shockwave(start, 4, 6, cyan);
        new BukkitRunnable() {
            int idx = 0;

            @Override
            public void run() {
                if (!p.isOnline()) {
                    rewinding.remove(id);
                    cancel();
                    return;
                }
                Fx.Emitter em = Fx.all(p.getWorld());
                for (int k = 0; k < 2 && idx < list.size(); k++, idx++) {
                    Location from = p.getLocation().add(0, 1, 0);
                    Snapshot s = list.get(idx);
                    p.teleport(s.loc());
                    Location to = p.getLocation().add(0, 1, 0);
                    if (from.getWorld() == to.getWorld()) {
                        Fx.line(em, from, to, 0.3, Particle.DUST, Fx.dust(cyan, 1.2f));
                        Fx.line(em, from, to, 0.9, Particle.REVERSE_PORTAL, null);
                    }
                    p.getWorld().spawnParticle(Particle.REVERSE_PORTAL, to, 14, 0.3, 0.7, 0.3, 0.3);
                }
                p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 0.6f + idx * 0.06f);
                if (idx >= list.size()) {
                    cancel();
                    Snapshot last = list.get(list.size() - 1);
                    restoreVitals(p, last);
                    p.setInvulnerable(wasInv);
                    rewinding.remove(id);
                    Location end = p.getLocation();
                    Fx.sound(end, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 0.7f);
                    Fx.sound(end, Sound.BLOCK_BEACON_ACTIVATE, 1f, 1.8f);
                    p.getWorld().spawnParticle(Particle.END_ROD, end.clone().add(0, 1, 0), 70, 0.3, 0.8, 0.3, 0.35);
                    Fx.shockwave(end, 5, 8, cyan);
                }
            }
        }.runTaskTimer(plugin, 0L, 1L);
        return true;
    }

    private void restoreVitals(Player p, Snapshot s) {
        p.setHealth(Math.max(1.0, Math.min(s.health(), p.getMaxHealth())));
        p.setFoodLevel(s.food());
        p.setSaturation(s.sat());
        p.setFireTicks(s.fire());
        p.setFallDistance(0);
        p.setVelocity(new Vector());
        for (PotionEffect ef : new ArrayList<>(p.getActivePotionEffects())) p.removePotionEffect(ef.getType());
        for (PotionEffect ef : s.effects()) p.addPotionEffect(ef);
    }

    /** Alt: called when a Reverse player takes a fatal hit. */
    public boolean tryRevive(Player p, org.bukkit.event.entity.EntityDamageEvent e) {
        PlayerData d = store.get(p.getUniqueId());
        if (d.loop != LoopType.REVERSE || rewinding.contains(p.getUniqueId())) return false;
        if (d.cooldownUntil > System.currentTimeMillis()) return false;
        if (p.getInventory().getItemInMainHand().getType() == Material.TOTEM_OF_UNDYING
                || p.getInventory().getItemInOffHand().getType() == Material.TOTEM_OF_UNDYING) return false;
        int stage = d.stage();
        if (stage >= 1 && rng.nextDouble() < stage * 0.25) return false; // corruption: the revive faltered
        Deque<Snapshot> q = history.get(p.getUniqueId());
        Snapshot s = q == null ? null : q.peekFirst();
        e.setCancelled(true);
        double hp = s != null ? Math.max(8.0, s.health()) : 10.0;
        p.setHealth(Math.min(hp, p.getMaxHealth()));
        if (s != null) {
            p.setFoodLevel(s.food());
            p.setSaturation(s.sat());
            for (PotionEffect ef : new ArrayList<>(p.getActivePotionEffects())) p.removePotionEffect(ef.getType());
            for (PotionEffect ef : s.effects()) p.addPotionEffect(ef);
        }
        p.setFireTicks(0);
        p.setFallDistance(0);
        p.addPotionEffect(new PotionEffect(PotionEffectType.RESISTANCE, 60, 4, false, false, true));
        p.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 80, 1, false, false, true));
        d.charge = 0;
        setCooldown(d, d.loop.altCooldownSec);
        if (q != null) q.clear();

        Location l = p.getLocation();
        Color cyan = Fx.color(LoopType.REVERSE);
        Fx.title(p, "&#00E5FF« &f&lDEATH REVERSED &#00E5FF«", "&7Time folded back - you live", 0, 1800, 500);
        Fx.sound(l, Sound.ITEM_TOTEM_USE, 1f, 1.2f);
        Fx.sound(l, Sound.BLOCK_BEACON_DEACTIVATE, 1.5f, 1.8f);
        Fx.sound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 0.5f);
        p.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, l.clone().add(0, 1, 0), 80, 0.4, 0.9, 0.4, 0.4);
        p.getWorld().spawnParticle(Particle.REVERSE_PORTAL, l.clone().add(0, 1, 0), 120, 0.5, 1.0, 0.5, 0.5);
        Fx.shockwave(l, 8, 12, cyan);
        Fx.animate(24, 1, i -> {
            if (!p.isOnline()) return;
            Location b = p.getLocation();
            Fx.helix(Fx.all(p.getWorld()), b, 1.1 - i * 0.02, 2.6, 2, -i * 0.35, Particle.DUST, Fx.dust(cyan, 1.4f));
        });
        return true;
    }

    // ------------------------------------------------------------------ FORWARD
    private Location forwardTarget(Player p) {
        double range = plugin.getConfig().getDouble("abilities.forward-range", 25);
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection();
        RayTraceResult r = p.getWorld().rayTraceBlocks(eye, dir, range, FluidCollisionMode.NEVER, true);
        Location t;
        if (r != null && r.getHitPosition() != null) {
            t = r.getHitPosition().subtract(dir.clone().multiply(0.6)).toLocation(p.getWorld());
        } else {
            t = eye.clone().add(dir.clone().multiply(range));
        }
        t.subtract(0, 1.62, 0);
        for (int i = 0; i < 4 && !(t.getBlock().isPassable() && t.clone().add(0, 1, 0).getBlock().isPassable()); i++) {
            t.add(0, 1, 0);
        }
        t.setYaw(p.getLocation().getYaw());
        t.setPitch(p.getLocation().getPitch());
        return t;
    }

    private boolean forward(Player p, PlayerData d, double dur) {
        Location from = p.getLocation().clone();
        Location tgt = forwardTarget(p);
        Color gold = Fx.color(LoopType.FORWARD);
        int slow = (int) (dur * 20);
        for (Entity en : p.getNearbyEntities(3, 3, 3)) {
            if (!(en instanceof Player o) || o.getGameMode() == GameMode.SPECTATOR || isTrusted(d, o)) continue;
            if (o.getLocation().distanceSquared(from) > 9 || isImmune(o)) continue;
            o.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, slow, 1, false, true, true));
            o.sendActionBar(ReverieSMP.c("&#FFC400» &7A Forward Loop drags at your legs"));
        }
        Fx.title(p, "&#FFC400» DASH »", "&7Hold your aim...", 0, 500, 200);
        Fx.sound(from, Sound.BLOCK_BEACON_POWER_SELECT, 1f, 1.7f);
        Fx.sound(from, Sound.ENTITY_EVOKER_CAST_SPELL, 1f, 1.5f);
        Fx.shockwave(from, 3, 6, gold);
        Fx.Emitter me = Fx.only(p);
        Location mark = tgt.clone().add(0, 0.1, 0);
        Fx.animate(10, 1, i -> {
            double r = 1.3 * (1 - i / 10.0) + 0.25;
            Fx.ring(me, mark, r, 24, i * 0.4, Particle.DUST, Fx.dust(gold, 1.2f));
            Fx.ring(me, mark, r + 0.45, 24, -i * 0.4, Particle.END_ROD, null);
            Fx.beam(me, mark, 2.2, 0.3, Particle.END_ROD, null);
            p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 0.6f, 0.8f + i * 0.08f);
        });
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline() || p.isDead()) return;
            Location now = p.getLocation();
            Location dest = tgt.clone();
            dest.setYaw(now.getYaw());
            dest.setPitch(now.getPitch());
            World w = p.getWorld();
            Fx.Emitter em = Fx.all(w);
            if (now.getWorld() == dest.getWorld()) {
                Fx.line(em, now.clone().add(0, 1, 0), dest.clone().add(0, 1, 0), 0.25, Particle.DUST, Fx.dust(gold, 1.5f));
                Fx.line(em, now.clone().add(0, 1, 0), dest.clone().add(0, 1, 0), 0.7, Particle.ELECTRIC_SPARK, null);
            }
            w.spawnParticle(Particle.END_ROD, now.clone().add(0, 1, 0), 40, 0.3, 0.8, 0.3, 0.25);
            p.teleport(dest);
            p.setFallDistance(0);
            w.spawnParticle(Particle.FLAME, dest.clone().add(0, 1, 0), 40, 0.3, 0.8, 0.3, 0.12);
            w.spawnParticle(Particle.END_ROD, dest.clone().add(0, 1, 0), 40, 0.3, 0.8, 0.3, 0.3);
            Fx.shockwave(dest, 3, 6, gold);
            Fx.sound(now, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1.6f);
            Fx.sound(dest, Sound.ITEM_TRIDENT_RIPTIDE_1, 1f, 1.3f);
            Fx.sound(dest, Sound.ENTITY_GENERIC_EXPLODE, 0.3f, 1.8f);
        }, 10L);
        return true;
    }

    private boolean frenzy(Player p, double dur) {
        int ticks = (int) (dur * 20);
        Color gold = Fx.color(LoopType.FORWARD);
        p.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, ticks, 3, false, false, true));
        p.addPotionEffect(new PotionEffect(PotionEffectType.HASTE, ticks, 4, false, false, true));
        Location l = p.getLocation();
        Fx.title(p, "&#FFC400&l» SPEED FRENZY »", "&7Everything slows around you", 0, (int) (dur * 700), 300);
        Fx.sound(l, Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 0.5f, 2f);
        Fx.sound(l, Sound.BLOCK_BEACON_POWER_SELECT, 1f, 2f);
        Fx.sound(l, Sound.ENTITY_BREEZE_WIND_BURST, 1f, 1f);
        Fx.shockwave(l, 6, 8, gold);
        p.getWorld().spawnParticle(Particle.FLASH, l.clone().add(0, 1, 0), 1);
        Fx.animate(ticks, 1, i -> {
            if (!p.isOnline()) return;
            Location b = p.getLocation().add(0, 1, 0);
            p.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, b, 8, 0.5, 0.8, 0.5, 0.2);
            p.getWorld().spawnParticle(Particle.DUST, b, 5, 0.4, 0.8, 0.4, 0, Fx.dust(gold, 1.3f));
            if (i % 2 == 0) p.getWorld().spawnParticle(Particle.END_ROD, p.getLocation().add(0, 0.2, 0), 2, 0.1, 0.0, 0.1, 0.0);
            if (i % 6 == 0) Fx.helix(Fx.all(p.getWorld()), p.getLocation(), 0.8, 2.0, 1.5, i * 0.5, Particle.DUST, Fx.dust(gold, 1f));
        });
        return true;
    }

    // ------------------------------------------------------------------ PAUSE
    private boolean pause(Player p, PlayerData d, double dur) {
        long until = System.currentTimeMillis() + (long) (dur * 1000);
        int ticks = (int) (dur * 20);
        double radius = plugin.getConfig().getDouble("abilities.pause-radius", 100);
        Location c = p.getLocation();
        Color violet = Fx.color(LoopType.PAUSE);
        pauseWeakUntil.put(p.getUniqueId(), until);
        for (Player o : p.getWorld().getPlayers()) {
            if (o.equals(p) || o.getGameMode() == GameMode.SPECTATOR || isTrusted(d, o)) continue;
            if (o.getLocation().distanceSquared(c) > radius * radius) continue;
            Fx.soundTo(o, Sound.BLOCK_BEACON_DEACTIVATE, 1f, 0.5f);
            if (isImmune(o)) {
                o.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, ticks, 4, false, true, true));
                o.addPotionEffect(new PotionEffect(PotionEffectType.MINING_FATIGUE, ticks, 2, false, true, true));
                Fx.title(o, "&#B388FF❄ TIME SLOWS", "&7You resist the stillness", 0, (int) (dur * 700), 300);
            } else {
                frozenUntil.put(o.getUniqueId(), until);
                Fx.title(o, "&#B388FF&l❄ FROZEN IN TIME", "&7" + p.getName() + " stopped the world", 0, (int) (dur * 700), 300);
            }
        }
        List<Mob> frozenMobs = new ArrayList<>();
        for (Entity en : p.getNearbyEntities(radius, 64, radius)) {
            if (en instanceof Mob m && m.isAware()) {
                m.setAware(false);
                unawareMobs.add(m.getUniqueId());
                frozenMobs.add(m);
            }
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            for (Mob m : frozenMobs) {
                if (m.isValid()) m.setAware(true);
                unawareMobs.remove(m.getUniqueId());
            }
        }, ticks);
        Fx.title(p, "&#B388FF&l❄ TIME STOPPED", "&7" + String.format("%.1f", dur) + " seconds  |  you are weakened", 0, (int) (dur * 700), 300);
        Fx.sound(c, Sound.BLOCK_BEACON_DEACTIVATE, 2f, 0.5f);
        Fx.sound(c, Sound.ENTITY_WARDEN_SONIC_BOOM, 0.6f, 0.7f);
        Fx.sound(c, Sound.BLOCK_END_PORTAL_SPAWN, 0.4f, 1.8f);
        Fx.shockwave(c, 30, 16, violet);
        Bukkit.getScheduler().runTaskLater(plugin, () -> Fx.shockwave(c, 22, 14, Color.WHITE), 4L);
        p.getWorld().spawnParticle(Particle.FLASH, c.clone().add(0, 1, 0), 1);
        p.getWorld().spawnParticle(Particle.END_ROD, c.clone().add(0, 1, 0), 120, 0.3, 0.3, 0.3, 0.6);
        p.getWorld().spawnParticle(Particle.SONIC_BOOM, c.clone().add(0, 1, 0), 1);
        return true;
    }

    private boolean absoluteZero(Player p, PlayerData d, double dur) {
        int ticks = (int) (dur * 20);
        double R = plugin.getConfig().getDouble("abilities.pause-alt-radius", 10);
        Location center = p.getLocation().clone();
        World w = center.getWorld();
        Color violet = Fx.color(LoopType.PAUSE);
        Fx.title(p, "&#B388FF&l❄ ABSOLUTE ZERO", "&7Nothing moves within " + (int) R + " blocks", 0, (int) (dur * 700), 300);
        Fx.sound(center, Sound.ENTITY_WARDEN_SONIC_BOOM, 1f, 0.5f);
        Fx.sound(center, Sound.ENTITY_PLAYER_HURT_FREEZE, 1f, 0.5f);
        Fx.sound(center, Sound.BLOCK_BEACON_DEACTIVATE, 2f, 0.4f);
        Fx.shockwave(center, R, 10, violet);
        w.spawnParticle(Particle.FLASH, center.clone().add(0, 1, 0), 1);
        Fx.Emitter em = Fx.all(w);
        Fx.animate(ticks, 2, i -> {
            double r = R * Math.min(1.0, (i + 2) / 12.0);
            Fx.sphere(em, center.clone().add(0, 0.5, 0), r, 150, i * 0.04, Particle.DUST, Fx.dust(violet, 1.2f));
            Fx.sphere(em, center.clone().add(0, 0.5, 0), r, 40, -i * 0.05, Particle.SNOWFLAKE, null);
            Fx.ring(em, center.clone().add(0, 0.1, 0), r, (int) (r * 10), i * 0.1, Particle.END_ROD, null);
            for (Entity en : w.getNearbyEntities(center, R, R, R)) {
                if (!(en instanceof LivingEntity le) || en.equals(p) || en instanceof ArmorStand) continue;
                if (en.getLocation().distanceSquared(center) > r * r) continue;
                if (le instanceof Player o) {
                    if (isTrusted(d, o) || o.getGameMode() == GameMode.SPECTATOR) continue;
                    o.addPotionEffect(new PotionEffect(PotionEffectType.MINING_FATIGUE, 10, 3, false, true, true));
                    if (i % 10 == 0) o.sendActionBar(ReverieSMP.c("&#B388FF❄ &7The air is frozen solid"));
                }
                le.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 10, 3, false, true, true));
                w.spawnParticle(Particle.SNOWFLAKE, le.getLocation().add(0, 1, 0), 3, 0.3, 0.6, 0.3, 0);
            }
        });
        return true;
    }

    // ------------------------------------------------------------------ REPEAT
    private boolean repeat(Player p, PlayerData d, double dur) {
        removeEcho(p.getUniqueId());
        Color green = Fx.color(LoopType.REPEAT);
        ArmorStand s = spawnStand(p, p, true);
        Echo e = new Echo(p, p, s, tick + (long) (dur * 20), false, green);
        echoList.add(e);
        mainEchoes.put(p.getUniqueId(), e);
        Location l = p.getLocation();
        Fx.title(p, "&#69F0AE❖ ECHO SUMMONED", "&7It copies you one second late", 0, 900, 300);
        Fx.sound(l, Sound.ENTITY_ILLUSIONER_PREPARE_MIRROR, 1f, 1.2f);
        Fx.sound(l, Sound.BLOCK_AMETHYST_CLUSTER_PLACE, 1f, 1.5f);
        Fx.shockwave(l, 3, 6, green);
        p.getWorld().spawnParticle(Particle.END_ROD, l.clone().add(0, 1, 0), 50, 0.4, 0.9, 0.4, 0.15);
        return true;
    }

    private boolean mimic(Player p, PlayerData d, double dur) {
        Player t = nearestTarget(p, plugin.getConfig().getDouble("abilities.target-range", 40));
        if (t == null) {
            ReverieSMP.msg(p, "&7No untrusted player in range to mimic.");
            return false;
        }
        Color green = Fx.color(LoopType.REPEAT);
        ArmorStand s = spawnStand(t, t, false);
        redirect.put(s.getUniqueId(), t.getUniqueId());
        Echo e = new Echo(p, t, s, tick + (long) (dur * 20), true, Color.fromRGB(0xFF5252));
        echoList.add(e);
        Fx.title(p, "&#69F0AE❖ MIMIC LINK", "&7Hurt the echo - " + t.getName() + " feels it", 0, 1200, 300);
        t.sendActionBar(ReverieSMP.c("&#69F0AE❖ &7A shadow of you has appeared..."));
        Fx.sound(p.getLocation(), Sound.ENTITY_ILLUSIONER_PREPARE_MIRROR, 1f, 0.7f);
        Fx.sound(t.getLocation(), Sound.ENTITY_WARDEN_HEARTBEAT, 1f, 1f);
        Fx.line(Fx.all(p.getWorld()), p.getLocation().add(0, 1, 0), s.getLocation().add(0, 1, 0), 0.4, Particle.DUST, Fx.dust(green, 1.3f));
        Fx.shockwave(t.getLocation(), 3, 6, Color.fromRGB(0xFF5252));
        return true;
    }

    public void recordSwing(Player p) {
        Echo e = mainEchoes.get(p.getUniqueId());
        if (e != null) e.actions.addLast(new EchoAction(tick + 20, null, 0));
    }

    public void recordAttack(Player p, Entity victim, double dmg) {
        Echo e = mainEchoes.get(p.getUniqueId());
        if (e != null) e.actions.addLast(new EchoAction(tick + 20, victim.getUniqueId(), dmg));
    }

    private void removeEcho(UUID owner) {
        Echo main = mainEchoes.remove(owner);
        if (main != null) {
            main.remove();
            echoList.remove(main);
        }
        Iterator<Echo> it = echoList.iterator();
        while (it.hasNext()) {
            Echo e = it.next();
            if (e.owner.getUniqueId().equals(owner)) {
                e.remove();
                it.remove();
            }
        }
    }

    private ArmorStand spawnStand(Player skinOf, LivingEntity gearFrom, boolean invulnerable) {
        ArmorStand s = skinOf.getWorld().spawn(skinOf.getLocation(), ArmorStand.class, as -> {
            as.setArms(true);
            as.setBasePlate(false);
            as.setGravity(false);
            as.setInvulnerable(invulnerable);
            as.setSilent(true);
            as.setPersistent(false);
            as.setCanPickupItems(false);
            EntityEquipment eq = as.getEquipment();
            EntityEquipment src = gearFrom.getEquipment();
            if (eq != null && src != null) {
                if (src.getChestplate() != null) eq.setChestplate(src.getChestplate().clone());
                if (src.getLeggings() != null) eq.setLeggings(src.getLeggings().clone());
                if (src.getBoots() != null) eq.setBoots(src.getBoots().clone());
                if (src.getItemInMainHand().getType() != Material.AIR) eq.setItemInMainHand(src.getItemInMainHand().clone());
                if (src.getItemInOffHand().getType() != Material.AIR) eq.setItemInOffHand(src.getItemInOffHand().clone());
                ItemStack head = new ItemStack(Material.PLAYER_HEAD);
                SkullMeta meta = (SkullMeta) head.getItemMeta();
                meta.setOwningPlayer(skinOf);
                head.setItemMeta(meta);
                eq.setHelmet(head);
            }
        });
        ghosts.add(s.getUniqueId());
        return s;
    }

    private final class Echo {
        final Player owner;
        final LivingEntity follow;
        final ArmorStand stand;
        final long end;
        final boolean redirectMode;
        final Color color;
        final ArrayDeque<Location> trail = new ArrayDeque<>();
        final ArrayDeque<EchoAction> actions = new ArrayDeque<>();

        Echo(Player owner, LivingEntity follow, ArmorStand stand, long end, boolean redirectMode, Color color) {
            this.owner = owner;
            this.follow = follow;
            this.stand = stand;
            this.end = end;
            this.redirectMode = redirectMode;
            this.color = color;
        }

        boolean tickOne() {
            if (tick >= end || !owner.isOnline() || !stand.isValid() || !follow.isValid()) return false;
            trail.addLast(follow.getLocation());
            if (trail.size() > 21) trail.removeFirst();
            Location l = trail.peekFirst();
            if (l != null) stand.teleport(l);
            EchoAction a;
            while ((a = actions.peekFirst()) != null && a.due <= tick) {
                actions.removeFirst();
                stand.swingMainHand();
                if (a.victim != null) strike(a);
            }
            if (tick % 2 == 0) {
                Location m = stand.getLocation().add(0, 1, 0);
                World w = stand.getWorld();
                w.spawnParticle(Particle.DUST, m, 3, 0.25, 0.6, 0.25, 0, Fx.dust(color, 1.1f));
                w.spawnParticle(Particle.ENCHANT, m, 2, 0.3, 0.7, 0.3, 0.4);
                if (redirectMode) w.spawnParticle(Particle.SOUL_FIRE_FLAME, m, 1, 0.2, 0.6, 0.2, 0.01);
            }
            return true;
        }

        void strike(EchoAction a) {
            Entity v = Bukkit.getEntity(a.victim);
            if (!(v instanceof LivingEntity le) || !le.isValid() || le.equals(owner)) return;
            if (le instanceof Player pl && store.get(owner.getUniqueId()).trusted.contains(pl.getUniqueId())) return;
            if (!le.getWorld().equals(stand.getWorld()) || le.getLocation().distanceSquared(stand.getLocation()) > 36) return;
            double mult = plugin.getConfig().getDouble("abilities.repeat-damage-multiplier", 1.0);
            echoDamage = true;
            try {
                le.damage(a.dmg * mult, owner);
            } finally {
                echoDamage = false;
            }
            Location hit = le.getLocation().add(0, 1, 0);
            le.getWorld().spawnParticle(Particle.CRIT, hit, 20, 0.3, 0.5, 0.3, 0.3);
            le.getWorld().spawnParticle(Particle.DUST, hit, 12, 0.3, 0.5, 0.3, 0, Fx.dust(color, 1.4f));
            Fx.sound(hit, Sound.ENTITY_PLAYER_ATTACK_CRIT, 0.8f, 0.8f);
        }

        void remove() {
            if (stand.isValid()) {
                Location l = stand.getLocation().add(0, 1, 0);
                World w = stand.getWorld();
                w.spawnParticle(Particle.POOF, l, 25, 0.3, 0.7, 0.3, 0.05);
                w.spawnParticle(Particle.END_ROD, l, 20, 0.3, 0.7, 0.3, 0.2);
                Fx.sound(l, Sound.BLOCK_AMETHYST_BLOCK_BREAK, 1f, 1.4f);
                stand.remove();
            }
            ghosts.remove(stand.getUniqueId());
            redirect.remove(stand.getUniqueId());
        }
    }

    // ------------------------------------------------------------------ ALTER
    private boolean alter(Player p, PlayerData d, double dur) {
        Player t = nearestTarget(p, plugin.getConfig().getDouble("abilities.target-range", 40));
        LivingEntity center = t != null ? t : p;
        int n = plugin.getConfig().getInt("abilities.alter-image-count", 4);
        Color pink = Fx.color(LoopType.ALTER);
        List<ArmorStand> stands = new ArrayList<>();
        double[] ang = new double[n];
        double[] tgtOff = new double[n * 2];
        int[] jump = new int[n];
        for (int i = 0; i < n; i++) {
            ang[i] = (Math.PI * 2 * i) / n;
            ArmorStand s = spawnStand(p, p, true);
            s.teleport(center.getLocation().add(Math.cos(ang[i]) * 3, 0, Math.sin(ang[i]) * 3));
            stands.add(s);
            tgtOff[i * 2] = Math.cos(ang[i]) * 3;
            tgtOff[i * 2 + 1] = Math.sin(ang[i]) * 3;
        }
        Location l = p.getLocation();
        Fx.title(p, "&#FF4081◈ AFTERIMAGES", "&7They can't tell which one is you", 0, 900, 300);
        Fx.sound(l, Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, 1f, 1.5f);
        Fx.sound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 2f);
        p.getWorld().spawnParticle(Particle.POOF, l.clone().add(0, 1, 0), 40, 0.4, 0.8, 0.4, 0.08);
        Fx.shockwave(l, 3, 6, pink);
        if (t != null) Fx.shockwave(t.getLocation(), 4, 8, pink);
        int total = (int) (dur * 20);
        new BukkitRunnable() {
            int t0 = 0;

            @Override
            public void run() {
                if (t0 >= total || !p.isOnline() || !center.isValid()) {
                    for (ArmorStand s : stands) {
                        if (s.isValid()) {
                            Location sl = s.getLocation().add(0, 1, 0);
                            s.getWorld().spawnParticle(Particle.POOF, sl, 20, 0.3, 0.6, 0.3, 0.05);
                            s.getWorld().spawnParticle(Particle.DUST, sl, 15, 0.3, 0.6, 0.3, 0, Fx.dust(pink, 1.4f));
                            s.remove();
                        }
                        ghosts.remove(s.getUniqueId());
                    }
                    cancel();
                    return;
                }
                Location cl = center.getLocation();
                for (int i = 0; i < n; i++) {
                    ArmorStand s = stands.get(i);
                    if (!s.isValid()) continue;
                    if (t0 % 14 == 0) {
                        double a = rng.nextDouble() * Math.PI * 2;
                        double r = 1.5 + rng.nextDouble() * 2.5;
                        tgtOff[i * 2] = Math.cos(a) * r;
                        tgtOff[i * 2 + 1] = Math.sin(a) * r;
                    }
                    Location cur = s.getLocation();
                    Vector step = new Vector(cl.getX() + tgtOff[i * 2] - cur.getX(), 0, cl.getZ() + tgtOff[i * 2 + 1] - cur.getZ());
                    double len = step.length();
                    if (len > 0.3) {
                        step.normalize().multiply(0.3);
                        cur.setDirection(step);
                        cur.add(step);
                    }
                    if (jump[i] <= 0 && rng.nextDouble() < 0.04) jump[i] = 10;
                    double jy = 0;
                    if (jump[i] > 0) {
                        jy = Math.sin((10 - jump[i]) / 10.0 * Math.PI) * 0.9;
                        jump[i]--;
                    }
                    cur.setY(cl.getY() + jy);
                    s.teleport(cur);
                    if (rng.nextDouble() < 0.07) s.swingMainHand();
                    if (t0 % 2 == 0) {
                        Location f = s.getLocation().add(0, 0.1, 0);
                        s.getWorld().spawnParticle(Particle.DUST, f.clone().add(0, 0.9, 0), 3, 0.25, 0.7, 0.25, 0, Fx.dust(pink, 1.0f));
                        s.getWorld().spawnParticle(Particle.SMOKE, f, 1, 0.1, 0.0, 0.1, 0.01);
                    }
                }
                // loopless players can still see where the real alter player is
                if (t0 % 4 == 0) {
                    for (Player o : p.getWorld().getPlayers()) {
                        if (o.equals(p) || !isImmune(o) || o.getLocation().distanceSquared(p.getLocation()) > 3600) continue;
                        o.spawnParticle(Particle.WITCH, p.getLocation().add(0, 1, 0), 8, 0.4, 0.8, 0.4, 0.05);
                        o.spawnParticle(Particle.DUST, p.getLocation().add(0, 1, 0), 6, 0.4, 0.8, 0.4, 0, Fx.dust(pink, 1.2f));
                    }
                }
                t0++;
            }
        }.runTaskTimer(plugin, 0L, 1L);
        return true;
    }

    private boolean vanish(Player p, double dur) {
        int ticks = (int) (dur * 20);
        Color pink = Fx.color(LoopType.ALTER);
        UUID id = p.getUniqueId();
        Location l = p.getLocation();
        Fx.title(p, "&#FF4081◈ &f&lVANISH", "&7You are gone for " + String.format("%.1f", dur) + " seconds", 0, (int) (dur * 700), 300);
        Fx.sound(l, Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, 1.2f, 0.8f);
        Fx.sound(l, Sound.BLOCK_FIRE_EXTINGUISH, 1f, 1.5f);
        p.getWorld().spawnParticle(Particle.POOF, l.clone().add(0, 1, 0), 80, 0.4, 0.9, 0.4, 0.12);
        p.getWorld().spawnParticle(Particle.LARGE_SMOKE, l.clone().add(0, 1, 0), 40, 0.4, 0.9, 0.4, 0.05);
        p.getWorld().spawnParticle(Particle.DUST, l.clone().add(0, 1, 0), 60, 0.5, 0.9, 0.5, 0, Fx.dust(pink, 1.6f));
        Fx.shockwave(l, 4, 6, pink);
        hidden.add(id);
        for (Player o : Bukkit.getOnlinePlayers()) {
            if (!o.equals(p)) o.hidePlayer(plugin, p);
        }
        p.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, ticks, 0, false, false, true));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            hidden.remove(id);
            for (Player o : Bukkit.getOnlinePlayers()) o.showPlayer(plugin, p);
            p.removePotionEffect(PotionEffectType.INVISIBILITY);
            if (!p.isOnline()) return;
            Location b = p.getLocation().add(0, 1, 0);
            p.getWorld().spawnParticle(Particle.END_ROD, b, 60, 0.4, 0.9, 0.4, 0.25);
            p.getWorld().spawnParticle(Particle.DUST, b, 40, 0.5, 0.9, 0.5, 0, Fx.dust(pink, 1.5f));
            Fx.sound(b, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1.8f);
            Fx.shockwave(p.getLocation(), 3, 6, pink);
        }, ticks);
        return true;
    }

    // ------------------------------------------------------------------ STOP
    private boolean stop(Player p, PlayerData d, boolean alt, double dur) {
        Player t = nearestTarget(p, plugin.getConfig().getDouble("abilities.stop-range", 30));
        if (t == null) {
            ReverieSMP.msg(p, "&7No untrusted player in range.");
            return false;
        }
        double f = isImmune(t) ? 0.5 : 1.0;
        long until = System.currentTimeMillis() + (long) (dur * f * 1000);
        Color red = Fx.color(LoopType.STOP);
        Location tl = t.getLocation();
        World w = p.getWorld();
        Fx.Emitter em = Fx.all(w);
        Fx.line(em, p.getEyeLocation().add(0, -0.3, 0), tl.clone().add(0, 1, 0), 0.3, Particle.DUST, Fx.dust(red, 1.4f));
        Fx.line(em, p.getEyeLocation().add(0, -0.3, 0), tl.clone().add(0, 1, 0), 0.8, Particle.CRIT, null);
        Fx.sound(p.getLocation(), Sound.BLOCK_ANVIL_PLACE, 0.8f, 0.6f);
        Fx.sound(tl, Sound.BLOCK_ANVIL_LAND, 1f, 0.5f);
        Fx.sound(tl, Sound.ENTITY_WARDEN_HEARTBEAT, 1f, 1.2f);
        w.spawnParticle(Particle.FLASH, tl.clone().add(0, 1, 0), 1);
        Fx.shockwave(tl, alt ? 6 : 4, 8, red);
        // contracting halo
        Fx.animate(10, 1, i -> {
            if (!t.isOnline()) return;
            double r = 2.2 * (1 - i / 10.0) + 0.3;
            Fx.ring(em, t.getLocation().add(0, 1, 0), r, 24, i * 0.5, Particle.DUST, Fx.dust(red, 1.3f));
            Fx.ring(em, t.getLocation().add(0, 1.9, 0), r, 24, -i * 0.5, Particle.DUST, Fx.dust(red, 1.3f));
        });
        if (alt) {
            lockedUntil.put(t.getUniqueId(), until);
            Fx.title(p, "&#FF5252✖ &f&lLOCKDOWN", "&7" + t.getName() + " can do nothing", 0, 1200, 300);
            Fx.title(t, "&#FF5252&l✖ LOCKED DOWN", "&7No eating, potions, totems, damage or placing", 0, (int) (dur * f * 700), 300);
        } else {
            frozenUntil.put(t.getUniqueId(), until);
            Fx.title(p, "&#FF5252✖ &f&lHALT", "&7" + t.getName() + " is held in place", 0, 1000, 300);
            Fx.title(t, "&#FF5252&l✖ HALTED", "&7You cannot move", 0, (int) (dur * f * 700), 300);
        }
        return true;
    }

    // =====================================================================
    // potions (corruption restrictions for loopless players)
    // =====================================================================
    public boolean potionBlocked(Player p, PotionMeta pm) {
        PlayerData d = store.get(p.getUniqueId());
        if (d.loop != null) return false;
        int stage = d.stage();
        if (stage < 1 || stage >= 4) return false;
        boolean tier2 = false;
        for (PotionEffect ef : pm.getCustomEffects()) if (ef.getAmplifier() >= 1) tier2 = true;
        PotionType base = pm.getBasePotionType();
        String n = base == null ? "" : base.getKey().getKey().toUpperCase(Locale.ROOT);
        if (n.startsWith("STRONG_")) tier2 = true;
        if (tier2) return true;
        if (stage >= 2 && base != null) {
            String core = n.replace("STRONG_", "").replace("LONG_", "");
            if (!NEUTRAL.contains(core) && !TIER2_CAPABLE.contains(core)) return true;
        }
        return false;
    }

    public Player resolvePlayer(Entity src) {
        if (src instanceof Player p) return p;
        if (src instanceof Projectile pr && pr.getShooter() instanceof Player p) return p;
        return null;
    }
}
