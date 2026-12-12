#include <errno.h>
#include <stdint.h>
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/mem.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>

typedef int (*pcm_sink)(void *, const int16_t *, int, int);
typedef int (*double_sink)(void *, const double *, int, int);
typedef struct { pcm_sink s16; double_sink f64; void *opaque; } Sink;

static int emit(SwrContext *swr, AVFrame *frame, int channels, enum AVSampleFormat format, Sink sink) {
    int capacity = swr_get_out_samples(swr, frame ? frame->nb_samples : 0);
    if (capacity < 0) return capacity;
    if (!capacity) return 0;
    if (capacity > 1048576) return AVERROR(EINVAL);
    void *pcm = av_malloc_array((size_t)capacity * channels, av_get_bytes_per_sample(format));
    if (!pcm) return AVERROR(ENOMEM);
    uint8_t *out = (uint8_t *)pcm;
    int n = swr_convert(swr, &out, capacity,
        frame ? (const uint8_t **)frame->extended_data : NULL,
        frame ? frame->nb_samples : 0);
    if (n > 0 && (sink.f64 ? sink.f64(sink.opaque, pcm, n, channels) : sink.s16(sink.opaque, pcm, n, channels))) n = AVERROR_EXIT;
    av_free(pcm);
    return n;
}

static int decode(const char *path, int rate, int channels, enum AVSampleFormat format, Sink sink, uint64_t mask, int quality) {
    if (!path || (!sink.s16 && !sink.f64) || rate < 8000 || rate > (format == AV_SAMPLE_FMT_DBL ? 768000 : 192000) || channels < 1 || channels > (format == AV_SAMPLE_FMT_DBL ? 8 : 2))
        return AVERROR(EINVAL);
    if (quality < 0 || quality > 3) return AVERROR(EINVAL);
    AVFormatContext *fmt = NULL;
    AVCodecContext *dec = NULL;
    AVPacket *pkt = NULL;
    AVFrame *frame = NULL;
    SwrContext *swr = NULL;
    AVChannelLayout layout = {0};
    int ret = avformat_open_input(&fmt, path, NULL, NULL);
    if (ret < 0) goto done;
    if ((ret = avformat_find_stream_info(fmt, NULL)) < 0) goto done;
    const AVCodec *codec = NULL;
    int stream = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, &codec, 0);
    if (stream < 0) { ret = stream; goto done; }
    dec = avcodec_alloc_context3(codec);
    pkt = av_packet_alloc();
    frame = av_frame_alloc();
    if (!dec || !pkt || !frame) { ret = AVERROR(ENOMEM); goto done; }
    if ((ret = avcodec_parameters_to_context(dec, fmt->streams[stream]->codecpar)) < 0) goto done;
    if ((ret = avcodec_open2(dec, codec, NULL)) < 0) goto done;
    static const uint64_t masks[] = {0, 0x4, 0x3, 0xb, 0x33, 0x607, 0x60f, 0x70f, 0x63f};
    if ((ret = av_channel_layout_from_mask(&layout, mask ? mask : masks[channels])) < 0) goto done;
    if (layout.nb_channels != channels) { ret = AVERROR(EINVAL); goto done; }
    int eof = 0;
    while (!eof) {
        ret = av_read_frame(fmt, pkt);
        if (ret == AVERROR_EOF) eof = 1;
        else if (ret < 0) goto done;
        else if (pkt->stream_index != stream) { av_packet_unref(pkt); continue; }
        ret = avcodec_send_packet(dec, eof ? NULL : pkt);
        av_packet_unref(pkt);
        if (ret < 0) goto done;
        while ((ret = avcodec_receive_frame(dec, frame)) >= 0) {
            if (!swr) {
                ret = swr_alloc_set_opts2(&swr, &layout, format, rate,
                    &frame->ch_layout, frame->format, frame->sample_rate, 0, NULL);
                if (ret < 0) goto done;
                static const int filter_sizes[] = {16,32,64,128};
                ret = av_opt_set_int(swr, "filter_size", filter_sizes[quality], 0);
                if (ret < 0) goto done;
                if ((ret = swr_init(swr)) < 0) goto done;
            }
            ret = emit(swr, frame, channels, format, sink);
            av_frame_unref(frame);
            if (ret < 0) goto done;
        }
        if (ret != AVERROR(EAGAIN) && ret != AVERROR_EOF) goto done;
    }
    if (swr) {
        do { ret = emit(swr, NULL, channels, format, sink); } while (ret > 0);
    } else ret = AVERROR_INVALIDDATA;
done:
    swr_free(&swr);
    av_channel_layout_uninit(&layout);
    av_frame_free(&frame);
    av_packet_free(&pkt);
    avcodec_free_context(&dec);
    avformat_close_input(&fmt);
    return ret;
}

int convertit_decode_pcm(const char *path, int rate, int channels, pcm_sink sink, void *opaque) {
    return decode(path, rate, channels, AV_SAMPLE_FMT_S16, (Sink){.s16=sink,.opaque=opaque}, 0, 1);
}
int convertit_decode_f64(const char *path, int rate, int channels, double_sink sink, void *opaque) {
    return decode(path, rate, channels, AV_SAMPLE_FMT_DBL, (Sink){.f64=sink,.opaque=opaque}, 0, 1);
}

int convertit_decode_f64_layout(const char *path, int rate, int channels, uint64_t mask, double_sink sink, void *opaque) {
    if (!mask || (mask & ~UINT64_C(0x3ffff))) return AVERROR(EINVAL);
    return decode(path, rate, channels, AV_SAMPLE_FMT_DBL, (Sink){.f64=sink,.opaque=opaque}, mask, 1);
}

int convertit_decode_f64_quality(const char *path, int rate, int channels, uint64_t mask, int quality, double_sink sink, void *opaque) {
    if (!mask || (mask & ~UINT64_C(0x3ffff))) return AVERROR(EINVAL);
    return decode(path, rate, channels, AV_SAMPLE_FMT_DBL, (Sink){.f64=sink,.opaque=opaque}, mask, quality);
}
