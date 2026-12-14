#pragma once

#include <cstdint>
#include "pipelinecache.h"

namespace chimahon_gpu {

// Vendor IDs used to apply safe driver-specific NCNN Vulkan tuning.
constexpr uint32_t kVendorNvidia = 0x10de;
constexpr uint32_t kVendorQualcomm = 0x5143;

struct GpuProfile {
    bool vulkan_available = false;
    int device_index = 0;
    // ncnn GpuInfo::type(): 0 = discrete, 1 = integrated, 2 = virtual, 3 = cpu
    int device_type = 3;
    uint32_t vendor_id = 0;
    bool is_discrete_desktop = false;
    bool is_adreno = false;
    bool support_cooperative_matrix = false;
};

const GpuProfile& ensure_gpu_initialized();
ncnn::PipelineCache* get_pipeline_cache();

} // namespace chimahon_gpu
