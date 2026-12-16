package com.logichh.capturezones;

import java.time.LocalTime;
import java.util.*;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;

final class BattleCommands {
    private final CaptureZones plugin;

    BattleCommands(CaptureZones plugin) { this.plugin = plugin; }

    List<String> validate(String filter) {
        List<String> problems = new ArrayList<>();
        if (filter != null && plugin.getCapturePoint(filter) == null) return List.of("Unknown zone " + filter);
        var config = plugin.getConfig();
        if (filter == null) {
            problems.addAll(plugin.territories.errors);
            String selection = config.getString("koth.activation.selection-mode", "ALL").toUpperCase(Locale.ROOT);
            if (!List.of("ALL", "LIST", "RANDOM").contains(selection))
                problems.add("config.yml koth.activation.selection-mode: choose ALL, LIST or RANDOM");
            List<String> ids = config.getStringList("koth.activation.zones");
            if (selection.equals("LIST") && ids.isEmpty()) problems.add("config.yml koth.activation.zones: add zone IDs for LIST");
            for (String id : ids) if (plugin.getCapturePoint(id) == null)
                problems.add("config.yml koth.activation.zones: remove missing zone " + id);
            for (String key : List.of("gameplay.max-duration", "gameplay.empty-timeout", "recurring.interval", "recurring.downtime")) {
                try { BattleRules.seconds(config.getString("koth." + key, "0s")); }
                catch (IllegalArgumentException e) { problems.add("config.yml koth." + key + ": use a duration like 30s or 1h30m"); }
            }
            String policy = config.getString("koth.gameplay.contested-behavior", "PAUSE");
            if (!Set.of("PAUSE","RESET","DECAY","CONTINUE").contains(policy.toUpperCase(Locale.ROOT)))
                problems.add("config.yml koth.gameplay.contested-behavior: unknown " + policy);
            if (config.getBoolean("koth.gameplay.team-mode") && plugin.getDefaultOwnerType() == CaptureOwnerType.PLAYER)
                problems.add("config.yml koth.gameplay.team-mode: select a team ownership platform");
            Set<LocalTime> times = new HashSet<>();
            for (String s : config.getStringList("koth.schedule.times")) {
                try {
                    if (!times.add(LocalTime.parse(s, java.time.format.DateTimeFormatter.ofPattern("H:mm"))))
                        problems.add("config.yml koth.schedule.times: duplicate " + s);
                } catch (Exception e) { problems.add("config.yml koth.schedule.times: invalid time " + s); }
            }
            var profiles = config.getConfigurationSection("conquest.profiles");
            if (profiles != null && config.getBoolean("conquest.enabled")) for (String profile : profiles.getKeys(false)) {
                for (String zone : profiles.getStringList(profile + ".zones")) {
                    if (plugin.getCapturePoint(zone) == null || plugin.territories.assigned(zone)
                        || plugin.getKothManager().isZoneManaged(zone))
                        problems.add("config.yml conquest.profiles." + profile + ".zones: missing or conflicting " + zone);
                }
            }
            if (plugin.getOrCreateShopEconomyAdapter() == null)
                problems.add("No economy provider. Enable Vault with an economy or Towny economy for money rewards.");
        }
        for (CapturePoint point : plugin.getCapturePoints().values()) {
            String id = point.getId();
            if (filter != null && !filter.equals(id)) continue;
            String path = "zones/" + id + "_config.yml ";
            if (point.getLocation() == null || point.getLocation().getWorld() == null) {
                problems.add(path + "load the configured world");
                continue;
            }
            String warning = plugin.rollback.validate(point);
            if (!warning.isBlank()) problems.add(path + "rollback: " + warning);
            var zone = plugin.getZoneConfigManager().getZoneConfig(id);
            for (String entry : zone.getStringList("rewards.item-rewards.items")) {
                String type = entry.split("[: ]")[0];
                if (Material.matchMaterial(type) == null) problems.add(path + "rewards.item-rewards.items: check " + entry);
            }
        }
        return problems;
    }

    List<String> ids() {
        var groups = plugin.getConfig().getConfigurationSection("territories.groups");
        return groups == null ? List.of() : new ArrayList<>(groups.getKeys(false));
    }

    void show(CommandSender sender, String[] args) {
        if (!PermissionNode.has(sender, "use")) {
            sender.sendMessage(Messages.get("errors.no-permission"));
            return;
        }
        var groups = plugin.territories.snapshot();
        if (args.length == 3 && "info".equalsIgnoreCase(args[1]) && groups.get(args[2]) instanceof Map<?,?> info) {
            sender.sendMessage(info.get("display") + " " + info.get("points"));
        } else if (args.length <= 2) sender.sendMessage("Territories: " + String.join(", ", groups.keySet()));
        else sender.sendMessage(Messages.get("messages.battle.help"));
    }

    String territory(String op, String id, String zone, boolean confirm) {
        if (id == null || !id.matches("[a-zA-Z0-9_-]+")) throw new IllegalArgumentException("Use a simple territory ID");
        var config = plugin.getConfig();
        String path = TerritoryManager.ROOT + id;
        if (op.equals("create")) {
            if (config.contains(path)) throw new IllegalArgumentException("Territory exists");
            config.set(path + ".points", new ArrayList<>());
            config.set(path + ".hold-duration", "60s");
            config.set("territories.enabled", true);
        } else {
            if (!config.isConfigurationSection(path)) throw new IllegalArgumentException("Unknown territory");
            var points = new ArrayList<>(config.getStringList(path + ".points"));
            if (points.stream().anyMatch(p -> plugin.isPointActive(p) || plugin.rollback.busy(p)))
                throw new IllegalArgumentException("Finish active battles first");
            switch (op) {
                case "reset", "delete" -> {
                    if (!confirm) throw new IllegalArgumentException("Repeat this command with confirm to " + op + " " + id);
                    if (op.equals("reset")) plugin.territories.reset(id);
                    else config.set(path, null);
                }
                case "add", "remove" -> {
                    if (zone == null || zone.isBlank()) throw new IllegalArgumentException("Zone ID required");
                    if (op.equals("add")) {
                        if (plugin.getCapturePoint(zone) == null || plugin.conquestActive(zone) ||
                            plugin.getKothManager().isZoneManaged(zone) || plugin.isPointActive(zone) || plugin.rollback.busy(zone)
                            || ids().stream().anyMatch(g -> config.getStringList(TerritoryManager.ROOT + g + ".points").contains(zone)))
                            throw new IllegalArgumentException("Missing, assigned or busy zone");
                        points.add(zone);
                    } else if (!points.remove(zone)) throw new IllegalArgumentException("Point is not assigned");
                    config.set(path + ".points", points);
                }
                default -> throw new IllegalArgumentException("Use create, add, remove, reset or delete");
            }
        }
        plugin.saveConfig();
        plugin.territories.reload();
        return "Territory " + id + " updated. " + String.join(" ", plugin.territories.errors);
    }

    boolean admin(CommandSender sender, String[] args) {
        String type = args[0].toLowerCase(Locale.ROOT);
        if (!PermissionNode.has(sender, "admin." + type)) {
            sender.sendMessage(Messages.get("errors.no-permission"));
            return true;
        }
        String op = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        String id = args.length > 2 ? args[2] : "";
        boolean confirmed = "confirm".equalsIgnoreCase(args[args.length - 1]);
        try {
            switch (type) {
                case "validate" -> {
                    var issues = validate(args.length > 1 ? args[1] : null);
                    if (issues.isEmpty()) sender.sendMessage("CaptureZones validation passed.");
                    issues.forEach(sender::sendMessage);
                }
                case "territory" -> sender.sendMessage(territory(op, id, args.length > 3 ? args[3] : "", confirmed));
                case "snapshot" -> {
                    if (!Set.of("save","info").contains(op) || id.isBlank())
                        throw new IllegalArgumentException("Use snapshot save|info <zone>");
                    if ("save".equals(op) && !confirmed) throw new IllegalArgumentException("Append confirm to overwrite the arena layout.");
                    sender.sendMessage(plugin.rollback.command(op, id));
                }
                case "rollback" -> {
                    if (op.isEmpty() || op.equals("status")) sender.sendMessage(plugin.rollback.snapshot().toString());
                    else if (Set.of("preview", "pause", "resume").contains(op)) sender.sendMessage(plugin.rollback.command(op, id));
                    else {
                        if (!confirmed) throw new IllegalArgumentException("Preview first, then append confirm to restore " + args[1]);
                        sender.sendMessage(plugin.rollback.command("restore", args[1]));
                    }
                }
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            sender.sendMessage("CaptureZones: " + e.getMessage());
        }
        return true;
    }
}
