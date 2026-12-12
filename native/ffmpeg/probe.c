#include <stdint.h>
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libavutil/error.h>

int convertit_probe_audio(const char *path, int32_t *sample_rate,
                          int32_t *channels, int64_t *duration_us) {
    if (!path || !sample_rate || !channels || !duration_us)
        return AVERROR(EINVAL);
    *sample_rate = 0;
    *channels = 0;
    *duration_us = -1;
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
    if (stream->duration != AV_NOPTS_VALUE)
        *duration_us = av_rescale_q(stream->duration, stream->time_base, AV_TIME_BASE_Q);
    else if (ctx->duration != AV_NOPTS_VALUE)
        *duration_us = ctx->duration;
    ret = 0;
done:
    avformat_close_input(&ctx);
    return ret;
}
