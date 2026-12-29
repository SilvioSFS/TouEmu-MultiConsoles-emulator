# The C bridges export JNI entry points by package, class and method name.
-keepclasseswithmembernames class org.emu.core.MgbaConsole {
    native <methods>;
}
-keepclasseswithmembernames class org.emu.core.NativeVulkan {
    native <methods>;
}
-keepclasseswithmembernames class org.emu.nes.NesConsole {
    native <methods>;
}

# Settings and themes resolve enum names via Enum.valueOf at runtime.
-keepclassmembers enum org.emu.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
