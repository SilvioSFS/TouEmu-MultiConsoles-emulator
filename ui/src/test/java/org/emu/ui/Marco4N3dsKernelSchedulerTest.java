// SPDX-License-Identifier: MIT
package org.emu.ui;

import org.emu.core.RomImage;
import org.emu.core.RomLoader;
import org.emu.n3ds.Arm11Cpu;
import org.emu.n3ds.N3dsConsole;
import org.emu.n3ds.N3dsKernelHle;
import org.emu.n3ds.N3dsMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Marco 4 tests: Nintendo 3DS Horizon kernel synchronization &amp; scheduling:
 * <ul>
 *   <li>{@code ArbitrateAddress} (SVC 0x22) types 0..4: wait queue per (arbiter, addr),
 *       priority-ordered {@code SIGNAL} (positive count and negative broadcast),
 *       {@code WAIT_IF_LESS_THAN}, atomic {@code DECREMENT_AND_WAIT_IF_LESS_THAN}
 *       with cross-core exclusive-monitor invalidation, and timed variants.</li>
 *   <li>{@code libctru}-style {@code LightLock}, {@code CondVar} (broadcast), and
 *       {@code LightSemaphore} executed as a real multi-threaded ARM11 {@code .3dsx} program.</li>
 *   <li>True blocking (zero polling!) for {@code WaitSynchronization1/N} (waitAny &amp; waitAll),
 *       {@code ReplyAndReceive}, {@code EVENT} (OneShot, Sticky, Pulse), {@code TIMER}
 *       (one-shot, periodic, cancel, clear), {@code MUTEX} (initialLocked, recursive,
 *       priority handoff, auto-release on ExitThread), {@code SEMAPHORE}, thread join,
 *       and {@code SleepThread} (yield vs timed sleep).</li>
 *   <li>Priority-preemptive &amp; core-affinity ARM11 scheduler ({@code Get/SetThreadPriority},
 *       {@code Get/SetThreadAffinityMask}, {@code Get/SetThreadIdealProcessor}, {@code GetProcessorID})
 *       validated via a multi-threaded ARM11 {@code .3dsx} homebrew.</li>
 * </ul>
 */
final class Marco4N3dsKernelSchedulerTest {

    private static final int RESULT_SUCCESS = 0;
    private static final int RESULT_TIMEOUT = 0x0940_1BFE;

    // -------------------------------------------------------------------------
    // Minimal clean-room ARMv6 assembler for multi-threaded .3dsx test binaries
    // -------------------------------------------------------------------------
    private static final class ArmAsm {
        static final int COND_EQ = 0x0;
        static final int COND_NE = 0x1;
        static final int COND_GE = 0xA;
        static final int COND_LT = 0xB;
        static final int COND_GT = 0xC;
        static final int COND_LE = 0xD;
        static final int COND_AL = 0xE;

        private final List<Integer> words = new ArrayList<>();
        private final Map<String, Integer> labels = new HashMap<>();
        private final List<int[]> branchFixups = new ArrayList<>(); // [wordIdx, cond, isLink]
        private final List<String> branchTargets = new ArrayList<>();

        int pc() {
            return N3dsMemory.CODE_BASE + words.size() * 4;
        }

        void label(String name) {
            labels.put(name, words.size());
        }

        int labelAddr(String name) {
            Integer idx = labels.get(name);
            assertNotNull(idx, "Label not found: " + name);
            return N3dsMemory.CODE_BASE + idx * 4;
        }

        void emit(int word) {
            words.add(word);
        }

        void movImm(int rd, int imm8) {
            emit(0xE3A0_0000 | (rd << 12) | (imm8 & 0xFF));
        }

        void mvnImm(int rd, int imm8) {
            emit(0xE3E0_0000 | (rd << 12) | (imm8 & 0xFF));
        }

        void movReg(int rd, int rm) {
            emit(0xE1A0_0000 | (rd << 12) | (rm & 0xF));
        }

        /** Loads any 32-bit immediate into {@code rd} in 4 fixed ARM instructions (no literal pool). */
        void mov32(int rd, int val) {
            emit(0xE3A0_0000 | (rd << 12) | (val & 0xFF));
            emit(0xE380_0000 | (rd << 16) | (rd << 12) | (12 << 8) | ((val >>> 8) & 0xFF));
            emit(0xE380_0000 | (rd << 16) | (rd << 12) | (8 << 8) | ((val >>> 16) & 0xFF));
            emit(0xE380_0000 | (rd << 16) | (rd << 12) | (4 << 8) | ((val >>> 24) & 0xFF));
        }

        void addImm(int rd, int rn, int imm8) {
            emit(0xE280_0000 | (rn << 16) | (rd << 12) | (imm8 & 0xFF));
        }

        void subImm(int rd, int rn, int imm8) {
            emit(0xE240_0000 | (rn << 16) | (rd << 12) | (imm8 & 0xFF));
        }

        void cmpImm(int rn, int imm8) {
            emit(0xE350_0000 | (rn << 16) | (imm8 & 0xFF));
        }

        void cmpReg(int rn, int rm) {
            emit(0xE150_0000 | (rn << 16) | (rm & 0xF));
        }

        void ldr(int rd, int rn, int off12) {
            emit(0xE590_0000 | (rn << 16) | (rd << 12) | (off12 & 0xFFF));
        }

        void str(int rd, int rn, int off12) {
            emit(0xE580_0000 | (rn << 16) | (rd << 12) | (off12 & 0xFFF));
        }

        void ldrb(int rd, int rn, int off12) {
            emit(0xE5D0_0000 | (rn << 16) | (rd << 12) | (off12 & 0xFFF));
        }

        void strb(int rd, int rn, int off12) {
            emit(0xE5C0_0000 | (rn << 16) | (rd << 12) | (off12 & 0xFFF));
        }

        void ldrex(int rd, int rn) {
            emit(0xE190_0F9F | (rn << 16) | (rd << 12));
        }

        void strex(int rd, int rm, int rn) {
            emit(0xE180_0F90 | (rn << 16) | (rd << 12) | (rm & 0xF));
        }

        void svc(int num) {
            emit(0xEF00_0000 | (num & 0x00FF_FFFF));
        }

        void b(String label) {
            bCond(COND_AL, label);
        }

        void bCond(int cond, String label) {
            branchFixups.add(new int[]{words.size(), cond, 0});
            branchTargets.add(label);
            emit(0);
        }

        void bl(String label) {
            branchFixups.add(new int[]{words.size(), COND_AL, 1});
            branchTargets.add(label);
            emit(0);
        }

        void bx(int rm) {
            emit(0xE12F_FF10 | (rm & 0xF));
        }

        int[] finish() {
            int[] out = new int[words.size()];
            for (int i = 0; i < words.size(); i++) {
                out[i] = words.get(i);
            }
            for (int i = 0; i < branchFixups.size(); i++) {
                int[] fix = branchFixups.get(i);
                int idx = fix[0];
                int cond = fix[1];
                int link = fix[2];
                Integer target = labels.get(branchTargets.get(i));
                assertNotNull(target, "Unresolved branch label: " + branchTargets.get(i));
                int rel = target - idx - 2;
                out[idx] = (cond << 28) | (link != 0 ? 0x0B00_0000 : 0x0A00_0000) | (rel & 0x00FF_FFFF);
            }
            return out;
        }
    }

    private static RomImage build3dsx(Path temp, String fileName, int... armCodeWords) throws IOException {
        int codeLen = Math.max(0x40, armCodeWords.length * 4);
        byte[] rom = new byte[0x38 + codeLen];
        ByteBuffer hdr = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        rom[0] = '3';
        rom[1] = 'D';
        rom[2] = 'S';
        rom[3] = 'X';
        hdr.putShort(0x04, (short) 0x20);
        hdr.putShort(0x06, (short) 0x08);
        hdr.putInt(0x10, codeLen);
        for (int i = 0; i < armCodeWords.length; i++) {
            hdr.putInt(0x38 + i * 4, armCodeWords[i]);
        }
        Path romFile = temp.resolve(fileName);
        Files.write(romFile, rom);
        return RomLoader.load(romFile);
    }

    private static int svcCreateArbiter(N3dsConsole n3ds, Arm11Cpu cpu) {
        n3ds.kernel().handleSvc(cpu, 0x21);
        assertEquals(RESULT_SUCCESS, cpu.reg(0));
        return cpu.reg(1);
    }

    private static int svcCreateEvent(N3dsConsole n3ds, Arm11Cpu cpu, int resetType) {
        cpu.setReg(1, resetType);
        n3ds.kernel().handleSvc(cpu, 0x17);
        assertEquals(RESULT_SUCCESS, cpu.reg(0));
        return cpu.reg(1);
    }

    private static int svcCreateTimer(N3dsConsole n3ds, Arm11Cpu cpu, int resetType) {
        cpu.setReg(1, resetType);
        n3ds.kernel().handleSvc(cpu, 0x1A);
        assertEquals(RESULT_SUCCESS, cpu.reg(0));
        return cpu.reg(1);
    }

    private static int svcCreateMutex(N3dsConsole n3ds, Arm11Cpu cpu, boolean initialLocked) {
        cpu.setReg(1, initialLocked ? 1 : 0);
        n3ds.kernel().handleSvc(cpu, 0x13);
        assertEquals(RESULT_SUCCESS, cpu.reg(0));
        return cpu.reg(1);
    }

    private static int svcCreateSemaphore(N3dsConsole n3ds, Arm11Cpu cpu, int initialCount, int maxCount) {
        cpu.setReg(1, initialCount);
        cpu.setReg(2, maxCount);
        n3ds.kernel().handleSvc(cpu, 0x15);
        assertEquals(RESULT_SUCCESS, cpu.reg(0));
        return cpu.reg(1);
    }

    private static int svcCreateThread(N3dsConsole n3ds, Arm11Cpu caller, int prio, int entry, int arg, int stackTop, int procId) {
        caller.setReg(0, prio);
        caller.setReg(1, entry);
        caller.setReg(2, arg);
        caller.setReg(3, stackTop);
        caller.setReg(4, procId);
        n3ds.kernel().handleSvc(caller, 0x08);
        assertEquals(RESULT_SUCCESS, caller.reg(0));
        return caller.reg(1);
    }

    // =========================================================================
    // TEST 1: ArbitrateAddress (SVC 0x22) all 5 types, priority order & atomicity
    // =========================================================================
    @Test
    void arbitrateAddressAllTypesPriorityOrderAndAtomicity(@TempDir Path temp) throws IOException {
        RomImage rom = build3dsx(temp, "arbiter_unit.3dsx", 0xEAFF_FFFE); // b .
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            N3dsMemory mem = n3ds.memory();
            N3dsKernelHle kernel = n3ds.kernel();
            Arm11Cpu main = n3ds.arm11(0);

            int addr = 0x0800_0100;
            mem.mapRange(0x0800_0000, 0x4000);
            mem.write32(addr, 0);

            int arbiter = svcCreateArbiter(n3ds, main);
            // Spawn 3 workers with distinct priorities: low (0x34), high (0x14), medium (0x24)
            svcCreateThread(n3ds, main, 0x34, N3dsMemory.CODE_BASE, 0, 0, 0);
            svcCreateThread(n3ds, main, 0x14, N3dsMemory.CODE_BASE, 0, 0, 0);
            svcCreateThread(n3ds, main, 0x24, N3dsMemory.CODE_BASE, 0, 0, 0);
            Arm11Cpu wLow = kernel.workerThread(0);
            Arm11Cpu wHigh = kernel.workerThread(1);
            Arm11Cpu wMed = kernel.workerThread(2);

            // Type 1 (WAIT_IF_LESS_THAN): cur=0 < 1 -> all 3 block in WAITING_ARBITER
            for (Arm11Cpu w : new Arm11Cpu[]{wLow, wHigh, wMed}) {
                w.setReg(0, arbiter);
                w.setReg(1, addr);
                w.setReg(2, 1); // WAIT_IF_LESS_THAN
                w.setReg(3, 1);
                kernel.handleSvc(w, 0x22);
                assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, w.threadState());
            }

            // Type 1 when condition NOT met (cur=0 < 0 is false): does NOT block
            main.setReg(0, arbiter);
            main.setReg(1, addr);
            main.setReg(2, 1);
            main.setReg(3, 0);
            kernel.handleSvc(main, 0x22);
            assertEquals(RESULT_SUCCESS, main.reg(0));
            assertEquals(Arm11Cpu.ThreadState.READY, main.threadState());

            // Type 0 (SIGNAL, count=1): MUST wake strictly wHigh (priority 0x14) first!
            main.setReg(0, arbiter);
            main.setReg(1, addr);
            main.setReg(2, 0); // SIGNAL
            main.setReg(3, 1);
            kernel.handleSvc(main, 0x22);
            assertEquals(RESULT_SUCCESS, main.reg(0));
            assertEquals(Arm11Cpu.ThreadState.READY, wHigh.threadState(), "Highest-priority waiter must wake first");
            assertEquals(RESULT_SUCCESS, wHigh.reg(0));
            assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, wMed.threadState(), "Medium waiter must stay blocked");
            assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, wLow.threadState(), "Low waiter must stay blocked");

            // Type 0 (SIGNAL, negative count=-1): MUST wake ALL remaining waiters (wMed and wLow)!
            main.setReg(0, arbiter);
            main.setReg(1, addr);
            main.setReg(2, 0); // SIGNAL
            main.setReg(3, -1); // negative = wake all
            kernel.handleSvc(main, 0x22);
            assertEquals(Arm11Cpu.ThreadState.READY, wMed.threadState(), "Negative SIGNAL must wake all waiters (wMed)");
            assertEquals(Arm11Cpu.ThreadState.READY, wLow.threadState(), "Negative SIGNAL must wake all waiters (wLow)");

            // Type 2 (DECREMENT_AND_WAIT_IF_LESS_THAN): decrements BEFORE comparing AND invalidates LDREX on other threads!
            int decAddr = 0x0800_0110;
            mem.write32(decAddr, 1);
            // Put LDREX + STREX instructions at CODE_BASE+0x10 and execute LDREX on wHigh
            int exPc = N3dsMemory.CODE_BASE + 0x10;
            mem.write32(exPc, 0xE190_1F9F);     // LDREX r1, [r0]
            mem.write32(exPc + 4, 0xE180_2F93); // STREX r2, r3, [r0]
            wHigh.reset(exPc, N3dsMemory.STACK_TOP - 0x4000, N3dsMemory.TLS_BASE + 0x200, false);
            wHigh.setReg(0, decAddr);
            wHigh.setReg(3, 0x99);
            wHigh.step(); // LDREX r1, [decAddr] -> sets exclusive monitor on decAddr
            assertEquals(1, wHigh.reg(1));

            // Main runs type=2 with threshold 0: 1 -> 0; (0 < 0) is FALSE -> does NOT block, and invalidates wHigh's monitor!
            main.setReg(0, arbiter);
            main.setReg(1, decAddr);
            main.setReg(2, 2); // DECREMENT_AND_WAIT_IF_LESS_THAN
            main.setReg(3, 0);
            kernel.handleSvc(main, 0x22);
            assertEquals(0, mem.read32(decAddr), "Type 2 must atomically decrement mem[addr] before comparing");
            assertEquals(Arm11Cpu.ThreadState.READY, main.threadState(), "0 < 0 is false so main must not block");

            // Now wHigh runs STREX on decAddr -> MUST FAIL (r2 == 1) because kernel invalidated exclusive monitors!
            wHigh.step();
            assertEquals(1, wHigh.reg(2), "STREX must fail after cross-core ArbitrateAddress decrement");
            assertEquals(0, mem.read32(decAddr), "Failed STREX must not overwrite decremented value");

            // Second type=2 with threshold 0: 0 -> -1; (-1 < 0) is TRUE -> wLow blocks!
            wLow.setReg(0, arbiter);
            wLow.setReg(1, decAddr);
            wLow.setReg(2, 2);
            wLow.setReg(3, 0);
            kernel.handleSvc(wLow, 0x22);
            assertEquals(-1, mem.read32(decAddr));
            assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, wLow.threadState());

            // Type 3 (WAIT_IF_LESS_THAN_TIMEOUT): timeout == 0 returns RESULT_TIMEOUT immediately without blocking
            main.setReg(0, arbiter);
            main.setReg(1, decAddr);
            main.setReg(2, 3);
            main.setReg(3, 0);
            main.setReg(4, 0);
            main.setReg(5, 0);
            kernel.handleSvc(main, 0x22);
            assertEquals(RESULT_TIMEOUT, main.reg(0));
            assertEquals(Arm11Cpu.ThreadState.READY, main.threadState());

            // Type 4 (DECREMENT_AND_WAIT_IF_LESS_THAN_TIMEOUT): positive timeout blocks and wakes with RESULT_TIMEOUT
            long startTick = kernel.systemTick();
            long timeoutNs = 1_000_000L; // 1 ms (~268,123 ticks)
            wMed.setReg(0, arbiter);
            wMed.setReg(1, decAddr);
            wMed.setReg(2, 4);
            wMed.setReg(3, 0);
            wMed.setReg(4, (int) timeoutNs);
            wMed.setReg(5, 0);
            kernel.handleSvc(wMed, 0x22);
            assertEquals(-2, mem.read32(decAddr), "Type 4 must decrement before waiting");
            assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, wMed.threadState());

            // Halfway through timeout -> still blocked!
            kernel.advanceTicks(100_000L);
            assertEquals(Arm11Cpu.ThreadState.WAITING_ARBITER, wMed.threadState());

            // Past timeout -> wakes with RESULT_TIMEOUT!
            kernel.advanceTicks(300_000L);
            assertEquals(Arm11Cpu.ThreadState.READY, wMed.threadState());
            assertEquals(RESULT_TIMEOUT, wMed.reg(0));
            assertTrue(kernel.systemTick() - startTick >= 268_000L);
        }
    }

    // =========================================================================
    // TEST 2: libctru-style LightLock, CondVar (broadcast), and LightSemaphore
    //         running as real multi-threaded ARM11 code inside a .3dsx binary
    // =========================================================================
    @Test
    void libctruLightLockCondVarAndLightSemaphoreMultiThreaded3dsx(@TempDir Path temp) throws IOException {
        final int DATA = 0x0800_0000;
        final int OFF_ARB        = 0x00; // arbiter handle
        final int OFF_LOCK       = 0x04; // LightLock word: 1=unlocked, 0=locked
        final int OFF_COUNTER    = 0x08; // shared counter protected by LightLock
        final int OFF_COND_FLAG  = 0x0C; // CondVar flag (0 -> 1 on broadcast)
        final int OFF_COND_DATA  = 0x10; // payload published before CondVar broadcast
        final int OFF_COND_SEEN  = 0x14; // count of consumers that saw payload (via LightLock)
        final int OFF_SEM        = 0x18; // LightSemaphore count (starts 0)
        final int OFF_SEM_DONE   = 0x1C; // consumer acquisitions completed
        final int OFF_HANDLES    = 0x20; // array of 3 worker thread handles
        final int OFF_MAGIC      = 0x40; // final result marker 0xC701_0001
        final int ITERS_PER_THREAD = 25;

        int[] code = buildLibctruScenarioCode(DATA, OFF_ARB, OFF_LOCK, OFF_COUNTER,
                OFF_COND_FLAG, OFF_COND_DATA, OFF_COND_SEEN, OFF_SEM, OFF_SEM_DONE,
                OFF_HANDLES, OFF_MAGIC, ITERS_PER_THREAD);

        RomImage rom = build3dsx(temp, "libctru_sync_test.3dsx", code);
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            n3ds.memory().mapRange(DATA, 0x10000);
            for (int f = 0; f < 8; f++) {
                n3ds.runFrame();
                if (n3ds.memory().read32(DATA + OFF_MAGIC) == 0xC701_0001) break;
            }
            assertEquals(0xC701_0001, n3ds.memory().read32(DATA + OFF_MAGIC),
                    "Multi-threaded .3dsx LightLock/CondVar/LightSemaphore scenario must complete without deadlock");
            assertEquals(ITERS_PER_THREAD * 3, n3ds.memory().read32(DATA + OFF_COUNTER),
                    "LightLock must serialize all 3 threads (main + 2 workers) without lost increments");
            assertEquals(2, n3ds.memory().read32(DATA + OFF_COND_SEEN),
                    "CondVar broadcast (SIGNAL -1) must wake both waiting consumer threads");
            assertEquals(3, n3ds.memory().read32(DATA + OFF_SEM_DONE),
                    "LightSemaphore consumer must acquire all 3 permits released by producer");
            assertEquals(0, n3ds.memory().read32(DATA + OFF_SEM),
                    "LightSemaphore count must return cleanly to 0 after 3 releases & 3 acquires");
        }
    }

    private static int[] buildLibctruScenarioCode(
            int DATA, int OFF_ARB, int OFF_LOCK, int OFF_COUNTER,
            int OFF_COND_FLAG, int OFF_COND_DATA, int OFF_COND_SEEN,
            int OFF_SEM, int OFF_SEM_DONE, int OFF_HANDLES, int OFF_MAGIC,
            int itersPerThread) {
        int[] entryAddrs = new int[3];
        for (int pass = 0; pass < 2; pass++) {
            ArmAsm a = new ArmAsm();
            // ---------------- MAIN THREAD ----------------
            a.mov32(9, DATA);
            a.svc(0x21); // CreateAddressArbiter -> r1
            a.str(1, 9, OFF_ARB);

            a.movImm(0, 1);
            a.str(0, 9, OFF_LOCK);
            a.movImm(0, 0);
            a.str(0, 9, OFF_COUNTER);
            a.str(0, 9, OFF_COND_FLAG);
            a.str(0, 9, OFF_COND_DATA);
            a.str(0, 9, OFF_COND_SEEN);
            a.str(0, 9, OFF_SEM);
            a.str(0, 9, OFF_SEM_DONE);
            a.str(0, 9, OFF_MAGIC);

            // Spawn Worker 0 (Lock + CondVar consumer, prio=0x28, Core 0)
            a.movImm(0, 0x28);
            a.mov32(1, entryAddrs[0]);
            a.mov32(2, DATA);
            a.mov32(3, DATA + 0x8000);
            a.movImm(4, 0);
            a.svc(0x08);
            a.str(1, 9, OFF_HANDLES);

            // Spawn Worker 1 (Lock + CondVar consumer, prio=0x28, Core 1)
            a.movImm(0, 0x28);
            a.mov32(1, entryAddrs[1]);
            a.mov32(2, DATA);
            a.mov32(3, DATA + 0xA000);
            a.movImm(4, 1);
            a.svc(0x08);
            a.str(1, 9, OFF_HANDLES + 4);

            // Spawn Worker 2 (LightSemaphore consumer, prio=0x24, Core 0)
            a.movImm(0, 0x24);
            a.mov32(1, entryAddrs[2]);
            a.mov32(2, DATA);
            a.mov32(3, DATA + 0xC000);
            a.movImm(4, 0);
            a.svc(0x08);
            a.str(1, 9, OFF_HANDLES + 8);

            // Main thread participates in LightLock contention (itersPerThread increments with yield inside lock!)
            a.movImm(10, itersPerThread);
            a.label("main_lock_loop");
            a.bl("light_lock");
            a.ldr(4, 9, OFF_COUNTER);
            // Yield while holding LightLock to force heavy contention from Workers 0 & 1!
            a.movImm(0, 0);
            a.movImm(1, 0);
            a.svc(0x0A); // SleepThread(0) yield
            a.addImm(4, 4, 1);
            a.str(4, 9, OFF_COUNTER);
            a.bl("light_unlock");
            a.subImm(10, 10, 1);
            a.cmpImm(10, 0);
            a.bCond(ArmAsm.COND_GT, "main_lock_loop");

            // Give consumers a slice to settle on CondVar wait, then publish payload & Broadcast (SIGNAL -1)
            a.movImm(0, 0);
            a.movImm(1, 0);
            a.svc(0x0A);
            a.mov32(4, 0xCAFE_BABE);
            a.str(4, 9, OFF_COND_DATA);
            a.movImm(4, 1);
            a.str(4, 9, OFF_COND_FLAG);
            a.ldr(0, 9, OFF_ARB);
            a.addImm(1, 9, OFF_COND_FLAG);
            a.movImm(2, 0);    // SIGNAL
            a.mvnImm(3, 0);    // -1 = broadcast (wake ALL waiting consumers!)
            a.svc(0x22);

            // Release 3 LightSemaphore permits one by one, yielding between each so consumer blocks & wakes cleanly
            a.movImm(10, 3);
            a.label("sem_rel_loop");
            a.bl("light_sem_release");
            a.movImm(0, 0);
            a.movImm(1, 0);
            a.svc(0x0A);
            a.subImm(10, 10, 1);
            a.cmpImm(10, 0);
            a.bCond(ArmAsm.COND_GT, "sem_rel_loop");

            // WaitSynchronizationN(waitAll=true) on all 3 worker thread handles to join them!
            a.mvnImm(0, 0);             // timeoutLo = -1
            a.addImm(1, 9, OFF_HANDLES); // handlesPtr
            a.movImm(2, 3);             // count = 3
            a.movImm(3, 1);             // waitAll = true
            a.mvnImm(4, 0);             // timeoutHi = -1
            a.svc(0x25);

            // Write completion magic & exit process
            a.mov32(4, 0xC701_0001);
            a.str(4, 9, OFF_MAGIC);
            a.svc(0x03); // ExitProcess

            // ---------------- WORKER 0 & WORKER 1 (Lock + CondVar Consumer) ----------------
            a.label("worker_lock_cond_0");
            entryAddrs[0] = a.pc();
            a.b("worker_lock_cond_body");

            a.label("worker_lock_cond_1");
            entryAddrs[1] = a.pc();

            a.label("worker_lock_cond_body");
            a.movReg(9, 0); // arg = DATA
            a.movImm(10, itersPerThread);
            a.label("w_lock_loop");
            a.bl("light_lock");
            a.ldr(4, 9, OFF_COUNTER);
            a.movImm(0, 0);
            a.movImm(1, 0);
            a.svc(0x0A); // yield inside critical section
            a.addImm(4, 4, 1);
            a.str(4, 9, OFF_COUNTER);
            a.bl("light_unlock");
            a.subImm(10, 10, 1);
            a.cmpImm(10, 0);
            a.bCond(ArmAsm.COND_GT, "w_lock_loop");

            // Wait on CondVar until DATA[OFF_COND_FLAG] >= 1
            a.label("w_cond_wait");
            a.ldr(4, 9, OFF_COND_FLAG);
            a.cmpImm(4, 1);
            a.bCond(ArmAsm.COND_GE, "w_cond_done");
            a.ldr(0, 9, OFF_ARB);
            a.addImm(1, 9, OFF_COND_FLAG);
            a.movImm(2, 1); // WAIT_IF_LESS_THAN
            a.movImm(3, 1);
            a.svc(0x22);
            a.b("w_cond_wait");

            a.label("w_cond_done");
            // Verify payload == 0xCAFE_BABE, then increment OFF_COND_SEEN under LightLock
            a.ldr(4, 9, OFF_COND_DATA);
            a.mov32(5, 0xCAFE_BABE);
            a.cmpReg(4, 5);
            a.bCond(ArmAsm.COND_NE, "w_exit");
            a.bl("light_lock");
            a.ldr(4, 9, OFF_COND_SEEN);
            a.addImm(4, 4, 1);
            a.str(4, 9, OFF_COND_SEEN);
            a.bl("light_unlock");
            a.label("w_exit");
            a.svc(0x09); // ExitThread

            // ---------------- WORKER 2 (LightSemaphore Consumer) ----------------
            a.label("worker_sem");
            entryAddrs[2] = a.pc();
            a.movReg(9, 0); // arg = DATA
            a.movImm(10, 3);
            a.label("w_sem_loop");
            // Acquire permit via DECREMENT_AND_WAIT_IF_LESS_THAN(arbiter, &sem, 2, 0)
            a.ldr(0, 9, OFF_ARB);
            a.addImm(1, 9, OFF_SEM);
            a.movImm(2, 2); // DECREMENT_AND_WAIT_IF_LESS_THAN
            a.movImm(3, 0);
            a.svc(0x22);
            a.ldr(4, 9, OFF_SEM_DONE);
            a.addImm(4, 4, 1);
            a.str(4, 9, OFF_SEM_DONE);
            a.subImm(10, 10, 1);
            a.cmpImm(10, 0);
            a.bCond(ArmAsm.COND_GT, "w_sem_loop");
            a.svc(0x09); // ExitThread

            // ---------------- HELPER: light_lock (uses r0..r3, r6..r8; preserves r9, r10, lr) ----------------
            a.label("light_lock");
            a.addImm(6, 9, OFF_LOCK);
            a.label("ll_try");
            a.ldrex(7, 6);
            a.cmpImm(7, 1);
            a.bCond(ArmAsm.COND_LT, "ll_wait");
            a.movImm(8, 0);
            a.strex(7, 8, 6);
            a.cmpImm(7, 0);
            a.bCond(ArmAsm.COND_NE, "ll_try");
            a.bx(14);
            a.label("ll_wait");
            a.ldr(0, 9, OFF_ARB);
            a.movReg(1, 6);
            a.movImm(2, 1); // WAIT_IF_LESS_THAN
            a.movImm(3, 1);
            a.svc(0x22);
            a.b("ll_try");

            // ---------------- HELPER: light_unlock ----------------
            a.label("light_unlock");
            a.movImm(6, 1);
            a.str(6, 9, OFF_LOCK);
            a.ldr(0, 9, OFF_ARB);
            a.addImm(1, 9, OFF_LOCK);
            a.movImm(2, 0); // SIGNAL
            a.movImm(3, 1); // wake 1 highest-priority waiter
            a.svc(0x22);
            a.bx(14);

            // ---------------- HELPER: light_sem_release (atomic ++sem, signal if old < 0) ----------------
            a.label("light_sem_release");
            a.addImm(6, 9, OFF_SEM);
            a.label("lsr_try");
            a.ldrex(7, 6);
            a.addImm(8, 7, 1);
            a.strex(0, 8, 6);
            a.cmpImm(0, 0);
            a.bCond(ArmAsm.COND_NE, "lsr_try");
            a.cmpImm(7, 0);
            a.bCond(ArmAsm.COND_GE, "lsr_done");
            a.ldr(0, 9, OFF_ARB);
            a.movReg(1, 6);
            a.movImm(2, 0); // SIGNAL
            a.movImm(3, 1);
            a.svc(0x22);
            a.label("lsr_done");
            a.bx(14);

            if (pass == 1) {
                return a.finish();
            }
        }
        throw new IllegalStateException();
    }

    // =========================================================================
    // TEST 3: True blocking (zero polling!) for WaitSync1/N, ReplyAndReceive,
    //         Events (OneShot/Sticky/Pulse), Timers, Mutex, Semaphore & SleepThread
    // =========================================================================
    @Test
    void trueBlockingWaitSyncEventsTimersMutexSemaphoreSleepAndReplyAndReceive(@TempDir Path temp) throws IOException {
        RomImage rom = build3dsx(temp, "kernel_objects.3dsx", 0xEAFF_FFFE); // b .
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            N3dsMemory mem = n3ds.memory();
            N3dsKernelHle kernel = n3ds.kernel();
            Arm11Cpu main = n3ds.arm11(0);
            mem.mapRange(0x0800_0000, 0x4000);

            // Spawn 2 workers with priorities 0x20 (high) and 0x30 (normal)
            int wHighHandle = svcCreateThread(n3ds, main, 0x20, N3dsMemory.CODE_BASE, 0, 0, 0);
            svcCreateThread(n3ds, main, 0x30, N3dsMemory.CODE_BASE, 0, 0, 0);
            Arm11Cpu wHigh = kernel.workerThread(0);
            Arm11Cpu wLow = kernel.workerThread(1);

            // --- 1) TRUE BLOCKING PROOF (ZERO POLLING!) + EVENT ONESHOT / STICKY / PULSE ---
            int evOneShot = svcCreateEvent(n3ds, main, 0);
            int evSticky = svcCreateEvent(n3ds, main, 1);
            int evPulse = svcCreateEvent(n3ds, main, 2);

            // Block wHigh and wLow on evOneShot with infinite timeout
            for (Arm11Cpu w : new Arm11Cpu[]{wHigh, wLow}) {
                w.setReg(0, evOneShot);
                w.setReg(2, -1);
                w.setReg(3, -1);
                kernel.handleSvc(w, 0x24);
                assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, w.threadState());
            }
            long wHighInstrBefore = wHigh.executedInstructions();
            long wLowInstrBefore = wLow.executedInstructions();
            int svcCountBefore = kernel.svcCount();

            // Run 5 full frames while main, wHigh & wLow are blocked -> MUST execute 0 instructions and 0 extra SVCs!
            int evHold = svcCreateEvent(n3ds, main, 0);
            main.setReg(0, evHold);
            main.setReg(2, -1);
            main.setReg(3, -1);
            kernel.handleSvc(main, 0x24);
            svcCountBefore = kernel.svcCount();
            for (int f = 0; f < 5; f++) {
                n3ds.runFrame();
            }
            assertEquals(wHighInstrBefore, wHigh.executedInstructions(), "Blocked thread must run 0 instructions (no polling)");
            assertEquals(wLowInstrBefore, wLow.executedInstructions(), "Blocked thread must run 0 instructions (no polling)");
            assertEquals(svcCountBefore, kernel.svcCount(), "Blocked threads must issue 0 polling SVCs across frames");
            main.setReg(0, evHold);
            kernel.handleSvc(main, 0x18); // SignalEvent(evHold) wakes main cleanly!

            // Signal ONESHOT event -> wakes ONLY wHigh (higher priority), auto-resets, wLow stays blocked!
            main.setReg(0, evOneShot);
            kernel.handleSvc(main, 0x18);
            assertEquals(Arm11Cpu.ThreadState.READY, wHigh.threadState(), "ONESHOT must wake highest-priority waiter");
            assertEquals(RESULT_SUCCESS, wHigh.reg(0));
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wLow.threadState(), "ONESHOT must auto-clear after waking 1 waiter");
            // Second signal wakes wLow
            main.setReg(0, evOneShot);
            kernel.handleSvc(main, 0x18);
            assertEquals(Arm11Cpu.ThreadState.READY, wLow.threadState());

            // STICKY event: wakes BOTH waiters and stays signaled until ClearEvent
            for (Arm11Cpu w : new Arm11Cpu[]{wHigh, wLow}) {
                w.setReg(0, evSticky);
                w.setReg(2, -1);
                w.setReg(3, -1);
                kernel.handleSvc(w, 0x24);
            }
            main.setReg(0, evSticky);
            kernel.handleSvc(main, 0x18);
            assertEquals(Arm11Cpu.ThreadState.READY, wHigh.threadState());
            assertEquals(Arm11Cpu.ThreadState.READY, wLow.threadState());
            // Still signaled for a subsequent WaitSync1(timeout=0)
            main.setReg(0, evSticky);
            main.setReg(2, 0);
            main.setReg(3, 0);
            kernel.handleSvc(main, 0x24);
            assertEquals(RESULT_SUCCESS, main.reg(0), "STICKY event must remain signaled until ClearEvent");
            main.setReg(0, evSticky);
            kernel.handleSvc(main, 0x19); // ClearEvent
            main.setReg(0, evSticky);
            main.setReg(2, 0);
            main.setReg(3, 0);
            kernel.handleSvc(main, 0x24);
            assertEquals(RESULT_TIMEOUT, main.reg(0), "Cleared STICKY event must time out on non-blocking wait");

            // PULSE event: wakes current waiter but does NOT latch
            wHigh.setReg(0, evPulse);
            wHigh.setReg(2, -1);
            wHigh.setReg(3, -1);
            kernel.handleSvc(wHigh, 0x24);
            main.setReg(0, evPulse);
            kernel.handleSvc(main, 0x18);
            assertEquals(Arm11Cpu.ThreadState.READY, wHigh.threadState());
            main.setReg(0, evPulse);
            main.setReg(2, 0);
            main.setReg(3, 0);
            kernel.handleSvc(main, 0x24);
            assertEquals(RESULT_TIMEOUT, main.reg(0), "PULSE event must not latch for future waiters");

            // --- 2) TIMERS (CreateTimer 0x1A, SetTimer 0x1B, CancelTimer 0x1C, ClearTimer 0x1D) ---
            int timer = svcCreateTimer(n3ds, main, 0); // ONESHOT reset timer
            long initialNs = 500_000L; // 0.5 ms (~134,062 ticks)
            long intervalNs = 500_000L;
            main.setReg(0, timer);
            main.setReg(2, (int) initialNs);
            main.setReg(3, 0);
            main.setReg(1, (int) intervalNs);
            main.setReg(4, 0);
            kernel.handleSvc(main, 0x1B); // SetTimer
            assertEquals(RESULT_SUCCESS, main.reg(0));

            wHigh.setReg(0, timer);
            wHigh.setReg(2, -1);
            wHigh.setReg(3, -1);
            kernel.handleSvc(wHigh, 0x24);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wHigh.threadState());

            kernel.advanceTicks(80_000L);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wHigh.threadState(), "Timer must not fire early");
            kernel.advanceTicks(80_000L); // total 160k > 134,062 -> fires!
            assertEquals(Arm11Cpu.ThreadState.READY, wHigh.threadState(), "Timer must wake waiter when deadline arrives");
            assertEquals(RESULT_SUCCESS, wHigh.reg(0));

            // Periodic firing: block again, advance another 140k ticks -> fires again!
            wHigh.setReg(0, timer);
            wHigh.setReg(2, -1);
            wHigh.setReg(3, -1);
            kernel.handleSvc(wHigh, 0x24);
            kernel.advanceTicks(140_000L);
            assertEquals(Arm11Cpu.ThreadState.READY, wHigh.threadState(), "Periodic timer must re-fire at interval");

            // CancelTimer + ClearTimer stops future firings
            main.setReg(0, timer);
            kernel.handleSvc(main, 0x1C); // CancelTimer
            main.setReg(0, timer);
            kernel.handleSvc(main, 0x1D); // ClearTimer
            wHigh.setReg(0, timer);
            wHigh.setReg(2, 500_000); // 0.5 ms timeout (~134k ticks)
            wHigh.setReg(3, 0);
            kernel.handleSvc(wHigh, 0x24);
            kernel.advanceTicks(500_000L);
            assertEquals(Arm11Cpu.ThreadState.READY, wHigh.threadState(), "Timed WaitSync on cancelled timer must wake via timeout");
            assertEquals(RESULT_TIMEOUT, wHigh.reg(0), "Cancelled timer must never fire (wakes with TIMEOUT, not SUCCESS)");

            // --- 3) MUTEX (initialLocked, recursive re-lock, priority handoff, auto-release on ExitThread + thread join) ---
            int mutex = svcCreateMutex(n3ds, main, true); // owned by main, count=1
            // Recursive re-lock by owner succeeds immediately (count -> 2)
            main.setReg(0, mutex);
            main.setReg(2, 0);
            main.setReg(3, 0);
            kernel.handleSvc(main, 0x24);
            assertEquals(RESULT_SUCCESS, main.reg(0), "Mutex owner must recursively re-acquire without blocking");

            // Both wLow and wHigh wait on mutex -> both block
            wLow.setReg(0, mutex);
            wLow.setReg(2, -1);
            wLow.setReg(3, -1);
            kernel.handleSvc(wLow, 0x24);
            wHigh.setReg(0, mutex);
            wHigh.setReg(2, -1);
            wHigh.setReg(3, -1);
            kernel.handleSvc(wHigh, 0x24);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wHigh.threadState());
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wLow.threadState());

            // First ReleaseMutex decrements recursive count 2 -> 1 (nobody wakes yet!)
            main.setReg(0, mutex);
            kernel.handleSvc(main, 0x14);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wHigh.threadState(), "Recursive mutex must stay locked until count reaches 0");

            // Second ReleaseMutex drops count 1 -> 0 -> hands ownership to wHigh (higher priority)!
            main.setReg(0, mutex);
            kernel.handleSvc(main, 0x14);
            assertEquals(Arm11Cpu.ThreadState.READY, wHigh.threadState(), "Mutex must hand off to highest-priority waiter");
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wLow.threadState(), "Lower-priority waiter must wait for wHigh");

            // Main joins wHigh via WaitSync1(wHighHandle), then wHigh calls ExitThread (0x09):
            // MUST both release mutex to wLow AND wake main's thread join!
            main.setReg(0, wHighHandle);
            main.setReg(2, -1);
            main.setReg(3, -1);
            kernel.handleSvc(main, 0x24);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, main.threadState());

            kernel.handleSvc(wHigh, 0x09); // ExitThread
            assertEquals(Arm11Cpu.ThreadState.TERMINATED, wHigh.threadState());
            assertEquals(Arm11Cpu.ThreadState.READY, wLow.threadState(), "ExitThread must auto-release owned mutexes");
            assertEquals(Arm11Cpu.ThreadState.READY, main.threadState(), "ExitThread must signal thread handle for joiners");

            // --- 4) SEMAPHORE (CreateSemaphore 0x15, ReleaseSemaphore 0x16 r1=handle, r2=count -> r1=prev) ---
            int sem = svcCreateSemaphore(n3ds, main, 0, 2);
            wLow.setReg(0, sem);
            wLow.setReg(2, -1);
            wLow.setReg(3, -1);
            kernel.handleSvc(wLow, 0x24);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wLow.threadState());

            // ReleaseSemaphore with releaseCount=2 -> prevCount=0, wakes wLow (consumes 1), leaves count=1
            main.setReg(1, sem);
            main.setReg(2, 2);
            kernel.handleSvc(main, 0x16);
            assertEquals(RESULT_SUCCESS, main.reg(0));
            assertEquals(0, main.reg(1), "ReleaseSemaphore must return previousCount=0 in r1");
            assertEquals(Arm11Cpu.ThreadState.READY, wLow.threadState());

            // Overflow check: current count=1, max=2, releasing +2 must fail with 0xD900_1BFA
            main.setReg(1, sem);
            main.setReg(2, 2);
            kernel.handleSvc(main, 0x16);
            assertEquals(0xD900_1BFA, main.reg(0), "ReleaseSemaphore overflow must return OutOfRange");
            assertEquals(1, main.reg(1));

            // --- 5) WaitSynchronizationN (waitAll=true + timeout) & ReplyAndReceive (0x4F) ---
            int evA = svcCreateEvent(n3ds, main, 1); // STICKY
            int evB = svcCreateEvent(n3ds, main, 1); // STICKY
            int listAddr = 0x0800_0200;
            mem.write32(listAddr, evA);
            mem.write32(listAddr + 4, evB);

            // wLow calls WaitSynchronizationN(waitAll=true, infinite)
            wLow.setReg(0, -1);
            wLow.setReg(1, listAddr);
            wLow.setReg(2, 2);
            wLow.setReg(3, 1); // waitAll = true
            wLow.setReg(4, -1);
            kernel.handleSvc(wLow, 0x25);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wLow.threadState());

            // Signal only evA -> wLow must STILL wait!
            main.setReg(0, evA);
            kernel.handleSvc(main, 0x18);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wLow.threadState(), "waitAll=true must remain blocked until ALL handles signal");

            // Signal evB -> NOW wLow wakes with r0=0!
            main.setReg(0, evB);
            kernel.handleSvc(main, 0x18);
            assertEquals(Arm11Cpu.ThreadState.READY, wLow.threadState());
            assertEquals(RESULT_SUCCESS, wLow.reg(0));

            // ReplyAndReceive (0x4F): replies to replyEv and blocks waiting on recvEv0/recvEv1
            int replyEv = svcCreateEvent(n3ds, main, 1);
            int recvEv0 = svcCreateEvent(n3ds, main, 0);
            int recvEv1 = svcCreateEvent(n3ds, main, 0);
            mem.write32(listAddr, recvEv0);
            mem.write32(listAddr + 4, recvEv1);
            wLow.setReg(1, listAddr);
            wLow.setReg(2, 2);
            wLow.setReg(3, replyEv);
            kernel.handleSvc(wLow, 0x4F);
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, wLow.threadState(), "ReplyAndReceive must block truly until a receive handle signals");
            // Verify replyEv WAS signaled by ReplyAndReceive!
            main.setReg(0, replyEv);
            main.setReg(2, 0);
            main.setReg(3, 0);
            kernel.handleSvc(main, 0x24);
            assertEquals(RESULT_SUCCESS, main.reg(0), "ReplyAndReceive must signal replyTarget");
            // Signal recvEv1 (index 1) -> wakes wLow with r0=0, r1=1!
            main.setReg(0, recvEv1);
            kernel.handleSvc(main, 0x18);
            assertEquals(Arm11Cpu.ThreadState.READY, wLow.threadState());
            assertEquals(RESULT_SUCCESS, wLow.reg(0));
            assertEquals(1, wLow.reg(1), "ReplyAndReceive must return matched handle index in r1");

            // --- 6) SleepThread (0x0A): ns=0 yields without blocking; ns>0 blocks until deadline ---
            main.setReg(0, 0);
            main.setReg(1, 0);
            kernel.handleSvc(main, 0x0A);
            assertEquals(Arm11Cpu.ThreadState.READY, main.threadState(), "SleepThread(0) yields without blocking");

            long sleepNs = 2_000_000L; // 2 ms (~536,247 ticks)
            wLow.setReg(0, (int) sleepNs);
            wLow.setReg(1, 0);
            kernel.handleSvc(wLow, 0x0A);
            assertEquals(Arm11Cpu.ThreadState.SLEEPING, wLow.threadState());
            kernel.advanceTicks(200_000L);
            assertEquals(Arm11Cpu.ThreadState.SLEEPING, wLow.threadState());
            kernel.advanceTicks(400_000L);
            assertEquals(Arm11Cpu.ThreadState.READY, wLow.threadState(), "SleepThread(ns>0) must wake when deadline passes");
        }
    }

    // =========================================================================
    // TEST 4: Priority-preemptive & core-affinity ARM11 scheduler (.3dsx)
    // =========================================================================
    @Test
    void priorityPreemptionAndCoreAffinityMultiThreaded3dsx(@TempDir Path temp) throws IOException {
        final int DATA = 0x0800_0000;
        final int OFF_HIGH_PRIO   = 0x00; // GetThreadPriority result from high-prio worker
        final int OFF_HIGH_PRIO2  = 0x04; // GetThreadPriority after SetThreadPriority(0x38)
        final int OFF_HIGH_CORE   = 0x08; // GetProcessorID on Core 0 worker
        final int OFF_CORE1_CORE  = 0x0C; // GetProcessorID on Core 1 worker (must be 1!)
        final int OFF_CORE1_IDEAL = 0x10; // GetThreadIdealProcessor on Core 1 worker (must be 1!)
        final int OFF_CORE1_MASK  = 0x14; // GetThreadAffinityMask byte (must be 0x2!)
        final int OFF_ANY_MASK    = 0x18; // GetThreadAffinityMask byte for procId=-1 (must be 0x3!)
        final int OFF_ORDER_FIRST = 0x1C; // first tag written into trace slot (high-prio=1 must preempt main=2!)
        final int OFF_ORDER_IDX   = 0x20;
        final int OFF_HANDLES     = 0x30;
        final int OFF_MAGIC       = 0x40;

        int[] code = buildSchedulerTestCode(DATA, OFF_HIGH_PRIO, OFF_HIGH_PRIO2, OFF_HIGH_CORE,
                OFF_CORE1_CORE, OFF_CORE1_IDEAL, OFF_CORE1_MASK, OFF_ANY_MASK,
                OFF_ORDER_FIRST, OFF_ORDER_IDX, OFF_HANDLES, OFF_MAGIC);

        RomImage rom = build3dsx(temp, "scheduler_affinity.3dsx", code);
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            N3dsMemory mem = n3ds.memory();
            mem.mapRange(DATA, 0x10000);
            for (int f = 0; f < 4; f++) {
                n3ds.runFrame();
                if (mem.read32(DATA + OFF_MAGIC) == 0x4D34_4F4B) break;
            }
            assertEquals(0x4D34_4F4B, mem.read32(DATA + OFF_MAGIC),
                    "Multi-threaded priority & affinity .3dsx test must finish cleanly");
            assertEquals(0x18, mem.read32(DATA + OFF_HIGH_PRIO),
                    "GetThreadPriority must return configured priority 0x18");
            assertEquals(0x38, mem.read32(DATA + OFF_HIGH_PRIO2),
                    "SetThreadPriority must update priority to 0x38");
            assertEquals(0, mem.read32(DATA + OFF_HIGH_CORE),
                    "Core 0 worker must report GetProcessorID() == 0");
            assertEquals(1, mem.read32(DATA + OFF_CORE1_CORE),
                    "Core 1 worker (procId=1) must execute on Core 1 and report GetProcessorID() == 1");
            assertEquals(1, mem.read32(DATA + OFF_CORE1_IDEAL),
                    "GetThreadIdealProcessor must report 1");
            assertEquals(0x2, mem.read8(DATA + OFF_CORE1_MASK),
                    "GetThreadAffinityMask for procId=1 must report bit 1 (0x2)");
            assertEquals(0x3, mem.read8(DATA + OFF_ANY_MASK),
                    "GetThreadAffinityMask for procId=-1 must report both cores (0x3)");
            assertEquals(1, mem.read32(DATA + OFF_ORDER_FIRST),
                    "Higher-priority thread (0x18) must preempt lower-priority main thread (0x30) immediately!");
        }
    }

    private static int[] buildSchedulerTestCode(
            int DATA, int OFF_HIGH_PRIO, int OFF_HIGH_PRIO2, int OFF_HIGH_CORE,
            int OFF_CORE1_CORE, int OFF_CORE1_IDEAL, int OFF_CORE1_MASK, int OFF_ANY_MASK,
            int OFF_ORDER_FIRST, int OFF_ORDER_IDX, int OFF_HANDLES, int OFF_MAGIC) {
        int[] entries = new int[3];
        for (int pass = 0; pass < 2; pass++) {
            ArmAsm a = new ArmAsm();
            a.mov32(9, DATA);
            a.movImm(0, 0);
            a.str(0, 9, OFF_ORDER_IDX);
            a.str(0, 9, OFF_ORDER_FIRST);
            a.str(0, 9, OFF_MAGIC);

            // Spawn Worker 0 (prio=0x18 < main 0x30, Core 0) -> MUST preempt main right after CreateThread!
            a.movImm(0, 0x18);
            a.mov32(1, entries[0]);
            a.mov32(2, DATA);
            a.mov32(3, DATA + 0x8000);
            a.movImm(4, 0);
            a.svc(0x08);
            a.str(1, 9, OFF_HANDLES);

            // Record main's tag (2) ONLY IF OFF_ORDER_IDX == 0 (if preempted, Worker 0 already wrote 1!)
            a.ldr(4, 9, OFF_ORDER_IDX);
            a.cmpImm(4, 0);
            a.bCond(ArmAsm.COND_NE, "skip_main_tag");
            a.movImm(5, 2);
            a.str(5, 9, OFF_ORDER_FIRST);
            a.movImm(5, 1);
            a.str(5, 9, OFF_ORDER_IDX);
            a.label("skip_main_tag");

            // Spawn Worker 1 (prio=0x28, Core 1)
            a.movImm(0, 0x28);
            a.mov32(1, entries[1]);
            a.mov32(2, DATA);
            a.mov32(3, DATA + 0xA000);
            a.movImm(4, 1);
            a.svc(0x08);
            a.str(1, 9, OFF_HANDLES + 4);

            // Spawn Worker 2 (prio=0x2C, procId=-1 = any core)
            a.movImm(0, 0x2C);
            a.mov32(1, entries[2]);
            a.mov32(2, DATA);
            a.mov32(3, DATA + 0xC000);
            a.mvnImm(4, 0); // -1 = any core
            a.svc(0x08);
            a.str(1, 9, OFF_HANDLES + 8);

            // Join all 3 workers via WaitSynchronizationN(waitAll=true)
            a.mvnImm(0, 0);
            a.addImm(1, 9, OFF_HANDLES);
            a.movImm(2, 3);
            a.movImm(3, 1);
            a.mvnImm(4, 0);
            a.svc(0x25);

            a.mov32(4, 0x4D34_4F4B); // "M4OK"
            a.str(4, 9, OFF_MAGIC);
            a.svc(0x03); // ExitProcess

            // ---- Worker 0: High-priority Core 0 thread ----
            entries[0] = a.pc();
            a.movReg(9, 0);
            // Record tag 1 if first
            a.ldr(4, 9, OFF_ORDER_IDX);
            a.cmpImm(4, 0);
            a.bCond(ArmAsm.COND_NE, "w0_after_tag");
            a.movImm(5, 1);
            a.str(5, 9, OFF_ORDER_FIRST);
            a.str(5, 9, OFF_ORDER_IDX);
            a.label("w0_after_tag");
            // GetThreadPriority(CUR_THREAD=0xFFFF8000)
            a.mov32(1, 0xFFFF_8000);
            a.svc(0x0B);
            a.str(1, 9, OFF_HIGH_PRIO);
            // SetThreadPriority(CUR_THREAD, 0x38)
            a.mov32(0, 0xFFFF_8000);
            a.movImm(1, 0x38);
            a.svc(0x0C);
            // Re-read GetThreadPriority
            a.mov32(1, 0xFFFF_8000);
            a.svc(0x0B);
            a.str(1, 9, OFF_HIGH_PRIO2);
            // GetProcessorID
            a.svc(0x11);
            a.str(0, 9, OFF_HIGH_CORE);
            a.svc(0x09);

            // ---- Worker 1: Core 1 thread ----
            entries[1] = a.pc();
            a.movReg(9, 0);
            a.svc(0x11); // GetProcessorID -> r0 (must be 1)
            a.str(0, 9, OFF_CORE1_CORE);
            a.mov32(1, 0xFFFF_8000);
            a.svc(0x0F); // GetThreadIdealProcessor -> r1 (must be 1)
            a.str(1, 9, OFF_CORE1_IDEAL);
            a.addImm(0, 9, OFF_CORE1_MASK);
            a.mov32(1, 0xFFFF_8000);
            a.movImm(2, 2);
            a.svc(0x0D); // GetThreadAffinityMask -> writes 0x02 at OFF_CORE1_MASK
            a.svc(0x09);

            // ---- Worker 2: Any-core thread (procId = -1) ----
            entries[2] = a.pc();
            a.movReg(9, 0);
            a.addImm(0, 9, OFF_ANY_MASK);
            a.mov32(1, 0xFFFF_8000);
            a.movImm(2, 2);
            a.svc(0x0D); // GetThreadAffinityMask -> writes 0x03 at OFF_ANY_MASK
            a.svc(0x09);

            if (pass == 1) {
                return a.finish();
            }
        }
        throw new IllegalStateException();
    }

    @Test
    void y2rConversionMasks16BitTransferGapAndWakesBlockedEventWaiter(@TempDir Path temp) throws IOException {
        RomImage rom = build3dsx(temp, "y2r_unit.3dsx", 0xEAFF_FFFE);
        try (N3dsConsole n3ds = new N3dsConsole(rom, temp)) {
            N3dsMemory mem = n3ds.memory();
            N3dsKernelHle kernel = n3ds.kernel();
            Arm11Cpu mainCpu = n3ds.arm11(0);
            svcCreateThread(n3ds, mainCpu, 0x30, N3dsMemory.CODE_BASE, 0, N3dsMemory.STACK_TOP - 0x4000, 0);
            Arm11Cpu waiter = kernel.workerThread(0);
            assertNotNull(waiter);

            // Connect to srv: (SVC 0x2D) and acquire y2r:u handle via GetServiceHandle (0x0005)
            int portStr = N3dsMemory.LINEAR_BASE + 0x8000;
            mem.mapRange(portStr, N3dsMemory.PAGE_SIZE);
            byte[] srvPort = "srv:\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            mem.writeBytes(portStr, srvPort, 0, srvPort.length);
            mainCpu.setReg(1, portStr);
            kernel.handleSvc(mainCpu, 0x2D);
            int srvHandle = mainCpu.reg(1);
            assertTrue(srvHandle > 0);

            int cmd = mainCpu.tlsAddress() + 0x80;
            mem.write32(cmd, 0x0005_0100);
            byte[] svcName = "y2r:u".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            mem.writeBytes(cmd + 4, svcName, 0, svcName.length);
            mem.write32(cmd + 12, svcName.length);
            mem.write32(cmd + 16, 0);
            mainCpu.setReg(0, srvHandle);
            kernel.handleSvc(mainCpu, 0x32);
            int y2rHandle = mem.read32(cmd + 12);
            assertTrue(y2rHandle > 0);

            // Fetch TransferEndEvent (0x000F), clear it, and block waiter thread on it
            mem.write32(cmd, 0x000F_0000);
            mainCpu.setReg(0, y2rHandle);
            kernel.handleSvc(mainCpu, 0x32);
            int endEv = mem.read32(cmd + 12);
            assertTrue(endEv > 0);

            mainCpu.setReg(0, endEv);
            kernel.handleSvc(mainCpu, 0x19); // ClearEvent
            waiter.setReg(0, endEv);
            waiter.setReg(1, -1);
            waiter.setReg(2, -1);
            kernel.handleSvc(waiter, 0x24); // WaitSynchronization1 -> blocks
            assertEquals(Arm11Cpu.ThreadState.WAITING_SYNC, waiter.threadState());

            // Prepare 16x8 YUV420 source planes padded to 32-byte stride (unit=16, gap=16 for Y; unit=8, gap=8 for U/V)
            // with neutral Y=16, U=128, V=128 in active pixels and 0x00 (bright green if mis-strided!) in gap bytes
            int yBase = N3dsMemory.LINEAR_BASE + 0x10000;
            int uBase = N3dsMemory.LINEAR_BASE + 0x11000;
            int vBase = N3dsMemory.LINEAR_BASE + 0x12000;
            int dstBase = N3dsMemory.LINEAR_BASE + 0x14000;
            mem.mapRange(yBase, 0x8000);
            for (int row = 0; row < 8; row++) {
                for (int col = 0; col < 16; col++) {
                    mem.write8(yBase + row * 32 + col, 16); // black luma
                }
            }
            for (int row = 0; row < 4; row++) {
                for (int col = 0; col < 8; col++) {
                    mem.write8(uBase + row * 16 + col, 128); // neutral chroma
                    mem.write8(vBase + row * 16 + col, 128);
                }
            }

            // Configure Y2R: YUV420_INDIV_8 (1), RGBA8 (0), rot=0, linear (0), 16x8, alpha=255
            int[][] cfgs = {
                    {0x0001_0040, 1}, {0x0003_0040, 0}, {0x0005_0040, 0}, {0x0007_0040, 0},
                    {0x001A_0040, 16}, {0x001C_0040, 8}, {0x0022_0040, 0xFF}
            };
            for (int[] c : cfgs) {
                mem.write32(cmd, c[0]);
                mem.write32(cmd + 4, c[1]);
                mainCpu.setReg(0, y2rHandle);
                kernel.handleSvc(mainCpu, 0x32);
            }
            // Pass upper-16-bit 0xFFFFxxxx stack garbage in transfer_unit and transfer_gap (matches real Pokemon X IPC!)
            mem.write32(cmd, 0x0010_0100);
            mem.write32(cmd + 4, yBase);
            mem.write32(cmd + 8, 16 * 8);
            mem.write32(cmd + 12, 0xFFFF_0010); // u16 unit=16
            mem.write32(cmd + 16, 0xFFFF_0010); // u16 gap=16
            mainCpu.setReg(0, y2rHandle);
            kernel.handleSvc(mainCpu, 0x32);

            mem.write32(cmd, 0x0011_0100);
            mem.write32(cmd + 4, uBase);
            mem.write32(cmd + 8, 8 * 4);
            mem.write32(cmd + 12, 0xFFFF_0008); // u16 unit=8
            mem.write32(cmd + 16, 0xFFFF_0008); // u16 gap=8
            mainCpu.setReg(0, y2rHandle);
            kernel.handleSvc(mainCpu, 0x32);

            mem.write32(cmd, 0x0012_0100);
            mem.write32(cmd + 4, vBase);
            mem.write32(cmd + 8, 8 * 4);
            mem.write32(cmd + 12, 0xFFFF_0008);
            mem.write32(cmd + 16, 0xFFFF_0008);
            mainCpu.setReg(0, y2rHandle);
            kernel.handleSvc(mainCpu, 0x32);

            mem.write32(cmd, 0x0018_0100);
            mem.write32(cmd + 4, dstBase);
            mem.write32(cmd + 8, 16 * 8 * 4);
            mem.write32(cmd + 12, 0xFFFF_0040); // u16 unit=64
            mem.write32(cmd + 16, 0xFFFF_0000); // u16 gap=0
            mainCpu.setReg(0, y2rHandle);
            kernel.handleSvc(mainCpu, 0x32);

            // StartConversion (0x0026) -> converts cleanly and wakes waiter
            mem.write32(cmd, 0x0026_0000);
            mainCpu.setReg(0, y2rHandle);
            kernel.handleSvc(mainCpu, 0x32);

            assertEquals(Arm11Cpu.ThreadState.READY, waiter.threadState(),
                    "y2r:u StartConversion must wake thread blocked on TransferEndEvent");
            for (int i = 0; i < 16 * 8; i++) {
                int rgba = mem.read32(dstBase + i * 4);
                // PICA200 RGBA8: byte0=A(0xFF), byte1=B(0), byte2=G(0), byte3=R(0) -> 0x000000FF (zero green stripes!)
                assertEquals(0x0000_00FF, rgba, "Pixel " + i + " must be clean black (no green gap corruption)");
            }
        }
    }

    @Test
    void pica200ImmediateModeVertexSubmissionRendersTriangleStrip() {
        N3dsMemory mem = new N3dsMemory();
        org.emu.n3ds.Pica200Gpu gpu = new org.emu.n3ds.Pica200Gpu(mem);
        int fbPhys = 0x1F00_0000;
        int fbVirt = 0x1800_0000;
        mem.mapRange(fbVirt, 64 * 64 * 4);

        // Build a PICA200 command list submitting a red full-screen 4-vertex TRI_STRIP via immediate mode (0x232=0xF)
        int cmdAddr = N3dsMemory.LINEAR_BASE + 0x20000;
        mem.mapRange(cmdAddr, 0x1000);
        int[] p = {cmdAddr};
        java.util.function.BiConsumer<Integer, Integer> emitReg = (reg, val) -> {
            mem.write32(p[0], val);
            mem.write32(p[0] + 4, (reg & 0xFFFF) | (0xF << 16));
            p[0] += 8;
        };
        emitReg.accept(0x11D, fbPhys >>> 3);                    // REG_COLOR_LOC
        emitReg.accept(0x11E, 64 | ((64 - 1) << 12));           // REG_FB_DIM (64x64)
        emitReg.accept(0x117, 0);                               // REG_COLOR_FORMAT = RGBA8
        emitReg.accept(0x041, org.emu.n3ds.Pica200Gpu.encodeFloat24(32.0f)); // viewport halfW
        emitReg.accept(0x043, org.emu.n3ds.Pica200Gpu.encodeFloat24(32.0f)); // viewport halfH
        emitReg.accept(0x068, 0);                               // viewport xy = (0, 0)
        emitReg.accept(0x25E, 1 << 8);                          // REG_PRIM_CONFIG = TRI_STRIP (1)
        emitReg.accept(0x242, 1);                               // 2 attributes per immediate vertex (pos + color)
        emitReg.accept(0x232, 0xF);                             // GPUREG_FIXEDATTRIB_INDEX = 0xF (immediate mode)

        float[][] quad = {
                {-1f, -1f, 0f, 1f}, {1f, 0f, 0f, 1f},
                { 1f, -1f, 0f, 1f}, {1f, 0f, 0f, 1f},
                {-1f,  1f, 0f, 1f}, {1f, 0f, 0f, 1f},
                { 1f,  1f, 0f, 1f}, {1f, 0f, 0f, 1f}
        };
        for (float[] attr : quad) {
            int fx = org.emu.n3ds.Pica200Gpu.encodeFloat24(attr[0]);
            int fy = org.emu.n3ds.Pica200Gpu.encodeFloat24(attr[1]);
            int fz = org.emu.n3ds.Pica200Gpu.encodeFloat24(attr[2]);
            int fw = org.emu.n3ds.Pica200Gpu.encodeFloat24(attr[3]);
            // Pack 4 float24s into 3 words (0x233, 0x234, 0x235): w0=[fw<<8 | fz>>16], w1=[fz<<16 | fy>>8], w2=[fy<<24 | fx]
            int w0 = ((fw & 0xFFFFFF) << 8) | ((fz >>> 16) & 0xFF);
            int w1 = ((fz & 0xFFFF) << 16) | ((fy >>> 8) & 0xFFFF);
            int w2 = ((fy & 0xFF) << 24) | (fx & 0xFFFFFF);
            emitReg.accept(0x233, w0);
            emitReg.accept(0x234, w1);
            emitReg.accept(0x235, w2);
        }
        emitReg.accept(0x245, 1); // GPUREG_PRIMITIVE_RESTART -> flush immediate draw

        gpu.submitCommandList(cmdAddr, p[0] - cmdAddr);
        assertEquals(1, gpu.drawCallCount(), "Immediate-mode quad must emit 1 draw call");
        assertEquals(2, gpu.trianglesDrawn(), "4-vertex TRI_STRIP must rasterize 2 triangles");
        // Verify center pixel (32, 32) is red (R=255, G=0, B=0, A=255 -> 0xFF0000FF in PICA RGBA8)
        int centerAddr = fbVirt + (32 * 64 + 32) * 4;
        int r = mem.read8(centerAddr + 3);
        int g = mem.read8(centerAddr + 2);
        int b = mem.read8(centerAddr + 1);
        assertTrue(r > 240 && g < 10 && b < 10,
                "Immediate-mode red quad must rasterize red center pixel (got R=" + r + " G=" + g + " B=" + b + ")");
    }
}
