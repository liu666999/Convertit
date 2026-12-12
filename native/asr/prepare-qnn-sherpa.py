#!/usr/bin/env python3
"""Prepare an experimental QNN session adapter on the pinned Sherpa source.
Does not download or distribute Qualcomm binaries.
"""
import pathlib
import subprocess
import sys

root = pathlib.Path(sys.argv[1])
expected = "5ce3d6d93a5f4fe11657bf11a6bf3a022eeef22f"
if subprocess.check_output(["git", "-C", str(root), "rev-parse", "HEAD"], text=True).strip() != expected:
    raise SystemExit("Unexpected Sherpa revision")
path = root / "sherpa-onnx/csrc/session.cc"
source = path.read_text()
anchor = "  Provider p = StringToProvider(provider_str);"
if "Convertit experimental QNN adapter" in source or source.count(anchor) != 1:
    raise SystemExit("Unexpected session implementation")
adapter = r'''
  // Convertit experimental QNN adapter: fail closed, no silent CPU fallback.
  if (provider_str == "qnn-htp" || provider_str == "qnn-gpu") {
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(num_threads);
    options.SetInterOpNumThreads(num_threads);
    auto providers = Ort::GetAvailableProviders();
    if (std::find(providers.begin(), providers.end(), "QNNExecutionProvider") ==
        providers.end()) {
      throw std::runtime_error("QNN Execution Provider is unavailable");
    }
    std::unordered_map<std::string, std::string> qnn_options{
        {"backend_path", provider_str == "qnn-htp" ? "libQnnHtp.so" : "libQnnGpu.so"}};
    options.AddConfigEntry("session.disable_cpu_ep_fallback", "1");
    options.AppendExecutionProvider("QNN", qnn_options);
    return options;
  }
'''
source = source.replace("#include <algorithm>", "#include <algorithm>\n#include <stdexcept>", 1)
path.write_text(source.replace(anchor, adapter + anchor, 1))
print("Prepared experimental QNN session adapter; runtime validation required")
