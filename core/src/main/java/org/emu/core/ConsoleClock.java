package org.emu.core;

/**
 * Hardware-faithful clock and cycle-budget model per console (pure Java 17, Android-safe).
 *
 * <p>Design rule: never underclock or reduce CPU cycles per frame to chase wall-clock FPS.
 * The only configurable abstraction relative to real silicon is CPI (cycles per instruction,
 * defaulting to {@code 1.0}). When the host cannot sustain 100% real-time speed, internal
 * relationships between CPU cycles, Timebase/Decrementer/SystemTick, VI/VBlank, DSP, DVD,
 * and Audio remain 100% faithful to the console hardware, and the UI reports the real speed
 * percentage relative to the console.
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

    private static volatile double gameCubeCpi = readCpiProperty("touemu.cpi.gc", DEFAULT_CPI);
    private static volatile double n3dsCpi = readCpiProperty("touemu.cpi.3ds", DEFAULT_CPI);

    public record Spec(
            ConsoleType console,
            long cpuHz,
            double targetFps,
            int tickDivisor,
            double cpi
    ) {
        /** Exact real-hardware CPU cycles per video frame (rounded to nearest integer cycle). */
        public long cyclesPerFrame() {
            return Math.round(cpuHz / targetFps);
        }

        /** Exact real-hardware CPU cycles per video frame as double (for fractional accumulation). */
        public double exactCyclesPerFrame() {
            return cpuHz / targetFps;
        }

        /** Target hardware tick frequency (40.5 MHz Timebase on GC; 268.123480 MHz SystemTick on 3DS). */
        public long tickHz() {
            return cpuHz / Math.max(1, tickDivisor);
        }

        /** Instructions executed per frame at the configured CPI (never underclocked). */
        public int instructionsPerFrame() {
            return (int) Math.max(1L, Math.round(exactCyclesPerFrame() / cpi));
        }

        /** Hardware-equivalent MIPS required to achieve 100% real-time speed at this CPI. */
        public double targetMipsFor100Percent() {
            return (cpuHz / cpi) / 1_000_000.0;
        }

        /** Converts measured effective host MIPS into percentage of real console speed. */
        public double speedPercentFromMips(double effectiveMips) {
            double target = targetMipsFor100Percent();
            return target > 0.0 ? (effectiveMips / target) * 100.0 : 0.0;
        }
    }

    public static Spec gameCube(boolean pal) {
        return new Spec(
                ConsoleType.GAMECUBE,
                GAMECUBE_CPU_HZ,
                pal ? GAMECUBE_PAL_FPS : GAMECUBE_NTSC_FPS,
                GAMECUBE_TIMEBASE_DIVISOR,
                gameCubeCpi);
    }

    public static Spec n3ds() {
        return new Spec(
                ConsoleType.N3DS,
                N3DS_CPU_HZ,
                N3DS_FPS,
                N3DS_SYSTICK_DIVISOR,
                n3dsCpi);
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
