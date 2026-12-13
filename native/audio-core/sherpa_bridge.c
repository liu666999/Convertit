#include "sherpa-onnx/c-api/c-api.h"
#include <stdint.h>
#include <string.h>
#include <stdio.h>
#ifdef __cplusplus
#include <exception>
#include <cstdlib>
static thread_local char convertit_sherpa_error[2048]={0};
static void convertit_sherpa_set_error(const char *message){snprintf(convertit_sherpa_error,sizeof(convertit_sherpa_error),"%s",message?message:"Unknown exception");}
const char *convertit_sherpa_last_error(void){return convertit_sherpa_error;}
#else
static void convertit_sherpa_set_error(const char *message){(void)message;}
const char *convertit_sherpa_last_error(void){return "";}
#endif
typedef int (*text_sink)(void *,const char *,int32_t,const char *const *,const float *,const float *);
const void *convertit_sherpa_open_provider(const char *model,const char *tokens,const char *language,int32_t threads,const char *provider){
    convertit_sherpa_set_error("");
    SherpaOnnxOfflineRecognizerConfig c={0};
    c.feat_config.sample_rate=16000;
    c.feat_config.feature_dim=80;
    c.model_config.sense_voice.model=model;
    c.model_config.sense_voice.language=language;
    c.model_config.sense_voice.use_itn=1;
    c.model_config.tokens=tokens;
    c.model_config.num_threads=threads;
    c.model_config.provider=provider;
    c.model_config.model_type="sense_voice";
    c.decoding_method="greedy_search";
#ifdef __cplusplus
    try { return SherpaOnnxCreateOfflineRecognizer(&c); } catch (const std::exception &e) { convertit_sherpa_set_error(e.what()); return nullptr; } catch (...) { convertit_sherpa_set_error("Unknown recognizer initialization error"); return nullptr; }
#else
    return SherpaOnnxCreateOfflineRecognizer(&c);
#endif
}
const void *convertit_sherpa_open(const char *model,const char *tokens,const char *language,int32_t threads){
    return convertit_sherpa_open_provider(model,tokens,language,threads,"cpu");
}
const void *convertit_sherpa_whisper_open_provider(const char *encoder,const char *decoder,const char *tokens,const char *language,int32_t threads,const char *provider){
    convertit_sherpa_set_error("");
    SherpaOnnxOfflineRecognizerConfig c={0};
    c.feat_config.sample_rate=16000;
    c.feat_config.feature_dim=80;
    c.model_config.whisper.encoder=encoder;
    c.model_config.whisper.decoder=decoder;
    c.model_config.whisper.language=strcmp(language,"auto")==0?"":language;
    c.model_config.whisper.task="transcribe";
    c.model_config.whisper.tail_paddings=-1;
    c.model_config.tokens=tokens;
    c.model_config.num_threads=threads;
    c.model_config.provider=provider;
    c.model_config.model_type="whisper";
    c.decoding_method="greedy_search";
#ifdef __cplusplus
    try { return SherpaOnnxCreateOfflineRecognizer(&c); } catch (const std::exception &e) { convertit_sherpa_set_error(e.what()); return nullptr; } catch (...) { convertit_sherpa_set_error("Unknown recognizer initialization error"); return nullptr; }
#else
    return SherpaOnnxCreateOfflineRecognizer(&c);
#endif
}
const void *convertit_sherpa_whisper_open(const char *encoder,const char *decoder,const char *tokens,const char *language,int32_t threads){
    return convertit_sherpa_whisper_open_provider(encoder,decoder,tokens,language,threads,"cpu");
}
#ifdef __cplusplus
static void convertit_sherpa_cleanup_failure(const char *message) noexcept {
    fprintf(stderr,"Sherpa cleanup failed: %s\n",message?message:"unknown exception");
    // An uncertain native resource state cannot safely be reused. The Android
    // speech worker is isolated; do not unwind a foreign exception into Rust.
    std::abort();
}
#endif
static void convertit_sherpa_free_stream(const SherpaOnnxOfflineStream *stream){
    if(!stream)return;
#ifdef __cplusplus
    try { SherpaOnnxDestroyOfflineStream(stream); }
    catch(const std::exception &e){convertit_sherpa_cleanup_failure(e.what());}
    catch(...){convertit_sherpa_cleanup_failure(nullptr);}
#else
    SherpaOnnxDestroyOfflineStream(stream);
#endif
}
static void convertit_sherpa_free_result(const SherpaOnnxOfflineRecognizerResult *result){
    if(!result)return;
#ifdef __cplusplus
    try { SherpaOnnxDestroyOfflineRecognizerResult(result); }
    catch(const std::exception &e){convertit_sherpa_cleanup_failure(e.what());}
    catch(...){convertit_sherpa_cleanup_failure(nullptr);}
#else
    SherpaOnnxDestroyOfflineRecognizerResult(result);
#endif
}
void convertit_sherpa_close(const void *p){
    if(!p)return;
#ifdef __cplusplus
    try { SherpaOnnxDestroyOfflineRecognizer((const SherpaOnnxOfflineRecognizer *)p); }
    catch(const std::exception &e){convertit_sherpa_cleanup_failure(e.what());}
    catch(...){convertit_sherpa_cleanup_failure(nullptr);}
#else
    SherpaOnnxDestroyOfflineRecognizer((const SherpaOnnxOfflineRecognizer *)p);
#endif
}
int convertit_sherpa_run(const void *p,const float *pcm,int32_t n,text_sink sink,void *opaque){
    convertit_sherpa_set_error("");
    if(!p||!pcm||n<=0||!sink)return -1;
    const SherpaOnnxOfflineRecognizer *recognizer=(const SherpaOnnxOfflineRecognizer *)p;
    const SherpaOnnxOfflineStream *stream=NULL;
    const SherpaOnnxOfflineRecognizerResult *result=NULL;
#ifdef __cplusplus
    try {
#endif
    stream=SherpaOnnxCreateOfflineStream(recognizer);
    if(!stream)return -2;
    SherpaOnnxAcceptWaveformOffline(stream,16000,pcm,n);
    SherpaOnnxDecodeOfflineStream(recognizer,stream);
    result=SherpaOnnxGetOfflineStreamResult(stream);
#ifdef __cplusplus
    } catch (const std::exception &e) { convertit_sherpa_set_error(e.what()); convertit_sherpa_free_stream(stream); return -4; }
      catch (...) { convertit_sherpa_set_error("Unknown inference error"); convertit_sherpa_free_stream(stream); return -4; }
#endif
    int rc=result&&result->text?sink(opaque,result->text,result->count,result->tokens_arr,result->timestamps,result->durations):-3;
    convertit_sherpa_free_result(result);
    convertit_sherpa_free_stream(stream);
    return rc;
}
