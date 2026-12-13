#include "whisper.h"
#include <cstdint>
#include <cstdio>
#include <exception>
#include <cstring>
#include <thread>
#ifdef __ANDROID__
#include <android/log.h>
#endif
namespace {
thread_local char last_error[2048]={0};
void set_error(const char *text) noexcept {
    const char *message=text?text:"Unknown Whisper error";
    const bool lost=std::strstr(message,"ErrorDeviceLost") || std::strstr(message,"VK_ERROR_DEVICE_LOST");
    if(lost) {
        std::snprintf(last_error,sizeof(last_error),"Vulkan device lost; GPU inference failed; worker must be recreated before retrying: %s",message);
    } else {
        std::snprintf(last_error,sizeof(last_error),"%s",message);
    }
#ifdef __ANDROID__
    if(last_error[0]) __android_log_write(ANDROID_LOG_ERROR,"ConvertItWhisper",last_error);
#endif
}
#ifdef __ANDROID__
void whisper_android_log(enum ggml_log_level, const char *text,void *) {if(text)__android_log_write(ANDROID_LOG_INFO,"ConvertItWhisper",text);}
void stage(const char *text) {__android_log_write(ANDROID_LOG_INFO,"ConvertItWhisper",text);}
#else
void stage(const char *) {}
#endif
}
#ifdef CONVERTIT_VULKAN
#include "ggml-vulkan.h"
#include <chrono>
extern "C" bool convertit_ggml_vk_memory_budget(int device, size_t * usage, size_t * budget);
namespace {
thread_local int active_vk_device = -1;
thread_local std::chrono::steady_clock::time_point last_budget_log{};
void log_budget(const char * phase, bool force) {
    if (active_vk_device < 0) return;
    auto now = std::chrono::steady_clock::now();
    if (!force && now-last_budget_log < std::chrono::seconds(30)) return;
    last_budget_log = now;
    size_t usage=0,budget=0;
    char message[256];
    if (convertit_ggml_vk_memory_budget(active_vk_device,&usage,&budget)) {
        std::snprintf(message,sizeof(message),"Vulkan memory budget [%s]: first local heap usage=%llu budget=%llu bytes (driver estimates)",phase,
            static_cast<unsigned long long>(usage),static_cast<unsigned long long>(budget));
    } else {
        std::snprintf(message,sizeof(message),"Vulkan memory budget [%s]: unavailable",phase);
    }
    stage(message);
}
}
#endif
extern "C" {
typedef int (*segment_sink)(void *, int64_t, int64_t, const char *);
typedef int (*cancel_sink)(void *);
typedef void (*progress_sink)(void *,int);
struct cancel_state { cancel_sink callback; progress_sink progress; void *opaque; std::thread::id owner; };
static void on_progress(whisper_context *, whisper_state *, int percent, void *p) {
    auto *s=static_cast<cancel_state *>(p);
    if(s->owner==std::this_thread::get_id() && s->progress) s->progress(s->opaque,percent);
}
static bool should_abort(void *p) {
    auto *s=static_cast<cancel_state *>(p);
    // The Rust/JNI callback borrows the owner thread's state. Never invoke it from a backend worker.
    return s->owner==std::this_thread::get_id() && s->callback && s->callback(s->opaque)!=0;
}
const char *convertit_whisper_last_error(){return last_error;}
int convertit_whisper_vulkan_devices() {
#ifdef CONVERTIT_VULKAN
    try { return ggml_backend_vk_get_device_count(); }
    catch(const std::exception &e){set_error(e.what());return 0;}
    catch(...){set_error("Vulkan device enumeration failed");return 0;}
#else
    return 0;
#endif
}
void *convertit_whisper_open_device(const char *model,int device) {
    set_error("");
#ifdef CONVERTIT_VULKAN
    active_vk_device = -1;
#endif
    try {
#ifdef __ANDROID__
        whisper_log_set(whisper_android_log,nullptr);
#endif
        if(device < -1) {set_error("Invalid Whisper device index");return nullptr;}
        if(device >= 0 && device >= convertit_whisper_vulkan_devices()) {
            if(!last_error[0])set_error("Requested Vulkan device unavailable");
            return nullptr;
        }
#ifdef CONVERTIT_VULKAN
        if(device >= 0) {
            char description[256]={0};
            size_t nominal_free=0,heap_size=0;
            ggml_backend_vk_get_device_description(device,description,sizeof(description));
            ggml_backend_vk_get_device_memory(device,&nominal_free,&heap_size);
            char diagnostic[512];
            std::snprintf(diagnostic,sizeof(diagnostic),"Vulkan device %d: %s; reported local heap capacity=%llu bytes (not live free memory)",device,description,static_cast<unsigned long long>(heap_size));
            stage(diagnostic);
            active_vk_device = device;
            log_budget("before model load",true);
        }
#endif
        auto params=whisper_context_default_params();
        params.use_gpu=device>=0;
        params.flash_attn=false; // conservative compatibility; not a proven driver fix
        if(device>=0)params.gpu_device=device;
        stage(device>=0?"Vulkan model initialization started":"CPU model initialization started");
        auto *ctx=whisper_init_from_file_with_params(model,params);
        if(!ctx)set_error("Whisper model/state initialization returned null");
        stage(ctx?"Whisper model initialization completed":"Whisper model initialization failed");
#ifdef CONVERTIT_VULKAN
        if(ctx)log_budget("after model load",true);
        else active_vk_device=-1;
#endif
        return ctx;
    } catch(const std::exception &e){set_error(e.what());return nullptr;}
      catch(...){set_error("Unknown Whisper initialization exception");return nullptr;}
}
void *convertit_whisper_open(const char *model) {return convertit_whisper_open_device(model,-1);}
void convertit_whisper_close(void *ctx) { if(ctx) { try {stage("Whisper context release started"); whisper_free(static_cast<whisper_context *>(ctx));stage("Whisper context release completed");} catch(const std::exception &e) {stage("Whisper context release exception");
#ifdef __ANDROID__
__android_log_write(ANDROID_LOG_ERROR,"ConvertItWhisper",e.what());
#endif
} catch(...) {stage("Unknown Whisper context release exception");} } }
int convertit_whisper_run(void *ctx,const float *pcm,int count,const char *language,int threads,
    segment_sink sink,cancel_sink cancel,progress_sink progress,void *opaque) {
    set_error("");
    if(!ctx||!pcm||count<=0||!language||threads<=0||!sink)return -1;
    try {
    auto params=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads=threads;
    params.language=language;
    params.translate=false;
    params.no_context=true; // clear prior-call prompt; upstream still accumulates context within this call
    params.print_progress=false;
    params.print_realtime=false;
    params.print_timestamps=false;
    params.print_special=false;
    cancel_state state{cancel,progress,opaque,std::this_thread::get_id()};
    params.progress_callback=on_progress;
    params.progress_callback_user_data=&state;
    params.abort_callback=should_abort;
    params.abort_callback_user_data=&state;
    auto *w=static_cast<whisper_context *>(ctx);
    char diagnostic[128];
    std::snprintf(diagnostic,sizeof(diagnostic),"Whisper inference started: samples=%d threads=%d",count,threads);
    stage(diagnostic);
    int ret=whisper_full(w,params,pcm,count);
    stage("Whisper inference returned");
    if(ret!=0){set_error("whisper_full returned an error; see native log");return ret;}
#ifdef CONVERTIT_VULKAN
    log_budget("after inference window",false);
#endif
    if(should_abort(&state))return -2;
    for(int i=0;i<whisper_full_n_segments(w);++i){
        if(should_abort(&state))return -2;
        if(sink(opaque,whisper_full_get_segment_t0(w,i),whisper_full_get_segment_t1(w,i),whisper_full_get_segment_text(w,i)))return -2;
    }
    return 0;
    } catch(const std::exception &e){set_error(e.what());stage("Whisper inference exception");return -100;}
      catch(...){set_error("Unknown Whisper inference exception");return -101;}
}
}
