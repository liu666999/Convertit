#include <stdlib.h>
#include <stdint.h>
#include "SKP_Silk_SDK_API.h"

void *convertit_silk_create(void) {
    SKP_int32 size = 0;
    if (SKP_Silk_SDK_Get_Decoder_Size(&size) || size <= 0) return NULL;
    void *state = calloc(1, (size_t)size);
    if (state && SKP_Silk_SDK_InitDecoder(state)) { free(state); return NULL; }
    return state;
}

void convertit_silk_destroy(void *state) { free(state); }

int convertit_silk_packet(void *state, const uint8_t *data, int len,
                          int16_t *out, int capacity) {
    if (!state || !data || len <= 0 || len > 1024 || !out || capacity < 2400) return -1;
    SKP_SILK_SDK_DecControlStruct control = {0};
    control.API_sampleRate = 24000;
    int total = 0;
    for (int frame = 0; frame < 5; ++frame) {
        SKP_int16 samples = 0;
        int result = SKP_Silk_SDK_Decode(state, &control, 0, data, len, out + total, &samples);
        if (result || samples <= 0 || samples > 480) return -2;
        total += samples;
        if (!control.moreInternalDecoderFrames) return total;
    }
    return -3;
}
