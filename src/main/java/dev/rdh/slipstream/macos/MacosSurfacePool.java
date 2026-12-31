package dev.rdh.slipstream.macos;

import java.util.Arrays;
import java.util.function.IntPredicate;

final class MacosSurfacePool {
    static final int SIZE = 3;
    final long[] surfaces;
    private final int size;
    private final long[] buffers, since;
    private final long layer, released;
    private long queue, retired;
    private final MacosHud hud;
    private int shown = -1;
    private final boolean[] pending;
    private int waiting;

    /** @param released {@link Macos#releaseCallback} */
    MacosSurfacePool(long window, long released) {
        this(window, released, SIZE, false);
    }

    /** @param bottomUp whether the first row of a surface is the bottom one */
    MacosSurfacePool(long window, long released, int size, boolean bottomUp) {
        this.released = released;
        this.size = size;
        surfaces = new long[size];
        buffers = new long[size];
        since = new long[size];
        pending = new boolean[size];
        long queue = 0, layer = 0;
        try {
            queue = Macos.createQueue(size);
            layer = Macos.attach(window, bottomUp);
            hud = Macos.HUD ? new MacosHud(Macos.send(layer, "superlayer")) : null;
        } catch (Throwable t) {
            if (layer != 0) Macos.detach(layer);
            if (queue != 0) Macos.destroyQueue(queue);
            throw t;
        }
        this.layer = layer;
        this.queue = queue;
    }

    /** Unhiding the HUD waits for the main thread, so a pool that shows frames from another thread does it up front. */
    void showHud() {
        if (Macos.HUD) hud.show();
    }

    void allocate(int width, int height) {
        Macos.queueSize(queue, width, height);
        for (int i = 0; i < size; i++) {
            surfaces[i] = Macos.surface(width, height);
            buffers[i] = Macos.registerSurface(queue, surfaces[i]);
        }
        if (Macos.HUD) hud.resize(width, height);
    }

    /** The next {@link #allocate} fills a new queue. The old one stays on screen until the first frame of the new one. */
    void replace() {
        long next = Macos.createQueue(size);
        for (int i = 0; i < size; i++) {
            if (surfaces[i] != 0) Macos.release(surfaces[i]);
            surfaces[i] = buffers[i] = 0;
        }
        if (shown < 0 && retired != 0) Macos.destroyQueue(queue);
        else {
            retire();
            retired = queue;
        }
        queue = next;
        shown = -1;
    }

    private void retire() {
        if (retired != 0) Macos.destroyQueue(retired);
        retired = 0;
    }

    int free(IntPredicate ready) {
        return free(ready, false);
    }

    /** @param keepLast whether the last frame still has to be shown when others are dropped to get a surface */
    synchronized int free(IntPredicate ready, boolean keepLast) {
        Macos.collectQueue(queue);
        int index = findFree(ready);
        if (index < 0) {
            Macos.dropUnconsumed(queue);
            if (keepLast && shown >= 0) Macos.enqueue(queue, buffers[shown], released, Macos.hostTime());
            index = findFree(ready);
        }
        return index;
    }

    private int findFree(IntPredicate ready) {
        for (int offset = 1; offset <= size; offset++) {
            int i = (shown + offset) % size;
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
        if (shown < 0) {
            Macos.commit(layer, queue);
            retire();
        }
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
        if (shown < 0 && retired == 0) return; // already hidden
        Macos.commit(layer, 0);
        retire();
        Macos.flushQueue(queue);
        if (Macos.HUD) hud.hide();
        shown = -1;
    }

    void release() {
        settle();
        for (int i = 0; i < size; i++) {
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
        retire();
        Macos.destroyQueue(queue);
    }
}
