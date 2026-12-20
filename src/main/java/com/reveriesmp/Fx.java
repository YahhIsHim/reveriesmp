package com.reveriesmp;

import net.kyori.adventure.title.Title;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.time.Duration;
import java.util.function.IntConsumer;

/** Visual / audio helpers so every ability looks and sounds the part. */
public final class Fx {
    private Fx() {
    }

    // ------------------------------------------------------------------ emitters
    public interface Emitter {
        void emit(Particle p, Location l, int n, double dx, double dy, double dz, double speed, Object data);
    }

    /** Everyone nearby sees the particles. */
    public static Emitter all(World w) {
        return (p, l, n, dx, dy, dz, s, d) -> w.spawnParticle(p, l, n, dx, dy, dz, s, d);
    }

    /** Only one player sees the particles. */
    public static Emitter only(Player pl) {
        return (p, l, n, dx, dy, dz, s, d) -> pl.spawnParticle(p, l, n, dx, dy, dz, s, d);
    }

    // ------------------------------------------------------------------ theme
    public static Color color(LoopType t) {
        if (t == null) return Color.fromRGB(0xE0E0E0);
        return switch (t) {
            case REVERSE -> Color.fromRGB(0x00E5FF);
            case FORWARD -> Color.fromRGB(0xFFC400);
            case PAUSE -> Color.fromRGB(0xB388FF);
            case REPEAT -> Color.fromRGB(0x69F0AE);
            case ALTER -> Color.fromRGB(0xFF4081);
            case STOP -> Color.fromRGB(0xFF5252);
        };
    }

    public static String hex(LoopType t) {
        if (t == null) return "&#E0E0E0";
        return switch (t) {
            case REVERSE -> "&#00E5FF";
            case FORWARD -> "&#FFC400";
            case PAUSE -> "&#B388FF";
            case REPEAT -> "&#69F0AE";
            case ALTER -> "&#FF4081";
            case STOP -> "&#FF5252";
        };
    }

    public static String sym(LoopType t) {
        if (t == null) return "◇";
        return switch (t) {
            case REVERSE -> "«";
            case FORWARD -> "»";
            case PAUSE -> "❄";
            case REPEAT -> "❖";
            case ALTER -> "◈";
            case STOP -> "✖";
        };
    }

    public static Particle.DustOptions dust(Color c, float size) {
        return new Particle.DustOptions(c, size);
    }

    public static Particle.DustTransition trans(Color a, Color b, float size) {
        return new Particle.DustTransition(a, b, size);
    }

    // ------------------------------------------------------------------ audio / text
    public static void sound(Location l, Sound s, float vol, float pitch) {
        if (l.getWorld() != null) l.getWorld().playSound(l, s, vol, pitch);
    }

    public static void soundTo(Player p, Sound s, float vol, float pitch) {
        p.playSound(p.getLocation(), s, vol, pitch);
    }

    public static void title(Player p, String title, String sub, int inMs, int stayMs, int outMs) {
        p.showTitle(Title.title(ReverieSMP.c(title), ReverieSMP.c(sub),
                Title.Times.times(Duration.ofMillis(inMs), Duration.ofMillis(stayMs), Duration.ofMillis(outMs))));
    }

    public static void title(Player p, String title, String sub) {
        title(p, title, sub, 150, 1200, 400);
    }

    public static String bar(double frac, int len, String on, String off) {
        frac = Math.max(0, Math.min(1, frac));
        int filled = (int) Math.round(frac * len);
        StringBuilder sb = new StringBuilder(on);
        for (int i = 0; i < len; i++) {
            if (i == filled) sb.append(off);
            sb.append(i < filled ? "▰" : "▱");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ shapes
    public static void ring(Emitter e, Location c, double r, int pts, double rot, Particle p, Object data) {
        for (int i = 0; i < pts; i++) {
            double a = rot + (Math.PI * 2 * i) / pts;
            e.emit(p, c.clone().add(Math.cos(a) * r, 0, Math.sin(a) * r), 1, 0, 0, 0, 0, data);
        }
    }

    public static void line(Emitter e, Location a, Location b, double step, Particle p, Object data) {
        Vector v = b.toVector().subtract(a.toVector());
        double len = v.length();
        if (len < 0.01) return;
        v.normalize();
        for (double d = 0; d <= len; d += step) {
            e.emit(p, a.clone().add(v.clone().multiply(d)), 1, 0, 0, 0, 0, data);
        }
    }

    public static void beam(Emitter e, Location base, double height, double step, Particle p, Object data) {
        for (double y = 0; y <= height; y += step) {
            e.emit(p, base.clone().add(0, y, 0), 1, 0.02, 0, 0.02, 0, data);
        }
    }

    public static void helix(Emitter e, Location base, double r, double height, double turns, double rot, Particle p, Object data) {
        int pts = (int) (height * 14);
        for (int i = 0; i < pts; i++) {
            double f = i / (double) pts;
            double a = rot + f * turns * Math.PI * 2;
            e.emit(p, base.clone().add(Math.cos(a) * r, f * height, Math.sin(a) * r), 1, 0, 0, 0, 0, data);
        }
    }

    public static void sphere(Emitter e, Location c, double r, int n, double rot, Particle p, Object data) {
        double ga = Math.PI * (3 - Math.sqrt(5));
        for (int i = 0; i < n; i++) {
            double y = 1 - (i / (double) (n - 1)) * 2;
            double rad = Math.sqrt(Math.max(0, 1 - y * y));
            double th = ga * i + rot;
            e.emit(p, c.clone().add(Math.cos(th) * rad * r, y * r, Math.sin(th) * rad * r), 1, 0, 0, 0, 0, data);
        }
    }

    public static void burst(Location l, Particle p, int n, double speed) {
        l.getWorld().spawnParticle(p, l, n, 0.1, 0.1, 0.1, speed);
    }

    // ------------------------------------------------------------------ animation
    public static void animate(int ticks, int period, IntConsumer frame) {
        new BukkitRunnable() {
            int i = 0;

            @Override
            public void run() {
                if (i >= ticks) {
                    cancel();
                    return;
                }
                frame.accept(i);
                i += period;
            }
        }.runTaskTimer(ReverieSMP.get(), 0L, period);
    }

    /** Expanding ground shockwave. */
    public static void shockwave(Location c, double maxR, int ticks, Color col) {
        Emitter e = all(c.getWorld());
        Location g = c.clone().add(0, 0.15, 0);
        animate(ticks, 1, i -> {
            double r = maxR * (i + 1) / ticks;
            int pts = (int) Math.max(12, r * 14);
            ring(e, g, r, pts, 0, Particle.DUST, dust(col, 1.4f));
            if (i % 2 == 0) ring(e, g, r * 0.9, pts / 2, 0.3, Particle.END_ROD, null);
        });
    }
}
