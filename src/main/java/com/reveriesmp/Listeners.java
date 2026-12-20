package com.reveriesmp;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.*;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;

import java.util.UUID;

public final class Listeners implements Listener {
    private final ReverieSMP plugin;
    private final LoopManager lm;
    private final DataStore store;

    public Listeners(ReverieSMP plugin, LoopManager lm, DataStore store) {
        this.plugin = plugin;
        this.lm = lm;
        this.store = store;
    }

    // ------------------------------------------------------------------ join / quit
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        boolean first = !store.has(p.getUniqueId());
        PlayerData d = store.get(p.getUniqueId());
        d.name = p.getName();
        lm.onJoin(p);
        if (first) {
            LoopType t = lm.roll(d, true);
            lm.setLoop(d, t, false);
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (p.isOnline()) lm.reveal(p, t);
            }, 40L);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        lm.onQuit(e.getPlayer());
    }

    // ------------------------------------------------------------------ damage
    /** Reverse loop alt: cheat death. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && p.getHealth() - e.getFinalDamage() <= 0) {
            lm.tryRevive(p, e);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        Entity src = e.getDamager();
        Player attacker = lm.resolvePlayer(src);
        Entity cause = attacker != null ? attacker : src;

        // damage dealt to a Repeat-alt echo transfers to the copied player
        UUID tid = lm.redirect.get(e.getEntity().getUniqueId());
        if (tid != null) {
            e.setCancelled(true);
            Player t = Bukkit.getPlayer(tid);
            if (t != null && t.isOnline() && !t.equals(attacker)) {
                t.damage(e.getDamage(), cause);
                Location l = e.getEntity().getLocation().add(0, 1, 0);
                l.getWorld().spawnParticle(org.bukkit.Particle.DAMAGE_INDICATOR, l, 8, 0.3, 0.5, 0.3, 0.1);
                l.getWorld().spawnParticle(org.bukkit.Particle.SOUL_FIRE_FLAME, t.getLocation().add(0, 1, 0), 15, 0.3, 0.6, 0.3, 0.05);
                Fx.sound(l, org.bukkit.Sound.ENTITY_PLAYER_HURT, 1f, 0.6f);
            }
            return;
        }

        if (attacker != null) {
            if (lm.isFrozen(attacker) || lm.isLocked(attacker)) {
                e.setCancelled(true);
                return;
            }
            if (lm.isPauseWeak(attacker)) e.setDamage(e.getDamage() * 0.5);
            PlayerData ad = store.get(attacker.getUniqueId());
            if (!lm.echoDamage) {
                if (ad.loop == LoopType.FORWARD) {
                    lm.addCharge(attacker, e.getFinalDamage());
                } else if (ad.loop == LoopType.REPEAT && e.getEntity() instanceof LivingEntity
                        && !lm.ghosts.contains(e.getEntity().getUniqueId())) {
                    lm.addCharge(attacker, 1);
                    lm.recordAttack(attacker, e.getEntity(), e.getFinalDamage());
                }
            } else if (e.getEntity() instanceof Player v && lm.isImmune(v)) {
                e.setDamage(e.getDamage() * 0.85); // loopless take less damage from mimics
            }
        }
        if (e.getEntity() instanceof Player v) {
            PlayerData vd = store.get(v.getUniqueId());
            if (vd.loop == LoopType.STOP) lm.addCharge(v, 1);
        }
    }

    // ------------------------------------------------------------------ death / corruption
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        Player v = e.getEntity();
        lm.clearStates(v);
        Player k = v.getKiller();
        if (k == null || k.equals(v)) return;
        double gain = plugin.getConfig().getDouble("corruption.death-gain", 50);
        double loss = plugin.getConfig().getDouble("corruption.kill-loss", 50);
        if (store.get(v.getUniqueId()).loop == null) {
            gain *= plugin.getConfig().getDouble("corruption.loopless-gain-multiplier", 1.5);
        }
        lm.addCorruption(v.getUniqueId(), gain);
        lm.addCorruption(k.getUniqueId(), -loss);
    }

    // ------------------------------------------------------------------ frozen / locked
    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!lm.isFrozen(e.getPlayer())) return;
        Location f = e.getFrom();
        Location t = e.getTo();
        if (t == null) return;
        if (f.getX() != t.getX() || f.getY() != t.getY() || f.getZ() != t.getZ()) {
            t.setX(f.getX());
            t.setY(f.getY());
            t.setZ(f.getZ());
            e.setTo(t);
        }
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        if (lm.isFrozen(p)) {
            e.setCancelled(true);
            return;
        }
        if (!plugin.getConfig().getBoolean("restrict-shields-to-loopless", true)) return;
        Action a = e.getAction();
        if (a != Action.RIGHT_CLICK_AIR && a != Action.RIGHT_CLICK_BLOCK) return;
        ItemStack it = e.getItem();
        if (it != null && it.getType() == Material.SHIELD && store.get(p.getUniqueId()).loop != null) {
            e.setUseItemInHand(Event.Result.DENY);
            p.sendActionBar(ReverieSMP.c("&7Shields only answer to those &fwithout a loop"));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent e) {
        Player p = e.getPlayer();
        if (lm.isLocked(p) || lm.isFrozen(p)) {
            e.setCancelled(true);
            p.sendActionBar(ReverieSMP.c("&c&l✖ &7You cannot do that right now"));
            return;
        }
        if (e.getItem().getItemMeta() instanceof PotionMeta pm && lm.potionBlocked(p, pm)) {
            e.setCancelled(true);
            Fx.soundTo(p, org.bukkit.Sound.ENTITY_WITHER_AMBIENT, 0.5f, 0.5f);
            p.getWorld().spawnParticle(org.bukkit.Particle.SQUID_INK, p.getLocation().add(0, 1.5, 0), 15, 0.2, 0.2, 0.2, 0.02);
            p.sendActionBar(ReverieSMP.c("&5&l☠ &dCorruption rejects this potion"));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onLaunch(ProjectileLaunchEvent e) {
        if (e.getEntity() instanceof ThrownPotion && e.getEntity().getShooter() instanceof Player p
                && (lm.isLocked(p) || lm.isFrozen(p))) {
            e.setCancelled(true);
            p.sendActionBar(ReverieSMP.c("&c&l✖ &7You cannot do that right now"));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (lm.isLocked(e.getPlayer()) || lm.isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (lm.isFrozen(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onResurrect(EntityResurrectEvent e) {
        if (e.getEntity() instanceof Player p && lm.isLocked(p)) {
            e.setCancelled(true);
            Fx.sound(p.getLocation(), org.bukkit.Sound.ITEM_SHIELD_BREAK, 1f, 0.6f);
            p.getWorld().spawnParticle(org.bukkit.Particle.ELECTRIC_SPARK, p.getLocation().add(0, 1, 0), 40, 0.4, 0.8, 0.4, 0.3);
        }
    }

    @EventHandler
    public void onSwing(PlayerAnimationEvent e) {
        lm.recordSwing(e.getPlayer());
    }

    @EventHandler
    public void onStandManipulate(PlayerArmorStandManipulateEvent e) {
        if (lm.ghosts.contains(e.getRightClicked().getUniqueId())) e.setCancelled(true);
    }
}
