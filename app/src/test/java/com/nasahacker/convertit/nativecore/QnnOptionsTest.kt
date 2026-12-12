package com.nasahacker.convertit.nativecore

import org.junit.Assert.assertEquals
import org.junit.Test

class QnnOptionsTest {
    @Test fun nativePolicyFlags() {
        val mixed = SpeechCore.QnnOptions()
        assertEquals(0,mixed.nativeFlags(SpeechCore.Acceleration.QNN_HTP))
        val strict = SpeechCore.QnnOptions(SpeechCore.QnnStrategy.STRICT,SpeechCore.HtpPrecision.FP16)
        assertEquals(3,strict.nativeFlags(SpeechCore.Acceleration.QNN_HTP))
        assertEquals(1,strict.nativeFlags(SpeechCore.Acceleration.QNN_GPU))
        assertEquals(0,strict.nativeFlags(SpeechCore.Acceleration.CPU))
        assertEquals(0,strict.nativeFlags(SpeechCore.Acceleration.VULKAN))
        assertEquals(4,SpeechCore.QnnOptions(precision = SpeechCore.HtpPrecision.QUANTIZED).nativeFlags(SpeechCore.Acceleration.QNN_HTP))
    }
}
