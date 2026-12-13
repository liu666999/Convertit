"""Patch only the pinned whisper.cpp backend initialization; fail closed on upstream drift."""
from pathlib import Path
import sys

source = Path(sys.argv[1]) / "src" / "whisper.cpp"
text = source.read_text(encoding="utf-8")
old = """    if (backend_gpu) {
        result.push_back(backend_gpu);
    }

    // ACCEL backends"""
new = """    if (backend_gpu) {
        result.push_back(backend_gpu);
    } else if (params.use_gpu) {
        throw std::runtime_error("Requested GPU backend failed to initialize; refusing silent CPU fallback");
    }

    // ACCEL backends"""
if text.count(old) != 1:
    raise SystemExit("Pinned Whisper GPU-init anchor missing or ambiguous")
source.write_text(text.replace(old, new), encoding="utf-8")

# Query the actual ggml-selected physical device, not a second Vulkan instance.
# Preserve ggml's existing memory capacity ABI and add an optional diagnostic.
vk_source = Path(sys.argv[1]) / "ggml" / "src" / "ggml-vulkan" / "ggml-vulkan.cpp"
vk_text = vk_source.read_text(encoding="utf-8")
anchor = "void ggml_backend_vk_get_device_memory(int device, size_t * free, size_t * total) {"
addition = """extern "C" bool convertit_ggml_vk_memory_budget(int device, size_t * usage, size_t * budget) {
    try {
        if (device < 0 || device >= (int) vk_instance.device_indices.size() || !usage || !budget) return false;
        auto physical = vk_instance.instance.enumeratePhysicalDevices()[vk_instance.device_indices[device]];
        bool supported = false;
        for (const auto & ext : physical.enumerateDeviceExtensionProperties()) {
            if (std::string(ext.extensionName.data()) == VK_EXT_MEMORY_BUDGET_EXTENSION_NAME) supported = true;
        }
        if (!supported) return false;
        vk::PhysicalDeviceMemoryBudgetPropertiesEXT values{};
        vk::PhysicalDeviceMemoryProperties2 properties{};
        properties.pNext = &values;
        physical.getMemoryProperties2(&properties);
        for (uint32_t i = 0; i < properties.memoryProperties.memoryHeapCount; ++i) {
            if (properties.memoryProperties.memoryHeaps[i].flags & vk::MemoryHeapFlagBits::eDeviceLocal) {
                *usage = static_cast<size_t>(values.heapUsage[i]);
                *budget = static_cast<size_t>(values.heapBudget[i]);
                return *budget != 0;
            }
        }
    } catch (...) { /* Diagnostic failure must never fail inference. */ }
    return false;
}

"""
if vk_text.count(anchor) != 1:
    raise SystemExit("Pinned Vulkan memory-budget anchor missing or ambiguous")
vk_source.write_text(vk_text.replace(anchor, addition + anchor), encoding="utf-8")


# Count accepted graph submissions by backend on the scheduler's owner thread.
# This does not synchronize extra GPU work, count fused kernels or measure utilization.
scheduler = Path(sys.argv[1]) / "ggml" / "src" / "ggml-backend.cpp"
sched = scheduler.read_text(encoding="utf-8")
anchor = "static enum ggml_status ggml_backend_sched_compute_splits(ggml_backend_sched_t sched) {"
addition = """static thread_local uint64_t convertit_dispatch_counts[3] = {0,0,0};
extern "C" void convertit_ggml_dispatch_stats(uint64_t * cpu, uint64_t * gpu, uint64_t * other) {
    if (cpu) *cpu = convertit_dispatch_counts[0];
    if (gpu) *gpu = convertit_dispatch_counts[1];
    if (other) *other = convertit_dispatch_counts[2];
    for (auto & count : convertit_dispatch_counts) count = 0;
}
static void convertit_record_dispatch(ggml_backend_t backend, const struct ggml_cgraph * graph) {
    const auto type = ggml_backend_dev_type(ggml_backend_get_device(backend));
    const int index = type == GGML_BACKEND_DEVICE_TYPE_CPU ? 0 : type == GGML_BACKEND_DEVICE_TYPE_GPU ? 1 : 2;
    for (int n = 0; n < graph->n_nodes; ++n) {
        const auto op = graph->nodes[n]->op;
        if (op != GGML_OP_NONE && op != GGML_OP_VIEW && op != GGML_OP_RESHAPE &&
            op != GGML_OP_PERMUTE && op != GGML_OP_TRANSPOSE) ++convertit_dispatch_counts[index];
    }
}

"""
if sched.count(anchor) != 1:
    raise SystemExit("Pinned ggml scheduler anchor missing or ambiguous")
sched = sched.replace(anchor, addition + anchor)
for graph, indent in (("&split->graph", "            "), ("&gv", "                ")):
    old = (indent + "enum ggml_status ec = ggml_backend_graph_compute_async(split_backend, " + graph + ");\n"
           + indent + "if (ec != GGML_STATUS_SUCCESS) {\n" + indent + "    return ec;\n" + indent + "}")
    if sched.count(old) != 1:
        raise SystemExit("Pinned ggml compute anchor missing or ambiguous: " + graph)
    sched = sched.replace(old, old + "\n" + indent + "convertit_record_dispatch(split_backend, " + graph + ");")
scheduler.write_text(sched, encoding="utf-8")
