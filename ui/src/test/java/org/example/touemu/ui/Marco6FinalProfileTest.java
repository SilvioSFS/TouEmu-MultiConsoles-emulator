package org.example.touemu.ui;

import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.GpuRendererConfig;
import org.example.touemu.core.HardwareProfile;
import org.example.touemu.core.NativeVulkan;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated verification for Marco 6 (Perfil automático i3 + RX 580, perfis genéricos, perfis
 * leves no Android e base nativa Vulkan 1.1+ via JNI touemu_vk).
 */
class Marco6FinalProfileTest {

    @Test
    void i3PlusRx580ProfileSelectsOptimalPerConsoleTuning() {
        HardwareProfile.Spec spec = HardwareProfile.classifyWithGpu(
                4, 15.6, false, "AMD Radeon RX 580 2048SP (radeonsi, polaris10)");
        assertEquals(HardwareProfile.ProfilePreset.I3_RX580_DISCRETE_GPU, spec.preset());
        assertEquals(2, spec.recommended3dScale());
        assertTrue(spec.recommendedDualCoreGpu());
        assertEquals(1, spec.recommendedBackgroundWorkers());

        HardwareProfile.ConsoleTuning n64 = spec.tuningFor(ConsoleType.N64);
        assertEquals(2, n64.internalScale());
        assertTrue(n64.textureFiltering());
        assertFalse(n64.antiAliasing());
        assertTrue(n64.dualCoreGpu());
        assertEquals(1, n64.backgroundWorkers());
        assertEquals(128, n64.jitClassCap());

        HardwareProfile.ConsoleTuning gc = spec.tuningFor(ConsoleType.GAMECUBE);
        assertEquals(2, gc.internalScale());
        assertFalse(gc.antiAliasing());
        assertEquals(128, gc.jitClassCap());

        HardwareProfile.ConsoleTuning n3ds = spec.tuningFor(ConsoleType.N3DS);
        assertEquals(2, n3ds.internalScale());
        assertEquals(512, n3ds.jitClassCap(), "3DS ARM11 benefits from 512 compiled block cap");

        HardwareProfile.ConsoleTuning ds = spec.tuningFor(ConsoleType.NDS);
        assertEquals(2, ds.internalScale());
        assertFalse(ds.textureFiltering(), "DS 2x keeps crisp nearest filtering by default");
        assertEquals(128, ds.jitClassCap());
    }

    @Test
    void genericDesktopAndLightweightAndroidProfilesAreWellCalibrated() {
        HardwareProfile.Spec androidLite = HardwareProfile.classifyWithGpu(4, 3.5, true, "Adreno 610");
        assertEquals(HardwareProfile.ProfilePreset.ANDROID_LITE, androidLite.preset());
        assertEquals(1, androidLite.recommended3dScale());
        assertFalse(androidLite.recommendedDualCoreGpu());
        assertEquals(1, androidLite.recommendedBackgroundWorkers());
        assertTrue(androidLite.defaultAdaptiveFrameSkip());
        assertFalse(androidLite.defaultN64DoubleResolution());
        assertEquals(0, androidLite.tuningFor(ConsoleType.N64).jitClassCap());

        HardwareProfile.Spec androidMid = HardwareProfile.classifyWithGpu(8, 8.0, true, "Adreno 730");
        assertEquals(HardwareProfile.ProfilePreset.ANDROID_BALANCED, androidMid.preset());
        assertEquals(1, androidMid.recommended3dScale());
        assertFalse(androidMid.recommendedDualCoreGpu());
        assertTrue(androidMid.defaultAdaptiveFrameSkip());

        HardwareProfile.Spec desktopLow = HardwareProfile.classifyWithGpu(2, 4.0, false, "Intel HD 4000");
        assertEquals(HardwareProfile.ProfilePreset.DESKTOP_LOW, desktopLow.preset());
        assertEquals(1, desktopLow.recommended3dScale());
        assertFalse(desktopLow.recommendedDualCoreGpu());

        HardwareProfile.Spec desktopHigh = HardwareProfile.classifyWithGpu(16, 32.0, false, "NVIDIA GeForce RTX 4070");
        assertEquals(HardwareProfile.ProfilePreset.DESKTOP_HIGH, desktopHigh.preset());
        assertEquals(2, desktopHigh.recommended3dScale());
        assertTrue(desktopHigh.recommendedDualCoreGpu());
        assertEquals(2, desktopHigh.recommendedBackgroundWorkers());
    }

    @Test
    void nativeVulkanBridgeProbesRealHardwareGracefully() {
        NativeVulkan.Info info = NativeVulkan.probe();
        assertNotNull(info);
        assertNotNull(info.summary());
        assertTrue(GpuRendererConfig.isVulkanProbed(), "NativeVulkan.probe() must report metadata to GpuRendererConfig");
        if (info.available()) {
            assertFalse(info.deviceName().isBlank(), "Detected Vulkan GPU must have a non-blank name");
            assertFalse(info.apiVersion().isBlank(), "Detected Vulkan GPU must report API version");
            assertTrue(info.graphicsQueueFamily() >= 0, "Detected Vulkan GPU must expose a graphics queue family");
            assertTrue(info.vramMiB() > 0, "Detected Vulkan GPU must report positive VRAM");
        }
        assertEquals(GpuRendererConfig.Backend.VULKAN, GpuRendererConfig.Backend.parse("vulkan"));
    }
}
