package com.nasahacker.convertit.nativecore

import org.junit.Assert.*
import org.junit.Test

class SpeechBenchmarkTest {
    @Test fun aggregatesRepeatedMeasurements() {
        val result = BenchmarkStats.of(listOf(100L,200L,300L))!!
        assertEquals(3,result.count)
        assertEquals(200.0,result.meanMs,0.001)
        assertEquals(200.0,result.medianMs,0.001)
        assertEquals(100L,result.minMs)
        assertEquals(300L,result.maxMs)
        assertEquals(kotlin.math.sqrt(20000.0/3),result.stddevMs,0.001)
        assertNull(BenchmarkStats.of(emptyList()))
    }
    @Test fun rotatesBackendOrder() {
        val a = SpeechCore.Acceleration.CPU
        val b = SpeechCore.Acceleration.VULKAN
        assertEquals(listOf(a,b,b,a,a,b),SpeechBenchmark.order(listOf(a,b),3))
    }
    @Test fun comparesOnlySameEngineBackends() {
        assertFalse(SpeechCore.Acceleration.QNN_HTP in SpeechBenchmark.supported(SpeechCore.Engine.WHISPER))
        assertFalse(SpeechCore.Acceleration.VULKAN in SpeechBenchmark.supported(SpeechCore.Engine.WHISPER_ONNX))
    }
}
