// SPDX-License-Identifier: MIT
package org.emu.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Clean-room, zero-dependency JVM bytecode (.class v61 / Java 17) emitter and hidden-class loader
 * for TouEmu's dynamic CPU recompilers (PowerPC Gekko, ARM11, MIPS R4300i, DS ARM9/ARM7).
 *
 * <p>Implements the public Java Virtual Machine Specification (JVMS §4) directly and loads compiled
 * basic blocks via {@link MethodHandles.Lookup#defineHiddenClass} so HotSpot C2 compiles guest CPU
 * blocks into native machine code. On Android (ART/Dalvik) or when {@code -Dtouemu.jit=false},
 * {@link #isJitSupported()} returns {@code false} and CPUs fall back cleanly to their cached
 * basic-block interpreter.
 */
public final class JvmBytecodeEmitter {
    // Verification types for StackMapTable FULL_FRAME (JVMS §4.7.4)
    public static final int ITEM_TOP = 0;
    public static final int ITEM_INTEGER = 1;
    public static final int ITEM_FLOAT = 2;
    public static final int ITEM_DOUBLE = 3;
    public static final int ITEM_LONG = 4;
    public static final int ITEM_NULL = 5;
    public static final int ITEM_OBJECT = 7;

    // JVM Opcodes (JVMS §6.5)
    public static final int OP_ACONST_NULL = 0x01;
    public static final int OP_ICONST_M1 = 0x02;
    public static final int OP_ICONST_0 = 0x03;
    public static final int OP_LCONST_0 = 0x09;
    public static final int OP_LCONST_1 = 0x0A;
    public static final int OP_BIPUSH = 0x10;
    public static final int OP_SIPUSH = 0x11;
    public static final int OP_LDC = 0x12;
    public static final int OP_LDC_W = 0x13;
    public static final int OP_LDC2_W = 0x14;
    public static final int OP_ILOAD = 0x15;
    public static final int OP_LLOAD = 0x16;
    public static final int OP_ALOAD = 0x19;
    public static final int OP_IALOAD = 0x2E;
    public static final int OP_LALOAD = 0x2F;
    public static final int OP_BALOAD = 0x33;
    public static final int OP_SALOAD = 0x35;
    public static final int OP_ISTORE = 0x36;
    public static final int OP_LSTORE = 0x37;
    public static final int OP_ASTORE = 0x3A;
    public static final int OP_IASTORE = 0x4F;
    public static final int OP_LASTORE = 0x50;
    public static final int OP_BASTORE = 0x54;
    public static final int OP_SASTORE = 0x56;
    public static final int OP_POP = 0x57;
    public static final int OP_POP2 = 0x58;
    public static final int OP_DUP = 0x59;
    public static final int OP_DUP2 = 0x5C;
    public static final int OP_SWAP = 0x5F;
    public static final int OP_IADD = 0x60;
    public static final int OP_LADD = 0x61;
    public static final int OP_ISUB = 0x64;
    public static final int OP_LSUB = 0x65;
    public static final int OP_IMUL = 0x68;
    public static final int OP_LMUL = 0x69;
    public static final int OP_IDIV = 0x6C;
    public static final int OP_LDIV = 0x6D;
    public static final int OP_IREM = 0x70;
    public static final int OP_LREM = 0x71;
    public static final int OP_INEG = 0x74;
    public static final int OP_LNEG = 0x75;
    public static final int OP_ISHL = 0x78;
    public static final int OP_LSHL = 0x79;
    public static final int OP_ISHR = 0x7A;
    public static final int OP_LSHR = 0x7B;
    public static final int OP_IUSHR = 0x7C;
    public static final int OP_LUSHR = 0x7D;
    public static final int OP_IAND = 0x7E;
    public static final int OP_LAND = 0x7F;
    public static final int OP_IOR = 0x80;
    public static final int OP_LOR = 0x81;
    public static final int OP_IXOR = 0x82;
    public static final int OP_LXOR = 0x83;
    public static final int OP_IINC = 0x84;
    public static final int OP_I2L = 0x85;
    public static final int OP_L2I = 0x88;
    public static final int OP_I2B = 0x91;
    public static final int OP_I2C = 0x92;
    public static final int OP_I2S = 0x93;
    public static final int OP_LCMP = 0x94;
    public static final int OP_IFEQ = 0x99;
    public static final int OP_IFNE = 0x9A;
    public static final int OP_IFLT = 0x9B;
    public static final int OP_IFGE = 0x9C;
    public static final int OP_IFGT = 0x9D;
    public static final int OP_IFLE = 0x9E;
    public static final int OP_IF_ICMPEQ = 0x9F;
    public static final int OP_IF_ICMPNE = 0xA0;
    public static final int OP_IF_ICMPLT = 0xA1;
    public static final int OP_IF_ICMPGE = 0xA2;
    public static final int OP_IF_ICMPGT = 0xA3;
    public static final int OP_IF_ICMPLE = 0xA4;
    public static final int OP_GOTO = 0xA7;
    public static final int OP_IRETURN = 0xAC;
    public static final int OP_LRETURN = 0xAD;
    public static final int OP_RETURN = 0xB1;
    public static final int OP_GETSTATIC = 0xB2;
    public static final int OP_PUTSTATIC = 0xB3;
    public static final int OP_GETFIELD = 0xB4;
    public static final int OP_PUTFIELD = 0xB5;
    public static final int OP_INVOKEVIRTUAL = 0xB6;
    public static final int OP_INVOKESPECIAL = 0xB7;
    public static final int OP_INVOKESTATIC = 0xB8;
    public static final int OP_INVOKEINTERFACE = 0xB9;

    private static final Object EMPTY_CLASS_OPTIONS = resolveEmptyClassOptions();
    private static final Method DEFINE_HIDDEN_CLASS = resolveDefineHiddenClass();
    private static final boolean JIT_SUPPORTED = detectJitSupport();

    private static Object resolveEmptyClassOptions() {
        try {
            Class<?> optClass = Class.forName("java.lang.invoke.MethodHandles$Lookup$ClassOption");
            return Array.newInstance(optClass, 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method resolveDefineHiddenClass() {
        if (EMPTY_CLASS_OPTIONS == null) {
            return null;
        }
        try {
            return MethodHandles.Lookup.class.getMethod(
                    "defineHiddenClass", byte[].class, boolean.class, EMPTY_CLASS_OPTIONS.getClass());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean detectJitSupport() {
        if ("false".equalsIgnoreCase(System.getProperty("touemu.jit"))) {
            return false;
        }
        String vm = System.getProperty("java.vm.name", "").toLowerCase(Locale.ROOT);
        String rt = System.getProperty("java.runtime.name", "").toLowerCase(Locale.ROOT);
        if (vm.contains("dalvik") || vm.contains("art") || rt.contains("android")) {
            return false;
        }
        return DEFINE_HIDDEN_CLASS != null;
    }

    private static final AtomicLong HIDDEN_CLASSES_DEFINED = new AtomicLong();
    private static final AtomicLong HIDDEN_CLASSES_UNLOADED = new AtomicLong();
    private static final AtomicLong HIDDEN_CLASS_BYTES_TOTAL = new AtomicLong();
    private static final ReferenceQueue<Class<?>> HIDDEN_CLASS_REF_QUEUE = new ReferenceQueue<>();
    private static final Set<WeakReference<Class<?>>> LIVE_HIDDEN_REFS = ConcurrentHashMap.newKeySet();

    /** Returns true when JVM hidden-class dynamic bytecode recompilation is available on this runtime. */
    public static boolean isJitSupported() {
        return JIT_SUPPORTED;
    }

    /** Total number of JIT hidden classes defined since JVM startup. */
    public static long hiddenClassesDefinedTotal() {
        return HIDDEN_CLASSES_DEFINED.get();
    }

    /** Number of JIT hidden classes observed as unloaded by GC since JVM startup. */
    public static long hiddenClassesUnloadedTotal() {
        drainUnloadedHiddenClasses();
        return HIDDEN_CLASSES_UNLOADED.get();
    }

    /** Estimated live JIT hidden classes currently loaded in JVM metaspace. */
    public static long hiddenClassesLiveCount() {
        drainUnloadedHiddenClasses();
        return Math.max(0L, HIDDEN_CLASSES_DEFINED.get() - HIDDEN_CLASSES_UNLOADED.get());
    }

    /** Cumulative bytecode bytes emitted for JIT hidden classes. */
    public static long hiddenClassBytesTotal() {
        return HIDDEN_CLASS_BYTES_TOTAL.get();
    }

    private static void drainUnloadedHiddenClasses() {
        Reference<? extends Class<?>> ref;
        while ((ref = HIDDEN_CLASS_REF_QUEUE.poll()) != null) {
            if (LIVE_HIDDEN_REFS.remove(ref)) {
                HIDDEN_CLASSES_UNLOADED.incrementAndGet();
            }
        }
    }

    /**
     * Defines a hidden class inside the caller's lookup package and instantiates it via its
     * public no-arg constructor. Uses reflection so this shared {@code core} class also compiles
     * cleanly against the Android SDK (where {@code defineHiddenClass} is absent and JIT is off).
     */
    @SuppressWarnings("unchecked")
    public static <T> T defineAndInstantiate(MethodHandles.Lookup lookup, byte[] classBytes, Class<T> iface) {
        if (DEFINE_HIDDEN_CLASS == null) {
            throw new UnsupportedOperationException("Recompilador JIT indisponível neste runtime.");
        }
        try {
            drainUnloadedHiddenClasses();
            MethodHandles.Lookup hidden = (MethodHandles.Lookup) DEFINE_HIDDEN_CLASS.invoke(
                    lookup, classBytes, Boolean.TRUE, EMPTY_CLASS_OPTIONS);
            Class<?> cls = hidden.lookupClass();
            Object instance = cls.getDeclaredConstructor().newInstance();
            HIDDEN_CLASSES_DEFINED.incrementAndGet();
            HIDDEN_CLASS_BYTES_TOTAL.addAndGet(classBytes != null ? classBytes.length : 0L);
            LIVE_HIDDEN_REFS.add(new WeakReference<>(cls, HIDDEN_CLASS_REF_QUEUE));
            return iface.cast(instance);
        } catch (Throwable t) {
            throw new IllegalStateException("Falha ao carregar bloco JIT em bytecode JVM", t);
        }
    }

    // ---- Instance state for building a single hidden class ----

    private final ByteArrayOutputStream cpBytes = new ByteArrayOutputStream(512);
    private final DataOutputStream cpOut = new DataOutputStream(cpBytes);
    private int cpCount = 1;
    private final Map<String, Integer> utf8Pool = new HashMap<>();
    private final Map<String, Integer> classPool = new HashMap<>();
    private final Map<String, Integer> natPool = new HashMap<>();
    private final Map<String, Integer> memberPool = new HashMap<>();
    private final Map<Integer, Integer> intPool = new HashMap<>();
    private final Map<Long, Integer> longPool = new HashMap<>();

    private final int thisClassIdx;
    private final int superClassIdx;
    private final int ifaceClassIdx; // 0 when extending an abstract superclass directly
    private final int superInitRef;
    private final int methodNameIdx;
    private final int methodDescIdx;
    private final int codeAttrNameIdx;
    private final int stackMapAttrNameIdx;

    private byte[] code = new byte[512];
    private int codeLen = 0;
    private int maxStack = 16;
    private int maxLocals = 8;

    private final List<Label> labels = new ArrayList<>();
    private final List<Patch> patches = new ArrayList<>();
    private int[] frameLocalTags;
    private int[] frameLocalClasses;
    private int frameLocalCount;

    public static final class Label {
        int offset = -1;
        boolean needsFrame = false;
    }

    private record Patch(int branchOpOffset, int operandOffset, Label target) {}

    public JvmBytecodeEmitter(String classInternalName, String ifaceInternalName,
                              String methodName, String methodDescriptor) {
        this(classInternalName, "java/lang/Object", ifaceInternalName, methodName, methodDescriptor);
    }

    /**
     * Emits a hidden class extending {@code superInternalName} (pass {@code null} for
     * {@code ifaceInternalName} to use O(1) {@code invokevirtual} dispatch on an abstract base
     * class instead of megamorphic {@code invokeinterface} scans).
     */
    public JvmBytecodeEmitter(String classInternalName, String superInternalName,
                              String ifaceInternalName, String methodName, String methodDescriptor) {
        String superName = (superInternalName == null || superInternalName.isEmpty())
                ? "java/lang/Object" : superInternalName;
        this.thisClassIdx = classConst(classInternalName);
        this.superClassIdx = classConst(superName);
        this.ifaceClassIdx = (ifaceInternalName != null && !ifaceInternalName.isEmpty())
                ? classConst(ifaceInternalName) : 0;
        this.superInitRef = methodRef(superName, "<init>", "()V");
        this.methodNameIdx = utf8(methodName);
        this.methodDescIdx = utf8(methodDescriptor);
        this.codeAttrNameIdx = utf8("Code");
        this.stackMapAttrNameIdx = utf8("StackMapTable");
    }

    public void setMaxStack(int maxStack) { this.maxStack = maxStack; }
    public void setMaxLocals(int maxLocals) { this.maxLocals = maxLocals; }

    /**
     * Configures the uniform local variable frame types emitted for every StackMapTable
     * FULL_FRAME at branch targets (operand stack is empty at all branch targets).
     * Each entry is either {@link #ITEM_INTEGER}, {@link #ITEM_LONG}, or an {@link #ITEM_OBJECT}
     * with corresponding internal class name in {@code objectInternalNames[i]}.
     */
    public void setFrameLocals(int[] tags, String[] objectInternalNames) {
        this.frameLocalCount = tags.length;
        this.frameLocalTags = Arrays.copyOf(tags, tags.length);
        this.frameLocalClasses = new int[tags.length];
        for (int i = 0; i < tags.length; i++) {
            if (tags[i] == ITEM_OBJECT) {
                this.frameLocalClasses[i] = classConst(objectInternalNames[i]);
            }
        }
    }

    // ---- Constant pool builders ----

    public int utf8(String s) {
        Integer existing = utf8Pool.get(s);
        if (existing != null) return existing;
        int idx = cpCount++;
        try {
            cpOut.writeByte(1);
            cpOut.writeUTF(s);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        utf8Pool.put(s, idx);
        return idx;
    }

    public int classConst(String internalName) {
        Integer existing = classPool.get(internalName);
        if (existing != null) return existing;
        int nameIdx = utf8(internalName);
        int idx = cpCount++;
        try {
            cpOut.writeByte(7);
            cpOut.writeShort(nameIdx);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        classPool.put(internalName, idx);
        return idx;
    }

    private int nameAndType(String name, String desc) {
        String key = name + '\0' + desc;
        Integer existing = natPool.get(key);
        if (existing != null) return existing;
        int n = utf8(name);
        int d = utf8(desc);
        int idx = cpCount++;
        try {
            cpOut.writeByte(12);
            cpOut.writeShort(n);
            cpOut.writeShort(d);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        natPool.put(key, idx);
        return idx;
    }

    private int memberRef(int tag, String owner, String name, String desc) {
        String key = tag + ":" + owner + "." + name + desc;
        Integer existing = memberPool.get(key);
        if (existing != null) return existing;
        int cls = classConst(owner);
        int nat = nameAndType(name, desc);
        int idx = cpCount++;
        try {
            cpOut.writeByte(tag);
            cpOut.writeShort(cls);
            cpOut.writeShort(nat);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        memberPool.put(key, idx);
        return idx;
    }

    public int fieldRef(String owner, String name, String desc) { return memberRef(9, owner, name, desc); }
    public int methodRef(String owner, String name, String desc) { return memberRef(10, owner, name, desc); }
    public int interfaceMethodRef(String owner, String name, String desc) { return memberRef(11, owner, name, desc); }

    public int intConst(int value) {
        Integer existing = intPool.get(value);
        if (existing != null) return existing;
        int idx = cpCount++;
        try {
            cpOut.writeByte(3);
            cpOut.writeInt(value);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        intPool.put(value, idx);
        return idx;
    }

    public int longConst(long value) {
        Integer existing = longPool.get(value);
        if (existing != null) return existing;
        int idx = cpCount;
        cpCount += 2; // Long occupies two constant-pool slots (JVMS §4.4.5)
        try {
            cpOut.writeByte(5);
            cpOut.writeLong(value);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        longPool.put(value, idx);
        return idx;
    }

    // ---- Code buffer helpers ----

    private void ensure(int extra) {
        if (codeLen + extra > code.length) {
            code = Arrays.copyOf(code, Math.max(code.length * 2, codeLen + extra));
        }
    }

    public int currentOffset() { return codeLen; }

    public void op(int opcode) {
        ensure(1);
        code[codeLen++] = (byte) opcode;
    }

    public void u1(int v) {
        ensure(1);
        code[codeLen++] = (byte) v;
    }

    public void u2(int v) {
        ensure(2);
        code[codeLen++] = (byte) (v >>> 8);
        code[codeLen++] = (byte) v;
    }

    public void iconst(int value) {
        if (value >= -1 && value <= 5) {
            op(OP_ICONST_0 + value);
        } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
            op(OP_BIPUSH);
            u1(value);
        } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            op(OP_SIPUSH);
            u2(value);
        } else {
            int idx = intConst(value);
            if (idx <= 255) {
                op(OP_LDC);
                u1(idx);
            } else {
                op(OP_LDC_W);
                u2(idx);
            }
        }
    }

    public void lconst(long value) {
        if (value == 0L) {
            op(OP_LCONST_0);
        } else if (value == 1L) {
            op(OP_LCONST_1);
        } else {
            int idx = longConst(value);
            op(OP_LDC2_W);
            u2(idx);
        }
    }

    public void iload(int slot) {
        if (slot <= 3) op(0x1A + slot);
        else { op(OP_ILOAD); u1(slot); }
    }

    public void lload(int slot) {
        if (slot <= 3) op(0x1E + slot);
        else { op(OP_LLOAD); u1(slot); }
    }

    public void aload(int slot) {
        if (slot <= 3) op(0x2A + slot);
        else { op(OP_ALOAD); u1(slot); }
    }

    public void istore(int slot) {
        if (slot <= 3) op(0x3B + slot);
        else { op(OP_ISTORE); u1(slot); }
    }

    public void lstore(int slot) {
        if (slot <= 3) op(0x3F + slot);
        else { op(OP_LSTORE); u1(slot); }
    }

    public void astore(int slot) {
        if (slot <= 3) op(0x4B + slot);
        else { op(OP_ASTORE); u1(slot); }
    }

    public void iinc(int slot, int delta) {
        op(OP_IINC);
        u1(slot);
        u1(delta);
    }

    public void getField(String owner, String name, String desc) {
        op(OP_GETFIELD);
        u2(fieldRef(owner, name, desc));
    }

    public void putField(String owner, String name, String desc) {
        op(OP_PUTFIELD);
        u2(fieldRef(owner, name, desc));
    }

    public void getStatic(String owner, String name, String desc) {
        op(OP_GETSTATIC);
        u2(fieldRef(owner, name, desc));
    }

    public void invokeVirtual(String owner, String name, String desc) {
        op(OP_INVOKEVIRTUAL);
        u2(methodRef(owner, name, desc));
    }

    public void invokeStatic(String owner, String name, String desc) {
        op(OP_INVOKESTATIC);
        u2(methodRef(owner, name, desc));
    }

    public void invokeInterface(String owner, String name, String desc, int argSlotsIncludingThis) {
        op(OP_INVOKEINTERFACE);
        u2(interfaceMethodRef(owner, name, desc));
        u1(argSlotsIncludingThis);
        u1(0);
    }

    public Label newLabel() {
        Label l = new Label();
        labels.add(l);
        return l;
    }

    public void bindLabel(Label label) {
        label.offset = codeLen;
    }

    public void branch(int branchOpcode, Label target) {
        target.needsFrame = true;
        int opOff = codeLen;
        op(branchOpcode);
        int operandOff = codeLen;
        u2(0);
        patches.add(new Patch(opOff, operandOff, target));
    }

    // ---- Final class assembly ----

    public byte[] toClassBytes() {
        // Resolve branch offsets
        for (Patch p : patches) {
            if (p.target.offset < 0) {
                throw new IllegalStateException("Unbound jump label in JIT bytecode");
            }
            int rel = p.target.offset - p.branchOpOffset;
            if (rel < Short.MIN_VALUE || rel > Short.MAX_VALUE) {
                throw new IllegalStateException("Branch offset out of range: " + rel);
            }
            code[p.operandOffset] = (byte) (rel >>> 8);
            code[p.operandOffset + 1] = (byte) rel;
        }

        // Collect sorted unique target offsets for StackMapTable
        int[] targetOffsets = labels.stream()
                .filter(l -> l.needsFrame && l.offset > 0)
                .mapToInt(l -> l.offset)
                .distinct()
                .sorted()
                .toArray();

        // Build StackMapTable attribute if any branch targets exist
        byte[] stackMapAttr = null;
        if (targetOffsets.length > 0) {
            if (frameLocalTags == null) {
                throw new IllegalStateException("setFrameLocals must be called when emitting branches");
            }
            ByteArrayOutputStream smBaos = new ByteArrayOutputStream(64);
            DataOutputStream sm = new DataOutputStream(smBaos);
            try {
                sm.writeShort(targetOffsets.length);
                int prevOffset = -1;
                for (int off : targetOffsets) {
                    int delta = prevOffset < 0 ? off : (off - prevOffset - 1);
                    prevOffset = off;
                    sm.writeByte(255); // FULL_FRAME
                    sm.writeShort(delta);
                    sm.writeShort(frameLocalCount);
                    for (int i = 0; i < frameLocalCount; i++) {
                        int tag = frameLocalTags[i];
                        sm.writeByte(tag);
                        if (tag == ITEM_OBJECT) {
                            sm.writeShort(frameLocalClasses[i]);
                        }
                    }
                    sm.writeShort(0); // empty operand stack at every branch target
                }
            } catch (IOException e) {
                throw new AssertionError(e);
            }
            stackMapAttr = smBaos.toByteArray();
        }

        // Assemble full .class file
        ByteArrayOutputStream outBaos = new ByteArrayOutputStream(codeLen + cpBytes.size() + 256);
        DataOutputStream out = new DataOutputStream(outBaos);
        try {
            out.writeInt(0xCAFEBABE);
            out.writeShort(0);  // minor
            out.writeShort(61); // major = Java 17

            // Constant pool
            out.writeShort(cpCount);
            out.write(cpBytes.toByteArray());

            // Class flags, this, super, interfaces
            out.writeShort(0x0031); // ACC_PUBLIC | ACC_FINAL | ACC_SUPER
            out.writeShort(thisClassIdx);
            out.writeShort(superClassIdx);
            if (ifaceClassIdx != 0) {
                out.writeShort(1); // 1 interface
                out.writeShort(ifaceClassIdx);
            } else {
                out.writeShort(0); // extends abstract superclass directly
            }

            // Fields (0)
            out.writeShort(0);

            // Methods (2: <init> and compiled block method)
            out.writeShort(2);

            // Method 1: public <init>()V { super(); }
            int initName = utf8("<init>");
            int initDesc = utf8("()V");
            out.writeShort(0x0001); // ACC_PUBLIC
            out.writeShort(initName);
            out.writeShort(initDesc);
            out.writeShort(1); // 1 attribute: Code
            out.writeShort(codeAttrNameIdx);
            out.writeInt(12 + 5); // maxStack(2)+maxLocals(2)+codeLen(4)+code(5)+exc(2)+attrs(2)
            out.writeShort(1); // maxStack
            out.writeShort(1); // maxLocals
            out.writeInt(5);   // code length
            out.writeByte(0x2A); // aload_0
            out.writeByte(OP_INVOKESPECIAL);
            out.writeShort(superInitRef);
            out.writeByte(OP_RETURN);
            out.writeShort(0); // exception_table_length
            out.writeShort(0); // attributes_count

            // Method 2: public final compiled block method
            out.writeShort(0x0011); // ACC_PUBLIC | ACC_FINAL
            out.writeShort(methodNameIdx);
            out.writeShort(methodDescIdx);
            out.writeShort(1); // 1 attribute: Code
            int subAttrBytes = stackMapAttr == null ? 0 : (6 + stackMapAttr.length);
            out.writeShort(codeAttrNameIdx);
            out.writeInt(12 + codeLen + subAttrBytes);
            out.writeShort(maxStack);
            out.writeShort(maxLocals);
            out.writeInt(codeLen);
            out.write(code, 0, codeLen);
            out.writeShort(0); // exception_table_length
            if (stackMapAttr != null) {
                out.writeShort(1);
                out.writeShort(stackMapAttrNameIdx);
                out.writeInt(stackMapAttr.length);
                out.write(stackMapAttr);
            } else {
                out.writeShort(0);
            }

            // Class attributes (0)
            out.writeShort(0);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return outBaos.toByteArray();
    }
}
