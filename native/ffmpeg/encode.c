#include <errno.h>
#include <string.h>
#include <stdint.h>
#include <libavutil/mem.h>
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/audio_fifo.h>
#include <libswresample/swresample.h>

typedef struct {
    AVFormatContext *fmt;
    AVCodecContext *enc;
    AVStream *stream;
    AVAudioFifo *fifo;
    SwrContext *swr;
    int64_t pts;
    enum AVSampleFormat input_fmt;
} Encoder;

/* FFmpeg 7.1+ exposes supported formats through the configuration API. */
static int select_sample_format(AVCodecContext *ctx, const AVCodec *codec) {
    const void *configs = NULL;
    int count = 0;
    int ret = avcodec_get_supported_config(ctx, codec, AV_CODEC_CONFIG_SAMPLE_FORMAT,
                                          0, &configs, &count);
    if (ret < 0) return ret;
    ctx->sample_fmt = configs && count > 0
        ? ((const enum AVSampleFormat *)configs)[0] : AV_SAMPLE_FMT_S16;
    return 0;
}

static int drain(Encoder *e, AVFrame *frame) {
    int ret = avcodec_send_frame(e->enc, frame);
    if (ret < 0) return ret;
    AVPacket *pkt = av_packet_alloc();
    if (!pkt) return AVERROR(ENOMEM);
    while ((ret = avcodec_receive_packet(e->enc, pkt)) >= 0) {
        av_packet_rescale_ts(pkt, e->enc->time_base, e->stream->time_base);
        pkt->stream_index = e->stream->index;
        ret = av_interleaved_write_frame(e->fmt, pkt);
        av_packet_unref(pkt);
        if (ret < 0) break;
    }
    av_packet_free(&pkt);
    return ret == AVERROR(EAGAIN) || ret == AVERROR_EOF ? 0 : ret;
}

static int consume(Encoder *e, int final) {
    int block = e->enc->frame_size ? e->enc->frame_size : 1024;
    while (av_audio_fifo_size(e->fifo) >= block || (final && av_audio_fifo_size(e->fifo))) {
        int n = av_audio_fifo_size(e->fifo);
        if (n > block) n = block;
        AVFrame *f = av_frame_alloc();
        if (!f) return AVERROR(ENOMEM);
        f->nb_samples = n;
        f->format = e->enc->sample_fmt;
        f->sample_rate = e->enc->sample_rate;
        int ret = av_channel_layout_copy(&f->ch_layout, &e->enc->ch_layout);
        if (ret >= 0) ret = av_frame_get_buffer(f, 0);
        if (ret >= 0 && av_audio_fifo_read(e->fifo, (void **)f->extended_data, n) != n)
            ret = AVERROR(EIO);
        if (ret >= 0) {
            f->pts = e->pts;
            e->pts += n;
            ret = drain(e, f);
        }
        av_frame_free(&f);
        if (ret < 0) return ret;
    }
    return 0;
}

void convertit_encoder_free(Encoder *e) {
    if (!e) return;
    swr_free(&e->swr);
    if (e->fifo) av_audio_fifo_free(e->fifo);
    avcodec_free_context(&e->enc);
    if (e->fmt) {
        if (!(e->fmt->oformat->flags & AVFMT_NOFILE)) avio_closep(&e->fmt->pb);
        avformat_free_context(e->fmt);
    }
    av_free(e);
}

/* 0 = target bitrate, 1 = quality-based VBR. Strict CBR/ABR require codec-specific support. */
static int configure_rate_control(AVCodecContext *ctx, enum AVCodecID id, int mode, int quality, int bitrate) {
    if (mode == 0) { ctx->bit_rate = bitrate; return 0; }
    if (mode != 1 || id != AV_CODEC_ID_AAC || quality < 1 || quality > 5) return AVERROR(ENOSYS);
    ctx->flags |= AV_CODEC_FLAG_QSCALE;
    ctx->global_quality = quality * FF_QP2LAMBDA;
    ctx->bit_rate = 0;
    return 0;
}

typedef struct {
    const uint8_t *data;
    int size, codec, width, height;
} ConvertitCover;

static int encoder_open(Encoder **out, const char *path, int format, int rate, int channels, int bitrate, int bits, uint64_t mask, int compression, int floating, int mode, int quality, const char *const *keys, const char *const *values, int count, const ConvertitCover *covers, int cover_count) {
    if (!out || !path || rate < 8000 || rate > (bits ? 655350 : 192000) || channels < 1 || channels > (bits ? 8 : 2) || bitrate < 0 || bitrate > 1000000)
        return AVERROR(EINVAL);
    *out = NULL;
    if (bits && (format != 0 || (bits != 8 && bits != 16 && bits != 24 && bits != 32) || !mask || compression < 0 || compression > 8)) return AVERROR(EINVAL);
    const char *mux;
    enum AVCodecID id;
    switch (format) {
        case 0: mux = "flac"; id = AV_CODEC_ID_FLAC; break;
        case 1: mux = "adts"; id = AV_CODEC_ID_AAC; break;
        case 2: mux = "mp4"; id = AV_CODEC_ID_AAC; break;
        case 3: mux = "ogg"; id = AV_CODEC_ID_VORBIS; break;
        case 4: mux = "ogg"; id = AV_CODEC_ID_OPUS; break;
        default: return AVERROR(EINVAL);
    }
    Encoder *e = av_mallocz(sizeof(*e));
    if (!e) return AVERROR(ENOMEM);
    int ret = avformat_alloc_output_context2(&e->fmt, NULL, mux, path);
    if (ret < 0) goto fail;
    const AVCodec *codec = id == AV_CODEC_ID_VORBIS ? avcodec_find_encoder_by_name("libvorbis") :
        id == AV_CODEC_ID_OPUS ? avcodec_find_encoder_by_name("libopus") : avcodec_find_encoder(id);
    if (!codec) { ret = AVERROR_ENCODER_NOT_FOUND; goto fail; }
    e->enc = avcodec_alloc_context3(codec);
    e->stream = avformat_new_stream(e->fmt, NULL);
    if (!e->enc || !e->stream) { ret = AVERROR(ENOMEM); goto fail; }
    e->enc->sample_rate = rate;
    e->enc->time_base = (AVRational){1, rate};
    if ((ret = select_sample_format(e->enc, codec)) < 0) goto fail;
    e->input_fmt = floating ? AV_SAMPLE_FMT_DBL : (bits ? AV_SAMPLE_FMT_S32 : AV_SAMPLE_FMT_S16);
    if (bits) {
        e->enc->sample_fmt = bits <= 16 ? AV_SAMPLE_FMT_S16 : AV_SAMPLE_FMT_S32;
        e->enc->bits_per_raw_sample = bits;
        e->enc->compression_level = compression;
        ret = av_channel_layout_from_mask(&e->enc->ch_layout, mask);
        if (ret < 0 || e->enc->ch_layout.nb_channels != channels) { ret = AVERROR(EINVAL); goto fail; }
    } else av_channel_layout_default(&e->enc->ch_layout, channels);
    if (id != AV_CODEC_ID_FLAC && (ret = configure_rate_control(e->enc,id,mode,quality,bitrate)) < 0) goto fail;
    if (e->fmt->oformat->flags & AVFMT_GLOBALHEADER) e->enc->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    if ((ret = avcodec_open2(e->enc, codec, NULL)) < 0) goto fail;
    if (bits && e->enc->bits_per_raw_sample != bits) { ret = AVERROR(ENOSYS); goto fail; }
    if ((ret = avcodec_parameters_from_context(e->stream->codecpar, e->enc)) < 0) goto fail;
    e->stream->time_base = e->enc->time_base;
    e->fifo = av_audio_fifo_alloc(e->enc->sample_fmt, channels, 1024);
    if (!e->fifo) { ret = AVERROR(ENOMEM); goto fail; }
    AVChannelLayout input = {0};
    ret = av_channel_layout_copy(&input, &e->enc->ch_layout);
    if (ret < 0) goto fail;
    ret = swr_alloc_set_opts2(&e->swr, &e->enc->ch_layout, e->enc->sample_fmt, rate,
        &input, e->input_fmt, rate, 0, NULL);
    av_channel_layout_uninit(&input);
    if (ret < 0 || (ret = swr_init(e->swr)) < 0) goto fail;
    if (!(e->fmt->oformat->flags & AVFMT_NOFILE) && (ret = avio_open(&e->fmt->pb, path, AVIO_FLAG_WRITE)) < 0) goto fail;
    if (count < 0 || count > 4096 || (count && (!keys || !values))) { ret=AVERROR(EINVAL); goto fail; }
    if (count && format == 1) { ret=AVERROR(ENOSYS); goto fail; }
    AVDictionary **tags = (format == 3 || format == 4) ? &e->stream->metadata : &e->fmt->metadata;
    for (int i=0;i<count;++i) {
        if (!keys[i] || !values[i] || !keys[i][0]) { ret=AVERROR(EINVAL); goto fail; }
        if ((ret=av_dict_set(tags,keys[i],values[i],0))<0) goto fail;
    }
    if (cover_count<0 || cover_count>16 || (cover_count && (!covers || (format!=0 && format!=2)))) {ret=AVERROR(EINVAL);goto fail;}
    for(int i=0;i<cover_count;++i){
        const ConvertitCover *c=&covers[i];
        if(!c->data || c->size<=0 || c->size>0xffff00 || c->width<=0 || c->height<=0 || (c->codec!=1 && c->codec!=2)){ret=AVERROR(EINVAL);goto fail;}
        AVStream *pic=avformat_new_stream(e->fmt,NULL);
        if(!pic){ret=AVERROR(ENOMEM);goto fail;}
        pic->codecpar->codec_type=AVMEDIA_TYPE_VIDEO;
        pic->codecpar->codec_id=c->codec==1?AV_CODEC_ID_MJPEG:AV_CODEC_ID_PNG;
        pic->codecpar->width=c->width;pic->codecpar->height=c->height;
        pic->disposition|=AV_DISPOSITION_ATTACHED_PIC;
        pic->time_base=(AVRational){1,90000};
        if((ret=av_dict_set(&pic->metadata,"comment",i==0?"Cover (front)":"Other",0))<0)goto fail;
    }
    if ((ret = avformat_write_header(e->fmt, NULL)) < 0) goto fail;
    for(int i=0;i<cover_count;++i){
        AVPacket *pkt=av_packet_alloc();
        if(!pkt){ret=AVERROR(ENOMEM);goto fail;}
        ret=av_new_packet(pkt,covers[i].size);
        if(ret>=0){
            memcpy(pkt->data,covers[i].data,covers[i].size);
            pkt->stream_index=i+1;pkt->pts=pkt->dts=0;pkt->flags=AV_PKT_FLAG_KEY;
            ret=av_interleaved_write_frame(e->fmt,pkt);
        }
        av_packet_free(&pkt);
        if(ret<0)goto fail;
    }
    *out = e;
    return 0;
fail:
    convertit_encoder_free(e);
    return ret;
}

static int encoder_write(Encoder *e, const void *pcm, int frames) {
    if (!e || !pcm || frames <= 0 || frames > 4096) return AVERROR(EINVAL);
    uint8_t **data = NULL;
    int channels = e->enc->ch_layout.nb_channels;
    int cap = swr_get_out_samples(e->swr, frames);
    if (cap <= 0) return AVERROR(EINVAL);
    int ret = av_samples_alloc_array_and_samples(&data, NULL, channels, cap, e->enc->sample_fmt, 0);
    if (ret < 0) return ret;
    const uint8_t *input = (const uint8_t *)pcm;
    ret = swr_convert(e->swr, data, cap, &input, frames);
    if (ret >= 0) {
        int n = ret;
        ret = av_audio_fifo_write(e->fifo, (void **)data, n);
        if (ret >= 0) ret = ret == n ? consume(e, 0) : AVERROR(EIO);
    }
    av_freep(&data[0]);
    av_freep(&data);
    return ret;
}

int convertit_encoder_finish(Encoder *e) {
    if (!e) return AVERROR(EINVAL);
    int ret = consume(e, 1);
    if (ret >= 0) ret = drain(e, NULL);
    if (ret >= 0) ret = av_write_trailer(e->fmt);
    return ret;
}

int convertit_encoder_open(Encoder **out, const char *path, int format, int rate, int channels, int bitrate) {
    return encoder_open(out,path,format,rate,channels,bitrate,0,0,0,0,0,0,NULL,NULL,0,NULL,0);
}
int convertit_flac_open(Encoder **out, const char *path, int rate, int channels, int bits, uint64_t mask, int compression) {
    return encoder_open(out,path,0,rate,channels,0,bits,mask,compression,0,0,0,NULL,NULL,0,NULL,0);
}
int convertit_encoder_write(Encoder *e, const int16_t *pcm, int frames) {
    if (!e || e->input_fmt != AV_SAMPLE_FMT_S16) return AVERROR(EINVAL);
    return encoder_write(e,pcm,frames);
}
int convertit_flac_write(Encoder *e, const int32_t *pcm, int frames) {
    if (!e || e->input_fmt != AV_SAMPLE_FMT_S32) return AVERROR(EINVAL);
    return encoder_write(e,pcm,frames);
}

/* Open a real encoder context to validate requested parameters without creating a file.
 * Reject silent bit-depth fallback by checking the negotiated raw sample depth.
 */
int convertit_flac_capability(int rate, uint64_t mask, int bits, int compression) {
    if (rate < 8000 || rate > 655350 || !mask || (mask & ~UINT64_C(0x3ffff)) ||
        (bits != 8 && bits != 16 && bits != 24 && bits != 32) ||
        compression < 0 || compression > 8) return AVERROR(EINVAL);
    const AVCodec *codec = avcodec_find_encoder(AV_CODEC_ID_FLAC);
    if (!codec) return AVERROR_ENCODER_NOT_FOUND;
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (!ctx) return AVERROR(ENOMEM);
    ctx->sample_rate = rate;
    ctx->time_base = (AVRational){1,rate};
    ctx->sample_fmt = bits <= 16 ? AV_SAMPLE_FMT_S16 : AV_SAMPLE_FMT_S32;
    ctx->bits_per_raw_sample = bits;
    ctx->compression_level = compression;
    int ret = av_channel_layout_from_mask(&ctx->ch_layout,mask);
    if (ret >= 0 && ctx->ch_layout.nb_channels > 8) ret = AVERROR(EINVAL);
    if (ret >= 0) ret = avcodec_open2(ctx,codec,NULL);
    if (ret >= 0 && ctx->bits_per_raw_sample != bits) ret = AVERROR(ENOSYS);
    avcodec_free_context(&ctx);
    return ret;
}

/* Validate the same encoder settings used by the legacy compressed output path. */
int convertit_lossy_capability_mode(int format, int rate, int channels, int bitrate, int mode, int quality) {
    if (rate < 8000 || rate > 192000 || channels < 1 || channels > 2 ||
        (mode == 0 && bitrate <= 0) || bitrate < 0 || bitrate > 1000000) return AVERROR(EINVAL);
    enum AVCodecID id;
    switch (format) {
        case 1: case 2: id = AV_CODEC_ID_AAC; break;
        case 3: id = AV_CODEC_ID_VORBIS; break;
        case 4: id = AV_CODEC_ID_OPUS; break;
        default: return AVERROR(EINVAL);
    }
    const AVCodec *codec = id == AV_CODEC_ID_VORBIS ? avcodec_find_encoder_by_name("libvorbis") :
        id == AV_CODEC_ID_OPUS ? avcodec_find_encoder_by_name("libopus") : avcodec_find_encoder(id);
    if (!codec) return AVERROR_ENCODER_NOT_FOUND;
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (!ctx) return AVERROR(ENOMEM);
    ctx->sample_rate = rate;
    ctx->time_base = (AVRational){1,rate};
    int format_ret = select_sample_format(ctx, codec);
    if (format_ret < 0) { avcodec_free_context(&ctx); return format_ret; }
    int config = configure_rate_control(ctx,id,mode,quality,bitrate);
    if (config < 0) { avcodec_free_context(&ctx); return config; }
    av_channel_layout_default(&ctx->ch_layout,channels);
    if (format == 2) ctx->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    int ret = avcodec_open2(ctx,codec,NULL);
    avcodec_free_context(&ctx);
    return ret;
}

int convertit_lossy_open_f64(Encoder **out, const char *path, int format, int rate, int channels, int bitrate) {
    if (format < 1 || format > 4 || bitrate <= 0) return AVERROR(EINVAL);
    return encoder_open(out,path,format,rate,channels,bitrate,0,0,0,1,0,0,NULL,NULL,0,NULL,0);
}
int convertit_lossy_write_f64(Encoder *e, const double *pcm, int frames) {
    if (!e || e->input_fmt != AV_SAMPLE_FMT_DBL) return AVERROR(EINVAL);
    return encoder_write(e,pcm,frames);
}

int convertit_lossy_open_mode(Encoder **out, const char *path, int format, int rate, int channels, int bitrate, int mode, int quality) {
    if (format < 1 || format > 4 || (mode == 0 && bitrate <= 0)) return AVERROR(EINVAL);
    return encoder_open(out,path,format,rate,channels,bitrate,0,0,0,1,mode,quality,NULL,NULL,0,NULL,0);
}

int convertit_lossy_capability(int format, int rate, int channels, int bitrate) {
    return convertit_lossy_capability_mode(format,rate,channels,bitrate,0,0);
}

int convertit_lossy_open_tagged(Encoder **out,const char *path,int format,int rate,int channels,int bitrate,int mode,int quality,const char *const *keys,const char *const *values,int count) {
    if (format<1 || format>4 || (mode==0 && bitrate<=0)) return AVERROR(EINVAL);
    return encoder_open(out,path,format,rate,channels,bitrate,0,0,0,1,mode,quality,keys,values,count,NULL,0);
}
int convertit_flac_open_tagged(Encoder **out,const char *path,int rate,int channels,int bits,uint64_t mask,int compression,const char *const *keys,const char *const *values,int count) {
    return encoder_open(out,path,0,rate,channels,0,bits,mask,compression,0,0,0,keys,values,count,NULL,0);
}

int convertit_flac_open_with_covers(Encoder **out,const char *path,int rate,int channels,int bits,uint64_t mask,int compression,const char *const *keys,const char *const *values,int count,const ConvertitCover *covers,int cover_count){
    return encoder_open(out,path,0,rate,channels,0,bits,mask,compression,0,0,0,keys,values,count,covers,cover_count);
}
int convertit_m4a_open_with_covers(Encoder **out,const char *path,int rate,int channels,int bitrate,int mode,int quality,const char *const *keys,const char *const *values,int count,const ConvertitCover *covers,int cover_count){
    return encoder_open(out,path,2,rate,channels,bitrate,0,0,0,1,mode,quality,keys,values,count,covers,cover_count);
}
