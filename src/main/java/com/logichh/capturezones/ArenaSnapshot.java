package com.logichh.capturezones;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard;
import com.sk89q.worldedit.extent.clipboard.Clipboard;
import com.sk89q.worldedit.extent.clipboard.io.BuiltInClipboardFormat;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.CuboidRegion;
import java.io.*;
import java.nio.file.*;
import org.bukkit.block.Block;

// Loaded only for the optional WorldEdit mode. Clipboard I/O has exclusive
// ownership of the clipboard while the arena is in SAVING or LOADING.
final class ArenaSnapshot {
    private Clipboard clipboard;

    ArenaSnapshot(int width, int height, int depth) {
        clipboard = new BlockArrayClipboard(new CuboidRegion(BlockVector3.at(0, 0, 0),
            BlockVector3.at(width - 1, height - 1, depth - 1)));
    }

    void transfer(Block block, int x, int y, int z, boolean saving) throws Exception {
        var world = BukkitAdapter.adapt(block.getWorld());
        var at = BlockVector3.at(block.getX(), block.getY(), block.getZ());
        var local = clipboard.getMinimumPoint().add(x, y, z);
        if (saving) clipboard.setBlock(local, world.getFullBlock(at));
        else world.setBlock(at, clipboard.getFullBlock(local), false);
    }

    void save(Path file) throws IOException {
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var out = Files.newOutputStream(temp);
             var writer = BuiltInClipboardFormat.SPONGE_V3_SCHEMATIC.getWriter(out)) {
            writer.write(clipboard);
        }
        StateWriter.replace(temp, file);
    }

    void load(Path file) throws IOException {
        try (var in = Files.newInputStream(file);
             var reader = BuiltInClipboardFormat.SPONGE_V3_SCHEMATIC.getReader(in)) {
            Clipboard loaded = reader.read();
            if (!loaded.getDimensions().equals(clipboard.getDimensions()))
                throw new IOException("Schematic size changed");
            clipboard = loaded;
        }
    }
}
