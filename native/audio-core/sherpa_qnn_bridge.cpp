// Optional ORT QNN bridge; ordinary builds never link QNN-enabled ORT.
#include <onnxruntime_cxx_api.h>
#include <algorithm>
#include <dlfcn.h>
#include <cstring>
#include <cstdlib>
#include <string>
#include <exception>
#include <stdio.h>
#ifdef __ANDROID__
#include <android/log.h>
#endif
static void qnn_probe_log(const char *message) {
#ifdef __ANDROID__
    __android_log_write(ANDROID_LOG_WARN,"ConvertItQnn",message?message:"Unknown QNN probe error");
#else
    fprintf(stderr,"%s\n",message?message:"Unknown QNN probe error");
#endif
}

// Flags: bit 0 = strict, bits 1-2 = precision, bits 3-5 = HTP performance.
static std::string qnn_provider(int backend,int policy) {
    const unsigned perf=static_cast<unsigned>(policy)>>3;
    if ((backend != 1 && backend != 2) || policy < 0 || perf > 4 || (policy & 6) == 6 || (backend == 2 && (policy & ~1))) return {};
    static const char *modes[]={"default","balanced","burst","sustained_high_performance","power_saver"};
    return std::string(backend == 1 ? "qnn-htp:" : "qnn-gpu:") + ((policy & 1) ? "strict:" : "mixed:") + ((policy & 2) ? "fp16" : (policy & 4) ? "quantized" : "auto") + ":" + modes[perf];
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
        if (std::find(providers.begin(),providers.end(),"QNNExecutionProvider")==providers.end()) {
            qnn_probe_log("ORT does not advertise QNNExecutionProvider");
            return 0;
        }
        int flags=0;
        for (int i=0;i<2;++i) {
            void *lib=dlopen(i==0?"libQnnHtp.so":"libQnnGpu.so",RTLD_NOW|RTLD_LOCAL);
            if(lib){flags|=1<<i;dlclose(lib);}
            else {
                const char *error=dlerror();
                qnn_probe_log(error);
            }
        }
        return flags;
    } catch (const std::exception &e) { qnn_probe_log(e.what()); return 0; }
      catch (...) { qnn_probe_log(nullptr); return 0; }
}
const void *convertit_sherpa_qnn_open(const char *model,const char *tokens,const char *language,int32_t threads,int backend,int policy) {
    convertit_sherpa_set_error("");
    try {
        if(backend!=1 && backend!=2) {convertit_sherpa_set_error("Invalid QNN backend");return nullptr;}
        if(!(convertit_sherpa_qnn_flags() & (1<<(backend-1)))) {convertit_sherpa_set_error("QNN provider/backend library unavailable");return nullptr;}
        const auto provider=qnn_provider(backend,policy);
        if(provider.empty()) {convertit_sherpa_set_error("Invalid QNN session policy");return nullptr;}
        return convertit_sherpa_open_provider(model,tokens,language,threads,provider.c_str());
    } catch(const std::exception &e){convertit_sherpa_set_error(e.what());return nullptr;}
      catch(...){convertit_sherpa_set_error("Unknown QNN initialization error");return nullptr;}
}
}

extern "C" const void *convertit_sherpa_whisper_qnn_open(const char *encoder,const char *decoder,const char *tokens,const char *language,int32_t threads,int backend,int policy){
    convertit_sherpa_set_error("");
    try {
        if(backend!=1 && backend!=2) {convertit_sherpa_set_error("Invalid QNN backend");return nullptr;}
        if(!(convertit_sherpa_qnn_flags() & (1<<(backend-1)))) {convertit_sherpa_set_error("QNN provider/backend library unavailable");return nullptr;}
        const auto provider=qnn_provider(backend,policy);
        if(provider.empty()) {convertit_sherpa_set_error("Invalid QNN session policy");return nullptr;}
        return convertit_sherpa_whisper_open_provider(encoder,decoder,tokens,language,threads,provider.c_str());
    } catch(const std::exception &e){convertit_sherpa_set_error(e.what());return nullptr;}
      catch(...){convertit_sherpa_set_error("Unknown QNN initialization error");return nullptr;}
}
