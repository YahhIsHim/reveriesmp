package com.reveriesmp;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public final class PlayerData {
    public final UUID uuid;
    public String name = "?";
    public LoopType loop;          // null = no loop
    public double corruption;      // 0 - max (percent)
    public long cooldownUntil;     // epoch millis
    public double charge;          // alt bar progress
    public final Set<UUID> trusted = new HashSet<>();
    public transient boolean warned;
    public transient long cooldownTotal; // for the boss bar fill

    public PlayerData(UUID uuid) {
        this.uuid = uuid;
    }

    public int stage() {
        return (int) Math.min(4, Math.floor(corruption / 100.0));
    }
}
