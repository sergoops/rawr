#pragma once
#include <vulkan/vulkan.h>

#include <cstddef>
#include <cstdint>
#include <vector>
namespace rawr::raw_gpu_pipeline {
enum class ShaderId : std::uint32_t {
    NoiseEstimate,
    // HDR+ spatial merge (merge_hdrplus/).
    HdrpPrepare,
    HdrpHotPixel,
    HdrpAvgPool,
    HdrpBlur,
    HdrpUpsampleAlign,
    HdrpCorrectUpsampling,
    HdrpTileDiff,
    HdrpBestTile,
    HdrpFinalize,
    // HDR+ frequency-domain merge (merge_hdrplus/hdrq_*).
    HdrqToRgba,
    HdrqWarpRgba,
    HdrqRms,
    HdrqMismatch,
    HdrqRegionMean,
    HdrqMismatchNorm,
    HdrqForwardDft,
    HdrqMerge,
    HdrqDeconvolute,
    HdrqBackwardDft,
    HdrqBorder,
    HdrqAccumulate,
    HdrqShiftTable,
    HdrqSeedDft,
    RxFramePrep,
    RxPyramid,
    RxKernelBlur,
    RxKernelCov,
    RxQinvDebug,
    RxRcdBound,
    RxRefTiles,
    RxCandSelect,
    RxBlockMatch,
    RxBlockMatchR1,
    RxBlockMatchR4,
    RxLk,
    RxLkFine,
    RxFill,
    RxRobust,
    RxAccumulate,
    RxFinalize,
    RxRcdDirection,
    RxRcdGreen,
    RxRcdDiagonal,
    RxRcdGreenSites,
    RxRcdExport,
    RxEven,
    RxFbFlags,
    RxFit,
    RxMoving,
    RxAccumulateLean,
    RxCandSelectLean,
    RxAccumulateLeanFit,
    RxFitMotion,
    RxMergedCfa,
    RxAccumulateFitUniformBlack,
    RxRobustShadow,
    RxAccumulateShadow,
    Count
};
struct ImageBinding {
    std::uint32_t binding;
    VkImageView view;
    VkImageLayout layout = VK_IMAGE_LAYOUT_GENERAL;
};
struct BufferBinding {
    std::uint32_t binding;
    VkBuffer buffer;
    VkDeviceSize offset = 0;
    VkDeviceSize range = VK_WHOLE_SIZE;
};
struct DispatchBindings {
    std::vector<ImageBinding> images;
    std::vector<BufferBinding> buffers;
};
struct TraceTarget {
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceSize range = VK_WHOLE_SIZE;
};
class VulkanExecutor final {
   public:
    VulkanExecutor() = default;
    ~VulkanExecutor() { reset(); };
    VulkanExecutor(const VulkanExecutor&) = delete;
    VulkanExecutor& operator=(const VulkanExecutor&) = delete;
    void initialize(VkDevice device, bool enableTracePipelines);
    void reset() noexcept;
    // Starts a recording batch on one of the two alternating descriptor pools. Call only
    // when the command buffers recorded on that slot have completed; the other slot may
    // still be executing. Every recorded dispatch keeps an immutable descriptor-set
    // snapshot for the lifetime of its command buffer.
    void beginBatch(std::uint32_t slot = 0u);
    void record(VkCommandBuffer cmd, ShaderId shader, const DispatchBindings& bindings, const void* push,
                std::uint32_t pushBytes, std::uint32_t groupsX, std::uint32_t groupsY, std::uint32_t groupsZ = 1,
                const TraceTarget* trace = nullptr);

   private:
    struct Program {
        VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
        VkPipelineLayout layout = VK_NULL_HANDLE;
        VkPipeline prod = VK_NULL_HANDLE;
        VkPipeline trace = VK_NULL_HANDLE;
        VkDescriptorPool pools[2] = {VK_NULL_HANDLE, VK_NULL_HANDLE};
    };
    VkDevice device_ = VK_NULL_HANDLE;
    bool trace_ = false;
    std::uint32_t batchSlot_ = 0u;
    Program programs_[static_cast<std::size_t>(ShaderId::Count)]{};
};
void computeWriteBarrier(VkCommandBuffer cmd);
}  // namespace rawr::raw_gpu_pipeline
