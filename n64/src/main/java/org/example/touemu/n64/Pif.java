package org.example.touemu.n64;

import java.util.Arrays;

/** Executes bounded controller transactions in the PIF RAM command buffer. */
final class Pif {
    private static final int CONTROL = 63;
    private final N64Controller[] ports = new N64Controller[4];

    Pif() {
        Arrays.setAll(ports, ignored -> new N64Controller());
        ports[0].setConnected(true);
    }

    N64Controller port(int index) { return ports[index]; }

    void reset() {
        for (N64Controller port : ports) port.stopRumble();
    }

    void execute(byte[] ram) {
        if ((ram[CONTROL] & 1) == 0) return;
        int channel = 0;
        int offset = 0;
        while (offset < CONTROL) {
            int send = ram[offset] & 255;
            if (send == 0xfe) break;
            if (send == 0xff) {
                offset++;
                continue;
            }
            if (send == 0 || send == 0xfd) {
                channel++;
                offset++;
                continue;
            }
            int tx = send & 63;
            if (tx == 0 || offset + 1 >= CONTROL) break;
            int receive = (ram[offset + 1] & 63);
            int command = offset + 2;
            int reply = command + tx;
            if (reply + receive > CONTROL) break;
            if (channel >= ports.length || !ports[channel].execute(ram, command, tx, reply, receive)) {
                ram[offset + 1] = (byte) (receive | 128);
            } else {
                ram[offset + 1] = (byte) receive;
            }
            channel++;
            offset = reply + receive;
        }
        ram[CONTROL] &= ~1;
    }
}
