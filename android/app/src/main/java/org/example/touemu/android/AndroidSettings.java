package org.example.touemu.android;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Properties;

/** Persistent settings store for Android, mirroring the desktop properties schema. */
final class AndroidSettings {
    private final Path file;
    private final Properties props = new Properties();

    AndroidSettings(Path file) {
        this.file = file;
        load();
        applyLightweightMobileDefaultsIfFirstRun();
    }

    /** Applies lightweight mobile hardware profile defaults on first Android launch. */
    private synchronized void applyLightweightMobileDefaultsIfFirstRun() {
        if (props.containsKey("hardware.profile.initialized")) return;
        org.example.touemu.core.HardwareProfile.Spec spec = org.example.touemu.core.HardwareProfile.detect();
        props.setProperty("hardware.profile.initialized", "true");
        props.setProperty("hardware.profile.preset", spec.preset().name());
        props.putIfAbsent("emulation.adaptiveFrameSkip", Boolean.toString(spec.defaultAdaptiveFrameSkip()));
        props.putIfAbsent("n64.doubleResolution", Boolean.toString(spec.defaultN64DoubleResolution()));
        props.putIfAbsent("display.vsync", Boolean.toString(spec.defaultVsync()));
        props.putIfAbsent("gpu.internalScale", Integer.toString(spec.recommended3dScale()));
        props.putIfAbsent("gpu.antiAliasing", "false");
        save();
    }

    private synchronized void load() {
        if (file == null || !Files.isRegularFile(file)) return;
        try (InputStream in = Files.newInputStream(file)) {
            props.load(in);
        } catch (IOException ignored) {
            // Keep defaults if settings file is unreadable.
        }
    }

    private synchronized void save() {
        if (file == null) return;
        try {
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = Files.createTempFile(parent, ".touemu-settings-", ".tmp");
            try {
                try (OutputStream out = Files.newOutputStream(tmp)) {
                    props.store(out, "TouEmu Android settings");
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) {
            // Non-fatal persistence failure.
        }
    }

    synchronized boolean flag(String key, boolean fallback) {
        String value = props.getProperty(key);
        return value == null ? fallback : Boolean.parseBoolean(value);
    }

    synchronized void set(String key, boolean value) {
        props.setProperty(key, Boolean.toString(value));
        save();
    }

    synchronized int number(String key, int fallback, int min, int max) {
        String value = props.getProperty(key);
        if (value == null) return fallback;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(value.trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    synchronized void set(String key, int value) {
        props.setProperty(key, Integer.toString(value));
        save();
    }

    synchronized String text(String key, String fallback) {
        String value = props.getProperty(key);
        return value == null ? fallback : value;
    }

    synchronized void set(String key, String value) {
        if (value == null) props.remove(key);
        else props.setProperty(key, value);
        save();
    }

    synchronized <E extends Enum<E>> E option(String key, E fallback) {
        String value = props.getProperty(key);
        if (value == null) return fallback;
        try {
            return Enum.valueOf(fallback.getDeclaringClass(), value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    synchronized void set(String key, Enum<?> value) {
        props.setProperty(key, value.name());
        save();
    }
}
