package dev.rdh.slipstream.macos;

import dev.rdh.slipstream.GlPresenter;
import org.lwjgl.BufferUtils;

import java.nio.ByteBuffer;
import java.util.concurrent.locks.LockSupport;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL32.*;

public final class MacosPresenter implements GlPresenter {
    private final long context, window;
    private final MacosSurfacePool pool;
    private final Thread owner = Thread.currentThread();
    private final int[] textures = new int[MacosSurfacePool.SIZE];
    private final int[] framebuffers = new int[MacosSurfacePool.SIZE];
    private int sourceFramebuffer;
    private int width, height;
    private final ByteBuffer mask = BufferUtils.createByteBuffer(4);
    private final float[] clear = new float[4];
    private boolean closed;
    private long scheduled;
    private final long flushed;

    private static final boolean DEBUG = Boolean.getBoolean("slipstream.debugPacing");
    // overlap by default. strict while a frame sits in overlap's queue, strict showed frames sooner than that the last
    // time it ran, and waiting out the GPU wouldn't miss a refresh. back to overlap once strict misses a refresh or stops
    // showing frames sooner than overlap did
    private static final int SETTLE = 8, SAMPLES = 16, HOLD = 32;
    private boolean strict, queued;
    private int settled, samples, held;
    // cpu: busy time without GPU waits; wait: how long the GPU runs on after submit
    private long lastFrame, idle, waited, interval, cpu, wait;
    // overlap measures the wait with one fence at a time, polled while pacing and at the next frame. only while frames
    // queue up, the one time overlap needs it: a fence a frame costs about 0.7ms of frame time p95
    private long fence, fencedAt;
    private final long released;
    private volatile long refresh;
    private final long[] fresh = new long[16];
    private int freshCount; // guarded by fresh
    // latency: the current mode's, since it settled; the others: each mode's when it was last left
    private long latency, strictLatency, overlapLatency;

    public MacosPresenter(long window) {
        if (window == 0) throw new IllegalArgumentException("Missing Cocoa window");
        context = Macos.currentContext();
        if (context == 0) throw new IllegalStateException("No current OpenGL context");
        this.window = window;
        released = Macos.releaseCallback(this::displayed);
        try {
            pool = new MacosSurfacePool(window, released);
        } catch (RuntimeException | Error failure) {
            Macos.free(released);
            throw failure;
        }
        scheduled = Macos.scheduledFlush();
        flushed = scheduled == 0 ? 0 : Macos.callback(index -> pool.enqueue((int) index));
    }

    @Override
    public void present(int texture, int width, int height) {
        if (texture == 0) throw new IllegalArgumentException("Invalid texture");
        present(texture, 0, width, height);
    }

    @Override
    public void presentFramebuffer(int framebuffer, int width, int height) {
        if (framebuffer < 0) throw new IllegalArgumentException("Invalid framebuffer");
        present(0, framebuffer, width, height);
    }

    private void present(int texture, int framebuffer, int width, int height) {
        checkContext();
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid frame");
        int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        boolean srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
        try {
            measure();
            if (this.width != width || this.height != height) resize(width, height);
            int next = pool.free(i -> true);
            if (next < 0) {
                if (strict) awaitGpuTimed(submit());
                return;
            }
            if (texture != 0) {
                if (sourceFramebuffer == 0) sourceFramebuffer = glGenFramebuffers();
                framebuffer = sourceFramebuffer;
            }
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            if (texture != 0) glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_FRAMEBUFFER_SRGB);
            if (!Macos.CONTENTS_OPAQUE) {
                // fallback: the compositor blends by the frame's alpha, so overwrite it in the source, at some cost
                glGetBooleanv(GL_COLOR_WRITEMASK, mask);
                glGetFloatv(GL_COLOR_CLEAR_VALUE, clear);
                glColorMask(false, false, false, true);
                glClearColor(0, 0, 0, 1);
                glClear(GL_COLOR_BUFFER_BIT);
                glColorMask(mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                glClearColor(clear[0], clear[1], clear[2], clear[3]);
            }
            boolean later = !strict && scheduled != 0 && Macos.scheduleFlush(scheduled, flushed, next);
            if (!strict && scheduled != 0 && !later) scheduled = 0;
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[next]);
            glBlitFramebuffer(0, 0, width, height, 0, height, width, 0, GL_COLOR_BUFFER_BIT, GL_NEAREST);
            if (strict) {
                long frame = submit();
                pool.show(next);
                awaitGpuTimed(frame);
            } else if (later) {
                if (queued) fence();
                // callback can run before glFlush returns, so mark the surface as pending beforehand
                pool.showLater(next);
                glFlush();
            } else {
                if (queued) fence();
                glFlush();
                pool.show(next);
            }
        } finally {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            if (scissor) glEnable(GL_SCISSOR_TEST);
            if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
        }
    }

    private void measure() {
        long now = System.nanoTime();
        if (lastFrame != 0) {
            // exponential averages over 8 frames
            interval = average(interval, now - lastFrame);
            cpu = average(cpu, Math.max(0, now - lastFrame - idle - waited));
            pollFence();
            decide();
        }
        lastFrame = now;
        idle = waited = 0;
    }

    private static long average(long average, long sample) {
        return average == 0 ? sample : average + (sample - average) / 8;
    }

    // runs on whichever thread collects the image queue
    private void displayed(long latency, long refresh) {
        synchronized (fresh) {
            if (freshCount < fresh.length) fresh[freshCount++] = latency;
        }
        this.refresh = refresh;
    }

    private void decide() {
        if (settled < Integer.MAX_VALUE) settled++;
        synchronized (fresh) {
            // feedback arrives a few frames late, so the first frames after a switch may belong to the other mode
            for (int i = 0; i < freshCount && settled > SETTLE; i++) {
                latency = average(latency, fresh[i]);
                if (samples < SAMPLES) samples++;
            }
            freshCount = 0;
        }
        long refresh = this.refresh;
        if (refresh == 0 || samples < SAMPLES) return;
        boolean costs = refreshes(cpu + wait, refresh) > refreshes(cpu, refresh);
        long margin = refresh / 4;
        if (strict) {
            if (costs || latency + margin >= overlapLatency) {
                strictLatency = latency;
                switchTo(false);
            }
            return;
        }
        // more than the frame's own GPU time and the wait for a vblank: a whole frame is sitting in the queue
        queued = latency > interval + refresh && (strictLatency == 0 || latency > strictLatency + margin);
        held = queued && !costs ? held + 1 : 0;
        if (held >= HOLD) {
            overlapLatency = latency;
            switchTo(true);
        }
    }

    private static long refreshes(long nanos, long refresh) {
        return (nanos + refresh - 1) / refresh;
    }

    private void switchTo(boolean strict) {
        if (DEBUG) System.out.printf("[Slipstream] -> %s: interval %.2fms, cpu %.2fms, gpu wait %.2fms, latency %.2fms, refresh %.2fms%n",
                strict ? "strict" : "overlap", interval / 1e6, cpu / 1e6, wait / 1e6, latency / 1e6, refresh / 1e6);
        this.strict = strict;
        latency = settled = samples = held = 0;
        queued = false;
    }

    @Override
    public void idle(long nanos) {
        idle += nanos;
    }

    private static long submit() {
        long sync = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();
        return sync;
    }

    private void awaitGpuTimed(long sync) {
        if (sync == 0) throw new IllegalStateException("glFenceSync failed");
        long start = System.nanoTime();
        // polled: a blocking wait wakes up to a millisecond late, which strict pays every frame
        int result;
        while ((result = glClientWaitSync(sync, 0, 0)) == GL_TIMEOUT_EXPIRED && System.nanoTime() - start < 1_000_000_000L) {
            LockSupport.parkNanos(25_000);
        }
        glDeleteSync(sync);
        if (result == GL_WAIT_FAILED) {
            throw new IllegalStateException("glClientWaitSync failed: 0x" + Integer.toHexString(glGetError()));
        }
        long elapsed = System.nanoTime() - start;
        waited += elapsed;
        wait = average(wait, elapsed);
    }

    private void fence() {
        if (fence != 0) return;
        fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        fencedAt = System.nanoTime();
    }

    // note: without pacing this is only checked at the next frame, so the wait reads up to a frame long
    // that only makes strict look costlier
    private boolean pollFence() {
        if (fence == 0) return true;
        int result = glClientWaitSync(fence, 0, 0);
        if (result == GL_TIMEOUT_EXPIRED) return false;
        if (result != GL_WAIT_FAILED) wait = average(wait, System.nanoTime() - fencedAt);
        glDeleteSync(fence);
        fence = 0;
        return true;
    }

    @Override
    public void pace() {
        checkContext();
        long start = System.nanoTime();
        Macos.pace(window, this::pollFence);
        idle += System.nanoTime() - start;
    }
    @Override
    public void hide() {
        checkContext();
        pool.hide();
    }

    private void resize(int width, int height) {
        pool.hide();
        releaseSurfaces();
        this.width = width;
        this.height = height;
        int rectangle = glGetInteger(0x84F6);
        try {
            pool.allocate(width, height);
            for (int i = 0; i < MacosSurfacePool.SIZE; i++) {
                textures[i] = glGenTextures();
                glBindTexture(0x84F5, textures[i]);
                int error = Macos.texture(context, pool.surfaces[i], width, height);
                if (error != 0) throw new IllegalStateException("CGLTexImageIOSurface2D failed: " + error);
                framebuffers[i] = glGenFramebuffers();
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[i]);
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, 0x84F5, textures[i], 0);
                requireFramebuffer(GL_DRAW_FRAMEBUFFER);
            }
        } catch (RuntimeException | Error failure) {
            releaseSurfaces();
            this.width = this.height = 0;
            throw failure;
        } finally {
            glBindTexture(0x84F5, rectangle);
        }
    }

    private static void requireFramebuffer(int target) {
        if (glCheckFramebufferStatus(target) != GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("Presentation framebuffer incomplete");
        }
    }

    private void checkContext() {
        if (closed) throw new IllegalStateException("Presenter is closed");
        if (Thread.currentThread() != owner || Macos.currentContext() != context) {
            throw new IllegalStateException("Presentation requires the original OpenGL thread and context");
        }
    }

    private void releaseSurfaces() {
        for (int i = 0; i < MacosSurfacePool.SIZE; i++) {
            if (framebuffers[i] != 0) glDeleteFramebuffers(framebuffers[i]);
            if (textures[i] != 0) glDeleteTextures(textures[i]);
            framebuffers[i] = textures[i] = 0;
        }
        pool.release();
    }

    @Override
    public void close() {
        if (closed) return;
        checkContext();
        Macos.stopDisplayLink();
        releaseSurfaces();
        pool.close();
        if (flushed != 0) Macos.free(flushed);
        Macos.free(released);
        if (fence != 0) glDeleteSync(fence);
        if (sourceFramebuffer != 0) glDeleteFramebuffers(sourceFramebuffer);
        closed = true;
    }
}
