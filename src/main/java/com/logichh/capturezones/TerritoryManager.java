package com.logichh.capturezones;

import java.io.File;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.boss.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

final class TerritoryManager {
    static final String ROOT = "territories.groups.";
    private final CaptureZones plugin;
    private final File file;
    private final YamlConfiguration state = new YamlConfiguration();
    private final Map<String, Group> groups = new LinkedHashMap<>();
    private final Map<String, Group> byPoint = new HashMap<>();
    final List<String> errors = new ArrayList<>();
    private boolean readable = true;

    TerritoryManager(CaptureZones plugin) {
        this.plugin = plugin;
        file = new File(plugin.getDataFolder(), "territory-state.yml");
        try {
            if (file.exists()) state.load(file);
        } catch (Exception error) {
            readable = false;
            plugin.getLogger().severe("Territories disabled. Repair " + file + ": " + error);
        }
    }

    static boolean validThreshold(int size, int required) {
        return size >= 2 && required > size / 2 && required <= size;
    }

    boolean assigned(String zone) { return byPoint.containsKey(zone); }

    boolean individual(String zone) {
        Group g = byPoint.get(zone);
        return g == null || g.config.getBoolean("rewards.individual-point-rewards", false);
    }

    String line(String zone) {
        Group g = byPoint.get(zone);
        return g == null ? "" : g.line();
    }

    Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        groups.forEach((id, g) -> result.put(id, g.snapshot()));
        return result;
    }

    void reload() {
        close();
        groups.clear();
        byPoint.clear();
        errors.clear();
        if (!readable) {
            errors.add("Repair territory-state.yml");
            return;
        }
        ConfigurationSection root = plugin.getConfig().getConfigurationSection("territories.groups");
        if (root == null) return;
        for (String id : root.getKeys(false)) {
            try {
                if (!id.matches("[a-zA-Z0-9_-]+")) throw new IllegalArgumentException("Invalid ID");
                ConfigurationSection config = root.getConfigurationSection(id);
                if (config == null) throw new IllegalArgumentException("Expected group settings");
                Group group = new Group(id, config);
                if (!validThreshold(group.points.size(), group.required))
                    throw new IllegalArgumentException("Require a strict majority of two or more points");
                Set<String> unique = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                for (String zone : group.points) {
                    if (!unique.add(zone) || assigned(zone) || plugin.getCapturePoint(zone) == null ||
                        plugin.getKothManager().isZoneManaged(zone) || plugin.isKothZoneActive(zone) || plugin.conquestActive(zone))
                        throw new IllegalArgumentException("Missing, repeated or conflicting point " + zone);
                }
                if (!plugin.getConfig().getBoolean("territories.enabled")) continue;
                groups.put(id, group);
                group.points.forEach(point -> byPoint.put(point, group));
                group.evaluate(false);
            } catch (IllegalArgumentException bad) {
                errors.add(ROOT + id + ": " + bad.getMessage());
            }
        }
        errors.forEach(plugin.getLogger()::warning);
    }

    void tick() {
        for (Group group : groups.values()) group.evaluate(false);
    }

    void changed(String zone, boolean gameplay) {
        Group group = byPoint.get(zone);
        if (group != null) group.evaluate(gameplay);
    }

    void reset(String id) {
        Group group = groups.get(id);
        if (group != null) {
            for (String point : group.points) plugin.resetPoint(point);
            group.owner = group.candidate = "";
            group.since = group.next = 0;
            group.earned = false;
            group.save();
            group.evaluate(false);
        }
    }

    void close() {
        groups.values().forEach(g -> { if (g.bar != null) g.bar.removeAll(); });
    }

    private final class Group {
        final String id, title;
        final ConfigurationSection config;
        final List<String> points;
        final int required, hold, cooldown, period;
        final BossBar bar;
        String owner, candidate, lastLine = "";
        int count;
        long since, next, lastReward;
        boolean earned;

        Group(String id, ConfigurationSection config) {
            this.id = id;
            this.config = config;
            title = config.getString("display-name", id);
            points = config.getStringList("points");
            required = config.getInt("required-points", points.size());
            hold = BattleRules.seconds(config.getString("hold-duration", "60s"));
            cooldown = BattleRules.seconds(config.getString("rewards.cooldown", "0s"));
            period = BattleRules.seconds(config.getString("rewards.interval", "0s"));
            owner = state.getString(id + ".owner", "");
            candidate = state.getString(id + ".candidate", "");
            earned = state.getBoolean(id + ".earned");
            since = state.getLong(id + ".since");
            next = state.getLong(id + ".next");
            lastReward = state.getLong(id + ".last");
            bar = config.getBoolean("bossbar", true) ? Bukkit.createBossBar(title, BarColor.BLUE, BarStyle.SOLID) : null;
        }

        void save() {
            state.set(id + ".owner", owner);
            state.set(id + ".candidate", candidate);
            state.set(id + ".since", since);
            state.set(id + ".earned", earned);
            state.set(id + ".next", next);
            state.set(id + ".last", lastReward);
            plugin.stateWriter.save(file.toPath(), state.saveToString(), plugin.getLogger());
        }

        String status() {
            return !candidate.isEmpty() && !owner.equals(candidate) ? "HOLDING" : owner.isEmpty() ? "NEUTRAL" : "CONTROLLED";
        }

        String displayName(String key) {
            for (String zone : points) {
                CapturePoint point = plugin.getCapturePoint(zone);
                if (point != null && key.equals(ActiveConquestMatch.ownerKey(point.getControllingOwner())))
                    return point.getControllingOwner().getDisplayName();
            }
            return key.substring(key.indexOf(':') + 1);
        }

        String line() {
            return title + " | " + (owner.isEmpty() ? "-" : displayName(owner)) + " | " + count + "/" + required
                + (status().equals("HOLDING") ? " | " + displayName(candidate) + " " + Math.max(0, hold - (System.currentTimeMillis() - since) / 1000) + "s" : "");
        }

        Map<String, Object> snapshot() {
            Map<String, String> control = new LinkedHashMap<>();
            for (String zone : points) {
                CapturePoint point = plugin.getCapturePoint(zone);
                control.put(zone, point == null ? "" : point.getControllingTown());
            }
            return Map.of("owner", displayName(owner), "ownerKey", owner, "progress", count, "required", required, "points", control,
                "status", status(), "candidate", candidate, "display", line());
        }

        void evaluate(boolean gameplay) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            CaptureOwner majority = null;
            count = 0;
            for (String zone : points) {
                CapturePoint point = plugin.getCapturePoint(zone);
                CaptureOwner current = point == null ? null : point.getControllingOwner();
                if (current == null) continue;
                int n = counts.merge(ActiveConquestMatch.ownerKey(current), 1, Integer::sum);
                count = Math.max(count, n);
                if (n >= required) majority = current;
            }
            long now = System.currentTimeMillis();
            String key = majority == null ? "" : ActiveConquestMatch.ownerKey(majority);
            String old = owner;
            boolean dirty = false;
            if (!key.equals(candidate)) {
                candidate = key;
                earned = gameplay;
                since = now;
                dirty = true;
            }
            if (!owner.equals(key) && config.getBoolean("lose-control-on-point-loss", true)) {
                owner = "";
                next = 0;
            }
            boolean pay = false;
            if (majority != null && !owner.equals(key) && now - since >= hold * 1000L) {
                owner = key;
                pay = earned;
                earned = false;
                next = period == 0 ? 0 : now + period * 1000L;
            } else if (majority != null && owner.equals(key) && period > 0 && next > 0 && now >= next) {
                pay = true;
                next = now + period * 1000L;
                dirty = true;
            }
            pay &= config.getBoolean("rewards.territory-rewards", true) && now - lastReward >= cooldown * 1000L;
            if (pay) lastReward = now;
            if (dirty || !old.equals(owner) || pay) save();
            if (!old.equals(owner)) {
                String message = Messages.get("messages.territory.changed", Map.of("territory", title, "owner", owner.isEmpty() ? "-" : displayName(owner)));
                plugin.broadcastChatMessage(message);
                if (plugin.getDiscordWebhook() != null) plugin.getDiscordWebhook().territory(id, message);
            }
            if (pay) {
                plugin.stateWriter.flush();
                reward(majority);
            }
            String display = line();
            if (!display.equals(lastLine)) {
                lastLine = display;
                points.forEach(plugin::refreshPointVisuals);
                if (bar != null) {
                    bar.setTitle(display);
                    bar.setProgress(Math.min(1, count / (double) required));
                }
            }
            if (bar != null || config.getBoolean("actionbar")) {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    boolean inside = points.stream().anyMatch(z -> plugin.isWithinZone(plugin.getCapturePoint(z), p.getLocation()));
                    if (bar != null) {
                        if (inside && !bar.getPlayers().contains(p)) bar.addPlayer(p);
                        if (!inside && bar.getPlayers().contains(p)) bar.removePlayer(p);
                    }
                    if (inside && config.getBoolean("actionbar")) plugin.sendActionBarMessage(p, display);
                }
            }
        }

        void reward(CaptureOwner recipient) {
            List<Player> players = Bukkit.getOnlinePlayers().stream().filter(p -> plugin.eligible(p, false)
                && plugin.doesPlayerMatchOwner(p, recipient)).map(p -> (Player) p)
                .sorted(Comparator.comparing(Player::getUniqueId)).toList();
            long cents = Math.round(config.getDouble("rewards.money") * 100);
            for (int i = 0; i < players.size(); i++) {
                Player player = players.get(i);
                long share = BattleRules.share(cents, players.size(), i);
                if (share > 0 && !plugin.depositPlayerReward(player, share / 100.0, "Territory " + id))
                    plugin.getLogger().warning("Failed territory payment " + id + " to " + player.getUniqueId());
                for (String item : config.getStringList("rewards.items")) {
                    Material material = Material.matchMaterial(item);
                    if (material != null && material.isItem() && !material.isAir())
                        player.getInventory().addItem(new ItemStack(material)).values().forEach(
                            left -> player.getWorld().dropItemNaturally(player.getLocation(), left));
                }
                for (String permission : config.getStringList("rewards.permissions"))
                    plugin.territoryPermission(player, permission, id);
            }
            plugin.getCommandRewardManager().executeTerritoryWin(id, recipient);
        }
    }
}
