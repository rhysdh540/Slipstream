package dev.rdh.slipstream.macos;

import java.util.Arrays;
import java.util.function.IntPredicate;

final class MacosSurfacePool {
    static final int SIZE = 3;
    final long[] surfaces = new long[SIZE];
    private final long[] buffers = new long[SIZE];
    private final long layer, queue, released;
    private final long[] since = new long[SIZE];
    private final MacosHud hud;
    private int shown = -1;
    private final boolean[] pending = new boolean[SIZE];
    private int waiting;

    /** @param released {@link Macos#releaseCallback} */
    MacosSurfacePool(long window, long released) {
        this.released = released;
        long queue = 0, layer = 0;
        try {
            queue = Macos.createQueue(SIZE);
            layer = Macos.attach(window);
            hud = Macos.HUD ? new MacosHud(Macos.send(layer, "superlayer")) : null;
        } catch (Throwable t) {
            if (layer != 0) Macos.detach(layer);
            if (queue != 0) Macos.destroyQueue(queue);
            throw t;
        }
        this.layer = layer;
        this.queue = queue;
    }

    void allocate(int width, int height) {
        Macos.queueSize(queue, width, height);
        for (int i = 0; i < SIZE; i++) {
            surfaces[i] = Macos.surface(width, height);
            buffers[i] = Macos.registerSurface(queue, surfaces[i]);
        }
        if (Macos.HUD) hud.resize(width, height);
    }

    synchronized int free(IntPredicate ready) {
        Macos.collectQueue(queue);
        int index = findFree(ready);
        if (index < 0) {
            Macos.dropUnconsumed(queue);
            index = findFree(ready);
        }
        return index;
    }

    private int findFree(IntPredicate ready) {
        for (int offset = 1; offset <= SIZE; offset++) {
            int i = (shown + offset) % SIZE;
            if (i != shown && !pending[i] && ready.test(i) && !Macos.inUse(surfaces[i])) return i;
        }
        return -1;
    }

    void show(int index) {
        synchronized (this) {
            Macos.enqueue(queue, buffers[index], released, Macos.hostTime());
        }
        begin(index);
    }

    void showLater(int index) {
        synchronized (this) {
            pending[index] = true;
            since[index] = Macos.hostTime();
            waiting++;
        }
        begin(index);
    }

    private void begin(int index) {
        if (shown < 0) Macos.commit(layer, queue);
        if (Macos.HUD) hud.present();
        shown = index;
    }

    synchronized void enqueue(int index) {
        if (!pending[index]) return;
        if (buffers[index] != 0) Macos.enqueue(queue, buffers[index], released, since[index]);
        pending[index] = false;
        waiting--;
        notifyAll();
    }

    synchronized void settle() {
        long deadline = System.nanoTime() + 1_000_000_000L;
        while (waiting > 0) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                Arrays.fill(pending, false);
                waiting = 0;
                return;
            }
            try {
                wait(left / 1_000_000L + 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    void hide() {
        settle();
        if (shown < 0) return; // already hidden
        Macos.commit(layer, 0);
        Macos.flushQueue(queue);
        if (Macos.HUD) hud.hide();
        shown = -1;
    }

    void release() {
        settle();
        for (int i = 0; i < SIZE; i++) {
            if (buffers[i] != 0) Macos.unregisterSurface(queue, buffers[i]);
            buffers[i] = 0;
            if (surfaces[i] != 0) Macos.release(surfaces[i]);
            surfaces[i] = 0;
        }
        shown = -1;
    }

    void close() {
        if (Macos.HUD) hud.close();
        Macos.detach(layer);
        release();
        Macos.destroyQueue(queue);
    }
}
