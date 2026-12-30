// SPDX-License-Identifier: MIT
package org.emu.core;

/**
 * Hardware-faithful clock and cycle-budget model per console (pure Java 17, Android-safe).
 *
 * <p>Design rule: by default ({@code clockPercent = 100}, override OFF), CPU cycles per frame are
 * 100% faithful to real silicon ({@code 486 MHz} on GameCube, {@code 268.123480 MHz} on 3DS) with
 * {@code CPI = 1.0}. Marco A6 adds an explicit, user-opt-in emulated CPU clock override
 * ({@code 25%..100%}, OFF and {@code 100%} by default, configurable per console and per game for
 * GameCube and 3DS) with clear warnings that altering the emulated clock changes in-game timing.
 */
public final class ConsoleClock {
    // Nintendo GameCube (IBM PowerPC 750CXe "Gekko" + Flipper, per public YAGCD specs)
    public static final long GAMECUBE_CPU_HZ = 486_000_000L;       // 486 MHz exact (3x bus clock)
    public static final long GAMECUBE_BUS_HZ = 162_000_000L;       // 162 MHz exact
    public static final int GAMECUBE_TIMEBASE_DIVISOR = 12;        // TB/DEC = Bus/4 = CPU/12 = 40.5 MHz
    public static final double GAMECUBE_NTSC_FPS = 60_000.0 / 1001.0; // 59.94005994... Hz
    public static final double GAMECUBE_PAL_FPS = 50.0;

    // Nintendo 3DS (ARM11 MPCore O3DS clock, per public 3dbrew specs)
    public static final long N3DS_CPU_HZ = 268_123_480L;           // 268.123480 MHz (exact ARM11 & SystemTick clock)
    public static final int N3DS_SYSTICK_DIVISOR = 1;              // SystemTick ticks at 1:1 with ARM11 cycles
    public static final double N3DS_FPS = 60.0;

    public static final double DEFAULT_CPI = 1.0;
    public static final double MIN_CPI = 0.5;
    public static final double MAX_CPI = 8.0;

    // Optional performance mode: Emulated CPU Clock override (Marco A6 — OFF / 100% by default)
    public static final int DEFAULT_CLOCK_PERCENT = 100;
    public static final int MIN_CLOCK_PERCENT = 25;
    public static final int MAX_CLOCK_PERCENT = 100;
    public static final int[] CLOCK_PERCENT_PRESETS = { 100, 75, 50, 35, 25 };
    public static final int SLOW_SPEED_SUGGEST_PERCENT = 50;
    public static final int SLOW_SPEED_RECOVER_PERCENT = 55;
    public static final double SLOW_SPEED_SUGGEST_SECONDS = 8.0;
    public static final String CLOCK_OVERRIDE_WARNING =
            "Atenção: reduzir o relógio da CPU emulada altera o tempo interno do jogo "
                    + "(física, cutscenes, temporizadores e áudio) e pode causar defeitos ou travamentos. "
                    + "O padrão é 100% (desligado, fiel ao console real).";

    private static volatile double gameCubeCpi = readCpiProperty("touemu.cpi.gc", DEFAULT_CPI);
    private static volatile double n3dsCpi = readCpiProperty("touemu.cpi.3ds", DEFAULT_CPI);

    public record Spec(
            ConsoleType console,
            long cpuHz,
            double targetFps,
            int tickDivisor,
            double cpi,
            int clockPercent
    ) {
        public Spec(ConsoleType console, long cpuHz, double targetFps, int tickDivisor, double cpi) {
            this(console, cpuHz, targetFps, tickDivisor, cpi, DEFAULT_CLOCK_PERCENT);
        }

        public Spec {
            clockPercent = clampClockPercent(clockPercent);
        }

        /** True only when the user explicitly opted into reducing the emulated CPU clock below 100%. */
        public boolean isClockOverridden() {
            return clockPercent < DEFAULT_CLOCK_PERCENT;
        }

        /** Effective CPU clock in Hz (exact silicon Hz when clockPercent == 100). */
        public long effectiveCpuHz() {
            if (clockPercent >= DEFAULT_CLOCK_PERCENT) {
                return cpuHz;
            }
            return Math.max(1L, Math.round(cpuHz * (clockPercent / 100.0)));
        }

        /** Emulated CPU cycles per video frame (exact real hardware when clockPercent == 100). */
        public long cyclesPerFrame() {
            return Math.round(effectiveCpuHz() / targetFps);
        }

        /** Emulated CPU cycles per video frame as double (for fractional accumulation). */
        public double exactCyclesPerFrame() {
            return effectiveCpuHz() / targetFps;
        }

        /** Target hardware tick frequency (40.5 MHz Timebase on GC; 268.123480 MHz SystemTick on 3DS at 100%). */
        public long tickHz() {
            return effectiveCpuHz() / Math.max(1, tickDivisor);
        }

        /** Instructions executed per frame at the configured CPI and emulated clock percentage. */
        public int instructionsPerFrame() {
            return (int) Math.max(1L, Math.round(exactCyclesPerFrame() / cpi));
        }

        /** Effective MIPS required to sustain 100% frame rate at this CPI and emulated clock percentage. */
        public double targetMipsFor100Percent() {
            return (effectiveCpuHz() / cpi) / 1_000_000.0;
        }

        /** Converts measured effective host MIPS into percentage of target speed. */
        public double speedPercentFromMips(double effectiveMips) {
            double target = targetMipsFor100Percent();
            return target > 0.0 ? (effectiveMips / target) * 100.0 : 0.0;
        }
    }

    /**
     * Non-intrusive slow-speed suggestion tracker (Marco A6): monitors sustained emulation speed
     * below {@code 50%} for several seconds and signals when to suggest — NEVER auto-activate —
     * the optional Emulated CPU Clock mode.
     */
    public static final class SlowSpeedAdvisor {
        private final double thresholdSeconds;
        private final int thresholdPercent;
        private final int recoverPercent;
        private long slowSinceNanos;
        private boolean suggested;
        private boolean dismissed;

        public SlowSpeedAdvisor() {
            this(SLOW_SPEED_SUGGEST_SECONDS, SLOW_SPEED_SUGGEST_PERCENT, SLOW_SPEED_RECOVER_PERCENT);
        }

        public SlowSpeedAdvisor(double thresholdSeconds, int thresholdPercent, int recoverPercent) {
            this.thresholdSeconds = Math.max(0.1, thresholdSeconds);
            this.thresholdPercent = Math.max(1, Math.min(99, thresholdPercent));
            this.recoverPercent = Math.max(this.thresholdPercent, Math.min(100, recoverPercent));
        }

        public void reset() {
            slowSinceNanos = 0L;
            suggested = false;
            dismissed = false;
        }

        public void dismiss() {
            dismissed = true;
            suggested = false;
        }

        public boolean isDismissed() { return dismissed; }
        public boolean isSuggested() { return suggested; }

        /**
         * Feeds a live speed sample and returns {@code true} ONLY on the edge where the suggestion
         * should be shown to the user (never auto-activates any setting).
         */
        public boolean observe(int speedPercent, long nowNanos, boolean eligible) {
            if (!eligible || dismissed || suggested) {
                if (!eligible) slowSinceNanos = 0L;
                return false;
            }
            if (speedPercent > 0 && speedPercent < thresholdPercent) {
                if (slowSinceNanos == 0L) {
                    slowSinceNanos = nowNanos;
                } else {
                    double elapsedSec = (nowNanos - slowSinceNanos) / 1_000_000_000.0;
                    if (elapsedSec >= thresholdSeconds) {
                        suggested = true;
                        return true;
                    }
                }
            } else if (speedPercent >= recoverPercent) {
                slowSinceNanos = 0L;
            }
            return false;
        }
    }

    public static Spec gameCube(boolean pal) {
        return gameCube(pal, DEFAULT_CLOCK_PERCENT);
    }

    public static Spec gameCube(boolean pal, int clockPercent) {
        return new Spec(
                ConsoleType.GAMECUBE,
                GAMECUBE_CPU_HZ,
                pal ? GAMECUBE_PAL_FPS : GAMECUBE_NTSC_FPS,
                GAMECUBE_TIMEBASE_DIVISOR,
                gameCubeCpi,
                clockPercent);
    }

    public static Spec n3ds() {
        return n3ds(DEFAULT_CLOCK_PERCENT);
    }

    public static Spec n3ds(int clockPercent) {
        return new Spec(
                ConsoleType.N3DS,
                N3DS_CPU_HZ,
                N3DS_FPS,
                N3DS_SYSTICK_DIVISOR,
                n3dsCpi,
                clockPercent);
    }

    public static boolean supportsClockOverride(ConsoleType type) {
        return type == ConsoleType.GAMECUBE || type == ConsoleType.N3DS;
    }

    public static int clampClockPercent(int percent) {
        return Math.max(MIN_CLOCK_PERCENT, Math.min(MAX_CLOCK_PERCENT, percent));
    }

    public static int normalizeClockPercent(boolean overrideEnabled, int percent) {
        return overrideEnabled ? clampClockPercent(percent) : DEFAULT_CLOCK_PERCENT;
    }

    public static String consoleClockEnabledKey(ConsoleType type) {
        return "performance.cpuClock." + type.name() + ".enabled";
    }

    public static String consoleClockPercentKey(ConsoleType type) {
        return "performance.cpuClock." + type.name() + ".percent";
    }

    public static String gameClockOverrideKey(String gameId) {
        return "performance.cpuClock.game." + gameId + ".override";
    }

    public static String gameClockPercentKey(String gameId) {
        return "performance.cpuClock.game." + gameId + ".percent";
    }

    public static double gameCubeCpi() { return gameCubeCpi; }
    public static double n3dsCpi() { return n3dsCpi; }

    public static void setGameCubeCpi(double cpi) {
        gameCubeCpi = clampCpi(cpi);
    }

    public static void setN3dsCpi(double cpi) {
        n3dsCpi = clampCpi(cpi);
    }

    public static void resetDefaults() {
        gameCubeCpi = readCpiProperty("touemu.cpi.gc", DEFAULT_CPI);
        n3dsCpi = readCpiProperty("touemu.cpi.3ds", DEFAULT_CPI);
    }

    private static double clampCpi(double cpi) {
        if (Double.isNaN(cpi) || Double.isInfinite(cpi)) return DEFAULT_CPI;
        return Math.max(MIN_CPI, Math.min(MAX_CPI, cpi));
    }

    private static double readCpiProperty(String prop, double fallback) {
        String val = System.getProperty(prop);
        if (val == null || val.isBlank()) return fallback;
        try {
            return clampCpi(Double.parseDouble(val.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private ConsoleClock() {}
}
