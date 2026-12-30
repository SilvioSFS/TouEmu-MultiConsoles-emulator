// SPDX-License-Identifier: MIT
package org.emu.core;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.CRC32;

/** Compact, deterministic binary codec with 4 KiB sparse-page encoding for console snapshots. */
public final class StateCodec {
    private static final int BYTE_PAGE = 4096;
    private static final int WORD_PAGE = 1024;
    private static final VarHandle LE_SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private StateCodec() {}

    public static final class Writer {
        private byte[] buf;
        private int pos;

        public Writer(int magic, int version) {
            this(magic, version, 65536);
        }

        public Writer(int magic, int version, int initialCapacity) {
            buf = new byte[Math.max(256, initialCapacity)];
            writeInt(magic);
            writeInt(version);
        }

        private void ensure(int extra) {
            int needed = pos + extra;
            if (needed <= buf.length) return;
            int next = buf.length;
            while (next < needed) next = Math.max(next << 1, needed);
            buf = Arrays.copyOf(buf, next);
        }

        public void writeBoolean(boolean value) {
            ensure(1);
            buf[pos++] = (byte) (value ? 1 : 0);
        }

        public void writeByte(int value) {
            ensure(1);
            buf[pos++] = (byte) value;
        }

        public void writeShort(int value) {
            ensure(2);
            LE_SHORT.set(buf, pos, (short) value);
            pos += 2;
        }

        public void writeInt(int value) {
            ensure(4);
            LE_INT.set(buf, pos, value);
            pos += 4;
        }

        public void writeLong(long value) {
            ensure(8);
            LE_LONG.set(buf, pos, value);
            pos += 8;
        }

        public void writeFloat(float value) {
            writeInt(Float.floatToRawIntBits(value));
        }

        public void writeDouble(double value) {
            writeLong(Double.doubleToRawLongBits(value));
        }

        public void writeBooleans(boolean[] values) {
            ensure(values.length);
            for (boolean value : values) buf[pos++] = (byte) (value ? 1 : 0);
        }

        public void writeBytes(byte[] values) {
            writeBytes(values, 0, values.length);
        }

        public void writeBytes(byte[] values, int offset, int length) {
            ensure(length);
            System.arraycopy(values, offset, buf, pos, length);
            pos += length;
        }

        public void writeShorts(short[] values) {
            ensure(values.length * 2);
            for (short value : values) {
                LE_SHORT.set(buf, pos, value);
                pos += 2;
            }
        }

        public void writeInts(int[] values) {
            ensure(values.length * 4);
            for (int value : values) {
                LE_INT.set(buf, pos, value);
                pos += 4;
            }
        }

        public void writeFloats(float[] values) {
            ensure(values.length * 4);
            for (float value : values) {
                LE_INT.set(buf, pos, Float.floatToRawIntBits(value));
                pos += 4;
            }
        }

        public void writeLongs(long[] values) {
            ensure(values.length * 8);
            for (long value : values) {
                LE_LONG.set(buf, pos, value);
                pos += 8;
            }
        }

        public void writeDoubles(double[] values) {
            ensure(values.length * 8);
            for (double value : values) {
                LE_LONG.set(buf, pos, Double.doubleToRawLongBits(value));
                pos += 8;
            }
        }

        /** Write a byte array omitting all-zero 4 KiB pages. */
        public void writeSparseBytes(byte[] data) {
            int len = data.length;
            writeInt(len);
            if (len == 0) return;
            int pages = (len + BYTE_PAGE - 1) >>> 12;
            int maskBytes = (pages + 7) >>> 3;
            ensure(maskBytes);
            int maskStart = pos;
            Arrays.fill(buf, maskStart, maskStart + maskBytes, (byte) 0);
            pos += maskBytes;
            for (int page = 0; page < pages; page++) {
                int off = page << 12;
                int end = Math.min(off + BYTE_PAGE, len);
                if (!allZeroBytes(data, off, end)) {
                    buf[maskStart + (page >>> 3)] |= (byte) (1 << (page & 7));
                    writeBytes(data, off, end - off);
                }
            }
        }

        /** Write an int array omitting 1024-int (4 KiB) pages filled with {@code defaultValue}. */
        public void writeSparseInts(int[] data, int defaultValue) {
            int len = data.length;
            writeInt(len);
            if (len == 0) return;
            int pages = (len + WORD_PAGE - 1) >>> 10;
            int maskBytes = (pages + 7) >>> 3;
            ensure(maskBytes);
            int maskStart = pos;
            Arrays.fill(buf, maskStart, maskStart + maskBytes, (byte) 0);
            pos += maskBytes;
            for (int page = 0; page < pages; page++) {
                int off = page << 10;
                int end = Math.min(off + WORD_PAGE, len);
                if (!allEqualInts(data, off, end, defaultValue)) {
                    buf[maskStart + (page >>> 3)] |= (byte) (1 << (page & 7));
                    int count = end - off;
                    ensure(count * 4);
                    for (int i = off; i < end; i++) {
                        LE_INT.set(buf, pos, data[i]);
                        pos += 4;
                    }
                }
            }
        }

        public void writeSparseInts(int[] data) {
            writeSparseInts(data, 0);
        }

        /** Write a float array omitting 1024-float (4 KiB) pages matching {@code defaultValue}'s raw bits. */
        public void writeSparseFloats(float[] data, float defaultValue) {
            int len = data.length;
            int defaultBits = Float.floatToRawIntBits(defaultValue);
            writeInt(len);
            if (len == 0) return;
            int pages = (len + WORD_PAGE - 1) >>> 10;
            int maskBytes = (pages + 7) >>> 3;
            ensure(maskBytes);
            int maskStart = pos;
            Arrays.fill(buf, maskStart, maskStart + maskBytes, (byte) 0);
            pos += maskBytes;
            for (int page = 0; page < pages; page++) {
                int off = page << 10;
                int end = Math.min(off + WORD_PAGE, len);
                if (!allEqualFloats(data, off, end, defaultBits)) {
                    buf[maskStart + (page >>> 3)] |= (byte) (1 << (page & 7));
                    int count = end - off;
                    ensure(count * 4);
                    for (int i = off; i < end; i++) {
                        LE_INT.set(buf, pos, Float.floatToRawIntBits(data[i]));
                        pos += 4;
                    }
                }
            }
        }

        public byte[] toByteArray() {
            CRC32 crc = new CRC32();
            crc.update(buf, 0, pos);
            int checksum = (int) crc.getValue();
            byte[] out = Arrays.copyOf(buf, pos + 4);
            LE_INT.set(out, pos, checksum);
            return out;
        }

        private static boolean allZeroBytes(byte[] data, int off, int end) {
            int i = off;
            int limit = end - 7;
            while (i < limit) {
                if ((long) LE_LONG.get(data, i) != 0L) return false;
                i += 8;
            }
            while (i < end) {
                if (data[i++] != 0) return false;
            }
            return true;
        }

        private static boolean allEqualInts(int[] data, int off, int end, int value) {
            for (int i = off; i < end; i++) {
                if (data[i] != value) return false;
            }
            return true;
        }

        private static boolean allEqualFloats(float[] data, int off, int end, int bits) {
            for (int i = off; i < end; i++) {
                if (Float.floatToRawIntBits(data[i]) != bits) return false;
            }
            return true;
        }
    }

    public static final class Reader {
        private final byte[] buf;
        private final int limit;
        private int pos;

        public Reader(byte[] data, int expectedMagic, int expectedVersion) {
            if (data == null || data.length < 12) {
                throw new IllegalArgumentException("Estado salvo inválido ou truncado.");
            }
            this.buf = data;
            this.limit = data.length - 4;
            int magic = readInt();
            int version = readInt();
            if (magic != expectedMagic || version != expectedVersion) {
                throw new IllegalArgumentException("Estado salvo incompatível com este console ou versão.");
            }
            CRC32 crc = new CRC32();
            crc.update(data, 0, limit);
            int expectedCrc = (int) LE_INT.get(data, limit);
            if ((int) crc.getValue() != expectedCrc) {
                throw new IllegalArgumentException("Estado salvo corrompido ou truncado.");
            }
        }

        private void require(int count) {
            if (count < 0 || pos + count > limit) {
                throw new IllegalArgumentException("Estado salvo truncado ou corrompido.");
            }
        }

        public boolean readBoolean() {
            require(1);
            int b = buf[pos++] & 0xff;
            if (b > 1) throw new IllegalArgumentException("Valor booleano inválido no estado salvo.");
            return b != 0;
        }

        public byte readByte() {
            require(1);
            return buf[pos++];
        }

        public short readShort() {
            require(2);
            short value = (short) LE_SHORT.get(buf, pos);
            pos += 2;
            return value;
        }

        public int readInt() {
            require(4);
            int value = (int) LE_INT.get(buf, pos);
            pos += 4;
            return value;
        }

        public long readLong() {
            require(8);
            long value = (long) LE_LONG.get(buf, pos);
            pos += 8;
            return value;
        }

        public float readFloat() {
            return Float.intBitsToFloat(readInt());
        }

        public double readDouble() {
            return Double.longBitsToDouble(readLong());
        }

        public void readBooleans(boolean[] dest) {
            require(dest.length);
            for (int i = 0; i < dest.length; i++) {
                int b = buf[pos++] & 0xff;
                if (b > 1) throw new IllegalArgumentException("Valor booleano inválido no estado salvo.");
                dest[i] = b != 0;
            }
        }

        public void readBytes(byte[] dest) {
            readBytes(dest, 0, dest.length);
        }

        public void readBytes(byte[] dest, int offset, int length) {
            require(length);
            System.arraycopy(buf, pos, dest, offset, length);
            pos += length;
        }

        public void readShorts(short[] dest) {
            require(dest.length * 2);
            for (int i = 0; i < dest.length; i++) {
                dest[i] = (short) LE_SHORT.get(buf, pos);
                pos += 2;
            }
        }

        public void readInts(int[] dest) {
            require(dest.length * 4);
            for (int i = 0; i < dest.length; i++) {
                dest[i] = (int) LE_INT.get(buf, pos);
                pos += 4;
            }
        }

        public void readFloats(float[] dest) {
            require(dest.length * 4);
            for (int i = 0; i < dest.length; i++) {
                dest[i] = Float.intBitsToFloat((int) LE_INT.get(buf, pos));
                pos += 4;
            }
        }

        public void readLongs(long[] dest) {
            require(dest.length * 8);
            for (int i = 0; i < dest.length; i++) {
                dest[i] = (long) LE_LONG.get(buf, pos);
                pos += 8;
            }
        }

        public void readDoubles(double[] dest) {
            require(dest.length * 8);
            for (int i = 0; i < dest.length; i++) {
                dest[i] = Double.longBitsToDouble((long) LE_LONG.get(buf, pos));
                pos += 8;
            }
        }

        public void readSparseBytes(byte[] dest) {
            int len = readInt();
            if (len != dest.length) {
                throw new IllegalArgumentException("Tamanho incompatível no estado salvo (" + len + " != " + dest.length + ").");
            }
            readSparseBytesInto(dest, len);
        }

        public byte[] readSparseBytesSized(int maxLength) {
            int len = readInt();
            if (len < 0 || len > maxLength) {
                throw new IllegalArgumentException("Tamanho de bloco inválido no estado salvo: " + len);
            }
            byte[] dest = new byte[len];
            readSparseBytesInto(dest, len);
            return dest;
        }

        private void readSparseBytesInto(byte[] dest, int len) {
            if (len == 0) return;
            int pages = (len + BYTE_PAGE - 1) >>> 12;
            int maskBytes = (pages + 7) >>> 3;
            require(maskBytes);
            int maskStart = pos;
            pos += maskBytes;
            for (int page = 0; page < pages; page++) {
                int off = page << 12;
                int end = Math.min(off + BYTE_PAGE, len);
                boolean present = (buf[maskStart + (page >>> 3)] & (1 << (page & 7))) != 0;
                if (present) {
                    readBytes(dest, off, end - off);
                } else {
                    Arrays.fill(dest, off, end, (byte) 0);
                }
            }
        }

        public void readSparseInts(int[] dest, int defaultValue) {
            int len = readInt();
            if (len != dest.length) {
                throw new IllegalArgumentException("Tamanho incompatível no estado salvo (" + len + " != " + dest.length + ").");
            }
            if (len == 0) return;
            int pages = (len + WORD_PAGE - 1) >>> 10;
            int maskBytes = (pages + 7) >>> 3;
            require(maskBytes);
            int maskStart = pos;
            pos += maskBytes;
            for (int page = 0; page < pages; page++) {
                int off = page << 10;
                int end = Math.min(off + WORD_PAGE, len);
                boolean present = (buf[maskStart + (page >>> 3)] & (1 << (page & 7))) != 0;
                if (present) {
                    int count = end - off;
                    require(count * 4);
                    for (int i = off; i < end; i++) {
                        dest[i] = (int) LE_INT.get(buf, pos);
                        pos += 4;
                    }
                } else {
                    Arrays.fill(dest, off, end, defaultValue);
                }
            }
        }

        public void readSparseInts(int[] dest) {
            readSparseInts(dest, 0);
        }

        public void readSparseFloats(float[] dest, float defaultValue) {
            int len = readInt();
            if (len != dest.length) {
                throw new IllegalArgumentException("Tamanho incompatível no estado salvo (" + len + " != " + dest.length + ").");
            }
            if (len == 0) return;
            int pages = (len + WORD_PAGE - 1) >>> 10;
            int maskBytes = (pages + 7) >>> 3;
            require(maskBytes);
            int maskStart = pos;
            pos += maskBytes;
            for (int page = 0; page < pages; page++) {
                int off = page << 10;
                int end = Math.min(off + WORD_PAGE, len);
                boolean present = (buf[maskStart + (page >>> 3)] & (1 << (page & 7))) != 0;
                if (present) {
                    int count = end - off;
                    require(count * 4);
                    for (int i = off; i < end; i++) {
                        dest[i] = Float.intBitsToFloat((int) LE_INT.get(buf, pos));
                        pos += 4;
                    }
                } else {
                    Arrays.fill(dest, off, end, defaultValue);
                }
            }
        }

        public void finish() {
            if (pos != limit) {
                throw new IllegalArgumentException("Dados extras inesperados no estado salvo.");
            }
        }
    }
}
