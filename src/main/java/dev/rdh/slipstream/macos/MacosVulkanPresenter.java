package dev.rdh.slipstream.macos;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import dev.rdh.slipstream.VulkanPresenter;

import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntPredicate;

import static org.lwjgl.vulkan.VK12.*;

public final class MacosVulkanPresenter implements VulkanPresenter {
    /** No display can use frames faster than this. */
    private static final long SHOW_INTERVAL = 2_000_000;
    private final VkDevice device;
    private final Thread owner = Thread.currentThread();
    private final long[] images, memory, values;
    private final int format, usage;
    private MacosSurfacePool pool;
    private long semaphore, sequence, displayed, completed;
    private final IntPredicate finished = this::finished;
    private int selected = -1;
    private boolean closed;
    // direct only: the render thread may not come back for seconds, like on a loading screen
    private Thread shower;
    private Throwable failure;

    public MacosVulkanPresenter(VkDevice device, long window, int width, int height, int format) {
        this(device, window, width, height, format, MacosSurfacePool.SIZE, false, VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    }

    public MacosVulkanPresenter(VkDevice device, long window, int width, int height, int format, int framesInFlight, boolean bottomUp) {
        // besides those in flight: one on screen, one the compositor lets go of, one to draw into
        this(device, window, width, height, format, framesInFlight + 3, bottomUp,
                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        pool.showHud();
        shower = new Thread(this::showFrames, "Slipstream presenter");
        shower.setDaemon(true);
        shower.start();
    }

    private MacosVulkanPresenter(VkDevice device, long window, int width, int height, int format, int surfaces, boolean bottomUp, int usage) {
        this.device = device;
        this.format = format;
        this.usage = usage;
        images = new long[surfaces];
        memory = new long[surfaces];
        values = new long[surfaces];
        if (window == 0 || width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid presentation window");
        if (!device.getCapabilities().VK_EXT_metal_objects) throw new UnsupportedOperationException("VK_EXT_metal_objects unavailable");
        if (format != VK_FORMAT_B8G8R8A8_UNORM && format != VK_FORMAT_B8G8R8A8_SRGB) {
            throw new UnsupportedOperationException("Unsupported IOSurface format: " + format);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            pool = new MacosSurfacePool(window, 0, surfaces, bottomUp);
            var result = stack.callocLong(1);
            var type = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default().semaphoreType(VK_SEMAPHORE_TYPE_TIMELINE);
            check(vkCreateSemaphore(device, VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(type), null, result));
            semaphore = result.get(0);
            allocate(width, height);
        } catch (RuntimeException | Error failure) {
            release();
            throw failure;
        }
    }

    private void allocate(int width, int height) {
        pool.allocate(width, height);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var result = stack.callocLong(1);
            var properties = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(device.getPhysicalDevice(), properties);
            for (int i = 0; i < images.length; i++) {
                var imported = VkImportMetalIOSurfaceInfoEXT.calloc(stack).sType$Default().ioSurface(pool.surfaces[i]);
                var info = VkImageCreateInfo.calloc(stack).sType$Default().pNext(imported)
                        .imageType(VK_IMAGE_TYPE_2D).format(format).mipLevels(1).arrayLayers(1)
                        .samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                        .usage(usage).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
                info.extent().set(width, height, 1);
                check(vkCreateImage(device, info, null, result));
                images[i] = result.get(0);
                var requirements = VkMemoryRequirements.calloc(stack);
                vkGetImageMemoryRequirements(device, images[i], requirements);
                int memoryType = -1;
                for (int j = 0; j < properties.memoryTypeCount(); j++) {
                    if ((requirements.memoryTypeBits() & (1 << j)) != 0) {
                        memoryType = j;
                        if ((properties.memoryTypes(j).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) break;
                    }
                }
                if (memoryType < 0) throw new IllegalStateException("No compatible IOSurface memory type");
                var dedicated = VkMemoryDedicatedAllocateInfo.calloc(stack).sType$Default().image(images[i]);
                check(vkAllocateMemory(device, VkMemoryAllocateInfo.calloc(stack).sType$Default().pNext(dedicated)
                        .allocationSize(requirements.size()).memoryTypeIndex(memoryType), null, result));
                memory[i] = result.get(0);
                check(vkBindImageMemory(device, images[i], memory[i], 0));
            }
        }
    }

    @Override
    public synchronized boolean acquire() {
        checkThread();
        if (shower == null) {
            present();
            selected = pool.free(finished);
        } else {
            if (failure != null) throw new IllegalStateException("Showing frames failed", failure);
            poll();
            selected = pool.free(finished, true);
        }
        if (selected >= 0) values[selected] = 0;
        return selected >= 0;
    }

    private boolean finished(int i) {
        // the newest frame of a direct renderer may be the last one for seconds, so it stays until it was shown
        return values[i] <= completed && (shower == null || values[i] != sequence || displayed == sequence);
    }

    @Override
    public long image() {
        checkThread();
        if (selected < 0) throw new IllegalStateException("No acquired IOSurface image");
        return images[selected];
    }

    @Override public long semaphore() { return semaphore; }

    @Override
    public synchronized long submitted() {
        checkThread();
        if (selected < 0) throw new IllegalStateException("No acquired IOSurface image");
        values[selected] = ++sequence;
        selected = -1;
        notifyAll();
        return sequence;
    }

    @Override
    public synchronized void present() {
        checkThread();
        showNewest();
    }

    private void poll() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var value = stack.callocLong(1);
            check(vkGetSemaphoreCounterValue(device, semaphore, value));
            completed = value.get(0);
        }
    }

    private void showNewest() {
        poll();
        int newest = -1;
        for (int i = 0; i < images.length; i++) {
            if (values[i] > displayed && values[i] <= completed && (newest < 0 || values[i] > values[newest])) newest = i;
        }
        if (newest < 0) return;
        pool.show(newest);
        displayed = values[newest];
    }

    private void showFrames() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var semaphores = stack.longs(semaphore);
            var value = stack.mallocLong(1);
            var info = VkSemaphoreWaitInfo.calloc(stack).sType$Default().semaphoreCount(1).pSemaphores(semaphores).pValues(value);
            while (true) {
                synchronized (this) {
                    while (!closed && oldestWaiting() == Long.MAX_VALUE) wait();
                    if (closed) return;
                    value.put(0, oldestWaiting());
                }
                int result = vkWaitSemaphores(device, info, 100_000_000L);
                if (result == VK_TIMEOUT) continue;
                check(result);
                synchronized (this) {
                    if (closed) return;
                    showNewest();
                }
                LockSupport.parkNanos(SHOW_INTERVAL);
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException | Error thrown) {
            synchronized (this) {
                failure = thrown;
            }
        }
    }

    private long oldestWaiting() {
        long oldest = Long.MAX_VALUE;
        for (long value : values) if (value > displayed) oldest = Math.min(oldest, value);
        return oldest;
    }

    @Override
    public synchronized void resize(int width, int height) {
        checkThread();
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid frame");
        Arrays.fill(values, 0);
        displayed = sequence;
        selected = -1;
        destroyImages();
        pool.replace();
        allocate(width, height);
    }

    private void checkThread() {
        if (closed || Thread.currentThread() != owner) throw new IllegalStateException("Presentation requires its original Vulkan thread");
    }

    private static void check(int result) {
        if (result != VK_SUCCESS) throw new IllegalStateException("Vulkan IOSurface operation failed: " + result);
    }

    private void destroyImages() {
        for (int i = 0; i < images.length; i++) {
            if (images[i] != 0) vkDestroyImage(device, images[i], null);
            if (memory[i] != 0) vkFreeMemory(device, memory[i], null);
            images[i] = memory[i] = 0;
        }
    }

    private void release() {
        destroyImages();
        if (pool != null) pool.close();
        if (semaphore != 0) vkDestroySemaphore(device, semaphore, null);
    }

    @Override public void close() {
        if (closed) return;
        checkThread();
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        if (shower != null) joinShower();
        check(vkDeviceWaitIdle(device));
        release();
    }

    private void joinShower() {
        boolean interrupted = false;
        while (true) {
            try {
                shower.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
