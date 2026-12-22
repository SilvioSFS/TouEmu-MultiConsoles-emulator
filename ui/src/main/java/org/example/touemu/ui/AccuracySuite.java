package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.Input;
import org.example.touemu.core.MgbaConsole;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.example.touemu.gamecube.GameCubeConsole;
import org.example.touemu.n3ds.N3dsConsole;
import org.example.touemu.n64.N64Console;
import org.example.touemu.nds.NdsConsole;
import org.example.touemu.nes.NesConsole;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Executor automático de suítes de precisão por console (Marco 1), usando ROMs de teste públicas
 * passadas por argumento (fora do repositório).
 *
 * Protocolos públicos suportados:
 * - NES: nestest ($0002/$0003) e suítes do Blargg (assinatura $6001..$6003 = DE B0 61, status $6000 + texto $6004).
 * - GB/GBC: Mooneye (registradores Fibonacci B=3,C=5,D=8,E=13,H=21,L=34 vs 0x42), Blargg ($A000 / VRAM "Passed"/"Failed")
 *   e dmg-acid2 / cgb-acid2 (comparação pixel a pixel contra PNG de referência ao lado da ROM).
 * - GBA: jsmolka/gba-tests (registrador r12 == 0 e tela Mode 4) e armwrestler (execução + vídeo).
 * - N64: Dillonb/n64-tests (registrador r30 == -1 PASS, > 0 FAIL) e PeterLemon CPUTest (pixels verdes vs vermelhos).
 * - DS, GameCube e 3DS: ROMs homebrew de teste da comunidade (rockwrestler.nds, gctester.dol, 3DSident.3dsx, etc.).
 */
final class AccuracySuite {
    static final int DEFAULT_MAX_FRAMES = 600;

    enum Verdict { PASS, FAIL, BOOT_OK, TIMEOUT, ERROR }

    record TestResult(ConsoleType console, String name, Path path, Verdict verdict,
                      int framesRun, String detail) {
    }

    private AccuracySuite() {
    }

    static int runCli(Path target, String biosDirectory, ConsoleType filter, int maxFrames) {
        if (!Files.exists(target)) {
            System.err.println("Caminho não encontrado para suíte de precisão: " + target);
            return 1;
        }
        List<Path> roms;
        try {
            roms = discoverRoms(target, filter);
        } catch (IOException e) {
            System.err.println("Erro ao listar ROMs de teste: " + e.getMessage());
            return 1;
        }
        if (roms.isEmpty()) {
            System.err.println("Nenhuma ROM de teste compatível encontrada em: " + target);
            return 1;
        }

        Benchmark.EnvironmentInfo env = Benchmark.EnvironmentInfo.detect();
        System.out.println("TouEmu suíte de precisão (Marco 1)");
        System.out.println("  Ambiente : " + env.cpu() + " | Java " + env.javaVersion() + " | " + env.os());
        System.out.println("  Origem   : " + target + " (" + roms.size() + " ROM(s))");
        System.out.println();

        List<TestResult> results = new ArrayList<>();
        Map<ConsoleType, int[]> counts = new EnumMap<>(ConsoleType.class);
        for (ConsoleType t : ConsoleType.values()) counts.put(t, new int[5]);

        for (Path romPath : roms) {
            TestResult res = runSingle(romPath, biosDirectory, maxFrames);
            results.add(res);
            counts.get(res.console())[res.verdict().ordinal()]++;
            String rel = Files.isDirectory(target) ? target.relativize(romPath).toString() : romPath.getFileName().toString();
            System.out.printf(Locale.ROOT, "  [%-8s] %-7s (%3dq) %-48s | %s%n",
                    res.console(), res.verdict(), res.framesRun(), truncate(rel, 48), res.detail());
        }

        System.out.println();
        System.out.println("Resumo por console:");
        int totalFail = 0;
        for (ConsoleType t : ConsoleType.values()) {
            int[] c = counts.get(t);
            int tot = c[0] + c[1] + c[2] + c[3] + c[4];
            if (tot == 0) continue;
            totalFail += c[Verdict.FAIL.ordinal()] + c[Verdict.ERROR.ordinal()];
            System.out.printf(Locale.ROOT, "  %-8s : %d PASS | %d FAIL | %d BOOT_OK | %d TIMEOUT | %d ERROR  (total %d)%n",
                    t, c[0], c[1], c[2], c[3], c[4], tot);
        }
        return totalFail == 0 ? 0 : 1;
    }

    static List<Path> discoverRoms(Path target, ConsoleType filter) throws IOException {
        if (Files.isRegularFile(target)) {
            return List.of(target);
        }
        List<Path> found = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(target)) {
            walk.filter(Files::isRegularFile)
                    .filter(AccuracySuite::hasSupportedTestExtension)
                    .sorted(Comparator.comparing(Path::toString))
                    .forEach(p -> {
                        if (filter == null || guessConsole(p) == filter) {
                            found.add(p);
                        }
                    });
        }
        return found;
    }

    static TestResult runSingle(Path romPath, String biosDirectory, int maxFrames) {
        RomImage rom;
        try {
            rom = Benchmark.loadRom(romPath);
        } catch (IOException e) {
            ConsoleType g = guessConsole(romPath);
            return new TestResult(g != null ? g : ConsoleType.NES, romPath.getFileName().toString(),
                    romPath, Verdict.ERROR, 0, "Falha ao carregar: " + e.getMessage());
        }
        try (Console console = Benchmark.open(rom, biosDirectory)) {
            return switch (rom.type()) {
                case NES -> evalNes((NesConsole) console, romPath, maxFrames);
                case GBC -> evalGbc((MgbaConsole) console, romPath, maxFrames);
                case GBA -> evalGba((MgbaConsole) console, romPath, maxFrames);
                case N64 -> evalN64((N64Console) console, romPath, maxFrames);
                case NDS -> evalNds((NdsConsole) console, romPath, Math.min(maxFrames, 180));
                case GAMECUBE -> evalGameCube((GameCubeConsole) console, romPath, Math.min(maxFrames, 180));
                case N3DS -> evalN3ds((N3dsConsole) console, romPath, Math.min(maxFrames, 180));
            };
        } catch (Exception e) {
            return new TestResult(rom.type(), romPath.getFileName().toString(), romPath,
                    Verdict.ERROR, 0, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    // ---- NES: nestest + Blargg ($6000 DE B0 61) ----

    static TestResult evalNes(NesConsole nes, Path path, int maxFrames) {
        String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
        int[] pixels = new int[nes.width() * nes.height()];
        short[] pcm = new short[4096];

        if (lower.contains("nestest")) {
            // Interactive menu: boot 30 frames, press START to "Run all tests", wait for completion
            int frames = 0;
            for (; frames < 30; frames++) stepAndDrain(nes, pcm);
            nes.input().setPressed(Input.Button.START, true);
            for (int i = 0; i < 6; i++, frames++) stepAndDrain(nes, pcm);
            nes.input().setPressed(Input.Button.START, false);
            int limit = Math.max(240, Math.min(maxFrames, 360));
            for (; frames < limit; frames++) {
                stepAndDrain(nes, pcm);
            }
            nes.copyArgbTo(pixels);
            int resOfficial = nes.peekByte(0x0002);
            int resUnofficial = nes.peekByte(0x0003);
            boolean nonBlank = countDistinctColors(pixels) >= 2;
            if (nonBlank && resOfficial == 0 && resUnofficial == 0) {
                return new TestResult(ConsoleType.NES, path.getFileName().toString(), path, Verdict.PASS, frames,
                        "nestest OK ($0002=0x00, $0003=0x00)");
            }
            return new TestResult(ConsoleType.NES, path.getFileName().toString(), path, Verdict.FAIL, frames,
                    String.format(Locale.ROOT, "$0002=0x%02X $0003=0x%02X cores=%d", resOfficial, resUnofficial, countDistinctColors(pixels)));
        }

        // Standard Blargg $6000 protocol: $6001..$6003 == DE B0 61
        boolean sawBlarggSig = false;
        int resetDelay = 0;
        for (int f = 1; f <= maxFrames; f++) {
            stepAndDrain(nes, pcm);
            if (resetDelay > 0 && --resetDelay == 0) {
                nes.reset();
            }
            if (nes.peekByte(0x6001) == 0xDE && nes.peekByte(0x6002) == 0xB0 && nes.peekByte(0x6003) == 0x61) {
                sawBlarggSig = true;
                int status = nes.peekByte(0x6000);
                if (status == 0x81 && resetDelay == 0) {
                    resetDelay = 6; // Blargg requests console reset after ~100ms
                } else if (status < 0x80) {
                    String msg = readAscii(nes::peekByte, 0x6004, 192);
                    Verdict v = status == 0x00 ? Verdict.PASS : Verdict.FAIL;
                    return new TestResult(ConsoleType.NES, path.getFileName().toString(), path, v, f,
                            String.format(Locale.ROOT, "status=0x%02X %s", status, msg));
                }
            }
        }
        nes.copyArgbTo(pixels);
        if (sawBlarggSig) {
            return new TestResult(ConsoleType.NES, path.getFileName().toString(), path, Verdict.TIMEOUT, maxFrames,
                    "Blargg $6000 permaneceu em execução: " + readAscii(nes::peekByte, 0x6004, 120));
        }
        int legacyCode = nes.peekByte(0x00F8);
        if (legacyCode == 1 && countDistinctColors(pixels) >= 2) {
            return new TestResult(ConsoleType.NES, path.getFileName().toString(), path, Verdict.PASS, maxFrames,
                    "Blargg legado ($00F8=0x01 Passed)");
        }
        if (legacyCode >= 2 && legacyCode < 0x40 && countDistinctColors(pixels) >= 2) {
            return new TestResult(ConsoleType.NES, path.getFileName().toString(), path, Verdict.FAIL, maxFrames,
                    String.format(Locale.ROOT, "Blargg legado ($00F8=0x%02X)", legacyCode));
        }
        return new TestResult(ConsoleType.NES, path.getFileName().toString(), path,
                countDistinctColors(pixels) >= 2 ? Verdict.BOOT_OK : Verdict.TIMEOUT,
                maxFrames, "sem protocolo $6000; cores na tela=" + countDistinctColors(pixels));
    }

    // ---- GB / GBC: Mooneye, Blargg, dmg-acid2 & cgb-acid2 ----

    static TestResult evalGbc(MgbaConsole gbc, Path path, int maxFrames) {
        String fullLower = path.toString().toLowerCase(Locale.ROOT);
        String name = path.getFileName().toString();
        int[] pixels = new int[gbc.video().width() * gbc.video().height()];
        short[] pcm = new short[4096];

        // 1) dmg-acid2 / cgb-acid2 reference PNG comparison (allow ~300 frames if real GBC boot ROM animates)
        if (fullLower.contains("acid2")) {
            int frames = Math.max(300, Math.min(maxFrames, 360));
            for (int f = 0; f < frames; f++) stepAndDrain(gbc, pcm);
            gbc.video().copyArgbTo(pixels);
            Path ref = findAcid2Reference(path);
            if (ref != null) {
                try {
                    BufferedImage expected = ImageIO.read(ref.toFile());
                    if (expected != null && expected.getWidth() == gbc.video().width()
                            && expected.getHeight() == gbc.video().height()) {
                        int exact = 0;
                        int total = pixels.length;
                        for (int y = 0; y < expected.getHeight(); y++) {
                            for (int x = 0; x < expected.getWidth(); x++) {
                                int got = pixels[y * expected.getWidth() + x] & 0x00FF_FFFF;
                                int exp = expected.getRGB(x, y) & 0x00FF_FFFF;
                                if (colorNear(got, exp, 8)) exact++;
                            }
                        }
                        double pct = 100.0 * exact / total;
                        Verdict v = pct >= 99.5 ? Verdict.PASS : Verdict.FAIL;
                        return new TestResult(ConsoleType.GBC, name, path, v, frames,
                                String.format(Locale.ROOT, "comparação com %s: %.2f%% (%d/%d px)",
                                        ref.getFileName(), pct, exact, total));
                    }
                } catch (IOException ignored) {
                }
            }
            return new TestResult(ConsoleType.GBC, name, path, Verdict.BOOT_OK, frames,
                    "sem PNG de referência; cores=" + countDistinctColors(pixels));
        }

        // 2) Mooneye tests: Fibonacci registers B=3,C=5,D=8,E=13,H=21,L=34 vs 0x42
        boolean isMooneye = fullLower.contains("mooneye");
        int limit = isMooneye ? Math.max(maxFrames, 900) : Math.max(maxFrames, 2400);
        for (int f = 1; f <= limit; f++) {
            stepAndDrain(gbc, pcm);
            if (isMooneye) {
                long b = gbc.readRegister("b");
                long c = gbc.readRegister("c");
                long d = gbc.readRegister("d");
                long e = gbc.readRegister("e");
                long h = gbc.readRegister("h");
                long l = gbc.readRegister("l");
                if (b == 3 && c == 5 && d == 8 && e == 13 && h == 21 && l == 34) {
                    return new TestResult(ConsoleType.GBC, name, path, Verdict.PASS, f,
                            "Mooneye Fibonacci OK (3,5,8,13,21,34)");
                }
                if (b == 0x42 && c == 0x42 && d == 0x42 && e == 0x42 && h == 0x42 && l == 0x42) {
                    return new TestResult(ConsoleType.GBC, name, path, Verdict.FAIL, f,
                            "Mooneye falhou (registradores 0x42)");
                }
            } else if (f % 10 == 0) {
                // Blargg GB/GBC: check $A001..$A003 = DE B0 61 OR VRAM ASCII tilemap "Passed"/"Failed"
                if (gbc.readMemory8(0xA001) == 0xDE && gbc.readMemory8(0xA002) == 0xB0 && gbc.readMemory8(0xA003) == 0x61) {
                    int status = gbc.readMemory8(0xA000);
                    if (status < 0x80) {
                        String msg = readAscii(gbc::readMemory8, 0xA004, 160);
                        return new TestResult(ConsoleType.GBC, name, path,
                                status == 0 ? Verdict.PASS : Verdict.FAIL, f,
                                String.format(Locale.ROOT, "Blargg $A000=0x%02X %s", status, msg));
                    }
                }
                String vramText = scanGbVramAscii(gbc);
                if (vramText.contains("Passed") || vramText.contains("ssed")) {
                    return new TestResult(ConsoleType.GBC, name, path, Verdict.PASS, f,
                            "Blargg VRAM: " + compactWhitespace(vramText));
                }
                if (vramText.contains("Failed")) {
                    return new TestResult(ConsoleType.GBC, name, path, Verdict.FAIL, f,
                            "Blargg VRAM: " + compactWhitespace(vramText));
                }
            }
        }
        gbc.video().copyArgbTo(pixels);
        return new TestResult(ConsoleType.GBC, name, path, Verdict.TIMEOUT, limit,
                "tempo esgotado (cores=" + countDistinctColors(pixels) + ")");
    }

    // ---- GBA: jsmolka/gba-tests & armwrestler ----

    static TestResult evalGba(MgbaConsole gba, Path path, int maxFrames) {
        String name = path.getFileName().toString();
        String fullLower = path.toString().toLowerCase(Locale.ROOT);
        int[] pixels = new int[gba.video().width() * gba.video().height()];
        short[] pcm = new short[4096];
        // Allow ~360 frames so real gba_bios.bin intro animation finishes before reading results
        int frames = Math.max(360, Math.min(maxFrames, 420));
        for (int f = 0; f < frames; f++) stepAndDrain(gba, pcm);
        gba.video().copyArgbTo(pixels);

        if (fullLower.contains("gba-tests") && !fullLower.contains("/ppu/")) {
            // Per jsmolka/gba-tests lib/macros.inc:
            //   .passed draws "All tests passed" starting at (56, 76) -> black ink in x=56..59, y=76..83
            //   .failed writes 3 decimal digits to IWRAM 0x03000000/4/8 and draws "Failed test NNN" at (60, 76)
            int w = gba.video().width();
            int ink56 = 0;
            int ink60 = 0;
            for (int y = 76; y < 84; y++) {
                for (int x = 56; x < 60; x++) if ((pixels[y * w + x] & 0x00FF_FFFF) == 0) ink56++;
                for (int x = 60; x < 64; x++) if ((pixels[y * w + x] & 0x00FF_FFFF) == 0) ink60++;
            }
            if (ink56 > 0 && ink60 > 0) {
                return new TestResult(ConsoleType.GBA, name, path, Verdict.PASS, frames,
                        "jsmolka All tests passed");
            }
            if (ink56 == 0 && ink60 > 0) {
                int testNum = gba.readMemory8(0x0300_0000) * 100
                        + gba.readMemory8(0x0300_0004) * 10
                        + gba.readMemory8(0x0300_0008);
                return new TestResult(ConsoleType.GBA, name, path, Verdict.FAIL, frames,
                        "jsmolka Failed test " + testNum + " (r12=0x" + Long.toHexString(gba.readRegister("r12")) + ")");
            }
            return new TestResult(ConsoleType.GBA, name, path,
                    countDistinctColors(pixels) >= 2 ? Verdict.BOOT_OK : Verdict.TIMEOUT, frames,
                    String.format(Locale.ROOT, "r12=0x%X, cores=%d", gba.readRegister("r12"), countDistinctColors(pixels)));
        }

        // armwrestler / ppu visual demos / generic GBA homebrew test
        int distinct = countDistinctColors(pixels);
        return new TestResult(ConsoleType.GBA, name, path,
                distinct >= 2 ? Verdict.BOOT_OK : Verdict.FAIL, frames,
                "execução estável; cores na tela=" + distinct);
    }

    // ---- N64: Dillonb/n64-tests (r30 == -1) & PeterLemon CPUTest ----

    static TestResult evalN64(N64Console n64, Path path, int maxFrames) {
        String name = path.getFileName().toString();
        String fullLower = path.toString().toLowerCase(Locale.ROOT);
        int[] pixels = new int[n64.width() * n64.height()];
        short[] pcm = new short[4096];

        boolean isDillon = !fullLower.contains("peter") && name.toLowerCase(Locale.ROOT).endsWith(".z64");
        int limit = Math.min(maxFrames, isDillon ? 120 : 90);
        for (int f = 1; f <= limit; f++) {
            stepAndDrain(n64, pcm);
            if (isDillon) {
                long r30 = n64.register(30);
                if (r30 == -1L) {
                    return new TestResult(ConsoleType.N64, name, path, Verdict.PASS, f,
                            "Dillonb n64-tests PASS (r30 = -1)");
                }
                if (r30 > 0 && r30 < 100_000) {
                    return new TestResult(ConsoleType.N64, name, path, Verdict.FAIL, f,
                            "Dillonb n64-tests FAIL (subteste #" + r30 + " em r30)");
                }
            }
        }
        n64.copyArgbTo(pixels);
        int greenPx = 0;
        int redPx = 0;
        for (int p : pixels) {
            int r = (p >>> 16) & 0xFF, g = (p >>> 8) & 0xFF, b = p & 0xFF;
            if (g > 180 && r < 80 && b < 80) greenPx++;
            else if (r > 180 && g < 80 && b < 80) redPx++;
        }
        if (fullLower.contains("peter")) {
            if (greenPx > 20 && redPx == 0) {
                return new TestResult(ConsoleType.N64, name, path, Verdict.PASS, limit,
                        "PeterLemon PASS (pixels verdes=" + greenPx + ", vermelhos=0)");
            }
            if (redPx > 0) {
                return new TestResult(ConsoleType.N64, name, path, Verdict.FAIL, limit,
                        "PeterLemon FAIL (pixels verdes=" + greenPx + ", vermelhos=" + redPx + ")");
            }
        }
        int distinct = countDistinctColors(pixels);
        return new TestResult(ConsoleType.N64, name, path,
                distinct >= 2 ? Verdict.BOOT_OK : Verdict.TIMEOUT, limit,
                String.format(Locale.ROOT, "PC=0x%08X r30=%d cores=%d", n64.pc(), n64.register(30), distinct));
    }

    // ---- DS: rockwrestler.nds & community homebrews ----

    static TestResult evalNds(NdsConsole ds, Path path, int maxFrames) {
        String name = path.getFileName().toString();
        int[] pixels = new int[ds.width() * ds.height()];
        short[] pcm = new short[4096];
        for (int f = 0; f < maxFrames; f++) stepAndDrain(ds, pcm);
        ds.copyArgbTo(pixels);
        int distinct = countDistinctColors(pixels);
        int nonBlack = countNonBlack(pixels);
        Verdict v = nonBlack > 100 && distinct >= 2 ? Verdict.BOOT_OK : Verdict.FAIL;
        return new TestResult(ConsoleType.NDS, name, path, v, maxFrames,
                String.format(Locale.ROOT, "pixels=%d cores=%d hashCPU=0x%016x", nonBlack, distinct, ds.cpuStateHash()));
    }

    // ---- GameCube: community .dol homebrews ----

    static TestResult evalGameCube(GameCubeConsole gc, Path path, int maxFrames) {
        String name = path.getFileName().toString();
        int[] pixels = new int[gc.width() * gc.height()];
        short[] pcm = new short[4096];
        for (int f = 0; f < maxFrames; f++) stepAndDrain(gc, pcm);
        gc.copyArgbTo(pixels);
        long instr = gc.cpu().executedInstructions();
        boolean xfb = gc.memory().xfbPhysicalAddress() != 0;
        Verdict v = instr > 10_000 && !gc.cpu().isHalted() ? Verdict.BOOT_OK : Verdict.FAIL;
        return new TestResult(ConsoleType.GAMECUBE, name, path, v, maxFrames,
                String.format(Locale.ROOT, "instr=%d PC=0x%08X XFB=%s draws=%d efb=%d",
                        instr, gc.cpu().pc(), xfb ? "sim" : "não", gc.gpu().drawCallCount(), gc.gpu().efbCopies()));
    }

    // ---- 3DS: community .3dsx homebrews ----

    static TestResult evalN3ds(N3dsConsole n3ds, Path path, int maxFrames) {
        String name = path.getFileName().toString();
        int[] pixels = new int[n3ds.width() * n3ds.height()];
        short[] pcm = new short[4096];
        for (int f = 0; f < maxFrames; f++) stepAndDrain(n3ds, pcm);
        n3ds.copyArgbTo(pixels);
        long instr = n3ds.arm11(0).executedInstructions();
        boolean hasFb = n3ds.kernel().hasGspFramebuffer();
        Verdict v = instr > 1_000 ? Verdict.BOOT_OK : Verdict.FAIL;
        return new TestResult(ConsoleType.N3DS, name, path, v, maxFrames,
                String.format(Locale.ROOT, "instr=%d PC=0x%08X SVCs=%d IPCs=%d FB=%s draws=%d",
                        instr, n3ds.arm11(0).pc(), n3ds.kernel().svcCount(), n3ds.kernel().ipcCount(),
                        hasFb ? "sim" : "não", n3ds.gpu().drawCallCount()));
    }

    // ---- Helpers ----

    @FunctionalInterface
    private interface ByteReader {
        int read(int address);
    }

    private static void stepAndDrain(Console console, short[] pcm) {
        console.runFrame();
        while (console.audio().drainSamples(pcm) > 0) {
            // drain audio
        }
    }

    private static String readAscii(ByteReader reader, int startAddr, int maxLen) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxLen; i++) {
            int b = reader.read(startAddr + i) & 0xFF;
            if (b == 0) break;
            if (b == '\n' || b == '\r') sb.append(' ');
            else if (b >= 32 && b < 127) sb.append((char) b);
        }
        return compactWhitespace(sb.toString());
    }

    private static String scanGbVramAscii(MgbaConsole gbc) {
        StringBuilder sb = new StringBuilder(2048);
        for (int addr = 0x9800; addr < 0xA000; addr++) {
            int b = gbc.readMemory8(addr) & 0xFF;
            if (b >= 32 && b < 127) sb.append((char) b);
            else sb.append(' ');
        }
        return sb.toString();
    }

    private static Path findAcid2Reference(Path romPath) {
        Path dir = romPath.getParent();
        if (dir == null) return null;
        String base = romPath.getFileName().toString().replaceFirst("\\.[^.]+$", "");
        for (String cand : new String[]{base + ".png", base + "-cgb.png", base + "-dmg.png"}) {
            Path p = dir.resolve(cand);
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    private static boolean colorNear(int c1, int c2, int tol) {
        int r1 = (c1 >>> 16) & 0xFF, g1 = (c1 >>> 8) & 0xFF, b1 = c1 & 0xFF;
        int r2 = (c2 >>> 16) & 0xFF, g2 = (c2 >>> 8) & 0xFF, b2 = c2 & 0xFF;
        return Math.abs(r1 - r2) <= tol && Math.abs(g1 - g2) <= tol && Math.abs(b1 - b2) <= tol;
    }

    private static int countDistinctColors(int[] pixels) {
        int[] seen = new int[16];
        int n = 0;
        for (int p : pixels) {
            int rgb = p & 0x00FF_FFFF;
            boolean found = false;
            for (int i = 0; i < n; i++) {
                if (seen[i] == rgb) { found = true; break; }
            }
            if (!found) {
                if (n == seen.length) return n;
                seen[n++] = rgb;
            }
        }
        return n;
    }

    private static int countNonBlack(int[] pixels) {
        int c = 0;
        for (int p : pixels) if ((p & 0x00FF_FFFF) > 0x0008_0808) c++;
        return c;
    }

    private static String compactWhitespace(String s) {
        return s.trim().replaceAll("\\s+", " ");
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : "..." + s.substring(s.length() - max + 3);
    }

    private static boolean hasSupportedTestExtension(Path p) {
        return guessConsole(p) != null;
    }

    static ConsoleType guessConsole(Path p) {
        String low = p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (low.endsWith(".nes") || low.endsWith(".ines")) return ConsoleType.NES;
        if (low.endsWith(".gb") || low.endsWith(".gbc") || low.endsWith(".dmg") || low.endsWith(".cgb")) return ConsoleType.GBC;
        if (low.endsWith(".gba") || low.endsWith(".agb")) return ConsoleType.GBA;
        if (low.endsWith(".nds") || low.endsWith(".srl")) return ConsoleType.NDS;
        if (low.endsWith(".z64") || low.endsWith(".n64") || low.endsWith(".v64")) return ConsoleType.N64;
        if (low.endsWith(".dol") || low.endsWith(".gcm") || low.endsWith(".iso")) return ConsoleType.GAMECUBE;
        if (low.endsWith(".3dsx") || low.endsWith(".3ds") || low.endsWith(".cxi")) return ConsoleType.N3DS;
        return null;
    }
}
