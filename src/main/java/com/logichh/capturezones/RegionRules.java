package com.logichh.capturezones;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.flags.Flags;
import org.bukkit.Location;
import org.bukkit.entity.Player;

final class RegionRules {
    static boolean permits(Player player, Location at) {
        try {
            var actor = WorldGuardPlugin.inst().wrapPlayer(player);
            var platform = WorldGuard.getInstance().getPlatform();
            return platform.getSessionManager().hasBypass(actor, BukkitAdapter.adapt(at.getWorld()))
                || platform.getRegionContainer().createQuery().testState(BukkitAdapter.adapt(at), actor, Flags.PVP);
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }
}
