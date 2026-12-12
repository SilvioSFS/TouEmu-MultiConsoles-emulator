package org.example.touemu.n64;

import org.example.touemu.core.BootRom;
import org.example.touemu.core.ConsoleType;
import org.example.touemu.core.ExperimentalConsole;
import org.example.touemu.core.ExperimentalAudio;
import org.example.touemu.core.Input;
import org.example.touemu.core.RomImage;

import java.io.IOException;
import java.nio.file.Path;

public final class N64Console extends ExperimentalConsole {
    private N64Memory memory;
    private MipsCpu cpu;
    private final BootRom pifRom;

    public N64Console(RomImage rom, Path directory) throws IOException {
        super(rom, ConsoleType.N64, 320, 240);
        pifRom = BootRom.load(directory.resolve("pif.rom"), 1984);
    }

    public N64Controller port(int number) {
        if (number < 1 || number > 4) throw new IllegalArgumentException("Porta de controle inválida.");
        if (memory == null) reset();
        return memory.pif.port(number - 1);
    }

    @Override public Input input() { return port(1); }
    @Override public Input secondInput() { return port(2); }
    @Override public boolean rumbleActive() { return port(1).rumbling(); }
    @Override public byte[] batteryData() {
        if (memory == null) reset();
        return memory.batteryData();
    }
    @Override public void restoreBatteryData(byte[] data) {
        if (memory == null) reset();
        memory.restoreBatteryData(data);
    }
    @Override protected int batterySize() { return N64Memory.BATTERY_SIZE; }

    @Override public BootRom bootRom() { return pifRom; }

    /** Copies the cartridge boot block to SP DMEM without executing the PIF ROM. */
    @Override
    public void reset() {
        if (memory == null) {
            memory = new N64Memory(rom().bytes());
            cpu = new MipsCpu(memory);
        }
        memory.reset();
        cpu.reset();
    }

    @Override
    public int step() {
        if (cpu == null) reset();
        return cpu.step();
    }

    @Override
    public int read8(int address) {
        if (cpu == null) reset();
        return (int) cpu.read(address, 1);
    }

    @Override
    public void write8(int address, int value) {
        if (cpu == null) reset();
        cpu.write(address, 1, value);
    }

    @Override
    public void copyArgbTo(int[] destination) {
        if (memory == null) {
            super.copyArgbTo(destination);
        } else memory.video.copyArgbTo(destination);
    }

    @Override
    public ExperimentalAudio audio() {
        if (cpu == null) reset();
        return memory.audio;
    }

    @Override
    public String firmwareSummary() {
        return "PIF ROM opcional: " + firmwareStatus(pifRom)
                + "\nBoot HLE experimental carrega o bloco inicial do cartucho."
                + "\nA prévia de vídeo permite avançar instruções manualmente.";
    }
}
