package com.logichh.capturezones;

import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.logging.Logger;

final class StateWriter implements AutoCloseable {
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "CaptureZones-state"));

    void execute(Runnable task) {
        executor.execute(task);
    }

    void save(Path file, String data, Logger logger) {
        execute(() -> {
            try {
                atomic(file, data);
            } catch (IOException e) {
                logger.severe("Cannot save " + file + ": " + e);
            }
        });
    }

    static void atomic(Path file, String data) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, data);
        replace(temp, file);
    }

    static void replace(Path temp, Path file) throws IOException {
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    void flush() {
        CompletableFuture.runAsync(() -> {}, executor).join();
    }

    public void close() {
        flush();
        executor.shutdown();
    }
}
