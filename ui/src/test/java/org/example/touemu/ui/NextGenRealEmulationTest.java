package org.example.touemu.ui;

import org.example.touemu.gamecube.FlipperGpu;
import org.example.touemu.gamecube.GameCubeAudio;
import org.example.touemu.gamecube.GameCubeDisc;
import org.example.touemu.gamecube.GameCubeDsp;
import org.example.touemu.gamecube.GameCubeDvd;
import org.example.touemu.gamecube.GameCubeMemory;
import org.example.touemu.gamecube.GameCubeMemoryCard;
import org.example.touemu.gamecube.GekkoCpu;
import org.example.touemu.n3ds.Arm11Cpu;
import org.example.touemu.n3ds.N3dsCroLoader;
import org.example.touemu.n3ds.N3dsDspAudio;
import org.example.touemu.n3ds.N3dsFileSystem;
import org.example.touemu.n3ds.N3dsKernelHle;
import org.example.touemu.n3ds.N3dsMemory;
import org.example.touemu.n3ds.Pica200Gpu;
import org.example.touemu.n3ds.Pica200VertexShader;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit regression tests for clean-room GameCube and Nintendo 3DS real-hardware emulation features
 * (no commercial ROMs, BIOS or keys required).
 */
class NextGenRealEmulationTest {

    // ---- GameCube real-hardware regression tests ----

    @Test
    void gameCubeDspIromHandshakeAndContinuousAiDma() {
        GameCubeDsp dsp = new GameCubeDsp();
        GameCubeDvd dvd = new GameCubeDvd(null, null);
        GameCubeMemory mem = new GameCubeMemory(dsp, dvd, new GameCubeMemoryCard());
        GameCubeAudio audio = new GameCubeAudio(mem, dsp);
        dsp.attachAudio(audio);
        mem.attachAudio(audio);

        // DSP_CSR_INIT (0x0800) posts Nintendo DSP IROM boot ready mail 0x8071FEED
        dsp.write16(0x0A, 0x0800, mem);
        assertEquals(0x8071, dsp.read16(0x04));
        assertEquals(0xFEED, dsp.read16(0x06));

        // 2-word IROM loader sequence ending in 0x80F3D001 + startPC posts 0xDCD10000
        dsp.write16(0x00, 0x80F3, mem);
        dsp.write16(0x02, 0xD001, mem);
        dsp.write16(0x00, 0x0000, mem);
        dsp.write16(0x02, 0x0010, mem);
        assertEquals(0xDCD1, dsp.read16(0x04));
        assertEquals(0x0000, dsp.read16(0x06));

        // Enable AIDINTMSK (0x0010) and start continuous AI DMA (2 blocks = 64 bytes = 16 stereo samples)
        dsp.write16(0x0A, 0x0010, mem);
        dsp.write16(0x30, 0x0001, mem);
        dsp.write16(0x32, 0x0000, mem);
        dsp.write16(0x36, 0x8002, mem);
        audio.tickFrame(60.0);
        // Must complete MANY buffers continuously, not stop after 1
        assertTrue(audio.dmaCompletedTransfers() >= 10,
                "Continuous AI DMA should reload automatically, completed=" + audio.dmaCompletedTransfers());
        assertNotEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_DSP);

        // Ack AIDINT clears level-sensitive PI_IRQ_DSP
        dsp.write16(0x0A, 0x0018, mem);
        assertEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_DSP);
    }

    @Test
    void gameCubeViHalfLineCrossingAndPeTokenFinish() {
        GameCubeDsp dsp = new GameCubeDsp();
        GameCubeMemory mem = new GameCubeMemory(dsp, new GameCubeDvd(null, null), new GameCubeMemoryCard());
        FlipperGpu gpu = new FlipperGpu(mem);
        mem.attachGpu(gpu);

        // Enable VI_DI1 at half-line 264 (0x1000 ENB | 264 = 0x1108)
        mem.write32(0xCC00_2034, 0x1108_0001);
        mem.advanceViLine(0, 525);
        assertEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_VI);
        mem.advanceViLine(280, 525);
        assertNotEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_VI);
        assertEquals(281, mem.read16(0xCC00_202C));
        // Ack VI_DI1 clears PI_IRQ_VI
        mem.write32(0xCC00_2034, 0x1108_0001);
        assertEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_VI);

        // Enable PE_TOKEN & PE_FINISH in PE_SR (0xCC00100A = 0x0003)
        mem.write16(0xCC00_100A, 0x0003);
        // Push BP 0x48 (PE_TOKEN_INT = 0x1234) and BP 0x45 (PE_DONE) through 64-bit WGP
        mem.write8(0xCC00_8000, 0x61);
        mem.write32(0xCC00_8000, 0x4800_1234);
        assertEquals(0x1234, mem.read16(0xCC00_100E));
        assertNotEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_PE_TOKEN);
        mem.write8(0xCC00_8000, 0x61);
        mem.write32(0xCC00_8000, 0x4500_0002);
        assertNotEquals(0, mem.piIntsr() & GameCubeMemory.PI_IRQ_PE_FINISH);
    }

    @Test
    void gameCubeGekkoLevelSensitiveDecrementerAndDisplayList() {
        GameCubeDsp dsp = new GameCubeDsp();
        GameCubeMemory mem = new GameCubeMemory(dsp, new GameCubeDvd(null, null), new GameCubeMemoryCard());
        FlipperGpu gpu = new FlipperGpu(mem);
        mem.attachGpu(gpu);
        GekkoCpu cpu = new GekkoCpu(mem);

        // Install a real Decrementer handler at 0x80000900: ori r3, r0, 0x55; rfi
        mem.write32(0x8000_0900, 0x6003_0055); // ori r3, r0, 0x55
        mem.write32(0x8000_0904, 0x4C00_0064); // rfi
        // Main code at 0x80003100: li r4, 0x8000; mtmsr r4 (enable EE); nop; nop
        mem.write32(0x8000_3100, 0x3880_0001); // li r4, 1 (placeholder)
        mem.write32(0x8000_3100, 0x3880_8000); // li r4, -32768 -> actually 0xFFFF8000 (has bit 15 = MSR_EE!)
        mem.write32(0x8000_3104, 0x7C80_0124); // mtmsr r4
        mem.write32(0x8000_3108, 0x6000_0000); // nop
        mem.write32(0x8000_310C, 0x6000_0000); // nop

        cpu.reset(0x8000_3100, false);
        // Set DEC = -10 while MSR.EE is still 0 (level-sensitive: must still fire once EE turns on!)
        // Use mtdec via small preamble or verify DEC firing by writing mtdec r5 (-10)
        mem.write32(0x8000_30F8, 0x38A0_FFF6); // li r5, -10
        mem.write32(0x8000_30FC, 0x7CB6_03A6); // mtdec r5 (SPR 22)
        cpu.reset(0x8000_30F8, false);
        cpu.runSlice(10);
        assertEquals(0x55, cpu.gpr(3), "Level-sensitive DEC < 0 must trigger 0x80000900 once MSR.EE is enabled");

        // Verify GX_CALL_DISPLAY_LIST (0x40) executes BP_PE_TOKEN inside MEM1 display list
        int dlAddr = 0x8002_0000;
        mem.write8(dlAddr, 0x61);
        mem.write32(dlAddr + 1, 0x4700_BEEF); // BP 0x47 PE_TOKEN = 0xBEEF
        mem.write8(0xCC00_8000, 0x40);
        mem.write64(0xCC00_8000, (((long) (dlAddr & 0x01FF_FFFF)) << 32) | 5L);
        assertEquals(0xBEEF, mem.read16(0xCC00_100E));
    }

    // ---- Nintendo 3DS real-hardware regression tests ----

    @Test
    void n3dsArmv6kUqsub8AndWorkerThreadSync() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsKernelHle kernel = new N3dsKernelHle(mem, fs);
        Arm11Cpu cpu = new Arm11Cpu(0, mem, kernel);

        // Test UQSUB8 r1, r2, r1 (0xE6621FF1): [0x01,0x00,0x41,0x50] - [0x01,0x01,0x01,0x01] = [0x00,0x00,0x40,0x4F]
        // Reverse test: [0x01,0x01,0x01,0x01] - [0x50,0x41,0x00,0x01] = [0x00,0x00,0x01,0x00] (used by 3DS strlen!)
        int code = N3dsMemory.CODE_BASE;
        mem.write32(code, 0xE662_1FF1); // uqsub8 r1, r2, r1
        cpu.reset(code, N3dsMemory.STACK_TOP, N3dsMemory.TLS_BASE, false);
        cpu.setReg(2, 0x0101_0101);
        cpu.setReg(1, 0x5041_0001);
        cpu.step();
        assertEquals(0x0000_0100, cpu.reg(1), "ARMv6K UQSUB8 must saturate unsigned byte subtractions to 0");

        // Test SVC 0x08 CreateThread + SVC 0x17 CreateEvent + blocking SVC 0x24 + SVC 0x18 SignalEvent
        int workerCode = code + 0x100;
        mem.write32(workerCode + 0, 0xE3E0_2000); // mvn r2, #0 (timeoutLo = -1)
        mem.write32(workerCode + 4, 0xE3E0_3000); // mvn r3, #0 (timeoutHi = -1)
        mem.write32(workerCode + 8, 0xEF00_0024); // svc 0x24 WaitSynchronization1(r0=event)
        mem.write32(workerCode + 12, 0xE3A0_5077); // mov r5, #0x77 (reached only after event signaled!)
        mem.write32(workerCode + 16, 0xEF00_0009); // svc 0x09 ExitThread

        // Create event via SVC 0x17
        mem.write32(code + 4, 0xEF00_0017);
        cpu.step();
        int evHandle = cpu.reg(1);

        // Create worker thread via SVC 0x08 passing evHandle in r2
        mem.write32(code + 8, 0xEF00_0008);
        cpu.setReg(1, workerCode);
        cpu.setReg(2, evHandle);
        cpu.setReg(3, N3dsMemory.STACK_TOP - 0x4000);
        cpu.step();
        assertEquals(1, kernel.workerThreadCount());

        // Worker blocks on unsignaled event (r5 remains 0)
        kernel.runWorkerThreads(20);
        assertEquals(0, kernel.workerThread(0).reg(5));

        // Signal event via SVC 0x18 -> worker wakes up on subsequent cooperative slices, sets r5 = 0x77, and exits!
        mem.write32(code + 12, 0xEF00_0018);
        cpu.setReg(0, evHandle);
        cpu.step();
        for (int s = 0; s < 5; s++) {
            kernel.runWorkerThreads(20);
        }
        assertEquals(0x77, kernel.workerThread(0).reg(5));
        assertTrue(kernel.workerThread(0).isHalted());
    }

    @Test
    void n3dsDspPipeStaticBufferAndCroReverseRelocation() {
        N3dsMemory mem = new N3dsMemory();
        N3dsFileSystem fs = new N3dsFileSystem();
        N3dsDspAudio dsp = new N3dsDspAudio(mem);
        dsp.resetAudio();
        N3dsKernelHle kernel = new N3dsKernelHle(mem, fs);
        kernel.attachDspAudio(dsp);
        Arm11Cpu cpu = new Arm11Cpu(0, mem, kernel);
        int code = N3dsMemory.CODE_BASE;
        cpu.reset(code, N3dsMemory.STACK_TOP, N3dsMemory.TLS_BASE, false);

        // Connect to srv: and acquire dsp::DSP handle
        int srvStr = N3dsMemory.HEAP_BASE;
        mem.writeBytes(srvStr, "srv:\0".getBytes(StandardCharsets.US_ASCII), 0, 5);
        mem.write32(code, 0xEF00_002D);
        cpu.setReg(1, srvStr);
        cpu.step();
        int srvHandle = cpu.reg(1);

        int cmdBuf = N3dsMemory.TLS_BASE + 0x80;
        mem.write32(cmdBuf + 0, 0x0005_0100);
        mem.writeBytes(cmdBuf + 4, "dsp::DSP".getBytes(StandardCharsets.US_ASCII), 0, 8);
        mem.write32(cmdBuf + 12, 8);
        mem.write32(code + 4, 0xEF00_0032);
        cpu.setReg(0, srvHandle);
        cpu.step();
        int dspHandle = mem.read32(cmdBuf + 12);

        // Call ReadPipeIfPossible (0x0010) using 3DS static buffer pointer at TLS+0x184 (cmdBuf + 0x104)
        int dstBuf = N3dsMemory.HEAP_BASE + 0x100;
        mem.write32(cmdBuf + 0, 0x0010_00C0);
        mem.write32(cmdBuf + 4, 2);  // channel 2
        mem.write32(cmdBuf + 8, 0);  // peer
        mem.write32(cmdBuf + 12, 32); // 16 uint16 entries
        mem.write32(cmdBuf + 0x104, dstBuf);
        mem.write32(code + 8, 0xEF00_0032);
        cpu.setReg(0, dspHandle);
        cpu.step();
        assertEquals(32, mem.read32(cmdBuf + 8));
        assertEquals(0x000F, mem.read16(dstBuf)); // 15 struct entries

        // Call ConvertProcessAddressFromDspDram(0x10000) -> Region 1 (0x1FF60000), not masked to 0x1FF40000
        mem.write32(cmdBuf + 0, 0x000C_0040);
        mem.write32(cmdBuf + 4, 0x0001_0000);
        mem.write32(code + 12, 0xEF00_0032);
        cpu.setReg(0, dspHandle);
        cpu.step();
        assertEquals(0x1FF6_0000, mem.read32(cmdBuf + 8));

        // Test clean-room CRO0 loader: CRS + CRO0 with internal relocation & static anonymous export into CRS
        N3dsCroLoader croLoader = new N3dsCroLoader(mem);
        int crsAddr = 0x0120_0000;
        mem.mapRange(crsAddr, 0x1000);
        mem.write32(crsAddr + 0x80, 0x304F_5243); // "CRO0"
        mem.write32(crsAddr + 0xC8, 0x200);       // segmentTableOffset
        mem.write32(crsAddr + 0xCC, 2);           // 2 segments
        mem.write32(crsAddr + 0x200, 0x0010_0000); // seg[0] = .text
        mem.write32(crsAddr + 0x204, 0x10000);
        mem.write32(crsAddr + 0x208, 0);
        mem.write32(crsAddr + 0x20C, 0x0020_0000); // seg[1] = .rodata
        mem.write32(crsAddr + 0x210, 0x10000);
        mem.write32(crsAddr + 0x214, 1);
        assertTrue(croLoader.initializeCrs(crsAddr, 0x1000, crsAddr));

        int croBuf = 0x0810_0000;
        int croAddr = 0x006A_0000;
        mem.mapRange(croBuf, 0x1000);
        mem.write32(croBuf + 0x80, 0x304F_5243);  // "CRO0"
        mem.write32(croBuf + 0x98, 0x1000);       // fixedSize
        mem.write32(croBuf + 0xC8, 0x200);        // segTbl
        mem.write32(croBuf + 0xCC, 2);
        mem.write32(croBuf + 0x200, 0x300);       // seg[0] (.text) -> croAddr + 0x300
        mem.write32(croBuf + 0x204, 0x100);
        mem.write32(croBuf + 0x208, 0);
        mem.write32(croBuf + 0x20C, 0x400);       // seg[1] (.rodata) -> croAddr + 0x400
        mem.write32(croBuf + 0x210, 0x100);
        mem.write32(croBuf + 0x214, 1);
        // Internal relocation: patch seg[0]+0x00 with seg[1]+0x20 (symSeg=1 at +0x05, type=2 ABS32)
        mem.write32(croBuf + 0x128, 0x500);
        mem.write32(croBuf + 0x12C, 1);
        mem.write32(croBuf + 0x500, 0x0000_0000); // targetTag = seg 0 + 0
        mem.write8(croBuf + 0x504, 2);            // R_ARM_ABS32
        mem.write8(croBuf + 0x505, 1);            // symSeg = 1 (.rodata)
        mem.write32(croBuf + 0x508, 0x20);        // addend = 0x20
        // StaticAnonymous export: export seg[1]+0x20 into static.crs seg[0]+0x500!
        mem.write32(croBuf + 0x120, 0x520);
        mem.write32(croBuf + 0x124, 1);
        mem.write32(croBuf + 0x520, (0x20 << 4) | 1); // CRO seg[1]+0x20
        mem.write32(croBuf + 0x524, 0x540);           // batch offset
        mem.write32(croBuf + 0x540, (0x500 << 4) | 0); // CRS seg[0]+0x500
        mem.write8(croBuf + 0x544, 2);                // R_ARM_ABS32
        mem.write8(croBuf + 0x545, 1);                // isBatchEnd = 1
        mem.write32(croBuf + 0x548, 0);

        int fixedSize = croLoader.loadCro(croBuf, croAddr, 0x1000, 0, 0, 0, 0, true);
        assertEquals(0x1000, fixedSize);
        assertEquals(croAddr + 0x420, mem.read32(croAddr + 0x300), "Internal CRO relocation should point to seg[1]+0x20");
        assertEquals(croAddr + 0x420, mem.read32(0x0010_0500), "Static anonymous export should patch static.crs");
    }

    @Test
    void n3dsPica200VertexShaderAndGspInterruptRelay() {
        N3dsMemory mem = new N3dsMemory();
        Pica200VertexShader vsh = new Pica200VertexShader();
        // Simple PICA200 VSH: MOV o0, v0; END
        // OpDesc 0: dest mask = 0xF (xyzw), src1 swizzle = 0x1B (xyzw = 00_01_10_11) -> (0x1B << 5) | 0xF = 0x36F
        vsh.writeRegister(0x2D5, 0);
        vsh.writeRegister(0x2D6, (0x1B << 5) | 0xF);
        vsh.writeRegister(0x2CB, 0);
        vsh.writeRegister(0x2CC, (0x13 << 26) | (0 << 21) | (0 << 12) | 0); // MOV o0, v0, desc 0
        vsh.writeRegister(0x2CC, 0x22 << 26); // END
        vsh.writeRegister(0x2BA, 0);
        vsh.setInput(0, 0.25f, -0.5f, 0.75f, 1.0f);
        vsh.run();
        assertEquals(0.25f, vsh.outputs()[0][0], 1e-5f);
        assertEquals(-0.5f, vsh.outputs()[0][1], 1e-5f);
        assertEquals(0.75f, vsh.outputs()[0][2], 1e-5f);

        // Verify GSP command queue returns interrupt bitmask (PSC0 for MemoryFill)
        Pica200Gpu gpu = new Pica200Gpu(mem);
        int gspBase = N3dsMemory.GSP_SHARED_MEM;
        mem.mapRange(gspBase, 0x2000);
        int qBase = gspBase + 0x800;
        mem.write32(qBase, 1 << 8); // index=0, count=1
        int cmd = qBase + 0x20;
        mem.write32(cmd + 0, 0x02); // SetMemoryFill
        mem.write32(cmd + 4, 0x1800_0000);
        mem.write32(cmd + 8, 0x1122_3344);
        mem.write32(cmd + 12, 0x1800_0010);
        mem.write32(cmd + 28, 0x0200); // 32-bit fill
        int irqMask = gpu.processGspCommandQueue(gspBase, 0);
        assertEquals(1, irqMask & 1, "SetMemoryFill must report PSC0 interrupt bit");
        assertEquals(0x1122_3344, mem.read32(0x1800_0000));
    }
}
