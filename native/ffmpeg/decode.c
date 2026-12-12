#include <errno.h>
#include <stdint.h>
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/mem.h>
#include <libswresample/swresample.h>

typedef int (*pcm_sink)(void *, const int16_t *, int, int);

static int emit(SwrContext *swr, AVFrame *frame, int channels, pcm_sink sink, void *opaque) {
    int capacity = swr_get_out_samples(swr, frame ? frame->nb_samples : 0);
    if (capacity < 0) return capacity;
    if (!capacity) return 0;
    if (capacity > 1048576) return AVERROR(EINVAL);
    int16_t *pcm = av_malloc_array((size_t)capacity * channels, sizeof(*pcm));
    if (!pcm) return AVERROR(ENOMEM);
    uint8_t *out = (uint8_t *)pcm;
    int n = swr_convert(swr, &out, capacity,
        frame ? (const uint8_t **)frame->extended_data : NULL,
        frame ? frame->nb_samples : 0);
    if (n > 0 && sink(opaque, pcm, n, channels)) n = AVERROR_EXIT;
    av_free(pcm);
    return n;
}

int convertit_decode_pcm(const char *path, int rate, int channels, pcm_sink sink, void *opaque) {
    if (!path || !sink || rate < 8000 || rate > 192000 || channels < 1 || channels > 2)
        return AVERROR(EINVAL);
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
    av_channel_layout_default(&layout, channels);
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
                ret = swr_alloc_set_opts2(&swr, &layout, AV_SAMPLE_FMT_S16, rate,
                    &frame->ch_layout, frame->format, frame->sample_rate, 0, NULL);
                if (ret < 0 || (ret = swr_init(swr)) < 0) goto done;
            }
            ret = emit(swr, frame, channels, sink, opaque);
            av_frame_unref(frame);
            if (ret < 0) goto done;
        }
        if (ret != AVERROR(EAGAIN) && ret != AVERROR_EOF) goto done;
    }
    if (swr) {
        do { ret = emit(swr, NULL, channels, sink, opaque); } while (ret > 0);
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
