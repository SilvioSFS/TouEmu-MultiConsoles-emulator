// SPDX-License-Identifier: MIT
package org.emu.nds;

import org.emu.core.BootRom;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Direct boot of a DS cartridge. Only the console's private copy is modified. */
final class DsSecureArea {
    private static final int END = 0x8000;
    private static final int ENCRYPTED_BYTES = 0x800;
    private static final long ID = 0x6a624f7972636e65L; // "encryObj", little endian
    private static final long VERIFIED = 0xe7ffdeffe7ffdeffL;

    private DsSecureArea() {}

    static String prepare(byte[] cart, BootRom arm7) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(cart).order(ByteOrder.LITTLE_ENDIAN);
        int start = data.getInt(0x20);
        String plain = "Inicialização direta experimental sem área segura criptografada.";
        if (start < 0x4000 || start >= END) return plain;
        int expected = data.getShort(0x6c) & 0xffff;
        if (cart.length < start + ENCRYPTED_BYTES || start + ENCRYPTED_BYTES > END) {
            if (expected == 0) return plain; // Small homebrew image without a secure area.
            throw new IOException("Área segura incompleta. Confira o tamanho do cartucho do DS.");
        }
        long marker = data.getLong(start);
        if (marker == VERIFIED || marker == ID) {
            if (marker == ID) data.putLong(start, VERIFIED);
            return "Inicialização direta experimental com área segura já decifrada.";
        }
        if (empty(cart, start)) return plain;
        // Homebrew can place normal ARM9 code at 0x4000 without declaring a secure CRC.
        if (expected != 0 && (cart.length < END || checksum(cart, start) != expected)) {
            throw new IOException("A verificação da área segura falhou. Confira a integridade do cartucho do DS.");
        }
        if (arm7.status() != BootRom.Status.LOADED) {
            if (expected == 0) return plain;
            String reason = arm7.status() == BootRom.Status.INVALID_SIZE
                    ? " tem tamanho inválido de " + arm7.actualBytes() + " bytes" : " não está disponível";
            throw new IOException("Este cartucho precisa da BIOS ARM7. " + arm7.path().orElseThrow() + reason
                    + ". Selecione a pasta da BIOS de 16384 bytes em Arquivo > BIOS.");
        }
        Key1 key = new Key1(arm7.bytes().orElseThrow(), data.getInt(0x0c));
        long first = key.decrypt(marker);
        key.levelThree();
        if (key.decrypt(first) != ID) {
            if (expected == 0) return plain;
            throw new IOException("Não foi possível decifrar a área segura. Confira a BIOS ARM7 em "
                    + arm7.path().orElseThrow() + " e a versão do cartucho do DS.");
        }
        data.putLong(start, VERIFIED);
        for (int i = start + 8; i < start + ENCRYPTED_BYTES; i += 8) {
            data.putLong(i, key.decrypt(data.getLong(i)));
        }
        return "Inicialização direta experimental com área segura decifrada pela BIOS ARM7.";
    }

    private static boolean empty(byte[] cart, int start) {
        for (int i = start; i < start + ENCRYPTED_BYTES; i++) if (cart[i] != 0) return false;
        return true;
    }

    private static int checksum(byte[] cart, int start) {
        int crc = 0xffff;
        for (int i = start; i < END; i++) {
            crc ^= cart[i] & 255;
            for (int bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0xa001);
        }
        return crc;
    }

    /** Cartridge KEY1 variant described by GBATEK, with the table supplied by the user's ARM7 BIOS. */
    private static final class Key1 {
        private final int[] table = new int[18 + 4 * 256];
        private int a, b, c;

        Key1(byte[] bios, int gameCode) {
            ByteBuffer tableBytes = ByteBuffer.wrap(bios).order(ByteOrder.LITTLE_ENDIAN);
            tableBytes.position(0x30);
            tableBytes.asIntBuffer().get(table);
            a = gameCode;
            b = gameCode >>> 1;
            c = gameCode << 1;
            expand();
            expand();
        }

        void levelThree() {
            b <<= 1;
            c >>>= 1;
            expand();
        }

        private void expand() {
            long upper = transform(pair(c, b), false);
            c = (int) (upper >>> 32);
            long lower = transform(pair((int) upper, a), false);
            b = (int) (lower >>> 32);
            a = (int) lower;
            for (int i = 0; i < 18; i++) table[i] ^= Integer.reverseBytes((i & 1) == 0 ? a : b);
            long block = 0;
            for (int i = 0; i < table.length; i += 2) {
                block = transform(block, false);
                table[i] = (int) (block >>> 32);
                table[i + 1] = (int) block;
            }
        }

        long decrypt(long block) {
            return transform(block, true);
        }

        private long transform(long block, boolean reverse) {
            int left = (int) (block >>> 32), right = (int) block;
            for (int round = 0; round < 16; round++) {
                int word = left ^ table[reverse ? 17 - round : round];
                int f = table[18 + (word >>> 24)] + table[274 + ((word >>> 16) & 255)];
                f ^= table[530 + ((word >>> 8) & 255)];
                left = right ^ (f + table[786 + (word & 255)]);
                right = word;
            }
            return pair(right ^ table[reverse ? 0 : 17], left ^ table[reverse ? 1 : 16]);
        }

        private static long pair(int high, int low) {
            return ((long) high << 32) | Integer.toUnsignedLong(low);
        }
    }
}
