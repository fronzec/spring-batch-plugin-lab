/* 2024-2026 */
package com.fronzec.frbatchservice.batchjobs.plugins.testsupport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

/** Builds small unsigned JARs for tests. */
public final class TestJars {

    private TestJars() {}

    /**
     * Returns the bytes of an unsigned JAR with a version 1.0 manifest and the given entries, written in order. An
     * entry with empty content, such as a directory entry ending in {@code /}, is written without data.
     */
    @SafeVarargs
    public static byte[] jarBytes(Map.Entry<String, byte[]>... entries) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(out, manifest)) {
            for (Map.Entry<String, byte[]> entry : entries) {
                jar.putNextEntry(new ZipEntry(entry.getKey()));
                jar.write(entry.getValue());
                jar.closeEntry();
            }
        }
        return out.toByteArray();
    }

    /** Writes {@link #jarBytes(Map.Entry[])} to {@code target} and returns it. */
    @SafeVarargs
    public static Path writeJar(Path target, Map.Entry<String, byte[]>... entries) throws IOException {
        Files.write(target, jarBytes(entries));
        return target;
    }
}
