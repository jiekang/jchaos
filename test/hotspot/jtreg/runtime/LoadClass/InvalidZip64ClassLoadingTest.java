/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

import jdk.test.lib.compiler.InMemoryJavaCompiler;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jtreg.SkippedException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;

import static java.nio.file.StandardOpenOption.*;

/*
 * @test
 * @bug 8399275
 * @summary Checks whether an oversized ZIP64 entry (over 2**32) or
 *      a negative declared size entry is excluded on loading it as a class
 * @requires vm.flagless
 * @library /test/lib
 * @build jdk.test.lib.compiler.InMemoryJavaCompiler
 * @run main InvalidZip64ClassLoadingTest
 */
public class InvalidZip64ClassLoadingTest {

    // From ZipConstants.
    private static final long LOCSIG = 0x04034b50L;
    private static final long CENSIG = 0x02014b50L;
    private static final long ENDSIG = 0x06054b50L;
    private static final int LOCHDR = 30;
    private static final int CENHDR = 46;
    private static final int ENDHDR = 22;

    // From ZipConstants64.
    private static final long ZIP64_ENDSIG = 0x06064b50L;
    private static final long ZIP64_LOCSIG = 0x07064b50L;
    private static final int ZIP64_ENDHDR = 56;
    private static final int ZIP64_LOCHDR = 20;
    private static final int ZIP64_MAGICCOUNT = 0xffff;
    private static final long ZIP64_MAGICVAL = 0xffff_ffffL;
    private static final int EXTID_ZIP64 = 0x0001;

    // Additional constants for this archive.
    private static final short ZIP64_VERSION = 45;
    private static final int ZIP64_EXTRA_DATA_SIZE = 2 * Long.BYTES;
    private static final int ZIP64_EXTRA_SIZE =
            2 * Short.BYTES + ZIP64_EXTRA_DATA_SIZE;
    private static final long OVERSIZED_SIZE = 0x1_0000_0040L; // 2**32 + 64
    private static final Path ZIP_PATH = Path.of("InvalidZip64.zip");

    private static class Entry {
        private final String className;
        private final long declaredSize;
        private final long dataSize;

        Entry(String className, long declaredSize, long dataSize) {
            this.className = className;
            this.declaredSize = declaredSize;
            this.dataSize = dataSize;
        }

        String className() {
            return className;
        }

        long declaredSize() {
            return declaredSize;
        }

        long dataSize() {
            return dataSize;
        }

        byte[] nameBytes() {
            return (className + ".class").getBytes(StandardCharsets.UTF_8);
        }
    }

    private static final int VALID_ENTRY_INDEX = 0;

    private static final List<Entry> INVALID_ENTRIES = Arrays.asList(
        new Entry("NegativeSizeZip64", -1L, 64),
        new Entry("OversizedZip64", OVERSIZED_SIZE, OVERSIZED_SIZE)
    );

    // Creates a ZIP archive containing a valid class entry and two entries
    // with invalid sizes: one exceeds INT_MAX, and the other is negative
    // when interpreted as a signed 64-bit integer.
    static void createInvalidZip() throws Exception {
        // Run only on file systems known to support sparse files
        // to avoid allocating over 4 GiB of disk space.
        String fsType = Files.getFileStore(Path.of(".").toAbsolutePath())
                .type()
                .toLowerCase(Locale.ROOT);
        if (!Arrays.asList("xfs", "ext4", "apfs", "ntfs").contains(fsType)) {
            throw new SkippedException("Unsupported file system for this test: " + fsType);
        }

        Files.deleteIfExists(ZIP_PATH);

        byte[] validClassBytes = InMemoryJavaCompiler.compile("ValidClass",
                "public class ValidClass {}");
        List<Entry> entries = new ArrayList<>();
        entries.add(new Entry("ValidClass", validClassBytes.length, validClassBytes.length));
        entries.addAll(INVALID_ENTRIES);
        long[] localOffsets = new long[entries.size()];
        CRC32 crc = new CRC32();
        crc.update(validClassBytes);
        int validClassCrc = (int) crc.getValue();

        try (FileChannel f = FileChannel.open(ZIP_PATH, CREATE_NEW, WRITE, SPARSE)) {
            for (int i = 0; i < entries.size(); i++) {
                Entry entry = entries.get(i);
                byte[] name = entry.nameBytes();
                localOffsets[i] = f.position();

                ByteBuffer locHdr = ByteBuffer
                        .allocate(LOCHDR + name.length + ZIP64_EXTRA_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);

                locHdr.putInt((int) LOCSIG);
                locHdr.putShort(ZIP64_VERSION);
                locHdr.putShort((short) 0);             // flags
                locHdr.putShort((short) ZipEntry.STORED);
                locHdr.putShort((short) 0);             // modification time
                locHdr.putShort((short) 0);             // modification date
                locHdr.putInt(i == VALID_ENTRY_INDEX ? validClassCrc : 0); // CRC-32
                locHdr.putInt((int) ZIP64_MAGICVAL);    // compressed size
                locHdr.putInt((int) ZIP64_MAGICVAL);    // uncompressed size
                locHdr.putShort((short) name.length);
                locHdr.putShort((short) ZIP64_EXTRA_SIZE);
                locHdr.put(name);
                locHdr.putShort((short) EXTID_ZIP64);
                locHdr.putShort((short) ZIP64_EXTRA_DATA_SIZE);
                locHdr.putLong(entry.declaredSize());   // uncompressed size
                locHdr.putLong(entry.declaredSize());   // compressed size
                writeFully(f, locHdr);

                if (i == VALID_ENTRY_INDEX) {
                    // valid class. copy the class data
                    writeFully(f, ByteBuffer.allocate(validClassBytes.length).put(validClassBytes));
                } else {
                    // Leave the entry data as a sparse region.
                    f.position(f.position() + entry.dataSize());
                }
            }

            long centralOffset = f.position();

            // Central directory
            for (int i = 0; i < entries.size(); i++) {
                Entry entry = entries.get(i);
                byte[] name = entry.nameBytes();

                ByteBuffer cenHDR = ByteBuffer
                        .allocate(CENHDR + name.length + ZIP64_EXTRA_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);

                cenHDR.putInt((int) CENSIG);
                cenHDR.putShort(ZIP64_VERSION);       // version made by
                cenHDR.putShort(ZIP64_VERSION);       // version needed
                cenHDR.putShort((short) 0);           // flags
                cenHDR.putShort((short) ZipEntry.STORED);
                cenHDR.putShort((short) 0);           // modification time
                cenHDR.putShort((short) 0);           // modification date
                cenHDR.putInt(i == VALID_ENTRY_INDEX ? validClassCrc : 0); // CRC-32
                cenHDR.putInt((int) ZIP64_MAGICVAL);  // compressed size
                cenHDR.putInt((int) ZIP64_MAGICVAL);  // uncompressed size
                cenHDR.putShort((short) name.length);
                cenHDR.putShort((short) ZIP64_EXTRA_SIZE);
                cenHDR.putShort((short) 0);           // comment length
                cenHDR.putShort((short) 0);           // starting disk
                cenHDR.putShort((short) 0);           // internal attributes
                cenHDR.putInt(0);               // external attributes
                cenHDR.putInt(Math.toIntExact(localOffsets[i])); // local header offset
                cenHDR.put(name);
                cenHDR.putShort((short) EXTID_ZIP64);
                cenHDR.putShort((short) ZIP64_EXTRA_DATA_SIZE);
                cenHDR.putLong(entry.declaredSize()); // uncompressed size
                cenHDR.putLong(entry.declaredSize()); // compressed size
                writeFully(f, cenHDR);
            }

            long centralSize = f.position() - centralOffset;
            long zip64EndOffset = f.position();

            ByteBuffer end = ByteBuffer
                    .allocate(ZIP64_ENDHDR + ZIP64_LOCHDR + ENDHDR)
                    .order(ByteOrder.LITTLE_ENDIAN);

            // ZIP64 end of central directory.
            end.putInt((int) ZIP64_ENDSIG);
            end.putLong(ZIP64_ENDHDR - Integer.BYTES - Long.BYTES);
            end.putShort(ZIP64_VERSION);           // version made by
            end.putShort(ZIP64_VERSION);           // version needed
            end.putInt(0);                  // disk number
            end.putInt(0);                  // central directory disk
            end.putLong(entries.size());          // entries on this disk
            end.putLong(entries.size());          // total entries
            end.putLong(centralSize);
            end.putLong(centralOffset);

            // ZIP64 end of central directory locator.
            end.putInt((int) ZIP64_LOCSIG);
            end.putInt(0);                  // ZIP64 end record disk
            end.putLong(zip64EndOffset);
            end.putInt(1);                  // total disks

            // End of central directory.
            end.putInt((int) ENDSIG);
            end.putShort((short) 0);              // disk number
            end.putShort((short) 0);              // central directory disk
            end.putShort((short) ZIP64_MAGICCOUNT);
            end.putShort((short) ZIP64_MAGICCOUNT);
            end.putInt((int) ZIP64_MAGICVAL);     // central directory size
            end.putInt((int) ZIP64_MAGICVAL);     // central directory offset
            end.putShort((short) 0);              // comment length
            writeFully(f, end);
        }
    }

    // FileChannel.write() does not guarantee full write
    private static void writeFully(FileChannel ch, ByteBuffer bb)
            throws IOException {
        bb.flip();
        while (bb.hasRemaining()) {
            ch.write(bb);
        }
    }

    // Launches a child VM with the ZIP archive on the bootstrap class path
    // and verifies that both entries are rejected during class loading.
    static void testInvalidZip64ClassLoading() throws Exception {
        ProcessBuilder p = ProcessTools.createJavaProcessBuilder(
                "-Xbootclasspath/a:" + ZIP_PATH.toAbsolutePath(),
                InvalidZip64ClassLoadingTest.class.getName(),
                "child");

        OutputAnalyzer output = ProcessTools.executeProcess(p);
        System.out.print(output.getStdout());
        System.err.print(output.getStderr());

        output.shouldHaveExitValue(0);
        for (Entry entry : INVALID_ENTRIES) {
            // from this test case
            output.stdoutShouldContain("rejected: " + entry.className());
            // from zip_util.c
            output.stderrShouldContain("invalid entry size(0x"
                + Long.toHexString(entry.declaredSize())
                + ") for " + entry.className() + ".class");
        }
    }

    // Attempts to load the valid class and both invalid entries in the child VM.
    static void childMain() throws Exception {
        // Confirms the archive is accessible to the bootstrap class loader.
        Class.forName("ValidClass", true, null);

        // Check if invalid classes are rejected
        for (Entry entry : INVALID_ENTRIES) {
            try {
                Class.forName(entry.className(), true, null);
                throw new AssertionError("unexpectedly loaded: " + entry.className());
            } catch (ClassNotFoundException expected) {
                System.out.println("rejected: " + entry.className());
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("child")) {
            childMain();
            return;
        }
        try {
            createInvalidZip();
            testInvalidZip64ClassLoading();
        } finally {
            Files.deleteIfExists(ZIP_PATH);
        }
    }
}
