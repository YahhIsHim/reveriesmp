package com.reveriesmp;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.*;

public final class DataStore {
    private final ReverieSMP plugin;
    private final File file;
    private final Map<UUID, PlayerData> map = new HashMap<>();
    public long nextCycle;

    public DataStore(ReverieSMP plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "data.yml");
    }

    public boolean has(UUID id) {
        return map.containsKey(id);
    }

    public PlayerData get(UUID id) {
        return map.computeIfAbsent(id, PlayerData::new);
    }

    public Collection<PlayerData> all() {
        return map.values();
    }

    public void load() {
        if (!file.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        nextCycle = y.getLong("nextCycle", 0);
        ConfigurationSection sec = y.getConfigurationSection("players");
        if (sec == null) return;
        for (String key : sec.getKeys(false)) {
            UUID id;
            try {
                id = UUID.fromString(key);
            } catch (IllegalArgumentException ex) {
                continue;
            }
            ConfigurationSection s = sec.getConfigurationSection(key);
            if (s == null) continue;
            PlayerData d = new PlayerData(id);
            d.name = s.getString("name", "?");
            d.loop = LoopType.parse(s.getString("loop", "none"));
            d.corruption = s.getDouble("corruption", 0);
            d.cooldownUntil = s.getLong("cooldown", 0);
            d.charge = s.getDouble("charge", 0);
            for (String t : s.getStringList("trusted")) {
                try {
                    d.trusted.add(UUID.fromString(t));
                } catch (IllegalArgumentException ignored) {
                }
            }
            map.put(id, d);
        }
    }

    public void save() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("nextCycle", nextCycle);
        for (PlayerData d : map.values()) {
            String p = "players." + d.uuid + ".";
            y.set(p + "name", d.name);
            y.set(p + "loop", d.loop == null ? "none" : d.loop.shortName());
            y.set(p + "corruption", d.corruption);
            y.set(p + "cooldown", d.cooldownUntil);
            y.set(p + "charge", d.charge);
            List<String> t = new ArrayList<>();
            for (UUID u : d.trusted) t.add(u.toString());
            y.set(p + "trusted", t);
        }
        try {
            plugin.getDataFolder().mkdirs();
            y.save(file);
        } catch (IOException e) {
            plugin.getLogger().severe("Could not save data.yml: " + e.getMessage());
        }
    }
}
