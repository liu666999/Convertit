#include "whisper.h"
#include <cstdint>
#ifdef CONVERTIT_VULKAN
#include "ggml-vulkan.h"
#endif
extern "C" {
typedef int (*segment_sink)(void *, int64_t, int64_t, const char *);
typedef int (*cancel_sink)(void *);
struct cancel_state { cancel_sink callback; void *opaque; };
static bool should_abort(void *p) {
    auto *s=static_cast<cancel_state *>(p);
    return s->callback && s->callback(s->opaque)!=0;
}
int convertit_whisper_vulkan_devices() {
#ifdef CONVERTIT_VULKAN
    return ggml_backend_vk_get_device_count();
#else
    return 0;
#endif
}
void *convertit_whisper_open_device(const char *model,int device) {
    if(device < -1 || (device >= 0 && device >= convertit_whisper_vulkan_devices())) return nullptr;
    auto params=whisper_context_default_params();
    params.use_gpu=device>=0;
    if(device>=0)params.gpu_device=device;
    return whisper_init_from_file_with_params(model,params);
}
void *convertit_whisper_open(const char *model) {return convertit_whisper_open_device(model,-1);}
void convertit_whisper_close(void *ctx) { if(ctx) whisper_free(static_cast<whisper_context *>(ctx)); }
int convertit_whisper_run(void *ctx,const float *pcm,int count,const char *language,int threads,
    segment_sink sink,cancel_sink cancel,void *opaque) {
    if(!ctx||!pcm||count<=0||!language||threads<=0||!sink)return -1;
    auto params=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads=threads;
    params.language=language;
    params.translate=false;
    params.no_context=true;
    params.print_progress=false;
    params.print_realtime=false;
    params.print_timestamps=false;
    params.print_special=false;
    cancel_state state{cancel,opaque};
    params.abort_callback=should_abort;
    params.abort_callback_user_data=&state;
    auto *w=static_cast<whisper_context *>(ctx);
    int ret=whisper_full(w,params,pcm,count);
    if(ret!=0)return ret;
    if(should_abort(&state))return -2;
    for(int i=0;i<whisper_full_n_segments(w);++i){
        if(should_abort(&state))return -2;
        if(sink(opaque,whisper_full_get_segment_t0(w,i),whisper_full_get_segment_t1(w,i),whisper_full_get_segment_text(w,i)))return -2;
    }
    return 0;
}
}
