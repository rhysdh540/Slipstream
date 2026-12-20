package dev.rdh.slipstream.macos;

import org.lwjgl.opengl.GL;
import org.lwjgl.system.Callback;
import org.lwjgl.system.CallbackI;
import org.lwjgl.system.Library;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.SharedLibrary;
import org.lwjgl.system.libffi.FFICIF;

import java.lang.invoke.MethodHandles;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

import static org.lwjgl.glfw.GLFWNativeCocoa.glfwGetCocoaWindow;
import static org.lwjgl.sdl.SDLProperties.SDL_GetPointerProperty;
import static org.lwjgl.sdl.SDLVideo.*;
import static org.lwjgl.system.JNI.*;
import static org.lwjgl.system.MemoryUtil.memAddress;
import static org.lwjgl.system.MemoryUtil.memGetAddress;
import static org.lwjgl.system.MemoryUtil.memGetDouble;
import static org.lwjgl.system.MemoryUtil.memGetInt;
import static org.lwjgl.system.MemoryUtil.memGetLong;
import static org.lwjgl.system.MemoryUtil.memPutLong;
import static org.lwjgl.system.APIUtil.apiCreateCIF;
import static org.lwjgl.system.libffi.LibFFI.*;
import static org.lwjgl.system.macosx.CoreFoundation.CFRelease;
import static org.lwjgl.system.macosx.ObjCRuntime.*;

public final class Macos {
    private static final SharedLibrary SURFACE = framework("IOSurface");
    private static final SharedLibrary OPENGL = framework("OpenGL");
    private static final SharedLibrary QUARTZ = framework("QuartzCore");
    private static final SharedLibrary DISPATCH = Library.loadNative(Macos.class, "slipstream", "/usr/lib/system/libdispatch.dylib");
    private static final SharedLibrary SYSTEM = Library.loadNative(Macos.class, "slipstream", "/usr/lib/libSystem.B.dylib");
    static final long SEND = getLibrary().getFunctionAddress("objc_msgSend");
    // the JIT folds this, so MacosHud is never loaded at all unless someone asks for the overlay
    static final boolean HUD = System.getenv("MTL_HUD_ENABLED") != null;
    // private CALayer SPI
    static final boolean CONTENTS_OPAQUE = invokePPPZ(objc_getClass("CALayer"), sel_getUid("instancesRespondToSelector:"), sel_getUid("setContentsOpaque:"), SEND);
    private static final long CREATE = symbol(SURFACE, "IOSurfaceCreate");
    private static final long IN_USE = symbol(SURFACE, "IOSurfaceIsInUse");
    private static final long TEX_IMAGE = symbol(OPENGL, "CGLTexImageIOSurface2D");
    private static final long CURRENT_CONTEXT = symbol(OPENGL, "CGLGetCurrentContext");
    private static final long MAIN_THREAD = symbol(SYSTEM, "pthread_main_np");
    private static final long MAIN_QUEUE = symbol(DISPATCH, "_dispatch_main_q");
    private static final long SYNC = symbol(DISPATCH, "dispatch_sync_f");
    // private QuartzCore CAImageQueue API
    private static final long IQ_CREATE = symbol(QUARTZ, "CAImageQueueCreate");
    private static final long IQ_SET_FLAGS = symbol(QUARTZ, "CAImageQueueSetFlags");
    private static final long IQ_SET_SIZE = symbol(QUARTZ, "CAImageQueueSetSize");
    private static final long IQ_REGISTER = symbol(QUARTZ, "CAImageQueueRegisterIOSurfaceBuffer");
    private static final long IQ_DELETE = symbol(QUARTZ, "CAImageQueueDeleteBuffer");
    private static final long IQ_COLLECT = symbol(QUARTZ, "CAImageQueueCollect");
    private static final long IQ_DROP = symbol(QUARTZ, "CAImageQueueConsumeUnconsumedInRange");
    private static final long IQ_INSERT = symbol(QUARTZ, "CAImageQueueInsertImage");
    private static final long IQ_FLUSH = symbol(QUARTZ, "CAImageQueueFlush");
    private static final long IQ_INVALIDATE = symbol(QUARTZ, "CAImageQueueInvalidate");
    private static final long IQ_RELEASED = symbol(QUARTZ, "CAImageQueueGetReleasedImageInfo");
    private static final long HOST_TIME = symbol(SYSTEM, "mach_absolute_time");
    private static final long NUMER, DENOM;
    static {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var timebase = stack.ints(0, 0);
            invokePI(memAddress(timebase), symbol(SYSTEM, "mach_timebase_info"));
            NUMER = timebase.get(0);
            DENOM = timebase.get(1);
        }
    }
    private static final FFICIF DROP_CIF = apiCreateCIF(FFI_DEFAULT_ABI, ffi_type_pointer,
            ffi_type_pointer, ffi_type_uint32, ffi_type_double, ffi_type_double);
    private static final FFICIF INSERT_CIF = apiCreateCIF(FFI_DEFAULT_ABI, ffi_type_uint8,
            ffi_type_pointer, ffi_type_double, ffi_type_uint32, ffi_type_uint64,
            ffi_type_uint32, ffi_type_pointer, ffi_type_pointer);
    private static final SharedLibrary VIDEO = framework("CoreVideo");
    private static volatile long vsyncs;
    private static volatile Thread pacing;
    private static long paced;
    private static long link, callback, screen;

    private Macos() {}

    static SharedLibrary framework(String name) {
        return Library.loadNative(Macos.class, "slipstream", "/System/Library/Frameworks/" + name + ".framework/" + name);
    }

    static long symbol(SharedLibrary library, String name) {
        long address = library.getFunctionAddress(name);
        if (address == 0) throw new IllegalStateException("Missing macOS symbol: " + name);
        return address;
    }

    static long send(long object, String selector) {
        return invokePPP(object, sel_getUid(selector), SEND);
    }

    static long send(long object, String selector, long value) {
        return invokePPPP(object, sel_getUid(selector), value, SEND);
    }

    static void set(long object, String selector, boolean value) {
        invokePPV(object, sel_getUid(selector), value, SEND);
    }

    static long string(String text) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            return send(objc_getClass("NSString"), "stringWithUTF8String:", memAddress(stack.UTF8(text)));
        }
    }

    static void zPosition(long layer, int z) {
        long number = invokePPP(objc_getClass("NSNumber"), sel_getUid("numberWithInt:"), z, SEND);
        invokePPPPV(layer, sel_getUid("setValue:forKey:"), number, string("zPosition"), SEND);
    }

    private static void put(long dictionary, String key, int value) {
        long number = invokePPP(objc_getClass("NSNumber"), sel_getUid("numberWithInt:"), value, SEND);
        invokePPPPV(dictionary, sel_getUid("setObject:forKey:"), number, string(key), SEND);
    }

    static long surface(int width, int height) {
        long pool = send(objc_getClass("NSAutoreleasePool"), "new");
        try {
            long dictionary = send(objc_getClass("NSMutableDictionary"), "dictionary");
            put(dictionary, "IOSurfaceWidth", width);
            put(dictionary, "IOSurfaceHeight", height);
            put(dictionary, "IOSurfaceBytesPerElement", 4);
            put(dictionary, "IOSurfacePixelFormat", 0x42475241);
            long surface = invokePP(dictionary, CREATE);
            if (surface == 0) throw new IllegalStateException("IOSurfaceCreate failed");
            return surface;
        } finally {
            send(pool, "drain");
        }
    }

    static long currentContext() {
        return invokeP(CURRENT_CONTEXT);
    }

    static boolean inUse(long surface) {
        return invokePZ(surface, IN_USE);
    }

    static void release(long surface) {
        CFRelease(surface);
    }

    static int texture(long context, long surface, int width, int height) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FFICIF cif = FFICIF.calloc(stack);
            var types = stack.pointers(ffi_type_pointer.address(), ffi_type_uint32.address(), ffi_type_uint32.address(),
                    ffi_type_sint32.address(), ffi_type_sint32.address(), ffi_type_uint32.address(),
                    ffi_type_uint32.address(), ffi_type_pointer.address(), ffi_type_uint32.address());
            if (ffi_prep_cif(cif, FFI_DEFAULT_ABI, ffi_type_sint32, types) != FFI_OK) {
                throw new IllegalStateException("Could not bind CGLTexImageIOSurface2D");
            }
            var arguments = stack.pointers(memAddress(stack.pointers(context)), memAddress(stack.ints(0x84F5)),
                    memAddress(stack.ints(0x8058)), memAddress(stack.ints(width)), memAddress(stack.ints(height)),
                    memAddress(stack.ints(0x80E1)), memAddress(stack.ints(0x8367)),
                    memAddress(stack.pointers(surface)), memAddress(stack.ints(0)));
            var result = stack.calloc(8);
            ffi_call(cif, TEX_IMAGE, result, arguments);
            return result.getInt(0);
        }
    }

    public static long cocoaWindow(long window, boolean sdl) {
		if(sdl) {
            return SDL_GetPointerProperty(SDL_GetWindowProperties(window), SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, 0);
        } else {
            return glfwGetCocoaWindow(window);
        }
	}

    static long attach(long window) {
        long[] result = new long[1];
        onMain(() -> {
            long view = send(window, "contentView");
            set(view, "setWantsLayer:", true);
            long parent = send(view, "layer");
            if (parent == 0) throw new IllegalStateException("Window has no backing layer");
            long layer = send(objc_getClass("CALayer"), "new");
            set(layer, "setOpaque:", true);
            if (CONTENTS_OPAQUE) set(layer, "setContentsOpaque:", true);
            set(layer, "setHidden:", true);
            invokePPV(layer, sel_getUid("setAutoresizingMask:"), 18L, SEND); // 18 = kCALayerWidthSizable | kCALayerHeightSizable
            zPosition(layer, 1);
            resize(layer, parent);
            send(parent, "addSublayer:", layer);
            result[0] = layer;
        });
        return result[0];
    }

    static void resize(long layer, long parent) {
        long bounds = send(parent, "valueForKey:", string("bounds"));
        invokePPPPV(layer, sel_getUid("setValue:forKey:"), bounds, string("frame"), SEND);
    }

    static void commit(long layer, long contents) {
        pooled(() -> {
            long transaction = objc_getClass("CATransaction");
            send(transaction, "begin");
            try {
                set(transaction, "setDisableActions:", true);
                if (contents != 0) resize(layer, send(layer, "superlayer"));
                send(layer, "setContents:", contents);
                set(layer, "setHidden:", contents == 0);
            } finally {
                send(transaction, "commit");
            }
        });
    }

    static long createQueue(int capacity) {
        long queue = invokePPPP(0, 0, capacity, IQ_CREATE);
        if (queue == 0) throw new IllegalStateException("CAImageQueueCreate failed");
        invokePV(queue, 2, 2, IQ_SET_FLAGS);
        return queue;
    }

    static void queueSize(long queue, int width, int height) {
        invokePV(queue, width, height, IQ_SET_SIZE);
    }

    static long registerSurface(long queue, long surface) {
        return invokePPJ(queue, surface, 0, IQ_REGISTER);
    }

    static void unregisterSurface(long queue, long buffer) {
        invokePJV(queue, buffer, IQ_DELETE);
    }

    static void collectQueue(long queue) {
        invokePI(queue, IQ_COLLECT);
    }

    static void flushQueue(long queue) {
        invokePV(queue, IQ_FLUSH);
    }

    static void dropUnconsumed(long queue) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var args = stack.pointers(
                    memAddress(stack.pointers(queue)),
                    memAddress(stack.ints(1)),
                    memAddress(stack.doubles(Double.NEGATIVE_INFINITY)),
                    memAddress(stack.doubles(Double.POSITIVE_INFINITY))
            );
            ffi_call(DROP_CIF, IQ_DROP, stack.calloc(8), args);
        }
        invokePI(queue, IQ_COLLECT);
    }

    static long hostTime() {
        return invokeJ(HOST_TIME);
    }

    interface FrameListener {
        void displayed(long latencyNanos, long refreshNanos);
    }

    static long releaseCallback(FrameListener listener) {
        ReleaseFunction function = (kind, id, since) -> {
            long info = invokeP(IQ_RELEASED);
            if (info == 0) return;
            int used = memGetInt(info); // refreshes the frame stayed on screen, 0 if it never made it
            long shown = memGetLong(info + 0x18);
            double refresh = memGetDouble(info + 0x20);
            // just in case the private layout moved
            if (used == 0 || shown < since || !(refresh > 0.004 && refresh < 0.05)) return;
            listener.displayed((shown - since) * NUMER / DENOM, (long) (refresh * 1e9));
        };
        return function.address();
    }

    @FunctionalInterface
    private interface ReleaseFunction extends CallbackI {
        Callback.Descriptor DESCRIPTOR = Macos.descriptor(ReleaseFunction.class, MethodHandles.lookup(),
                apiCreateCIF(FFI_DEFAULT_ABI, ffi_type_void, ffi_type_uint32, ffi_type_uint64, ffi_type_pointer));

        @Override
        default Callback.Descriptor getDescriptor() {
            return DESCRIPTOR;
        }

        // LWJGL 3.4 binds the native arguments straight to released(), older versions go through callback()
        @Override
        default void callback(long result, long arguments) {
            released(memGetInt(memGetAddress(arguments)), memGetLong(memGetAddress(arguments + Long.BYTES)),
                    memGetAddress(memGetAddress(arguments + 2L * Long.BYTES)));
        }

        void released(int kind, long id, long since);
    }

    static void enqueue(long queue, long buffer, long callback, long since) {
        if (invokePI(queue, IQ_COLLECT) == 0) dropUnconsumed(queue);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var args = stack.pointers(
                    memAddress(stack.pointers(queue)),
                    memAddress(stack.doubles(0.0)),
                    memAddress(stack.ints(3)),
                    memAddress(stack.longs(buffer)),
                    memAddress(stack.ints(3)),
                    memAddress(stack.pointers(callback)),
                    memAddress(stack.pointers(callback == 0 ? 0L : since)));
            ffi_call(INSERT_CIF, IQ_INSERT, stack.calloc(8), args);
        }
    }

    static void destroyQueue(long queue) {
        invokePV(queue, IQ_INVALIDATE);
        CFRelease(queue);
    }

    static void detach(long layer) {
        onMain(() -> {
            send(layer, "setContents:", 0);
            send(layer, "removeFromSuperlayer");
            send(layer, "release");
        });
    }

    private static volatile Consumer<Runnable> mainThread;

    /**
     * For a launcher that keeps the main thread in a loop of its own (RetroFuturaBootstrap, under lwjgl3ify), which
     * never drains the main dispatch queue: main-thread work goes through it instead, or waiting on the queue hangs.
     */
    public static void setMainThread(Consumer<Runnable> runner) {
        mainThread = runner;
    }

    static void onMain(Runnable action) {
        if (invokeI(MAIN_THREAD) != 0) {
            pooled(action);
            return;
        }
        Consumer<Runnable> runner = mainThread;
        if (runner != null) {
            runner.accept(() -> pooled(action));
            return;
        }
        Throwable[] failure = new Throwable[1];
        DispatchFunction callback = ignored -> {
            try {
                pooled(action);
            } catch (Throwable t) {
                failure[0] = t;
            }
        };
        long address = callback.address();
        try {
            invokePPPV(MAIN_QUEUE, 0, address, SYNC);
        } finally {
            Callback.free(address);
        }
        if (failure[0] != null) throw new IllegalStateException("Main-thread presentation failed", failure[0]);
    }

    @FunctionalInterface
    private interface DispatchFunction extends CallbackI {
        Callback.Descriptor DESCRIPTOR = descriptor();

        private static Callback.Descriptor descriptor() {
            return Macos.descriptor(DispatchFunction.class, MethodHandles.lookup(), apiCreateCIF(FFI_DEFAULT_ABI, ffi_type_void, ffi_type_pointer));
        }

        @Override
        default Callback.Descriptor getDescriptor() {
            return DESCRIPTOR;
        }

        @Override
        default void callback(long result, long arguments) {
            invoke(memGetAddress(memGetAddress(arguments)));
        }

        void invoke(long context);
    }

    private static Callback.Descriptor descriptor(Class<?> type, MethodHandles.Lookup lookup, FFICIF cif) {
        var constructor = Callback.Descriptor.class.getConstructors()[0];
        try {
            return (Callback.Descriptor) constructor.newInstance(constructor.getParameterCount() == 2
                    ? new Object[]{lookup, cif} : new Object[]{type, lookup, cif});
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not bind a native callback", failure);
        }
    }

    @FunctionalInterface
    private interface DisplayLinkFunction extends CallbackI {
        Callback.Descriptor DESCRIPTOR = Macos.descriptor(DisplayLinkFunction.class, MethodHandles.lookup(),
                apiCreateCIF(FFI_DEFAULT_ABI, ffi_type_sint32, ffi_type_pointer, ffi_type_pointer, ffi_type_pointer, ffi_type_uint64, ffi_type_pointer, ffi_type_pointer));

        @Override
        default Callback.Descriptor getDescriptor() {
            return DESCRIPTOR;
        }

        @Override
        default void callback(long result, long arguments) {
            vsync();
            memPutLong(result, 0);
        }

        void vsync();
    }

    private static void startDisplayLink() {
        if (link != 0) return;
        DisplayLinkFunction tick = () -> {
            vsyncs++;
            Thread waiting = pacing;
            if (waiting != null) LockSupport.unpark(waiting);
        };
        callback = tick.address(); // we need to free it later
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var created = stack.mallocPointer(1);
            check(invokePI(memAddress(created), symbol(VIDEO, "CVDisplayLinkCreateWithActiveCGDisplays")), "create");
            link = created.get(0);
            check(invokePPPI(link, callback, 0, symbol(VIDEO, "CVDisplayLinkSetOutputCallback")), "callback");
            check(invokePI(link, symbol(VIDEO, "CVDisplayLinkStart")), "start");
        } catch (RuntimeException | Error failure) {
            stopDisplayLink();
            throw failure;
        }
    }

    static void stopDisplayLink() {
        if (link != 0) {
            invokePI(link, symbol(VIDEO, "CVDisplayLinkStop"));
            CFRelease(link);
            link = 0;
            screen = 0;
        }
        if (callback != 0) {
            Callback.free(callback);
            callback = 0;
        }
    }

    private static void check(int result, String what) {
        if (result != 0) throw new IllegalStateException("CVDisplayLink " + what + " failed: " + result);
    }

    private static void follow(long window) {
        long current = send(window, "screen");
        if (current == 0 || current == screen) return;
        pooled(() -> {
            long number = send(send(current, "deviceDescription"), "objectForKey:", string("NSScreenNumber"));
            int display = number == 0 ? 0 : (int) send(number, "unsignedIntValue");
            if (display != 0) check(invokePI(link, display, symbol(VIDEO, "CVDisplayLinkSetCurrentCGDisplay")), "display " + display);
        });
        screen = current;
    }

    // poll runs while waiting, in short slices until it returns true; the vsync still wakes this thread right away
    static void pace(long window, BooleanSupplier poll) {
        startDisplayLink();
        follow(window);
        if (vsyncs == paced) {
            pacing = Thread.currentThread();
            // a display link that stops ticking (cause the display is asleep) must not hang the game
            long deadline = System.nanoTime() + 50_000_000L;
            boolean polling = true;
            while (vsyncs == paced && System.nanoTime() < deadline) {
                if (polling) polling = !poll.getAsBoolean();
                long left = deadline - System.nanoTime();
                LockSupport.parkNanos(polling ? Math.min(left, 25_000) : left);
            }
            pacing = null;
        }
        paced = vsyncs;
    }

    static long scheduledFlush() {
        try {
            return GL.getFunctionProvider().getFunctionAddress("glScheduledFlushRDH");
        } catch (Throwable ignored) {
            return 0;
        }
    }

    static boolean scheduleFlush(long function, long callback, long user) {
        return invokePPZ(callback, user, function);
    }

    static long callback(LongConsumer action) {
        DispatchFunction function = action::accept;
        return function.address();
    }

    static void free(long callback) {
        Callback.free(callback);
    }

    static void pooled(Runnable action) {
        long pool = send(objc_getClass("NSAutoreleasePool"), "new");
        try {
            action.run();
        } finally {
            send(pool, "drain");
        }
    }
}
