package org.example.touemu.ui;

import org.example.touemu.core.Console;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.FrameStageMetrics;
import org.example.touemu.core.FrameStageMetrics.Stage;
import org.example.touemu.core.RomImage;
import org.example.touemu.core.RomLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class Marco1SceneProfilerTest {
    @TempDir Path temp;

    @Test
    void frameStageMetricsComputesStatsSpikesCsvAndCulpritReport() throws Exception {
        FrameStageMetrics metrics = new FrameStageMetrics(100);
        metrics.reset(60.0); // target = 16.67 ms, 2x spike threshold = 33.33 ms

        // 95 normal frames (~12 ms total, dominated by CPU ~8 ms)
        for (int i = 0; i < 95; i++) {
            metrics.record(
                    12_000_000L, // total
                    8_000_000L,  // cpu
                    2_000_000L,  // gpuCmd
                    1_500_000L,  // gpuReal (async)
                    500_000L,    // texUpload
                    0L,          // shaderCompile
                    1_000_000L,  // fbReadback
                    200_000L,    // audio
                    0L,          // gc
                    300_000L,    // present
                    i % 3 == 0 ? 1 : 0
            );
        }
        // 5 heavy spike frames (> 33.33 ms) dominated by SHADER_COMPILE (35 ms)
        for (int i = 0; i < 5; i++) {
            metrics.record(
                    45_000_000L, // total (> 2x 16.67 ms)
                    6_000_000L,  // cpu
                    2_000_000L,  // gpuCmd
                    4_000_000L,  // gpuReal
                    1_000_000L,  // texUpload
                    35_000_000L, // shaderCompile (spike culprit!)
                    500_000L,    // fbReadback
                    200_000L,    // audio
                    0L,          // gc
                    300_000L,    // present
                    0
            );
        }

        FrameStageMetrics.Snapshot snap = metrics.snapshot();
        assertEquals(100, snap.count());

        FrameStageMetrics.Summary s = FrameStageMetrics.summarize(snap);
        assertEquals(100, s.frameCount());
        assertEquals(5, s.spikesOver2xCount());
        assertEquals(5.0, s.spikesOver2xPercent(), 0.01);
        assertTrue(s.avgFps() > 50.0 && s.avgFps() < 90.0);
        assertEquals(1000.0 / 45.0, s.onePercentLowFps(), 0.5);
        assertEquals(Stage.CPU, s.culprit().primaryAvgCulprit());
        assertEquals(Stage.SHADER_COMPILE, s.culprit().primarySpikeCulprit());
        assertTrue(s.culprit().headline().contains("Shaders"));
        assertTrue(s.culprit().recommendation().contains("uber-shader"));

        StringWriter csvOut = new StringWriter();
        FrameStageMetrics.writeCsv(snap, csvOut);
        String[] lines = csvOut.toString().trim().split("\\R");
        assertEquals(101, lines.length); // header + 100 frames
        assertEquals(FrameStageMetrics.csvHeader(), lines[0]);
        assertTrue(lines[1].endsWith(",0"));
        assertTrue(lines[100].endsWith(",1"));

        String table = FrameStageMetrics.formatStageTable(s);
        assertTrue(table.contains("Readback FB"));
        assertTrue(table.contains("GPU real"));
        assertTrue(table.contains("Principal culpado"));
    }

    @Test
    void problematicSceneStoreAndHeadlessSceneBenchmarkRoundTrip() throws Exception {
        Path dolPath = Files.write(temp.resolve("cutscene_test.dol"), minimalGcDol());
        RomImage rom = RomLoader.load(dolPath);

        ProblematicSceneStore store = new ProblematicSceneStore(temp.resolve("cenas-problematicas"));
        Path savedSceneDir;
        try (Console console = Benchmark.open(rom, temp.toString())) {
            console.runFrame();
            console.runFrame();
            byte[] state = console.captureState();
            assertTrue(state.length > 0);

            FrameStageMetrics last10s = new FrameStageMetrics(60);
            last10s.reset(console.frameRate());
            for (int i = 0; i < 15; i++) {
                last10s.record(18_000_000L, 6_000_000L, 2_000_000L, 1_000_000L,
                        500_000L, 0L, 8_000_000L, 200_000L, 0L, 300_000L, (i & 1) == 0 ? 1 : 4);
            }

            savedSceneDir = store.save(rom, console.frameRate(), "Software (teste)",
                    "Cutscene inicial da mansão", state, last10s.snapshot());
        }

        assertTrue(Files.isRegularFile(savedSceneDir.resolve(ProblematicSceneStore.MANIFEST_FILE)));
        assertTrue(Files.isRegularFile(savedSceneDir.resolve(ProblematicSceneStore.STATE_FILE)));
        assertTrue(Files.isRegularFile(savedSceneDir.resolve(ProblematicSceneStore.FRAMES_CSV_FILE)));
        assertTrue(Files.isRegularFile(savedSceneDir.resolve(ProblematicSceneStore.INPUTS_CSV_FILE)));

        ProblematicSceneStore.SceneBundle loaded = ProblematicSceneStore.load(savedSceneDir);
        assertEquals("Cutscene inicial da mansão", loaded.description());
        assertEquals(ConsoleType.GAMECUBE, loaded.consoleType());
        assertEquals(15, loaded.recordedInputMasks().length);
        assertEquals(1, loaded.recordedInputMasks()[0]);
        assertEquals(4, loaded.recordedInputMasks()[1]);

        Path csvOut = temp.resolve("out/scene.csv");
        Path txtOut = temp.resolve("out/scene.txt");
        SceneBenchmark.SceneResult res = SceneBenchmark.run(
                savedSceneDir, null, temp.toString(), 2, 12, csvOut, txtOut);

        assertEquals(12, res.summary().frameCount());
        assertTrue(res.replayedInputs());
        assertEquals(15, res.replayedInputFrames());
        assertTrue(res.summary().avgFps() > 0.0);
        assertTrue(Files.isRegularFile(csvOut));
        assertTrue(Files.isRegularFile(txtOut));
        String csvContent = Files.readString(csvOut, StandardCharsets.UTF_8);
        assertEquals(13, csvContent.trim().split("\\R").length); // header + 12 frames
        String txtContent = Files.readString(txtOut, StandardCharsets.UTF_8);
        assertTrue(txtContent.contains("Cutscene inicial da mansão"));
        assertTrue(txtContent.contains("Principal culpado"));
    }

    @Test
    void performancePanelRendersStackedGraphOffscreen() {
        FrameStageMetrics metrics = new FrameStageMetrics(120);
        metrics.reset(60.0);
        for (int i = 0; i < 40; i++) {
            long total = (i == 20) ? 40_000_000L : 14_000_000L;
            metrics.record(total, 7_000_000L, 2_500_000L, 3_000_000L,
                    1_000_000L, (i == 20) ? 25_000_000L : 0L, 2_000_000L, 300_000L, 0L, 500_000L, 0);
        }
        PerformancePanel panel = new PerformancePanel();
        panel.setSize(720, 170);
        panel.update(metrics.snapshot(), metrics.summarize());

        BufferedImage img = new BufferedImage(720, 170, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img.createGraphics();
        try {
            panel.paint(g2);
        } finally {
            g2.dispose();
        }
        // Verify plot actually drew non-background pixels
        int nonBg = 0;
        int bg = img.getRGB(0, 0);
        for (int y = 0; y < img.getHeight(); y += 4) {
            for (int x = 0; x < img.getWidth(); x += 4) {
                if (img.getRGB(x, y) != bg) nonBg++;
            }
        }
        assertTrue(nonBg > 100, "Painel de desempenho deve desenhar gráfico e legenda");
    }

    @Test
    void benchmarkResultIncludesNineStageSummaryAndCulprit() throws Exception {
        Path dsxPath = Files.write(temp.resolve("stage_bench.3dsx"), minimal3dsx());
        RomImage rom = RomLoader.load(dsxPath);
        try (Console n3ds = Benchmark.open(rom, temp.toString())) {
            Benchmark.Result r = Benchmark.measure(rom, n3ds, 2, 10, false);
            assertNotNull(r.stageSummary());
            assertNotNull(r.stageSnapshot());
            assertEquals(10, r.stageSummary().frameCount());
            assertNotNull(r.stageSummary().culprit());
            assertFalse(r.stageSummary().culprit().headline().isBlank());
        }
    }

    private static byte[] minimalGcDol() {
        ByteBuffer b = ByteBuffer.allocate(0x100 + 8).order(ByteOrder.BIG_ENDIAN);
        b.putInt(0x00, 0x100);
        b.putInt(0x48, 0x8000_3100);
        b.putInt(0x90, 8);
        b.putInt(0xE0, 0x8000_3100);
        b.putInt(0x100, 0x3863_0001); // addi r3, r3, 1
        b.putInt(0x104, 0x4BFF_FFFC); // b -4
        return b.array();
    }

    private static byte[] minimal3dsx() {
        ByteBuffer b = ByteBuffer.allocate(0x2C + 8).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) '3').put((byte) 'D').put((byte) 'S').put((byte) 'X');
        b.putShort(0x04, (short) 0x20);
        b.putShort(0x06, (short) 0x0C);
        b.putInt(0x0C, 8);
        b.putInt(0x2C, 0xE280_0001); // add r0, r0, #1
        b.putInt(0x30, 0xEAFF_FFFD); // b -4
        return b.array();
    }
}
