package org.vaylorm.mattikagent.tools;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Выполняет короткую операцию Bukkit в основном потоке без ожидания на нём. */
public final class PaperMainThreadExecutor {
    private PaperMainThreadExecutor() {}

    public static <T> T call(Plugin plugin, Callable<T> operation) throws Exception {
        if (Bukkit.isPrimaryThread()) return operation.call();
        FutureTask<T> task = new FutureTask<>(operation);
        Bukkit.getScheduler().runTask(plugin, task);
        try {
            return task.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw e;
        } catch (java.util.concurrent.TimeoutException e) {
            task.cancel(false);
            throw e;
        }
    }
}
