#include "vk.h"
#include "log.h"

#include <dlfcn.h>
#include <algorithm>
#include <cmath>
#include <cstring>

#if defined(__aarch64__)
#include <adrenotools/driver.h>
#endif

#define VK_GLOBAL_FNS(X) X(vkCreateInstance)
#define VK_INSTANCE_FNS(X) \
    X(vkDestroyInstance) X(vkEnumeratePhysicalDevices) X(vkGetPhysicalDeviceProperties) \
    X(vkGetPhysicalDeviceMemoryProperties) X(vkGetPhysicalDeviceQueueFamilyProperties) \
    X(vkCreateDevice) X(vkGetDeviceProcAddr) X(vkCreateAndroidSurfaceKHR) X(vkDestroySurfaceKHR) \
    X(vkGetPhysicalDeviceSurfaceSupportKHR) X(vkGetPhysicalDeviceSurfaceCapabilitiesKHR) \
    X(vkGetPhysicalDeviceSurfaceFormatsKHR) X(vkGetPhysicalDeviceSurfacePresentModesKHR)
#define VK_DEVICE_FNS(X) \
    X(vkDestroyDevice) X(vkGetDeviceQueue) X(vkDeviceWaitIdle) X(vkQueueSubmit) X(vkQueuePresentKHR) \
    X(vkCreateSwapchainKHR) X(vkDestroySwapchainKHR) X(vkGetSwapchainImagesKHR) X(vkAcquireNextImageKHR) \
    X(vkCreateSemaphore) X(vkDestroySemaphore) X(vkCreateFence) X(vkDestroyFence) X(vkWaitForFences) \
    X(vkResetFences) X(vkCreateCommandPool) X(vkDestroyCommandPool) X(vkAllocateCommandBuffers) \
    X(vkBeginCommandBuffer) X(vkEndCommandBuffer) X(vkResetCommandBuffer) X(vkCmdPipelineBarrier) \
    X(vkCmdBlitImage) X(vkCmdClearColorImage) X(vkCmdCopyBufferToImage) X(vkCreateBuffer) \
    X(vkDestroyBuffer) X(vkGetBufferMemoryRequirements) X(vkCreateImage) X(vkDestroyImage) \
    X(vkGetImageMemoryRequirements) X(vkAllocateMemory) X(vkFreeMemory) X(vkMapMemory) \
    X(vkBindBufferMemory) X(vkBindImageMemory)

#define DECLARE(fn) static PFN_##fn fn;
static PFN_vkGetInstanceProcAddr vkGetInstanceProcAddr;
VK_GLOBAL_FNS(DECLARE)
VK_INSTANCE_FNS(DECLARE)
VK_DEVICE_FNS(DECLARE)
#undef DECLARE

static bool check(VkResult r, const char* what) {
    if (r >= 0) return true;
    LOGE("%s failed: VkResult %d", what, (int)r);
    return false;
}

static void barrier(VkCommandBuffer cmd, VkImage image, VkImageLayout from, VkImageLayout to,
                    VkPipelineStageFlags srcStage, VkAccessFlags srcAccess,
                    VkPipelineStageFlags dstStage, VkAccessFlags dstAccess,
                    uint32_t srcFamily = VK_QUEUE_FAMILY_IGNORED,
                    uint32_t dstFamily = VK_QUEUE_FAMILY_IGNORED) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.srcAccessMask = srcAccess;
    b.dstAccessMask = dstAccess;
    b.oldLayout = from;
    b.newLayout = to;
    b.srcQueueFamilyIndex = srcFamily;
    b.dstQueueFamilyIndex = dstFamily;
    b.image = image;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, 0, nullptr, 0, nullptr, 1, &b);
}

bool Presenter::loadDriver(const std::string& hookDir, const std::string& driverDir,
                           const std::string& driverName) {
#if defined(__aarch64__)
    if (!driverName.empty()) {
        lib_ = adrenotools_open_libvulkan(RTLD_NOW | RTLD_LOCAL, ADRENOTOOLS_DRIVER_CUSTOM, nullptr,
                                          hookDir.c_str(), driverDir.c_str(), driverName.c_str(),
                                          nullptr, nullptr);
        if (lib_) LOGI("Custom Adreno driver requested: %s", driverName.c_str());
        else LOGW("Custom driver could not be opened, using the system driver");
    }
#else
    (void)hookDir; (void)driverDir; (void)driverName;
#endif
    if (!lib_) lib_ = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib_) { LOGE("No libvulkan.so: %s", dlerror()); return false; }
    vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(lib_, "vkGetInstanceProcAddr");
    if (!vkGetInstanceProcAddr) return false;
    vkCreateInstance = (PFN_vkCreateInstance)vkGetInstanceProcAddr(nullptr, "vkCreateInstance");
    return vkCreateInstance != nullptr;
}

bool Presenter::createDevice(const retro_hw_render_context_negotiation_interface_vulkan* neg) {
    neg_ = neg;
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "DualWield";
    app.apiVersion = VK_API_VERSION_1_1;
    const VkApplicationInfo* useApp = &app;
    if (neg && neg->get_application_info)
        if (const VkApplicationInfo* a = neg->get_application_info()) useApp = a;

    const char* exts[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};
    VkInstanceCreateInfo ici{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ici.pApplicationInfo = useApp;
    ici.enabledExtensionCount = 2;
    ici.ppEnabledExtensionNames = exts;
    if (!check(vkCreateInstance(&ici, nullptr, &instance_), "vkCreateInstance")) return false;

#define LOAD(fn) \
    fn = (PFN_##fn)vkGetInstanceProcAddr(instance_, #fn); \
    if (!fn) { LOGE("missing %s", #fn); return false; }
    VK_INSTANCE_FNS(LOAD)
#undef LOAD

    uint32_t n = 1;
    VkResult er = vkEnumeratePhysicalDevices(instance_, &n, &gpu_);
    if (er < 0 || n == 0) { LOGE("No Vulkan device (result %d, count %u)", (int)er, n); return false; }

    bool made = false;
    if (neg && neg->interface_version >= 2 && neg->create_device2) {
        // The core fills in what it needs, and only the extension for the windows is added.
        auto wrap = [](VkPhysicalDevice gpu, void*, const VkDeviceCreateInfo* want) -> VkDevice {
            VkDeviceCreateInfo d = *want;
            std::vector<const char*> exts(d.ppEnabledExtensionNames, d.ppEnabledExtensionNames + d.enabledExtensionCount);
            if (std::none_of(exts.begin(), exts.end(), [](const char* e) { return !strcmp(e, VK_KHR_SWAPCHAIN_EXTENSION_NAME); }))
                exts.push_back(VK_KHR_SWAPCHAIN_EXTENSION_NAME);
            d.enabledExtensionCount = (uint32_t)exts.size();
            d.ppEnabledExtensionNames = exts.data();
            VkDevice device = VK_NULL_HANDLE;
            check(vkCreateDevice(gpu, &d, nullptr, &device), "vkCreateDevice");
            return device;
        };
        retro_vulkan_context ctx{};
        made = neg->create_device2(&ctx, instance_, gpu_, VK_NULL_HANDLE, vkGetInstanceProcAddr, wrap, nullptr);
        if (!made) { LOGE("Core could not create its Vulkan device"); return false; }
        gpu_ = ctx.gpu;
        device_ = ctx.device;
        queue_ = ctx.queue;
        family_ = ctx.queue_family_index;
    } else if (neg && neg->create_device) {
        const char* devExts[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
        VkPhysicalDeviceFeatures features{};
        retro_vulkan_context ctx{};
        made = neg->create_device(&ctx, instance_, gpu_, VK_NULL_HANDLE, vkGetInstanceProcAddr,
                                  devExts, 1, nullptr, 0, &features);
        if (made) {
            gpu_ = ctx.gpu;
            device_ = ctx.device;
            queue_ = ctx.queue;
            family_ = ctx.queue_family_index;
        } else {
            LOGE("Core could not create its Vulkan device");
            return false;
        }
    }
    if (!made && !createDefaultDevice()) return false;

#define LOAD(fn) \
    fn = (PFN_##fn)vkGetDeviceProcAddr(device_, #fn); \
    if (!fn) { LOGE("missing %s", #fn); return false; }
    VK_DEVICE_FNS(LOAD)
#undef LOAD
    if (!queue_) vkGetDeviceQueue(device_, family_, 0, &queue_);

    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(gpu_, &props);
    vkGetPhysicalDeviceMemoryProperties(gpu_, &memProps_);
    gpuName_ = props.deviceName;
    LOGI("Vulkan device: %s, driver 0x%x, API %u.%u.%u", props.deviceName, props.driverVersion,
         VK_API_VERSION_MAJOR(props.apiVersion), VK_API_VERSION_MINOR(props.apiVersion),
         VK_API_VERSION_PATCH(props.apiVersion));

    VkCommandPoolCreateInfo pci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pci.queueFamilyIndex = family_;
    if (!check(vkCreateCommandPool(device_, &pci, nullptr, &pool_), "vkCreateCommandPool")) return false;
    for (Frame& f : frames_) {
        VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        ai.commandPool = pool_;
        ai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        ai.commandBufferCount = 1;
        VkFenceCreateInfo fi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        if (!check(vkAllocateCommandBuffers(device_, &ai, &f.cmd), "vkAllocateCommandBuffers") ||
            !check(vkCreateFence(device_, &fi, nullptr, &f.fence), "vkCreateFence")) return false;
    }

    iface_.interface_type = RETRO_HW_RENDER_INTERFACE_VULKAN;
    iface_.interface_version = RETRO_HW_RENDER_INTERFACE_VULKAN_VERSION;
    iface_.handle = this;
    iface_.instance = instance_;
    iface_.gpu = gpu_;
    iface_.device = device_;
    iface_.get_device_proc_addr = vkGetDeviceProcAddr;
    iface_.get_instance_proc_addr = vkGetInstanceProcAddr;
    iface_.queue = queue_;
    iface_.queue_index = family_;
    iface_.set_image = cbSetImage;
    iface_.get_sync_index = cbSyncIndex;
    iface_.get_sync_index_mask = cbSyncMask;
    iface_.set_command_buffers = cbSetCmds;
    iface_.wait_sync_index = cbWaitSync;
    iface_.lock_queue = cbLock;
    iface_.unlock_queue = cbUnlock;
    iface_.set_signal_semaphore = cbSetSignal;
    return true;
}

bool Presenter::createDefaultDevice() {
    uint32_t n = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu_, &n, nullptr);
    std::vector<VkQueueFamilyProperties> fams(n);
    vkGetPhysicalDeviceQueueFamilyProperties(gpu_, &n, fams.data());
    family_ = UINT32_MAX;
    for (uint32_t i = 0; i < n; i++)
        if (fams[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) { family_ = i; break; }
    if (family_ == UINT32_MAX) return false;
    float prio = 1.0f;
    VkDeviceQueueCreateInfo q{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    q.queueFamilyIndex = family_;
    q.queueCount = 1;
    q.pQueuePriorities = &prio;
    const char* exts[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
    VkDeviceCreateInfo d{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    d.queueCreateInfoCount = 1;
    d.pQueueCreateInfos = &q;
    d.enabledExtensionCount = 1;
    d.ppEnabledExtensionNames = exts;
    return check(vkCreateDevice(gpu_, &d, nullptr, &device_), "vkCreateDevice");
}

void Presenter::waitIdle() {
    if (!device_ || !vkDeviceWaitIdle) return;
    std::lock_guard<std::mutex> l(queueMutex_);
    vkDeviceWaitIdle(device_);
}

void Presenter::destroy() {
    if (device_) {
        waitIdle();
        for (Window& w : win_) destroyWindow(w);
        for (Frame& f : frames_) {
            destroyImage(f.upload);
            destroyImage(f.scaled);
            if (f.staging) vkDestroyBuffer(device_, f.staging, nullptr);
            if (f.stagingMem) vkFreeMemory(device_, f.stagingMem, nullptr);
            if (f.fence) vkDestroyFence(device_, f.fence, nullptr);
            f = Frame{};
        }
        if (pool_) vkDestroyCommandPool(device_, pool_, nullptr);
        if (neg_ && neg_->destroy_device) neg_->destroy_device();
        vkDestroyDevice(device_, nullptr);
    }
    // The instance is left to process exit: cores may still hold pointers obtained from it.
    device_ = VK_NULL_HANDLE;
    pool_ = VK_NULL_HANDLE;
}

// ---------------------------------------------------------------- windows

void Presenter::setWindow(int index, ANativeWindow* window) {
    Window& w = win_[index];
    if (device_ && w.surface) waitIdle();
    destroyWindow(w);
    if (!window) return;
    w.native = window;
    VkAndroidSurfaceCreateInfoKHR ci{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    ci.window = window;
    if (!check(vkCreateAndroidSurfaceKHR(instance_, &ci, nullptr, &w.surface), "vkCreateAndroidSurfaceKHR")) {
        destroyWindow(w);
        return;
    }
    VkBool32 ok = VK_FALSE;
    vkGetPhysicalDeviceSurfaceSupportKHR(gpu_, family_, w.surface, &ok);
    if (!ok) { LOGE("Queue cannot present to screen %d", index); destroyWindow(w); return; }
    VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (VkSemaphore& s : w.acquired) vkCreateSemaphore(device_, &si, nullptr, &s);
    createSwapchain(w);
}

bool Presenter::createSwapchain(Window& w) {
    VkSurfaceCapabilitiesKHR caps;
    if (!check(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu_, w.surface, &caps), "surface caps")) return false;
    VkExtent2D extent = caps.currentExtent;
    if (extent.width == UINT32_MAX) {
        extent.width = (uint32_t)ANativeWindow_getWidth(w.native);
        extent.height = (uint32_t)ANativeWindow_getHeight(w.native);
    }
    if (!extent.width || !extent.height) return false;
    if (!(caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) {
        LOGE("Swapchain images cannot be blit targets on this driver");
        return false;
    }

    uint32_t n = 0;
    vkGetPhysicalDeviceSurfaceFormatsKHR(gpu_, w.surface, &n, nullptr);
    std::vector<VkSurfaceFormatKHR> formats(n);
    vkGetPhysicalDeviceSurfaceFormatsKHR(gpu_, w.surface, &n, formats.data());
    if (!n) return false;
    VkSurfaceFormatKHR fmt = formats[0];
    for (const auto& f : formats)
        if (f.format == VK_FORMAT_R8G8B8A8_UNORM || f.format == VK_FORMAT_B8G8R8A8_UNORM) { fmt = f; break; }

    n = 0;
    vkGetPhysicalDeviceSurfacePresentModesKHR(gpu_, w.surface, &n, nullptr);
    std::vector<VkPresentModeKHR> modes(n);
    vkGetPhysicalDeviceSurfacePresentModesKHR(gpu_, w.surface, &n, modes.data());
    // Mailbox: the emulation clock paces frames, so neither screen may stall the other.
    VkPresentModeKHR mode = VK_PRESENT_MODE_FIFO_KHR;
    for (auto m : modes) if (m == VK_PRESENT_MODE_MAILBOX_KHR) mode = m;

    uint32_t count = std::max(caps.minImageCount + 1, 3u);
    if (caps.maxImageCount) count = std::min(count, caps.maxImageCount);

    VkSwapchainCreateInfoKHR ci{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    ci.surface = w.surface;
    ci.minImageCount = count;
    ci.imageFormat = fmt.format;
    ci.imageColorSpace = fmt.colorSpace;
    ci.imageExtent = extent;
    ci.imageArrayLayers = 1;
    ci.imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    ci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ci.preTransform = (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
                          ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR : caps.currentTransform;
    ci.compositeAlpha = (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
                            ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR : VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    ci.presentMode = mode;
    ci.clipped = VK_TRUE;
    if (!check(vkCreateSwapchainKHR(device_, &ci, nullptr, &w.swapchain), "vkCreateSwapchainKHR")) {
        w.swapchain = VK_NULL_HANDLE;
        return false;
    }
    w.extent = extent;
    w.stale = false;
    w.blank = false;
    n = 0;
    vkGetSwapchainImagesKHR(device_, w.swapchain, &n, nullptr);
    w.images.resize(n);
    vkGetSwapchainImagesKHR(device_, w.swapchain, &n, w.images.data());
    w.rendered.resize(n);
    VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (VkSemaphore& s : w.rendered) vkCreateSemaphore(device_, &si, nullptr, &s);
    LOGI("Swapchain %ux%u, %u images, %s", extent.width, extent.height, n,
         mode == VK_PRESENT_MODE_MAILBOX_KHR ? "mailbox" : "fifo");
    return true;
}

void Presenter::destroySwapchain(Window& w) {
    for (VkSemaphore s : w.rendered) vkDestroySemaphore(device_, s, nullptr);
    w.rendered.clear();
    w.images.clear();
    if (w.swapchain) vkDestroySwapchainKHR(device_, w.swapchain, nullptr);
    w.swapchain = VK_NULL_HANDLE;
    w.extent = {};
}

void Presenter::destroyWindow(Window& w) {
    if (device_) {
        destroySwapchain(w);
        for (VkSemaphore& s : w.acquired) { if (s) vkDestroySemaphore(device_, s, nullptr); s = VK_NULL_HANDLE; }
    }
    if (w.surface) vkDestroySurfaceKHR(instance_, w.surface, nullptr);
    if (w.native) ANativeWindow_release(w.native);
    w = Window{};
}

// ---------------------------------------------------------------- resources

uint32_t Presenter::memoryType(uint32_t bits, VkMemoryPropertyFlags want) {
    for (uint32_t i = 0; i < memProps_.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (memProps_.memoryTypes[i].propertyFlags & want) == want) return i;
    for (uint32_t i = 0; i < memProps_.memoryTypeCount; i++)
        if (bits & (1u << i)) return i;
    return 0;
}

bool Presenter::ensureStaging(Frame& f, size_t size) {
    if (f.stagingSize >= size) return true;
    if (f.staging) vkDestroyBuffer(device_, f.staging, nullptr);
    if (f.stagingMem) vkFreeMemory(device_, f.stagingMem, nullptr);
    f.staging = VK_NULL_HANDLE; f.stagingMem = VK_NULL_HANDLE; f.mapped = nullptr; f.stagingSize = 0;
    VkBufferCreateInfo bi{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    bi.size = size;
    bi.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
    if (!check(vkCreateBuffer(device_, &bi, nullptr, &f.staging), "vkCreateBuffer")) return false;
    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(device_, f.staging, &req);
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = req.size;
    ai.memoryTypeIndex = memoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                                                        VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (!check(vkAllocateMemory(device_, &ai, nullptr, &f.stagingMem), "vkAllocateMemory")) return false;
    vkBindBufferMemory(device_, f.staging, f.stagingMem, 0);
    if (!check(vkMapMemory(device_, f.stagingMem, 0, VK_WHOLE_SIZE, 0, &f.mapped), "vkMapMemory")) return false;
    f.stagingSize = size;
    return true;
}

bool Presenter::ensureImage(Image& img, unsigned w, unsigned h) {
    if (img.image && img.w == w && img.h == h) return true;
    destroyImage(img);
    VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ci.imageType = VK_IMAGE_TYPE_2D;
    ci.format = VK_FORMAT_B8G8R8A8_UNORM;
    ci.extent = {w, h, 1};
    ci.mipLevels = ci.arrayLayers = 1;
    ci.samples = VK_SAMPLE_COUNT_1_BIT;
    ci.tiling = VK_IMAGE_TILING_OPTIMAL;
    ci.usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    if (!check(vkCreateImage(device_, &ci, nullptr, &img.image), "vkCreateImage")) return false;
    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(device_, img.image, &req);
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = req.size;
    ai.memoryTypeIndex = memoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (!check(vkAllocateMemory(device_, &ai, nullptr, &img.mem), "vkAllocateMemory")) {
        destroyImage(img);
        return false;
    }
    vkBindImageMemory(device_, img.image, img.mem, 0);
    img.w = w; img.h = h;
    return true;
}

void Presenter::destroyImage(Image& img) {
    if (img.image) vkDestroyImage(device_, img.image, nullptr);
    if (img.mem) vkFreeMemory(device_, img.mem, nullptr);
    img = Image{};
}

// ---------------------------------------------------------------- frames

void Presenter::waitSlot(uint32_t slot) {
    std::lock_guard<std::mutex> l(fenceMutex_);
    Frame& f = frames_[slot];
    if (f.submitted) vkWaitForFences(device_, 1, &f.fence, VK_TRUE, UINT64_MAX);  // returns early if the device is lost
}

void Presenter::beginFrame() {
    if (!device_) return;
    uint32_t next = (slot_.load() + 1) % kFrames;
    waitSlot(next);
    slot_.store(next);
    for (Window& w : win_) {
        if (w.surface && (w.stale || !w.swapchain)) {
            waitIdle();
            destroySwapchain(w);
            createSwapchain(w);
        }
    }
}

void Presenter::presentSoftware(const void* data, unsigned w, unsigned h, size_t pitch,
                                const std::vector<Region> (&regions)[kWindows], Filter filter, bool exact) {
    if (!device_ || !data || !w || !h) return;
    Frame& f = frames_[slot_.load()];
    if (!ensureStaging(f, (size_t)w * h * 4) || !ensureImage(f.upload, w, h)) return;
    for (unsigned y = 0; y < h; y++)
        memcpy((uint8_t*)f.mapped + (size_t)y * w * 4, (const uint8_t*)data + y * pitch, (size_t)w * 4);

    // "Sharp": nearest-neighbour prescale by 4, then linear to the screen. Crisp pixels
    // without the uneven widths plain nearest gives at non-integer scales. `exact` prescales
    // up to the screen's own size, so only the edges between pixels are blended.
    unsigned kPre = 4;
    if (exact) {
        float k = 1;
        for (auto& window : regions) for (const Region& r : window)
            k = std::max({k, r.dst.w / (r.src.w * w), r.dst.h / (r.src.h * h)});
        kPre = std::max(1u, std::min((unsigned)std::ceil(k), 4096 / std::max(w, h)));
    }
    const bool sharp = filter == Filter::Sharp && w * kPre <= 4096 && h * kPre <= 4096 &&
                       ensureImage(f.scaled, w * kPre, h * kPre);

    vkResetCommandBuffer(f.cmd, 0);
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(f.cmd, &bi);
    constexpr auto XFER = VK_PIPELINE_STAGE_TRANSFER_BIT;
    barrier(f.cmd, f.upload.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, XFER, VK_ACCESS_TRANSFER_WRITE_BIT);
    VkBufferImageCopy copy{};
    copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.imageExtent = {w, h, 1};
    vkCmdCopyBufferToImage(f.cmd, f.staging, f.upload.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
    barrier(f.cmd, f.upload.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            XFER, VK_ACCESS_TRANSFER_WRITE_BIT, XFER, VK_ACCESS_TRANSFER_READ_BIT);

    VkImage src = f.upload.image;
    unsigned sw = w, sh = h;
    if (sharp) {
        barrier(f.cmd, f.scaled.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, XFER, VK_ACCESS_TRANSFER_WRITE_BIT);
        VkImageBlit b{};
        b.srcSubresource = b.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        b.srcOffsets[1] = {(int)w, (int)h, 1};
        b.dstOffsets[1] = {(int)(w * kPre), (int)(h * kPre), 1};
        vkCmdBlitImage(f.cmd, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, f.scaled.image,
                       VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &b, VK_FILTER_NEAREST);
        barrier(f.cmd, f.scaled.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                XFER, VK_ACCESS_TRANSFER_WRITE_BIT, XFER, VK_ACCESS_TRANSFER_READ_BIT);
        src = f.scaled.image; sw = w * kPre; sh = h * kPre;
    }
    compose(f, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, sw, sh, regions,
            filter == Filter::Nearest ? VK_FILTER_NEAREST : VK_FILTER_LINEAR, false);
}

void Presenter::presentHardware(unsigned w, unsigned h,
                                const std::vector<Region> (&regions)[kWindows], Filter filter) {
    if (!device_ || !coreImage_ || !coreImage_->create_info.image) return;
    Frame& f = frames_[slot_.load()];
    VkImage image = coreImage_->create_info.image;
    VkImageLayout layout = coreImage_->image_layout;
    const bool transfer = coreFamily_ != VK_QUEUE_FAMILY_IGNORED && coreFamily_ != family_;
    const uint32_t from = transfer ? coreFamily_ : VK_QUEUE_FAMILY_IGNORED;
    const uint32_t to = transfer ? family_ : VK_QUEUE_FAMILY_IGNORED;
    const bool general = layout == VK_IMAGE_LAYOUT_GENERAL;
    const VkImageLayout blitLayout = general ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;

    vkResetCommandBuffer(f.cmd, 0);
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(f.cmd, &bi);
    barrier(f.cmd, image, layout, blitLayout, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT, from, to);
    compose(f, image, blitLayout, w, h, regions,
            filter == Filter::Nearest ? VK_FILTER_NEAREST : VK_FILTER_LINEAR, true);
}

// Records the per-screen blits, closes the command buffer, submits and presents.
void Presenter::compose(Frame& f, VkImage src, VkImageLayout srcLayout, unsigned srcW, unsigned srcH,
                        const std::vector<Region> (&regions)[kWindows], VkFilter filter, bool hw) {
    const uint32_t slot = slot_.load();
    std::vector<VkSemaphore> waits, signals, presentWaits;
    std::vector<VkPipelineStageFlags> stages;
    std::vector<VkSwapchainKHR> chains;
    std::vector<uint32_t> indices;
    std::vector<int> owners;
    constexpr auto XFER = VK_PIPELINE_STAGE_TRANSFER_BIT;

    for (int i = 0; i < kWindows; i++) {
        Window& w = win_[i];
        if (!w.swapchain || w.stale || (regions[i].empty() && w.blank)) continue;
        uint32_t idx = 0;
        VkResult r = vkAcquireNextImageKHR(device_, w.swapchain, 20000000ull, w.acquired[slot], VK_NULL_HANDLE, &idx);
        if (r == VK_TIMEOUT || r == VK_NOT_READY) continue;   // screen is behind: skip it this frame
        if (r < 0) { w.stale = true; continue; }
        w.blank = regions[i].empty();
        waits.push_back(w.acquired[slot]);
        stages.push_back(XFER);
        VkImage dst = w.images[idx];
        barrier(f.cmd, dst, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                XFER, 0, XFER, VK_ACCESS_TRANSFER_WRITE_BIT);
        VkClearColorValue black{{0.f, 0.f, 0.f, 1.f}};
        VkImageSubresourceRange range{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        vkCmdClearColorImage(f.cmd, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);
        barrier(f.cmd, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                XFER, VK_ACCESS_TRANSFER_WRITE_BIT, XFER, VK_ACCESS_TRANSFER_WRITE_BIT);
        const int ww = (int)w.extent.width, wh = (int)w.extent.height;
        for (const Region& rg : regions[i]) {
            VkImageBlit b{};
            b.srcSubresource = b.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            b.srcOffsets[0] = {(int)std::lround(rg.src.x * srcW), (int)std::lround(rg.src.y * srcH), 0};
            b.srcOffsets[1] = {std::min((int)srcW, (int)std::lround((rg.src.x + rg.src.w) * srcW)),
                               std::min((int)srcH, (int)std::lround((rg.src.y + rg.src.h) * srcH)), 1};
            b.dstOffsets[0] = {std::clamp((int)std::lround(rg.dst.x), 0, ww),
                               std::clamp((int)std::lround(rg.dst.y), 0, wh), 0};
            b.dstOffsets[1] = {std::clamp((int)std::lround(rg.dst.x + rg.dst.w), 0, ww),
                               std::clamp((int)std::lround(rg.dst.y + rg.dst.h), 0, wh), 1};
            if (b.dstOffsets[1].x <= b.dstOffsets[0].x || b.dstOffsets[1].y <= b.dstOffsets[0].y) continue;
            vkCmdBlitImage(f.cmd, src, srcLayout, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &b, filter);
        }
        barrier(f.cmd, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                XFER, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0);
        signals.push_back(w.rendered[idx]);
        presentWaits.push_back(w.rendered[idx]);
        chains.push_back(w.swapchain);
        indices.push_back(idx);
        owners.push_back(i);
    }

    if (hw) {
        // Hand the image back exactly as the core gave it to us.
        const bool transfer = coreFamily_ != VK_QUEUE_FAMILY_IGNORED && coreFamily_ != family_;
        barrier(f.cmd, src, srcLayout, coreImage_->image_layout, XFER, 0,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                transfer ? family_ : VK_QUEUE_FAMILY_IGNORED, transfer ? coreFamily_ : VK_QUEUE_FAMILY_IGNORED);
        for (VkSemaphore s : coreWaits_) { waits.push_back(s); stages.push_back(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT); }
        coreWaits_.clear();
        if (coreSignal_) signals.push_back(coreSignal_);
        coreSignal_ = VK_NULL_HANDLE;
    }
    vkEndCommandBuffer(f.cmd);

    std::vector<VkCommandBuffer> cmds;
    if (hw) cmds.swap(coreCmds_);
    cmds.push_back(f.cmd);

    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.waitSemaphoreCount = (uint32_t)waits.size();
    si.pWaitSemaphores = waits.data();
    si.pWaitDstStageMask = stages.data();
    si.commandBufferCount = (uint32_t)cmds.size();
    si.pCommandBuffers = cmds.data();
    si.signalSemaphoreCount = (uint32_t)signals.size();
    si.pSignalSemaphores = signals.data();

    std::lock_guard<std::mutex> ql(queueMutex_);
    {
        std::lock_guard<std::mutex> fl(fenceMutex_);
        vkResetFences(device_, 1, &f.fence);
        f.submitted = check(vkQueueSubmit(queue_, 1, &si, f.fence), "vkQueueSubmit");
    }
    if (chains.empty() || !f.submitted) return;
    // One present per screen, each with its own semaphore. Android's loader handles a combined
    // present swapchain by swapchain, and waiting twice on a binary semaphore deadlocks the queue.
    for (size_t i = 0; i < chains.size(); i++) {
        VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
        pi.waitSemaphoreCount = 1;
        pi.pWaitSemaphores = &presentWaits[i];
        pi.swapchainCount = 1;
        pi.pSwapchains = &chains[i];
        pi.pImageIndices = &indices[i];
        // SUBOPTIMAL is expected on panels mounted rotated: the compositor turns the image for us.
        if (vkQueuePresentKHR(queue_, &pi) < 0) win_[owners[i]].stale = true;
    }
}

// ---------------------------------------------------------------- libretro interface

void Presenter::cbSetImage(void* h, const retro_vulkan_image* image, uint32_t n, const VkSemaphore* sems, uint32_t family) {
    auto* p = (Presenter*)h;
    p->coreImage_ = image;
    p->coreFamily_ = family;
    p->coreWaits_.assign(sems, sems + (sems ? n : 0));
}
uint32_t Presenter::cbSyncIndex(void* h) { return ((Presenter*)h)->slot_.load(); }
uint32_t Presenter::cbSyncMask(void*) { return (1u << kFrames) - 1; }
void Presenter::cbSetCmds(void* h, uint32_t n, const VkCommandBuffer* cmds) {
    ((Presenter*)h)->coreCmds_.assign(cmds, cmds + n);
}
void Presenter::cbWaitSync(void* h) { auto* p = (Presenter*)h; p->waitSlot(p->slot_.load()); }
void Presenter::cbLock(void* h) { ((Presenter*)h)->queueMutex_.lock(); }
void Presenter::cbUnlock(void* h) { ((Presenter*)h)->queueMutex_.unlock(); }
void Presenter::cbSetSignal(void* h, VkSemaphore s) { ((Presenter*)h)->coreSignal_ = s; }

std::string querySystemGpuName() {
    void* lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return "";
    auto gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
    if (!gipa) return "";
    auto create = (PFN_vkCreateInstance)gipa(nullptr, "vkCreateInstance");
    VkInstanceCreateInfo ci{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    VkInstance inst = VK_NULL_HANDLE;
    if (!create || create(&ci, nullptr, &inst) != VK_SUCCESS) return "";
    auto enumerate = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
    auto props = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
    auto destroy = (PFN_vkDestroyInstance)gipa(inst, "vkDestroyInstance");
    std::string name;
    uint32_t n = 1;
    VkPhysicalDevice gpu;
    if (enumerate(inst, &n, &gpu) >= 0 && n) {
        VkPhysicalDeviceProperties p;
        props(gpu, &p);
        name = p.deviceName;
    }
    destroy(inst, nullptr);
    return name;
}
