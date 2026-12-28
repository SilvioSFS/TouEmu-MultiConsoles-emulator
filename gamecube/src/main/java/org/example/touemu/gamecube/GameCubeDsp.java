package org.example.touemu.gamecube;

import org.example.touemu.core.StateCodec;

import java.util.Arrays;

/**
 * Clean-room GameCube DSP interface and 16 MiB ARAM DMA controller (MMIO 0xCC005000..0xCC00503F)
 * per public YAGCD documentation. Allocates ARAM lazily on first transfer.
 */
public final class GameCubeDsp {
    public static final int ARAM_SIZE = 16 * 1024 * 1024;

    private byte[] aram;
    private int cpuMailboxHi;
    private int cpuMailboxLo;
    private int dspMailboxHi;
    private int dspMailboxLo;
    private int csr = 0x0001; // Reset bit set initially
    private int arSize = 0x0043; // 16 MiB internal ARAM
    private int arMode = 1;
    private int arRefresh = 0x009C;
    private int arDmaMmAddr;
    private int arDmaArAddr;
    private int arDmaCnt;
    private int aiDmaAddr;
    private int aiDmaCtrl;
    private int arDmaTransfers;
    private boolean iromParamPending;
    private boolean iromBootPending;
    private boolean axListAddrPending;
    private boolean pendingUcodeDspInt;
    private GameCubeAudio audio;

    public void attachAudio(GameCubeAudio audio) {
        this.audio = audio;
    }

    public void signalAiDmaInterrupt(GameCubeMemory mem) {
        csr |= 0x0008; // AIDINT
        updatePiIrq(mem);
    }

    /** Delivers deferred HLE ucode DSPINT (e.g. JAudio subframe completion) once per scheduler slice. */
    public void tickSlice(GameCubeMemory mem) {
        if (pendingUcodeDspInt) {
            pendingUcodeDspInt = false;
            if ((csr & 4) == 0 && (csr & 0x0100) != 0) {
                csr |= 0x0080; // DSPINT
                updatePiIrq(mem);
            }
        }
    }

    public boolean isInterruptActive() {
        boolean dspInt = (csr & 0x0080) != 0 && (csr & 0x0100) != 0;
        boolean arInt  = (csr & 0x0020) != 0 && (csr & 0x0040) != 0;
        boolean aidInt = (csr & 0x0008) != 0 && (csr & 0x0010) != 0;
        return dspInt || arInt || aidInt;
    }

    public void updatePiIrq(GameCubeMemory mem) {
        mem.setPiInterrupt(GameCubeMemory.PI_IRQ_DSP, isInterruptActive());
    }

    public void reset() {
        if (aram != null) Arrays.fill(aram, (byte) 0);
        cpuMailboxHi = cpuMailboxLo = 0;
        dspMailboxHi = dspMailboxLo = 0;
        csr = 0x0001;
        arSize = 0x0043;
        arMode = 1;
        arRefresh = 0x009C;
        arDmaMmAddr = arDmaArAddr = arDmaCnt = 0;
        aiDmaAddr = aiDmaCtrl = 0;
        arDmaTransfers = 0;
        iromParamPending = false;
        iromBootPending = false;
        axListAddrPending = false;
        pendingUcodeDspInt = false;
    }

    public int arDmaTransfers() { return arDmaTransfers; }

    void saveState(StateCodec.Writer w) {
        w.writeInt(cpuMailboxHi); w.writeInt(cpuMailboxLo);
        w.writeInt(dspMailboxHi); w.writeInt(dspMailboxLo);
        w.writeInt(csr); w.writeInt(arSize); w.writeInt(arMode); w.writeInt(arRefresh);
        w.writeInt(arDmaMmAddr); w.writeInt(arDmaArAddr); w.writeInt(arDmaCnt);
        w.writeInt(aiDmaAddr); w.writeInt(aiDmaCtrl); w.writeInt(arDmaTransfers);
        w.writeBoolean(aram != null);
        if (aram != null) w.writeSparseBytes(aram);
    }

    void loadState(StateCodec.Reader rd) {
        cpuMailboxHi = rd.readInt(); cpuMailboxLo = rd.readInt();
        dspMailboxHi = rd.readInt(); dspMailboxLo = rd.readInt();
        csr = rd.readInt(); arSize = rd.readInt(); arMode = rd.readInt(); arRefresh = rd.readInt();
        arDmaMmAddr = rd.readInt(); arDmaArAddr = rd.readInt(); arDmaCnt = rd.readInt();
        aiDmaAddr = rd.readInt(); aiDmaCtrl = rd.readInt(); arDmaTransfers = rd.readInt();
        if (rd.readBoolean()) {
            rd.readSparseBytes(ensureAram());
        } else if (aram != null) {
            Arrays.fill(aram, (byte) 0);
        }
    }

    public int read16(int reg) {
        return switch (reg & 0xFF) {
            case 0x00 -> cpuMailboxHi;
            case 0x02 -> cpuMailboxLo;
            case 0x04 -> dspMailboxHi;
            case 0x06 -> {
                int v = dspMailboxLo;
                dspMailboxHi &= ~0x8000; // Reading low word clears DSP-to-CPU mailbox pending bit
                yield v;
            }
            case 0x0A -> csr;
            case 0x12 -> arSize;
            case 0x16 -> arMode;
            case 0x1A -> arRefresh;
            case 0x20 -> (arDmaMmAddr >>> 16) & 0xFFFF;
            case 0x22 -> arDmaMmAddr & 0xFFFF;
            case 0x24 -> (arDmaArAddr >>> 16) & 0xFFFF;
            case 0x26 -> arDmaArAddr & 0xFFFF;
            case 0x28 -> (arDmaCnt >>> 16) & 0xFFFF;
            case 0x2A -> arDmaCnt & 0xFFFF;
            case 0x30 -> (aiDmaAddr >>> 16) & 0xFFFF;
            case 0x32 -> aiDmaAddr & 0xFFFF;
            case 0x36 -> aiDmaCtrl & 0xFFFF;
            case 0x3A -> audio == null ? 0 : audio.remainingDmaBlocks();
            default -> 0;
        };
    }

    public void write16(int reg, int value, GameCubeMemory mem) {
        int v = value & 0xFFFF;
        switch (reg & 0xFF) {
            case 0x00 -> cpuMailboxHi = v;
            case 0x02 -> {
                cpuMailboxLo = v;
                int mail = (cpuMailboxHi << 16) | cpuMailboxLo;
                // HLE acknowledge: clear CPU-to-DSP busy bit
                cpuMailboxHi &= ~0x8000;
                if (axListAddrPending) {
                    axListAddrPending = false;
                    if (audio != null) {
                        audio.processAxCommandList(mail);
                    }
                    dspMailboxHi = 0xDCD1;
                    dspMailboxLo = 0x0002; // AX task done
                    csr |= 0x0080;
                    updatePiIrq(mem);
                } else if (iromParamPending) {
                    // Second word (address/length/entry PC) of a 2-word IROM boot command
                    iromParamPending = false;
                    if (iromBootPending) {
                        iromBootPending = false;
                        // UCode booted! Post INIT_DONE ready mail (0xDCD10000) without forcing unsolicited DSPINT
                        // (MusyX / DSP libraries poll DSPCheckMailFromDSP or install their DSP handler right after boot).
                        dspMailboxHi = 0xDCD1;
                        dspMailboxLo = 0x0000;
                    }
                } else if ((mail & 0xFFFF_0000) == 0xBABE_0000) {
                    // Standard Nintendo AX HLE command-list header -> next mailbox word is MEM1 list address
                    axListAddrPending = true;
                } else if ((mail & 0xFFFE_0000) == 0x80F2_0000 || (mail & 0xFFFE_0000) == 0x80F4_0000) {
                    // First word of a 2-word Nintendo DSP IROM loader command (0x80F3A001, 0x80F4A001, ..., 0x80F3D001)
                    iromParamPending = true;
                    iromBootPending = (mail & 0xFFFF) == 0xD001;
                } else if (mail == 0xCDD1_0000 || mail == 0xCDD1_0001 || mail == 0xCDD1_0002 || mail == 0xCDD1_0003) {
                    // Standard AX/UCode resume/yield acknowledge -> reply ready
                    dspMailboxHi = 0xDCD1;
                    dspMailboxLo = 0x0000;
                    csr |= 0x0080;
                    updatePiIrq(mem);
                } else if ((csr & 4) == 0) {
                    // Running HLE ucode mail reply (JAudio / Zelda ucode):
                    // Post ready/sync mail and defer DSPINT to the next scheduler slice once AI DMA is active
                    // so high-priority JAudio threads never enter a synchronous IRQ storm.
                    if ((mail & 0xFFFF_0000) == 0xF355_0000) {
                        dspMailboxHi = 0xF355;
                        dspMailboxLo = mail & 0xFFFF;
                    } else {
                        dspMailboxHi = 0xDCD1;
                        dspMailboxLo = 0x0000;
                    }
                    if ((csr & 0x0100) != 0 && audio != null && audio.dmaCompletedTransfers() > 0) {
                        pendingUcodeDspInt = true;
                    }
                }
            }
            case 0x0A -> {
                // Writing 1 to bits 3, 5, 7 acknowledges AIDINT, ARINT, DSPINT.
                // Hardware auto-clears bit 0 (DSP_CSR_RES) and bit 11 (DSP_CSR_INIT) when reset/init finishes.
                int prev = csr;
                int ack = v & 0x00A8;
                csr = (csr & ~ack & ~0x0957) | (v & 0x0156);
                if ((v & 0x0801) != 0 || ((prev & 4) != 0 && (v & 4) == 0)) {
                    // DSP IROM boot/init ready mail (0x8071FEED per public YAGCD / Nintendo DSP IROM spec)
                    iromParamPending = false;
                    iromBootPending = false;
                    dspMailboxHi = 0x8071;
                    dspMailboxLo = 0xFEED;
                }
                updatePiIrq(mem);
            }
            case 0x12 -> arSize = v;
            case 0x16 -> arMode = v;
            case 0x1A -> arRefresh = v;
            case 0x20 -> arDmaMmAddr = (arDmaMmAddr & 0xFFFF) | (v << 16);
            case 0x22 -> arDmaMmAddr = (arDmaMmAddr & 0xFFFF_0000) | (v & 0xFFE0);
            case 0x24 -> arDmaArAddr = (arDmaArAddr & 0xFFFF) | (v << 16);
            case 0x26 -> arDmaArAddr = (arDmaArAddr & 0xFFFF_0000) | (v & 0xFFE0);
            case 0x28 -> arDmaCnt = (arDmaCnt & 0xFFFF) | (v << 16);
            case 0x2A -> {
                arDmaCnt = (arDmaCnt & 0xFFFF_0000) | (v & 0xFFE0);
                executeAramDma(mem);
            }
            case 0x30 -> {
                aiDmaAddr = (aiDmaAddr & 0xFFFF) | (v << 16);
                if (audio != null) audio.setAiDmaAddress(aiDmaAddr);
            }
            case 0x32 -> {
                aiDmaAddr = (aiDmaAddr & 0xFFFF_0000) | (v & 0xFFE0);
                if (audio != null) audio.setAiDmaAddress(aiDmaAddr);
            }
            case 0x36 -> {
                aiDmaCtrl = v;
                if (audio != null) audio.configureAiDma(aiDmaAddr, v);
            }
            default -> { }
        }
    }

    private void executeAramDma(GameCubeMemory mem) {
        boolean aramToMem = (arDmaCnt & 0x8000_0000) != 0;
        int len = arDmaCnt & 0x7FFF_FFE0;
        if (len <= 0) return;
        byte[] ram = ensureAram();
        int mm = arDmaMmAddr & 0x01FF_FFE0;
        int ar = arDmaArAddr & 0x00FF_FFE0;
        int count = Math.min(len, Math.min(GameCubeMemory.MEM1_SIZE - mm, ARAM_SIZE - ar));
        if (count > 0) {
            if (aramToMem) {
                for (int i = 0; i < count; i++) mem.write8(0x8000_0000 | (mm + i), ram[ar + i]);
            } else {
                for (int i = 0; i < count; i++) ram[ar + i] = (byte) mem.read8(0x8000_0000 | (mm + i));
            }
            arDmaTransfers++;
        }
        arDmaCnt &= 0x8000_0000; // Remaining length = 0
        csr |= 0x0020;           // ARINT
        updatePiIrq(mem);
    }

    public byte readAramByte(int offset) {
        if (aram == null || offset < 0 || offset >= ARAM_SIZE) return 0;
        return aram[offset];
    }

    public void writeAramByte(int offset, byte value) {
        if (offset < 0 || offset >= ARAM_SIZE) return;
        ensureAram()[offset] = value;
    }

    private byte[] ensureAram() {
        if (aram == null) aram = new byte[ARAM_SIZE];
        return aram;
    }
}
