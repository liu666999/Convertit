#include <stdint.h>
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/error.h>

int convertit_probe_layout(const char *path, int32_t *sample_rate,
                          int32_t *channels, int64_t *duration_us, int32_t *bits, int32_t *kind, uint64_t *mask) {
    if (!path || !sample_rate || !channels || !duration_us || !bits || !kind || !mask)
        return AVERROR(EINVAL);
    *sample_rate = 0;
    *channels = 0;
    *duration_us = -1;
    *bits = 0;
    *kind = 0;
    *mask = 0;
    AVFormatContext *ctx = NULL;
    int ret = avformat_open_input(&ctx, path, NULL, NULL);
    if (ret < 0) return ret;
    ret = avformat_find_stream_info(ctx, NULL);
    if (ret < 0) goto done;
    ret = av_find_best_stream(ctx, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
    if (ret < 0) goto done;
    AVStream *stream = ctx->streams[ret];
    *sample_rate = stream->codecpar->sample_rate;
    *channels = stream->codecpar->ch_layout.nb_channels;
    AVCodecParameters *p = stream->codecpar;
    if (p->ch_layout.order == AV_CHANNEL_ORDER_NATIVE) *mask = p->ch_layout.u.mask;
    switch (p->codec_id) {
        case AV_CODEC_ID_PCM_U8: case AV_CODEC_ID_PCM_S8: *bits = 8; *kind = 1; break;
        case AV_CODEC_ID_PCM_S16LE: case AV_CODEC_ID_PCM_S16BE: *bits = 16; *kind = 1; break;
        case AV_CODEC_ID_PCM_S24LE: case AV_CODEC_ID_PCM_S24BE: *bits = 24; *kind = 1; break;
        case AV_CODEC_ID_PCM_S32LE: case AV_CODEC_ID_PCM_S32BE: *bits = 32; *kind = 1; break;
        case AV_CODEC_ID_PCM_F32LE: case AV_CODEC_ID_PCM_F32BE: *bits = 32; *kind = 2; break;
        case AV_CODEC_ID_PCM_F64LE: case AV_CODEC_ID_PCM_F64BE: *bits = 64; *kind = 2; break;
        case AV_CODEC_ID_FLAC: case AV_CODEC_ID_ALAC:
            if (p->bits_per_raw_sample > 0) { *bits = p->bits_per_raw_sample; *kind = 1; }
            break;
        default: break;
    }
    if (stream->duration != AV_NOPTS_VALUE)
        *duration_us = av_rescale_q(stream->duration, stream->time_base, AV_TIME_BASE_Q);
    else if (ctx->duration != AV_NOPTS_VALUE)
        *duration_us = ctx->duration;
    ret = 0;
done:
    avformat_close_input(&ctx);
    return ret;
}

int convertit_probe_extended(const char *, int32_t *, int32_t *, int64_t *, int32_t *, int32_t *);

int convertit_probe_audio(const char *path, int32_t *sample_rate,
                          int32_t *channels, int64_t *duration_us) {
    int32_t bits, kind;
    return convertit_probe_extended(path, sample_rate, channels, duration_us, &bits, &kind);
}

int convertit_probe_extended(const char *path, int32_t *sample_rate,
    int32_t *channels, int64_t *duration_us, int32_t *bits, int32_t *kind) {
    uint64_t mask;
    return convertit_probe_layout(path, sample_rate, channels, duration_us, bits, kind, &mask);
}

#if defined(__unix__) || defined(__ANDROID__)
#include <sys/statvfs.h>
#include <errno.h>
int convertit_available_bytes(const char *path, uint64_t *available) {
    struct statvfs st;
    if (!path || !available) return EINVAL;
    if (statvfs(path, &st) != 0) return errno;
    uint64_t block = st.f_frsize ? st.f_frsize : st.f_bsize;
    uint64_t count = st.f_bavail;
    *available = block && count > UINT64_MAX / block ? UINT64_MAX : count * block;
    return 0;
}
#endif

/* Borrowed UTF-8 tag strings are valid only during the callback. */
typedef int (*metadata_sink)(void *, const char *, const char *, int);
int convertit_read_metadata(const char *path, metadata_sink sink, void *opaque) {
    if (!path || !sink) return AVERROR(EINVAL);
    AVFormatContext *ctx = NULL;
    int ret = avformat_open_input(&ctx,path,NULL,NULL);
    if (ret < 0) return ret;
    ret = avformat_find_stream_info(ctx,NULL);
    if (ret < 0) goto done;
    int audio = av_find_best_stream(ctx,AVMEDIA_TYPE_AUDIO,-1,-1,NULL,0);
    if (audio < 0) { ret = audio; goto done; }
    for (int scope=0; scope<2; ++scope) {
        AVDictionary *dict = scope ? ctx->streams[audio]->metadata : ctx->metadata;
        const AVDictionaryEntry *entry = NULL;
        while ((entry = av_dict_get(dict,"",entry,AV_DICT_IGNORE_SUFFIX))) {
            if (sink(opaque,entry->key,entry->value,scope)) {
                ret = AVERROR_EXIT; goto done;
            }
        }
    }
    ret = 0;
done:
    avformat_close_input(&ctx);
    return ret;
}

typedef int (*cover_sink)(void *, const uint8_t *, int, const char *, int, int);
int convertit_read_covers(const char *path, cover_sink sink, void *opaque) {
    if (!path || !sink) return AVERROR(EINVAL);
    AVFormatContext *ctx = NULL;
    int ret = avformat_open_input(&ctx,path,NULL,NULL);
    if (ret < 0) return ret;
    ret = avformat_find_stream_info(ctx,NULL);
    if (ret < 0) goto done;
    for (unsigned i=0; i<ctx->nb_streams; ++i) {
        AVStream *st=ctx->streams[i];
        if (!(st->disposition & AV_DISPOSITION_ATTACHED_PIC)) continue;
        AVPacket *pic=&st->attached_pic;
        if (!pic->data || pic->size<=0) continue;
        const char *codec=avcodec_get_name(st->codecpar->codec_id);
        if (sink(opaque,pic->data,pic->size,codec,st->codecpar->width,st->codecpar->height)) {
            ret=AVERROR_EXIT; goto done;
        }
    }
    ret=0;
done:
    avformat_close_input(&ctx);
    return ret;
}
