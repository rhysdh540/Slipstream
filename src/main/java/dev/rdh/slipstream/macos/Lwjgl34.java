package dev.rdh.slipstream.macos;

import org.lwjgl.system.Callback;
import org.lwjgl.system.CallbackI;
import org.lwjgl.system.libffi.FFICIF;

import java.lang.invoke.MethodHandles;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.lwjgl.sdl.SDLProperties.SDL_GetPointerProperty;
import static org.lwjgl.sdl.SDLVideo.SDL_GetWindowProperties;
import static org.lwjgl.sdl.SDLVideo.SDL_PROP_WINDOW_COCOA_WINDOW_POINTER;

final class Lwjgl34 {
    private Lwjgl34() {}

    static long sdlCocoaWindow(long window) {
        return SDL_GetPointerProperty(SDL_GetWindowProperties(window), SDL_PROP_WINDOW_COCOA_WINDOW_POINTER, 0);
    }

    interface NativeCallback extends CallbackI {
        Map<Class<?>, Callback.Descriptor> DESCRIPTORS = new ConcurrentHashMap<>();

        FFICIF getCallInterface();

        MethodHandles.Lookup lookup();

        default Callback.Descriptor getDescriptor() {
            MethodHandles.Lookup lookup = lookup();
            return DESCRIPTORS.computeIfAbsent(lookup.lookupClass(), type -> descriptor(type, lookup, getCallInterface()));
        }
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
}
