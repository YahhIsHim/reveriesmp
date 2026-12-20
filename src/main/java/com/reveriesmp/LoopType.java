package com.reveriesmp;

public enum LoopType {
    REVERSE("Reverse Loop", 60, 45 * 60, 0.0,
            "Sends you 2 seconds back in time (position, health, hunger, effects).",
            "Fatal damage is cancelled: you are revived on the spot with all your gear. 45 min cooldown."),
    FORWARD("Forward Loop", 90, 20 * 60, 3.0,
            "Marks where you look (only you see it) then teleports you there. Players within 3 blocks get Slowness II.",
            "Deal 30 damage to fill the bar, then your next use is a 3s speed frenzy. 20 min cooldown."),
    PAUSE("Pause Loop", 60, 15 * 60, 4.0,
            "Stops time for 4s - other players freeze while you are weakened.",
            "At 2 hearts or below: everything within 10 blocks is crushed in time for 4s. 15 min cooldown."),
    REPEAT("Repeat Loop", 60, 15 * 60, 5.0,
            "Summons an echo that copies your movement and attacks with a 1s delay for 5s.",
            "Land 10 hits to fill the bar, then echo the nearest untrusted player - damage to it transfers to them. 15 min cooldown."),
    ALTER("Alter Loop", 60, 10 * 60, 5.0,
            "Afterimages wander, jump and fake-hit around the nearest player for 5s.",
            "Missing an armour piece: you vanish completely for 5s. 10 min cooldown."),
    STOP("Stop Loop", 60, 20 * 60, 3.0,
            "Freezes the nearest untrusted player in place for 3s.",
            "Take 15 hits to fill the bar, then lock the nearest player out of eating, potions, totems, damage and placing for 3s. 20 min cooldown.");

    public final String display;
    public final int cooldownSec;
    public final int altCooldownSec;
    public final double durationSec;
    public final String info;
    public final String altInfo;

    LoopType(String display, int cooldownSec, int altCooldownSec, double durationSec, String info, String altInfo) {
        this.display = display;
        this.cooldownSec = cooldownSec;
        this.altCooldownSec = altCooldownSec;
        this.durationSec = durationSec;
        this.info = info;
        this.altInfo = altInfo;
    }

    /** Charge needed for the alt (0 = alt does not use a charge bar). */
    public double chargeNeeded() {
        return switch (this) {
            case FORWARD -> 30;
            case REPEAT -> 10;
            case STOP -> 15;
            default -> 0;
        };
    }

    public String shortName() {
        return name().toLowerCase();
    }

    public static LoopType parse(String s) {
        if (s == null) return null;
        String n = s.toLowerCase().replace(" loop", "").replace("_loop", "").trim();
        for (LoopType t : values()) {
            if (t.shortName().equals(n)) return t;
        }
        return null;
    }
}
