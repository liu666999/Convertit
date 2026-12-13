package com.nasahacker.convertit.nativecore

import org.junit.Assert.*
import org.junit.Test

class VulkanCompatibilityTest {
    @Test fun onlySm8850GetsConservativeDefaults() {
        assertTrue(VulkanCompatibility.settings("SM8650","qcom").isEmpty())
        assertTrue(VulkanCompatibility.settings("","unknown").isEmpty())
        val settings = VulkanCompatibility.settings("sm8850","qcom")
        assertEquals("1",settings["GGML_VK_DISABLE_COOPMAT"])
        assertEquals("268435456",settings["GGML_VK_SUBALLOCATION_BLOCK_SIZE"])
        assertFalse(settings.containsKey("GGML_VK_DISABLE_F16"))
        assertTrue(VulkanCompatibility.settings("SM8850","qcom",VulkanProfile.STANDARD).isEmpty())
        assertEquals(settings,VulkanCompatibility.settings("SM8650","qcom",VulkanProfile.COMPATIBLE))
        val fp32 = VulkanCompatibility.settings("SM8850","qcom",VulkanProfile.FP32_DIAGNOSTIC)
        assertEquals(settings + ("GGML_VK_DISABLE_F16" to "1"),fp32)
    }
}
