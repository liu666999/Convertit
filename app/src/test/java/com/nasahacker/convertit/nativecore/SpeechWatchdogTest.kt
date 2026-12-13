package com.nasahacker.convertit.nativecore

import org.junit.Assert.*
import org.junit.Test

class SpeechWatchdogTest {
    @Test fun onlyNewProgressResetsTimer() {
        val timer = SpeechWatchdog(1000,2000)
        timer.progress(100,2000)
        timer.progress(100,3000)
        assertFalse(timer.expired(3999))
        assertTrue(timer.expired(4000))
        timer.stage(4100)
        assertFalse(timer.expired(4100))
    }
    @Test fun disabledDoesNotExpire() {
        assertFalse(SpeechWatchdog(0,0).expired(Long.MAX_VALUE))
    }
}
