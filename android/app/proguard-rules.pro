# The C bridges export JNI entry points by package, class and method name.
-keepclasseswithmembernames class org.example.touemu.core.MgbaConsole {
    native <methods>;
}
-keepclasseswithmembernames class org.example.touemu.core.NativeVulkan {
    native <methods>;
}
-keepclasseswithmembernames class org.example.touemu.nes.NesConsole {
    native <methods>;
}

# Settings and themes resolve enum names via Enum.valueOf at runtime.
-keepclassmembers enum org.example.touemu.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
