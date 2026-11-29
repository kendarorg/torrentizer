package com.torrentizer;

import com.torrentizer.jackett.JackettInstaller;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.zip.*;

import static org.junit.jupiter.api.Assertions.*;

class JackettInstallerTest {
    @Test void assetNames() {
        assertEquals("Jackett.Binaries.LinuxAMDx64.tar.gz", JackettInstaller.assetName("Linux", "amd64"));
        assertEquals("Jackett.Binaries.LinuxARM64.tar.gz", JackettInstaller.assetName("Linux", "aarch64"));
        assertEquals("Jackett.Binaries.macOS.tar.gz", JackettInstaller.assetName("Mac OS X", "x86_64"));
        assertEquals("Jackett.Binaries.macOSARM64.tar.gz", JackettInstaller.assetName("Mac OS X", "aarch64"));
        assertEquals("Jackett.Binaries.Windows.zip", JackettInstaller.assetName("Windows 11", "amd64"));
    }

    static byte[] tarEntry(String name, byte[] data, int mode) {
        byte[] h = new byte[512];
        put(h, 0, name);
        put(h, 100, String.format("%07o", mode));
        put(h, 124, String.format("%011o", data.length));
        h[156] = '0';
        put(h, 257, "ustar");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(h);
        o.writeBytes(data);
        o.writeBytes(new byte[(512 - data.length % 512) % 512]);
        return o.toByteArray();
    }

    static void put(byte[] b, int off, String s) {
        byte[] x = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(x, 0, b, off, x.length);
    }

    static byte[] tgz(byte[]... entries) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (GZIPOutputStream g = new GZIPOutputStream(bo)) {
            for (byte[] e : entries) g.write(e);
            g.write(new byte[1024]);
        }
        return bo.toByteArray();
    }

    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    @Test void untarExtractsFilesAndSetsExecutable(@TempDir Path dir) throws Exception {
        byte[] data = tgz(tarEntry("Jackett/jackett", "BIN".getBytes(), 0755), tarEntry("Jackett/readme.txt", "hi".getBytes(), 0644));
        JackettInstaller.untarGz(new ByteArrayInputStream(data), dir);
        assertEquals("BIN", Files.readString(dir.resolve("Jackett/jackett")));
        assertEquals("hi", Files.readString(dir.resolve("Jackett/readme.txt")));
        assertTrue(Files.isExecutable(dir.resolve("Jackett/jackett")));
        assertFalse(Files.isExecutable(dir.resolve("Jackett/readme.txt")));
        assertEquals(dir.resolve("Jackett/jackett"), JackettInstaller.findBinary(dir, "Linux"));
    }

    @Test void untarRejectsPathTraversal(@TempDir Path dir) throws Exception {
        byte[] data = tgz(tarEntry("../evil.txt", "x".getBytes(), 0644));
        assertThrows(IOException.class, () -> JackettInstaller.untarGz(new ByteArrayInputStream(data), dir.resolve("bin")));
        assertFalse(Files.exists(dir.resolve("evil.txt")));
    }

    @Test void unzipExtractsAndRejectsTraversal(@TempDir Path dir) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bo)) {
            z.putNextEntry(new ZipEntry("Jackett/JackettConsole.exe"));
            z.write("EXE".getBytes());
            z.closeEntry();
        }
        JackettInstaller.unzip(new ByteArrayInputStream(bo.toByteArray()), dir);
        assertEquals("EXE", Files.readString(dir.resolve("Jackett/JackettConsole.exe")));
        assertNotNull(JackettInstaller.findBinary(dir, "Windows 11"));

        ByteArrayOutputStream bad = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bad)) {
            z.putNextEntry(new ZipEntry("../evil.txt"));
            z.write(1);
            z.closeEntry();
        }
        assertThrows(IOException.class, () -> JackettInstaller.unzip(new ByteArrayInputStream(bad.toByteArray()), dir.resolve("sub")));
    }
}
