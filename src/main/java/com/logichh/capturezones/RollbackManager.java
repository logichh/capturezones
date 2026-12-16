package com.logichh.capturezones;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Bed;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;

final class RollbackManager implements Listener {
    private final CaptureZones plugin;
    private final Path directory;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final Set<String> locked = new HashSet<>();
    private int rotation;

    RollbackManager(CaptureZones plugin) {
        this.plugin = plugin;
        directory = plugin.getDataFolder().toPath().resolve("restoration");
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
    }

    enum Phase { ACTIVE, WAITING, RESTORING, COOLDOWN, PAUSED, SAVING, LOADING, WRITING, ERROR }

    record Pos(int x, int y, int z) {
        Pos(Block b) { this(b.getX(), b.getY(), b.getZ()); }
        Block block(World world) { return world.getBlockAt(x, y, z); }
        long chunk() { return ((long)(x >> 4) << 32) | ((z >> 4) & 0xffffffffL); }
    }

    static final class Change {
        final String original;
        String expected;
        Change(String original) { this.original = original; }
    }

    record Bounds(int x, int y, int z, int width, int height, int depth) {
        long size() { return Math.multiplyExact(Math.multiplyExact((long)width, height), depth); }
        Pos at(int index) {
            return new Pos(x + index / height % width, y + index % height, z + index / height / width);
        }
    }

    private Path file(String id, String extension) {
        if (!id.matches("[a-zA-Z0-9_-]+")) throw new IllegalArgumentException("Invalid arena ID");
        return directory.resolve(id + extension);
    }

    private FileConfiguration config(String id) {
        return plugin.getZoneConfigManager().getZoneConfig(id);
    }

    private Bounds bounds(CapturePoint point, boolean snapshot) {
        FileConfiguration settings = config(point.getId());
        World w = point.getLocation().getWorld();
        int bottom = point.getCuboidMinY(), top = point.getCuboidMaxY();
        if (!point.isCuboid()) {
            if (snapshot && (!settings.isInt("rollback.min-y") || !settings.isInt("rollback.max-y")))
                throw new IllegalArgumentException("Set rollback.min-y and max-y for circular snapshots");
            bottom = settings.getInt("rollback.min-y", w.getMinHeight());
            top = settings.getInt("rollback.max-y", w.getMaxHeight() - 1);
        }
        if (bottom < w.getMinHeight() || top >= w.getMaxHeight() || bottom > top)
            throw new IllegalArgumentException("Invalid vertical bounds");
        Bounds result = new Bounds(point.getCuboidMinX(), bottom, point.getCuboidMinZ(),
            point.getCuboidWidthBlocks(), top - bottom + 1, point.getCuboidDepthBlocks());
        if (snapshot && (result.size() > plugin.getConfig().getInt("rollback.max-snapshot-blocks", 2000000)
            || result.size() < 1)) throw new IllegalArgumentException("Snapshot exceeds block limit");
        return result;
    }

    private final class Job {
        final String id, kind;
        final CapturePoint point;
        final World world;
        final Bounds area;
        final boolean snapshot;
        final String geometry;
        final Map<Pos, Change> changes = new LinkedHashMap<>();
        final Set<Pos> pending = new LinkedHashSet<>();
        final StringBuilder journal = new StringBuilder();
        final int batch, delay, cooldown;
        Phase phase = Phase.ACTIVE;
        long deadline;
        int cursor, skipped;
        List<Pos> order;
        ArenaSnapshot clipboard;
        CompletableFuture<Void> io;
        volatile Exception failure;

        Job(CapturePoint point, String kind, boolean snapshot) {
            this.point = point;
            this.kind = kind;
            this.snapshot = snapshot;
            id = point.getId();
            world = Objects.requireNonNull(point.getLocation().getWorld());
            area = bounds(point, snapshot);
            geometry = world.getUID() + ":" + point.isCuboid() + ":" + area + ":" +
                point.getLocation().getX() + ":" + point.getLocation().getZ();
            FileConfiguration conf = config(id);
            batch = Math.max(1, Math.min(10000, conf.getInt("rollback.blocks-per-tick", 100)));
            delay = BattleRules.seconds(conf.getString("rollback.delay", "5m"));
            cooldown = BattleRules.seconds(conf.getString("rollback.cooldown-after-restore", "30s"));
            if (snapshot && !Bukkit.getPluginManager().isPluginEnabled("WorldEdit"))
                throw new IllegalArgumentException("WorldEdit required for SNAPSHOT");
        }

        String currentGeometry() {
            CapturePoint live = plugin.getCapturePoint(id);
            if (live == null || live.getLocation().getWorld() != world) return "";
            return world.getUID() + ":" + live.isCuboid() + ":" + bounds(live, snapshot) + ":"
                + live.getLocation().getX() + ":" + live.getLocation().getZ();
        }

        boolean contains(Block b) {
            return b.getWorld().equals(world) && b.getY() >= area.y && b.getY() < area.y + area.height
                && point.contains(b.getLocation(), 0);
        }

        int total() { return snapshot ? (int)area.size() : changes.size(); }

        void persist() {
            String data = String.join("\n", geometry, kind, String.valueOf(snapshot), phase.name(),
                String.valueOf(deadline), String.valueOf(cursor), String.valueOf(changes.size()));
            plugin.stateWriter.execute(() -> {
                try { StateWriter.atomic(file(id, ".job"), data); }
                catch (IOException bad) { failure = bad; }
            });
        }

        void mark(BlockState before) {
            if (snapshot) return;
            Pos pos = new Pos(before.getBlock());
            String data = before.getBlockData().getAsString();
            Change old = changes.get(pos);
            if (old == null) {
                changes.put(pos, new Change(data));
                append(pos, data, "?");
            }
            pending.add(pos);
        }

        void append(Pos pos, String original, String expected) {
            journal.append(pos.x).append(' ').append(pos.y).append(' ').append(pos.z)
                .append(' ').append(original).append(' ').append(expected).append('\n');
        }

        void captureAfter() {
            if (pending.isEmpty()) return;
            for (Pos pos : pending) {
                Change change = changes.get(pos);
                change.expected = pos.block(world).getBlockData().getAsString();
                append(pos, change.original, change.expected);
            }
            pending.clear();
            flushJournal();
            persist();
        }

        void flushJournal() {
            if (journal.isEmpty()) return;
            String text = journal.toString();
            journal.setLength(0);
            plugin.stateWriter.execute(() -> {
                try {
                    Files.writeString(file(id, ".changes"), text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException bad) { failure = bad; }
            });
        }

        void loadChanges() throws IOException {
            if (!Files.exists(file(id, ".changes"))) return;
            try (var lines = Files.lines(file(id, ".changes"))) {
                lines.forEach(line -> {
                    String[] parts = line.split(" ", 5);
                    Pos pos = new Pos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
                    if (!point.contains(new Location(world, pos.x, pos.y, pos.z), 0)
                        || pos.y < area.y || pos.y >= area.y + area.height) throw new IllegalArgumentException("Position outside arena");
                    Change change = changes.computeIfAbsent(pos, p -> new Change(parts[3]));
                    if (!change.original.equals(parts[3])) throw new IllegalArgumentException("Inconsistent block history");
                    change.expected = parts[4];
                });
            }
            if (changes.values().stream().anyMatch(v -> "?".equals(v.expected)))
                throw new IOException("Interrupted block update");
        }

        void transition(Phase next) {
            phase = next;
            persist();
            plugin.refreshPointVisuals(id);
        }

        void fail(Exception e) {
            failure = e;
            phase = Phase.ERROR;
            locked.add(id);
            plugin.getLogger().severe("Restoration locked for " + id + ": " + e);
        }

        void prepare() {
            if (snapshot) {
                clipboard = new ArenaSnapshot(area.width, area.height, area.depth);
                transition(Phase.LOADING);
                io = CompletableFuture.runAsync(() -> {
                    try {
                        if (!Files.readString(file(id, ".layout")).equals(geometry)) throw new IOException("Arena bounds changed");
                        clipboard.load(file(id, ".schem"));
                    } catch (IOException e) { throw new UncheckedIOException(e); }
                }, plugin.stateWriter::execute);
            } else {
                order = new ArrayList<>(changes.keySet());
                order.sort(java.util.Comparator.comparingLong(Pos::chunk).thenComparingInt(Pos::y));
                transition(Phase.RESTORING);
            }
        }

        void step(long until) throws Exception {
            if (phase == Phase.ERROR) return;
            if (Bukkit.getWorld(world.getUID()) != world) return;
            if (failure != null) throw failure;
            captureAfter();
            if (phase == Phase.ACTIVE || phase == Phase.PAUSED || System.currentTimeMillis() < deadline) return;
            if (phase == Phase.COOLDOWN) { discard(this); return; }
            if (phase == Phase.WAITING) { prepare(); return; }
            if (phase == Phase.LOADING || phase == Phase.WRITING) {
                if (!io.isDone()) return;
                io.join();
                if (phase == Phase.WRITING) { discard(this); return; }
                transition(Phase.RESTORING);
            }
            if (!geometry.equals(currentGeometry())) throw new IOException("Arena geometry changed");
            boolean saving = phase == Phase.SAVING;
            int limit = Math.min(total(), cursor + batch);
            int initial = cursor;
            while (cursor < limit && System.nanoTime() < until) {
                Pos pos = snapshot ? area.at(cursor) : order.get(cursor);
                if (!world.isChunkLoaded(pos.x >> 4, pos.z >> 4)) {
                    if (loading == null) loading = world.getChunkAtAsync(pos.x >> 4, pos.z >> 4, true);
                    if (!loading.isDone()) break;
                    loading.join();
                    loading = null;
                    if (!world.isChunkLoaded(pos.x >> 4, pos.z >> 4)) break;
                }
                loading = null;
                Block b = pos.block(world);
                if (snapshot) {
                    if (contains(b)) {
                        if (!saving) evacuate(b);
                        clipboard.transfer(b, pos.x - area.x, pos.y - area.y, pos.z - area.z, saving);
                    }
                } else {
                    Change change = changes.get(pos);
                    String current = b.getBlockData().getAsString();
                    if (!current.equals(change.original)) {
                        if (current.equals(change.expected) && !(b.getState() instanceof TileState)) {
                            var data = Bukkit.createBlockData(change.original);
                            if (!data.getMaterial().isAir()) evacuate(b);
                            b.setBlockData(data, false);
                        } else skipped++;
                    }
                }
                cursor++;
            }
            if (cursor < total()) {
                if (cursor != initial && cursor / 1000 != initial / 1000) persist();
                return;
            }
            if (saving) {
                transition(Phase.WRITING);
                io = CompletableFuture.runAsync(() -> {
                    try {
                        clipboard.save(file(id, ".schem"));
                        StateWriter.atomic(file(id, ".layout"), geometry);
                    } catch (IOException e) { throw new UncheckedIOException(e); }
                }, plugin.stateWriter::execute);
                return;
            }
            if (skipped > 0) plugin.getLogger().warning(id + ": skipped " + skipped + " conflicting edits");
            deadline = System.currentTimeMillis() + cooldown * 1000L;
            clipboard = null;
            transition(Phase.COOLDOWN);
        }

        CompletableFuture<Chunk> loading;

        void evacuate(Block b) throws IOException {
            for (Player player : occupants) {
                if (!world.equals(player.getWorld()) || !player.getBoundingBox().overlaps(
                    org.bukkit.util.BoundingBox.of(b))) continue;
                Location safe = world.getSpawnLocation();
                if (contains(safe.getBlock()) || !safe.getBlock().isPassable() ||
                    !safe.clone().add(0, 1, 0).getBlock().isPassable() ||
                    !safe.clone().subtract(0, 1, 0).getBlock().getType().isSolid() || !player.teleport(safe))
                    throw new IOException("Move " + player.getName() + " clear of " + id + " and retry");
            }
        }
    }

    private List<Player> occupants = List.of();
    boolean busy(String id) { return jobs.containsKey(id) || locked.contains(id); }

    String status(String id) {
        return locked.contains(id) ? "ERROR" : jobs.containsKey(id) ? jobs.get(id).phase.name() : "READY";
    }

    Map<String, Object> details(String id) {
        Job job = jobs.get(id);
        int total = job == null ? 0 : job.total();
        return Map.of("status", status(id), "blocks", total,
            "progress", total == 0 ? 0 : (int)(100L * job.cursor / total),
            "remaining", job == null ? 0 : Math.max(0, (job.deadline - System.currentTimeMillis()) / 1000));
    }

    Map<String, Object> snapshot() {
        Map<String, Object> all = new LinkedHashMap<>();
        plugin.getCapturePoints().keySet().forEach(id -> all.put(id, details(id)));
        return all;
    }

    String validate(CapturePoint point) {
        String id = point.getId();
        if (locked.contains(id)) return "Restoration locked. Inspect restoration/" + id + ".job";
        if (!config(id).getBoolean("rollback.enabled")) return "";
        try {
            String mode = config(id).getString("rollback.mode", "CHANGES");
            if (!mode.equals("SNAPSHOT") && !mode.equals("CHANGES")) return "rollback.mode must be CHANGES or SNAPSHOT";
            Job job = new Job(point, "capture", mode.equals("SNAPSHOT"));
            file(id, ".job");
            if (job.snapshot && (!Files.isRegularFile(file(id, ".schem")) || !Files.exists(file(id, ".layout"))
                || !job.geometry.equals(Files.readString(file(id, ".layout"))))) return "Save a matching WorldEdit snapshot first";
            if (!config(id).getBoolean("rollback.protection.prevent-item-duplication", true)
                || !config(id).getBoolean("rollback.protection.prevent-block-drops", true)
                || !config(id).getBoolean("rollback.protection.prevent-container-looting", true)
                || !config(id).getBoolean("rollback.protection.lock-during-restoration", true))
                return "All rollback.protection safeguards must be enabled";
            return "";
        } catch (Exception bad) { return bad.toString(); }
    }

    static boolean intersects(Bounds a, Bounds b) {
        return a.x < b.x + b.width && b.x < a.x + a.width && a.z < b.z + b.depth && b.z < a.z + a.depth
            && a.y < b.y + b.height && b.y < a.y + a.height;
    }

    private boolean overlaps(Job job) {
        for (Job existing : jobs.values()) {
            if (existing.world != job.world) continue;
            if (intersects(job.area, existing.area)) return true;
        }
        return false;
    }

    boolean begin(CapturePoint point, String kind) {
        if (point == null) return false;
        String id = point.getId();
        if (busy(id)) {
            Job current = jobs.get(id);
            return current != null && current.phase == Phase.ACTIVE && current.kind.equals("conquest") && current.kind.equals(kind);
        }
        if (!config(id).getBoolean("rollback.enabled")) {
            if (!jobs.isEmpty() && overlaps(new Job(point, kind, false))) return false;
            return true;
        }
        String problem = validate(point);
        if (!problem.isEmpty()) {
            plugin.getLogger().warning(id + ": " + problem);
            return false;
        }
        Job job = new Job(point, kind, "SNAPSHOT".equals(config(id).getString("rollback.mode")));
        if (overlaps(job)) return false;
        for (CapturePoint other : plugin.getCapturePoints().values()) {
            String otherId = other.getId();
            if (otherId.equals(id) || !Objects.equals(other.getLocation().getWorld(), job.world)) continue;
            if (!plugin.isPointActive(otherId) && !plugin.isKothZoneActive(otherId) && !plugin.conquestActive(otherId)) continue;
            if (intersects(job.area, bounds(other, false))) return false;
        }
        jobs.put(id, job);
        job.persist();
        plugin.stateWriter.flush();
        if (job.failure != null) { job.fail(job.failure); return false; }
        return true;
    }

    void end(String id, String trigger) {
        Job job = jobs.get(id);
        if (job == null || job.phase != Phase.ACTIVE || !trigger.startsWith(job.kind + "-")) return;
        if (!config(id).getBoolean("rollback.triggers." + trigger, true)) {
            discard(job);
            return;
        }
        job.deadline = System.currentTimeMillis() + 1000L * job.delay;
        job.transition(Phase.WAITING);
    }

    private void discard(Job job) {
        jobs.remove(job.id);
        plugin.stateWriter.execute(() -> {
            try {
                Files.deleteIfExists(file(job.id, ".job"));
                Files.deleteIfExists(file(job.id, ".changes"));
            } catch (IOException e) {
                plugin.getLogger().severe("Cannot retire recovery data: " + e);
            }
        });
        plugin.refreshPointVisuals(job.id);
    }

    String command(String op, String id) {
        CapturePoint point = plugin.getCapturePoint(id);
        if (point == null) throw new IllegalArgumentException("Unknown zone " + id);
        Job job = jobs.get(id);
        if (op.equals("info")) return Files.exists(file(id, ".layout")) ? "Snapshot recorded for " + id : "No snapshot";
        if (op.equals("preview")) return id + " " + details(id) + " bounds " + bounds(point, false)
            + " mode " + config(id).getString("rollback.mode", "CHANGES");
        if (locked.contains(id)) throw new IllegalArgumentException("Arena locked. Check the server log.");
        if (op.equals("save") && !busy(id) && !plugin.isPointActive(id) && !plugin.isKothZoneActive(id) && !plugin.conquestActive(id)) {
            job = new Job(point, "snapshot", true);
            if (overlaps(job)) throw new IllegalArgumentException("Overlapping arena");
            job.clipboard = new ArenaSnapshot(job.area.width, job.area.height, job.area.depth);
            jobs.put(id, job);
            job.transition(Phase.SAVING);
        } else if (op.equals("pause") && job != null && (job.phase == Phase.RESTORING || job.phase == Phase.WAITING)) {
            job.transition(Phase.PAUSED);
        } else if (op.equals("resume") && job != null && job.phase == Phase.PAUSED) {
            job.transition(Phase.WAITING);
        } else if (op.equals("restore") && !plugin.isPointActive(id) && !plugin.isKothZoneActive(id) && !plugin.conquestActive(id)) {
            if (job == null && "SNAPSHOT".equals(config(id).getString("rollback.mode"))
                && config(id).getBoolean("rollback.enabled") && begin(point, "manual")) job = jobs.get(id);
            if (job == null || (job.phase != Phase.WAITING && !(job.kind.equals("manual") && job.phase == Phase.ACTIVE)))
                throw new IllegalArgumentException("No pending restoration");
            job.deadline = 0;
            job.transition(Phase.WAITING);
        } else throw new IllegalArgumentException("Operation unavailable in " + status(id));
        return id + ": " + status(id);
    }

    void reconcile() {
        for (Job job : new ArrayList<>(jobs.values())) {
            if (job.kind.equals("conquest") && !plugin.conquestActive(job.id)) end(job.id, "conquest-ended");
        }
    }

    void recover() {
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.list(directory)) {
            for (Path path : files.filter(p -> p.toString().endsWith(".job")).toList()) {
                String id = path.getFileName().toString().replaceFirst("[.]job$", "");
                try {
                    List<String> data = Files.readAllLines(path);
                    Job job = new Job(Objects.requireNonNull(plugin.getCapturePoint(id)), data.get(1), Boolean.parseBoolean(data.get(2)));
                    if (!job.geometry.equals(data.get(0)) || overlaps(job)) throw new IOException("Geometry conflict");
                    Phase phase = Phase.valueOf(data.get(3));
                    if (phase == Phase.SAVING || phase == Phase.WRITING || phase == Phase.ERROR)
                        throw new IOException("Interrupted snapshot. Verify baseline before recovering");
                    job.deadline = Long.parseLong(data.get(4));
                    job.cursor = Integer.parseInt(data.get(5));
                    if (!job.snapshot) job.loadChanges();
                    if (job.changes.size() < Integer.parseInt(data.get(6)) || job.cursor < 0 || job.cursor > job.total())
                        throw new IOException("Incomplete journal");
                    jobs.put(id, job);
                    if (phase == Phase.ACTIVE && job.kind.equals("conquest") && plugin.conquestActive(id)) continue;
                    if (phase == Phase.ACTIVE) job.deadline = System.currentTimeMillis() + job.delay * 1000L;
                    job.transition(phase == Phase.PAUSED || phase == Phase.COOLDOWN ? phase : Phase.WAITING);
                } catch (Exception | LinkageError bad) {
                    locked.add(id);
                    plugin.getLogger().severe("Locked " + id + " after recovery failed: " + bad);
                }
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private void tick() {
        if (jobs.isEmpty()) return;
        long start = System.nanoTime();
        long until = start + Math.max(1, Math.min(20, plugin.getConfig().getInt("rollback.tick-budget-ms", 2))) * 1000000L;
        List<Job> active = new ArrayList<>(jobs.values());
        Collections.rotate(active, ++rotation % active.size());
        occupants = new ArrayList<>(Bukkit.getOnlinePlayers());
        for (Job job : active) {
            try { job.step(until); }
            catch (Exception | LinkageError e) { job.fail(new IllegalStateException(e)); }
        }
        occupants = List.of();
        if (plugin.getConfig().getBoolean("settings.debug-mode") && rotation % 200 == 0)
            plugin.getLogger().info("Rollback jobs " + active.size() + ", last tick " + (System.nanoTime() - start) / 1000 + "us");
    }

    void close() {
        for (Job job : jobs.values()) {
            job.captureAfter();
            job.persist();
        }
        plugin.stateWriter.flush();
    }

    private Job at(Block block) {
        if (block == null) return null;
        for (Job job : jobs.values()) if (job.contains(block)) return job;
        return null;
    }

    private boolean protectedAt(Block block) {
        if (block == null) return false;
        for (String id : locked) if (plugin.isWithinZone(plugin.getCapturePoint(id), block.getLocation())) return true;
        Job job = at(block);
        return job != null && job.phase != Phase.ACTIVE;
    }

    private boolean record(BlockState before, String type) {
        Block block = before.getBlock();
        if (protectedAt(block)) return false;
        Job job = at(block);
        if (job == null) return true;
        if (job.failure != null) return false;
        if (!config(job.id).getBoolean("rollback.restore." + type, true)) return false;
        if (before instanceof TileState && (!job.snapshot || !config(job.id).getBoolean("rollback.restore.containers", true))) return false;
        if (before instanceof org.bukkit.inventory.InventoryHolder) return false;
        if (before.getBlockData() instanceof Bed bed) {
            Block other = block.getRelative(bed.getPart() == Bed.Part.FOOT ? bed.getFacing() : bed.getFacing().getOppositeFace());
            if (at(other) != job) return false;
            job.mark(other.getState());
        } else if (before.getBlockData() instanceof Bisected half && !(before.getBlockData() instanceof org.bukkit.block.data.type.Stairs)
            && !(before.getBlockData() instanceof org.bukkit.block.data.type.TrapDoor)) {
            Block other = block.getRelative(half.getHalf() == Bisected.Half.BOTTOM ? BlockFace.UP : BlockFace.DOWN);
            if (other.getType() == before.getType()) {
                if (at(other) != job) return false;
                job.mark(other.getState());
            }
        }
        job.mark(before);
        if (job.journal.length() >= 16384) job.flushJournal();
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Block b = event.getBlock();
        if (!inside(b)) {
            if (inLayout(b) && b.getState() instanceof TileState) event.setCancelled(true);
            return;
        }
        if (!record(b.getState(), "broken-blocks")) event.setCancelled(true);
        else if (at(b) != null) {
            event.setDropItems(false);
            event.setExpToDrop(0);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (jobs.isEmpty() && locked.isEmpty()) return;
        List<BlockState> affected = event instanceof BlockMultiPlaceEvent multi
            ? multi.getReplacedBlockStates() : List.of(event.getBlockReplacedState());
        Job job = at(event.getBlock());
        for (BlockState before : affected) {
            if (at(before.getBlock()) != job || (job != null && before.getBlock().getState() instanceof TileState)
                || !record(before, "placed-blocks")) {
                event.setCancelled(true);
                return;
            }
        }
    }

    private void explosion(List<Block> blocks, java.util.function.Consumer<Float> yield) {
        if (jobs.isEmpty() && locked.isEmpty()) return;
        blocks.removeIf(b -> inside(b) && !record(b.getState(), "explosions"));
        for (Job job : jobs.values()) job.flushJournal();
        if (blocks.stream().anyMatch(b -> at(b) != null)) yield.accept(0f);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explode(EntityExplodeEvent event) { explosion(event.blockList(), event::setYield); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explodeBlock(BlockExplodeEvent event) { explosion(event.blockList(), event::setYield); }

    @EventHandler(ignoreCancelled = true)
    public void drops(BlockDropItemEvent event) {
        if (inside(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        Block b = event.getToBlock();
        if (at(event.getBlock()) != at(b) || (inside(b) && !record(b.getState(), "fluids"))) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void burn(BlockBurnEvent e) {
        if (inside(e.getBlock()) && !record(e.getBlock().getState(), "fire")) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void ignite(BlockIgniteEvent e) {
        if (e.getIgnitingBlock() != null && at(e.getIgnitingBlock()) != at(e.getBlock())
            || inside(e.getBlock()) && !record(e.getBlock().getState(), "fire")) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void spread(BlockSpreadEvent e) {
        if (at(e.getBlock()) != at(e.getSource()) || inside(e.getBlock()) && !record(e.getBlock().getState(), "fire"))
            e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void fade(BlockFadeEvent e) {
        if (inside(e.getBlock()) && !record(e.getBlock().getState(), "fire")) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void form(BlockFormEvent e) {
        if (inside(e.getBlock()) && !record(e.getBlock().getState(), "fluids")) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void bucket(PlayerBucketEmptyEvent e) {
        if (inside(e.getBlock()) && !record(e.getBlock().getState(), "fluids")) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void fill(PlayerBucketFillEvent e) {
        if (inside(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void blocks(EntityChangeBlockEvent e) {
        if (inside(e.getBlock())) e.setCancelled(true);
    }

    private boolean inLayout(Block b) {
        if (b == null) return false;
        Location at = b.getLocation();
        for (CapturePoint p : plugin.getCandidateCapturePoints(at, 0)) {
            if (!p.contains(at, 0)) continue;
            FileConfiguration zone = config(p.getId());
            if (zone.getBoolean("rollback.enabled") && "SNAPSHOT".equals(zone.getString("rollback.mode"))
                && (p.isCuboid() || (b.getY() >= zone.getInt("rollback.min-y") && b.getY() <= zone.getInt("rollback.max-y")))) return true;
        }
        return false;
    }

    private boolean inside(Block b) { return at(b) != null || protectedAt(b); }

    @EventHandler(ignoreCancelled = true)
    public void interact(PlayerInteractEvent event) {
        Block b = event.getClickedBlock();
        if (b != null && (protectedAt(b) || (inside(b) || inLayout(b)) && b.getState() instanceof TileState && event.getAction().isRightClick()))
            event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void open(InventoryOpenEvent e) {
        Location l = e.getInventory().getLocation();
        if (l != null && (inside(l.getBlock()) || inLayout(l.getBlock()))) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void transfer(InventoryMoveItemEvent e) {
        Location from = e.getSource().getLocation(), to = e.getDestination().getLocation();
        if (from != null && (inside(from.getBlock()) || inLayout(from.getBlock())) || to != null && (inside(to.getBlock()) || inLayout(to.getBlock()))) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void dispense(BlockDispenseEvent e) {
        if (inside(e.getBlock()) || inLayout(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void extend(BlockPistonExtendEvent e) {
        if (inside(e.getBlock()) || inside(e.getBlock().getRelative(e.getDirection()))
            || e.getBlocks().stream().anyMatch(b -> inside(b) || inside(b.getRelative(e.getDirection())))) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void retract(BlockPistonRetractEvent e) {
        if (inside(e.getBlock()) || e.getBlocks().stream().anyMatch(b -> inside(b)
            || inside(b.getRelative(e.getDirection())))) e.setCancelled(true);
    }
}
