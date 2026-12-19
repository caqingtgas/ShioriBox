package com.winlator.cmod.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Lightweight, bounded event recorder for embedded XServer, GLRenderer, SysVSHM, and ALSA servers.
 * Writes directly to `files/logs/xserver.log` so every real-device diagnostic bundle shows exactly
 * whether Wine connected to X11, mapped windows, created SHM/GPUImage textures, and rendered frames.
 */
public final class XServerTelemetry {
    public static final String LOG_FILENAME = "xserver.log";
    private static final long MAX_BYTES = 512 * 1024L;
    private static final Object LOCK = new Object();
    private static volatile File logFile = null;
    private static volatile String activeSessionId = null;
    private static long writtenBytes = 0L;

    private XServerTelemetry() {}

    public static String fileNameForSession(String shortSessionId) {
        if (shortSessionId == null) return LOG_FILENAME;
        String trimmed = shortSessionId.trim();
        if (trimmed.isEmpty()) return LOG_FILENAME;
        String safeId = trimmed.replaceAll("[^A-Za-z0-9]", "_");
        return "xserver_" + safeId + ".log";
    }

    public static void startSession(File targetFile, String sessionId, String gameTitle) {
        synchronized (LOCK) {
            logFile = targetFile;
            activeSessionId = sessionId;
            writtenBytes = 0L;
            if (targetFile == null) return;
            try {
                File parent = targetFile.getParentFile();
                if (parent != null) parent.mkdirs();
                try (OutputStreamWriter w = new OutputStreamWriter(
                    new FileOutputStream(targetFile, false), StandardCharsets.UTF_8
                )) {
                    String header = "# XServer/GL Telemetry Session " + sessionId + " | " + gameTitle + "\n";
                    w.write(header);
                    writtenBytes = header.length();
                }
            } catch (Throwable ignored) {}
        }
    }

    public static void logForSession(String expectedSessionId, String tag, String message) {
        if (expectedSessionId == null) return;
        synchronized (LOCK) {
            if (!expectedSessionId.equals(activeSessionId)) return;
            writeLineLocked(tag, message);
        }
    }

    public static void log(String tag, String message) {
        File f = logFile;
        if (f == null) return;
        synchronized (LOCK) {
            writeLineLocked(tag, message);
        }
    }

    private static void writeLineLocked(String tag, String message) {
        if (logFile == null || writtenBytes >= MAX_BYTES) return;
        try {
            String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(new Date());
            String line = ts + " [" + tag + "] " + message + "\n";
            try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(logFile, true), StandardCharsets.UTF_8
            )) {
                w.write(line);
            }
            writtenBytes += line.length();
        } catch (Throwable ignored) {}
    }
}
