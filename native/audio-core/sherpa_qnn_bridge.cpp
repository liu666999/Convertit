// Optional ORT QNN bridge; ordinary builds never link QNN-enabled ORT.
#include <onnxruntime_cxx_api.h>
#include <algorithm>
#include <dlfcn.h>
#include <cstring>
#include <cstdlib>
#include <string>

// Flags: bit 0 = strict, bit 1 = FP16, bit 2 = quantized-only HTP.
static std::string qnn_provider(int backend,int policy) {
    if ((backend != 1 && backend != 2) || policy < 0 || policy > 5 || (policy & 6) == 6 || (backend == 2 && (policy & 6))) return {};
    return std::string(backend == 1 ? "qnn-htp:" : "qnn-gpu:") + ((policy & 1) ? "strict:" : "mixed:") + ((policy & 2) ? "fp16" : (policy & 4) ? "quantized" : "auto");
}
#include "sherpa-onnx/c-api/c-api.h"

extern "C" {
#include "sherpa_bridge.c"
int convertit_sherpa_qnn_configure(const char *path) {
    if (!path || !*path) return -1;
    return setenv("ADSP_LIBRARY_PATH",path,1);
}
int convertit_sherpa_qnn_flags() {
    try {
        auto providers = Ort::GetAvailableProviders();
        if (std::find(providers.begin(),providers.end(),"QNNExecutionProvider")==providers.end()) return 0;
        int flags=0;
        for (int i=0;i<2;++i) {
            void *lib=dlopen(i==0?"libQnnHtp.so":"libQnnGpu.so",RTLD_NOW|RTLD_LOCAL);
            if(lib){flags|=1<<i;dlclose(lib);}
        }
        return flags;
    } catch (...) { return 0; }
}
const void *convertit_sherpa_qnn_open(const char *model,const char *tokens,const char *language,int32_t threads,int backend,int policy) {
    if(backend!=1 && backend!=2) return nullptr;
    if(!(convertit_sherpa_qnn_flags() & (1<<(backend-1)))) return nullptr;
    const auto provider=qnn_provider(backend,policy);
    if(provider.empty()) return nullptr;
    return convertit_sherpa_open_provider(model,tokens,language,threads,provider.c_str());
}
}

extern "C" const void *convertit_sherpa_whisper_qnn_open(const char *encoder,const char *decoder,const char *tokens,const char *language,int32_t threads,int backend,int policy){
    if(backend!=1 && backend!=2) return nullptr;
    if(!(convertit_sherpa_qnn_flags() & (1<<(backend-1)))) return nullptr;
    const auto provider=qnn_provider(backend,policy);
    if(provider.empty()) return nullptr;
    return convertit_sherpa_whisper_open_provider(encoder,decoder,tokens,language,threads,provider.c_str());
}
