// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.ConsoleClock;
import org.emu.core.ConsoleType;
import org.emu.core.DeveloperDiagnostics;
import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.gamecube.GameCubeConsole;
import org.emu.n3ds.N3dsConsole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for MARCO A6 ("Modo desempenho opcional — Relógio da CPU emulada 25%..100%"):
 * verifies default 100% OFF behavior, per-console/per-game settings &amp; status bar indicator,
 * hardware-coherent cycle scaling for GameCube and 3DS, sustained &lt; 50% suggestion advisor
 * (never auto-activating), Report v2 clock + CPI registration, and slow-speed audio policy.
 */
class MarcoA6OptionalClockModeTest {
    @TempDir Path temp;

    private RomImage buildLoopDol(String name) throws Exception {
        byte[] dol = new byte[0x200];
        ByteBuffer bb = ByteBuffer.wrap(dol).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(0x00, 0x100);
        bb.putInt(0x48, 0x8000_3100);
        bb.putInt(0x90, 0x100);
        bb.putInt(0xE0, 0x8000_3100);
        // addi r3, r3, 1; b -4 (active loop, not idle-skipped)
        bb.putInt(0x100, (14 << 26) | (3 << 21) | (3 << 16) | 1);
        bb.putInt(0x104, (18 << 26) | ((-4) & 0x03FF_FFFC));
        Path p = temp.resolve(name);
        Files.write(p, dol);
        return RomLoader.load(p);
    }

    private RomImage buildLoop3dsx(String name) throws Exception {
        int codeOff = 0x40;
        byte[] data = new byte[0x100];
        ByteBuffer le = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        System.arraycopy("3DSX".getBytes(StandardCharsets.US_ASCII), 0, data, 0, 4);
        le.putShort(4, (short) 32);
        le.putShort(6, (short) 12);
        le.putInt(12, 0x40); // codeSize
        le.putInt(16, 0);
        le.putInt(20, 0);
        // ARM11: add r0, r0, #1; b -4 (active loop)
        le.putInt(codeOff, 0xE280_0001);
        le.putInt(codeOff + 4, 0xEAFF_FFFD);
        Path p = temp.resolve(name);
        Files.write(p, data);
        return RomLoader.load(p);
    }

    @Test
    void defaultClockIs100PercentOffAndCpiIsOne() throws Exception {
        ConsoleClock.resetDefaults();
        ConsoleClock.Spec gc = ConsoleClock.gameCube(false);
        ConsoleClock.Spec n3ds = ConsoleClock.n3ds();

        assertEquals(100, gc.clockPercent());
        assertFalse(gc.isClockOverridden());
        assertEquals(ConsoleClock.GAMECUBE_CPU_HZ, gc.effectiveCpuHz());
        assertEquals(1.0, gc.cpi(), 1e-9);
        assertEquals(8_108_100L, gc.cyclesPerFrame());

        assertEquals(100, n3ds.clockPercent());
        assertFalse(n3ds.isClockOverridden());
        assertEquals(ConsoleClock.N3DS_CPU_HZ, n3ds.effectiveCpuHz());
        assertEquals(1.0, n3ds.cpi(), 1e-9);

        assertTrue(ConsoleClock.supportsClockOverride(ConsoleType.GAMECUBE));
        assertTrue(ConsoleClock.supportsClockOverride(ConsoleType.N3DS));
        assertFalse(ConsoleClock.supportsClockOverride(ConsoleType.NES));
        assertFalse(ConsoleClock.supportsClockOverride(ConsoleType.GBC));
        assertFalse(ConsoleClock.supportsClockOverride(ConsoleType.GBA));
        assertFalse(ConsoleClock.supportsClockOverride(ConsoleType.NDS));
        assertFalse(ConsoleClock.supportsClockOverride(ConsoleType.N64));

        assertFalse(ConsoleClock.CLOCK_OVERRIDE_WARNING.isBlank());
        assertTrue(ConsoleClock.CLOCK_OVERRIDE_WARNING.toLowerCase().contains("tempo"));
    }

    @Test
    void emulatedClockScalingPreservesInternalHardwareRatiosForGameCubeAnd3ds() throws Exception {
        // GameCube: 100% -> 50% -> 25% + clamping (10% -> 25%, 150% -> 100%)
        try (GameCubeConsole gc = new GameCubeConsole(buildLoopDol("a6_clock_gc.dol"), temp)) {
            assertTrue(gc.supportsEmulatedCpuClockOverride());
            assertEquals(100, gc.emulatedCpuClockPercent(), "Must default to 100% (OFF)");
            assertEquals(1.0, gc.configuredCpi(), 1e-9);

            gc.runFrame();
            long c100 = gc.effectiveCycleCount();
            long tb100 = gc.cpu().timeBase();
            assertEquals(8_108_100L, c100, 100L, "100% frame must execute ~8.108M cycles");
            assertEquals(c100 / 12L, tb100, 1L, "TB must stay locked at cycles/12");

            gc.setEmulatedCpuClockPercent(50);
            assertEquals(50, gc.emulatedCpuClockPercent());
            gc.runFrame();
            long delta50 = gc.effectiveCycleCount() - c100;
            long tbDelta50 = gc.cpu().timeBase() - tb100;
            assertEquals(4_054_050L, delta50, 100L, "50% frame must execute ~4.054M cycles");
            assertEquals(delta50 / 12L, tbDelta50, 2L, "TB ratio must remain exact 12:1 at 50%");

            gc.setEmulatedCpuClockPercent(10); // below 25% -> clamped to 25%
            assertEquals(25, gc.emulatedCpuClockPercent());
            long prevCycles = gc.effectiveCycleCount();
            gc.runFrame();
            long delta25 = gc.effectiveCycleCount() - prevCycles;
            assertEquals(2_027_025L, delta25, 100L, "25% frame must execute ~2.027M cycles");

            gc.setEmulatedCpuClockPercent(150); // above 100% -> clamped to 100%
            assertEquals(100, gc.emulatedCpuClockPercent());
        }

        // 3DS: 100% -> 50% -> 25% + clamping
        try (N3dsConsole n3ds = new N3dsConsole(buildLoop3dsx("a6_clock_3ds.3dsx"), temp)) {
            assertTrue(n3ds.supportsEmulatedCpuClockOverride());
            assertEquals(100, n3ds.emulatedCpuClockPercent(), "Must default to 100% (OFF)");
            assertEquals(1.0, n3ds.configuredCpi(), 1e-9);

            n3ds.runFrame();
            long t100 = n3ds.effectiveCycleCount();
            assertEquals(4_468_724L, t100, 10L, "100% 3DS frame must advance ~4.468M SystemTicks");

            n3ds.setEmulatedCpuClockPercent(50);
            assertEquals(50, n3ds.emulatedCpuClockPercent());
            n3ds.runFrame();
            long delta50 = n3ds.effectiveCycleCount() - t100;
            assertEquals(2_234_362L, delta50, 10L, "50% 3DS frame must advance ~2.234M SystemTicks");

            n3ds.setEmulatedCpuClockPercent(5); // clamped to 25%
            assertEquals(25, n3ds.emulatedCpuClockPercent());
            long prevTick = n3ds.effectiveCycleCount();
            n3ds.runFrame();
            long delta25 = n3ds.effectiveCycleCount() - prevTick;
            assertEquals(1_117_181L, delta25, 10L, "25% 3DS frame must advance ~1.117M SystemTicks");
        }
    }

    @Test
    void perConsoleAndPerGamePersistenceAndStatusSuffix() throws Exception {
        DesktopSettings settings = new DesktopSettings(null, msg -> fail("Unexpected warning: " + msg));

        // Defaults: OFF (100%) for everything
        assertEquals(100, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.GAMECUBE, "gameA"));
        assertEquals(100, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.N3DS, "gameX"));
        assertEquals(100, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.NES, "nes1"));
        assertFalse(EmulatedCpuClockConfig.isConsoleOverrideEnabled(settings, ConsoleType.GAMECUBE));

        // Enable 50% for GameCube console -> GC inherits 50%, 3DS remains 100%, NES unaffected
        EmulatedCpuClockConfig.saveConsoleSetting(settings, ConsoleType.GAMECUBE, true, 50);
        assertEquals(50, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.GAMECUBE, "gameA"));
        assertEquals(100, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.N3DS, "gameX"));
        assertEquals(100, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.NES, "nes1"));

        // Per-game OFF overrides console 50% back to 100%
        EmulatedCpuClockConfig.saveGameSetting(settings, "gameA",
                EmulatedCpuClockConfig.GameOverrideMode.OFF, 100);
        assertEquals(100, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.GAMECUBE, "gameA"));

        // Per-game ON (35%) overrides console 50% specifically for gameB
        EmulatedCpuClockConfig.saveGameSetting(settings, "gameB",
                EmulatedCpuClockConfig.GameOverrideMode.ON, 35);
        assertEquals(35, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.GAMECUBE, "gameB"));
        assertEquals(50, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.GAMECUBE, "gameC"));

        // Reset gameB to INHERIT -> follows console 50% again
        EmulatedCpuClockConfig.saveGameSetting(settings, "gameB",
                EmulatedCpuClockConfig.GameOverrideMode.INHERIT, 100);
        assertEquals(50, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.GAMECUBE, "gameB"));

        // Disable console override -> back to 100%
        EmulatedCpuClockConfig.saveConsoleSetting(settings, ConsoleType.GAMECUBE, false, 50);
        assertEquals(100, EmulatedCpuClockConfig.resolveEffectivePercent(settings, ConsoleType.GAMECUBE, "gameB"));

        // Status bar suffix: empty at 100%, " · relógio emulado: N%" when < 100%
        try (GameCubeConsole gc = new GameCubeConsole(buildLoopDol("a6_status_gc.dol"), temp)) {
            assertEquals("", EmulatedCpuClockConfig.formatStatusSuffix(gc));
            gc.setEmulatedCpuClockPercent(50);
            assertEquals(" · relógio emulado: 50%", EmulatedCpuClockConfig.formatStatusSuffix(gc));
            gc.setEmulatedCpuClockPercent(100);
            assertEquals("", EmulatedCpuClockConfig.formatStatusSuffix(gc));
        }
    }

    @Test
    void slowSpeedAdvisorSuggestsOnlyAfterSustainedBelow50AndNeverAutoActivates() {
        ConsoleClock.SlowSpeedAdvisor advisor = new ConsoleClock.SlowSpeedAdvisor(8.0, 50, 55);
        long t0 = 1_000_000_000L;

        // Momentary dip (3 s) then recovery to 60% -> MUST NOT suggest
        assertFalse(advisor.observe(35, t0, true));
        assertFalse(advisor.observe(38, t0 + TimeUnit.SECONDS.toNanos(3), true));
        assertFalse(advisor.observe(60, t0 + TimeUnit.SECONDS.toNanos(4), true));
        assertFalse(advisor.isSuggested());

        // Sustained < 50% for 8+ s -> triggers ONCE
        long t1 = t0 + TimeUnit.SECONDS.toNanos(10);
        assertFalse(advisor.observe(32, t1, true));
        assertFalse(advisor.observe(41, t1 + TimeUnit.SECONDS.toNanos(5), true));
        assertTrue(advisor.observe(39, t1 + TimeUnit.SECONDS.toNanos(8), true),
                "Sustained speed < 50% for >= 8s must trigger suggestion");
        assertTrue(advisor.isSuggested());
        // Does NOT re-trigger repeatedly
        assertFalse(advisor.observe(30, t1 + TimeUnit.SECONDS.toNanos(12), true));

        // Dismissed -> never triggers again until reset()
        advisor.dismiss();
        assertTrue(advisor.isDismissed());
        assertFalse(advisor.observe(20, t1 + TimeUnit.SECONDS.toNanos(30), true));

        // Reset + ineligible (already overridden or paused) -> never triggers
        advisor.reset();
        assertFalse(advisor.observe(25, t1 + TimeUnit.SECONDS.toNanos(40), false));
        assertFalse(advisor.observe(25, t1 + TimeUnit.SECONDS.toNanos(60), false));
        assertFalse(advisor.isSuggested());
    }

    @Test
    void diagnosticReportV2RecordsEmulatedClockAndCpiAndSlowAudioDefaultMute() throws Exception {
        try (GameCubeConsole gc = new GameCubeConsole(buildLoopDol("a6_rep_gc.dol"), temp)) {
            gc.runFrame();
            String report100 = DeveloperDiagnostics.formatCopyableReport(
                    gc.diagnosticReportSnapshot(), "test.dol", "Software", "CPU", "Software",
                    DeveloperDiagnostics.HostInputTrace.NONE, null, gc.diagnosticV2Extras());
            assertTrue(report100.contains("Relógio da CPU emulada: 100% (fiel ao hardware — padrão/desligado) | CPI: 1.00"),
                    "Default 100% report must explicitly record 100% and CPI 1.00");

            gc.setEmulatedCpuClockPercent(50);
            gc.runFrame();
            String report50 = DeveloperDiagnostics.formatCopyableReport(
                    gc.diagnosticReportSnapshot(), "test.dol", "Software", "CPU", "Software",
                    DeveloperDiagnostics.HostInputTrace.NONE, null, gc.diagnosticV2Extras());
            assertTrue(report50.contains("Relógio da CPU emulada: 50% (MODO DESEMPENHO OPCIONAL"),
                    "Overridden clock report must explicitly flag optional performance mode");
            assertTrue(report50.contains("RelógioCPU=50%"),
                    "Boot summary must include RelógioCPU=50% when overridden");
        }

        try (N3dsConsole n3ds = new N3dsConsole(buildLoop3dsx("a6_rep_3ds.3dsx"), temp)) {
            n3ds.setEmulatedCpuClockPercent(35);
            n3ds.runFrame();
            String report35 = DeveloperDiagnostics.formatCopyableReport(
                    n3ds.diagnosticReportSnapshot(), "test.3dsx", "Software", "CPU", "Software",
                    DeveloperDiagnostics.HostInputTrace.NONE, null, n3ds.diagnosticV2Extras());
            assertTrue(report35.contains("Relógio da CPU emulada: 35% (MODO DESEMPENHO OPCIONAL"));
            assertTrue(report35.contains("CPI: 1.00"));
            assertTrue(report35.contains("RelógioCPU=35%"));
        }

        // Verify slow-speed audio policy defaults to MUTE_BELOW_90 and supports SLOW_DOWN & KEEP_AS_IS
        AudioOutput audioOut = new AudioOutput(err -> {});
        try (EmulationLoop loop = new EmulationLoop(audioOut, snap -> {}, err -> {})) {
            assertEquals(SlowSpeedAudioPolicy.MUTE_BELOW_90, loop.slowAudioPolicy());
            loop.setSlowAudioPolicy(SlowSpeedAudioPolicy.SLOW_DOWN);
            assertEquals(SlowSpeedAudioPolicy.SLOW_DOWN, loop.slowAudioPolicy());
            loop.setSlowAudioPolicy(SlowSpeedAudioPolicy.KEEP_AS_IS);
            assertEquals(SlowSpeedAudioPolicy.KEEP_AS_IS, loop.slowAudioPolicy());
        } finally {
            audioOut.close();
        }
    }
}
