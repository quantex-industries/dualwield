// Vulkan presenter: one device, up to two swapchains (one per physical screen).
// Frames are composed with vkCmdBlitImage, so no pipelines or shaders are needed.
#pragma once
#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_ANDROID_KHR
#include <android/native_window.h>
#include <vulkan/vulkan.h>
#include <libretro.h>
#include <libretro_vulkan.h>

#include <atomic>
#include <mutex>
#include <string>
#include <vector>

struct Rect { float x = 0, y = 0, w = 0, h = 0; };

// Copies `src` (normalised coordinates of the core's frame) into `dst` (window pixels).
struct Region { Rect src; Rect dst; };

enum class Filter { Sharp = 0, Smooth = 1, Nearest = 2 };

class Presenter {
public:
    static constexpr uint32_t kFrames = 3;
    static constexpr int kWindows = 2;

    // Empty driver path = system driver.
    bool loadDriver(const std::string& hookDir, const std::string& driverDir, const std::string& driverName);
    bool createDevice(const retro_hw_render_context_negotiation_interface_vulkan* neg);
    void destroy();
    bool ready() const { return device_ != VK_NULL_HANDLE; }
    const std::string& gpuName() const { return gpuName_; }

    void setWindow(int index, ANativeWindow* window);  // takes ownership of the reference
    bool hasWindow(int index) const { return win_[index].swapchain != VK_NULL_HANDLE; }
    int width(int index) const { return (int)win_[index].extent.width; }
    int height(int index) const { return (int)win_[index].extent.height; }

    void beginFrame();
    // data is BGRA8888 (libretro XRGB8888 in memory) with the given pitch in bytes.
    void presentSoftware(const void* data, unsigned w, unsigned h, size_t pitch,
                         const std::vector<Region> (&regions)[kWindows], Filter filter, bool exact);
    void presentHardware(unsigned w, unsigned h,
                         const std::vector<Region> (&regions)[kWindows], Filter filter);
    void waitIdle();

    retro_hw_render_interface_vulkan* interface() { return &iface_; }

private:
    struct Window {
        ANativeWindow* native = nullptr;
        VkSurfaceKHR surface = VK_NULL_HANDLE;
        VkSwapchainKHR swapchain = VK_NULL_HANDLE;
        VkExtent2D extent{};
        std::vector<VkImage> images;
        std::vector<VkSemaphore> rendered;     // one per swapchain image
        VkSemaphore acquired[kFrames]{};       // one per frame slot
        bool stale = false;
        bool blank = false;                    // already cleared while not in use
    };
    struct Image {
        VkImage image = VK_NULL_HANDLE;
        VkDeviceMemory mem = VK_NULL_HANDLE;
        unsigned w = 0, h = 0;
    };
    struct Frame {
        VkCommandBuffer cmd = VK_NULL_HANDLE;
        VkFence fence = VK_NULL_HANDLE;
        bool submitted = false;
        VkBuffer staging = VK_NULL_HANDLE;
        VkDeviceMemory stagingMem = VK_NULL_HANDLE;
        void* mapped = nullptr;
        size_t stagingSize = 0;
        Image upload, scaled;                  // per slot, so the CPU never touches in-flight data
    };

    void* lib_ = nullptr;
    VkInstance instance_ = VK_NULL_HANDLE;
    VkPhysicalDevice gpu_ = VK_NULL_HANDLE;
    VkDevice device_ = VK_NULL_HANDLE;
    VkQueue queue_ = VK_NULL_HANDLE;
    uint32_t family_ = 0;
    VkCommandPool pool_ = VK_NULL_HANDLE;
    VkPhysicalDeviceMemoryProperties memProps_{};
    std::string gpuName_;
    Window win_[kWindows];
    Frame frames_[kFrames];
    std::atomic<uint32_t> slot_{0};
    std::mutex queueMutex_, fenceMutex_;
    retro_hw_render_interface_vulkan iface_{};
    const retro_hw_render_context_negotiation_interface_vulkan* neg_ = nullptr;

    // Filled by the core through the libretro interface.
    const retro_vulkan_image* coreImage_ = nullptr;
    std::vector<VkSemaphore> coreWaits_;
    std::vector<VkCommandBuffer> coreCmds_;
    VkSemaphore coreSignal_ = VK_NULL_HANDLE;
    uint32_t coreFamily_ = VK_QUEUE_FAMILY_IGNORED;

    bool createDefaultDevice();
    bool createSwapchain(Window& w);
    void destroySwapchain(Window& w);
    void destroyWindow(Window& w);
    bool ensureStaging(Frame& f, size_t size);
    bool ensureImage(Image& img, unsigned w, unsigned h);
    void destroyImage(Image& img);
    uint32_t memoryType(uint32_t bits, VkMemoryPropertyFlags want);
    void waitSlot(uint32_t slot);
    void compose(Frame& f, VkImage src, VkImageLayout srcLayout, unsigned srcW, unsigned srcH,
                 const std::vector<Region> (&regions)[kWindows], VkFilter filter, bool hw);

    static void cbSetImage(void*, const retro_vulkan_image*, uint32_t, const VkSemaphore*, uint32_t);
    static uint32_t cbSyncIndex(void*);
    static uint32_t cbSyncMask(void*);
    static void cbSetCmds(void*, uint32_t, const VkCommandBuffer*);
    static void cbWaitSync(void*);
    static void cbLock(void*);
    static void cbUnlock(void*);
    static void cbSetSignal(void*, VkSemaphore);
};

// Name of the GPU as reported by the system driver, or "".
std::string querySystemGpuName();
