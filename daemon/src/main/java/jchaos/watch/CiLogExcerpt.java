package jchaos.watch;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cuts one job log down to what a CI assessment needs, at most {@code maxBytes} of UTF-8 (architecture 8.3.1).
 *
 * <p>A test job of a JDK build prints one jtreg block per test ({@code TEST: <path>} ... {@code TEST RESULT: ...}).
 * A job log is mostly passed tests, so the last 200 KiB often misses the one block that failed. A log over the cap
 * that holds failed jtreg tests is therefore cut to three parts: the names of the failed tests, the block of each
 * failed test (at most {@link #BLOCK_BYTES} bytes each, the end of the block kept), and the end of the log (half of
 * the cap). Any other log over the cap is cut to its last {@code maxBytes}. A log within the cap is kept whole.
 *
 * <p>The result is still text of the log, apart from the {@code [jchaos: ...]} lines that mark the parts, so a
 * quotation from it is looked up as before. The log is untrusted: it is only split into lines and copied.
 */
final class CiLogExcerpt {

    /** The most bytes kept of one failed test block. */
    static final int BLOCK_BYTES = 16 * 1024;
    /** The most failed test names listed. */
    static final int MAX_NAMES = 50;
    private static final int MAX_NAME_CHARS = 200;
    /** How far back from a failed result line the {@code TEST:} line of its block is looked for. */
    private static final int MAX_BLOCK_LINES = 5000;
    private static final int NO_TEST_LINE_CONTEXT = 50;

    // A GitHub log line starts with a timestamp: "2026-12-26T19:04:08.8359024Z TEST: ...".
    private static final Pattern TEST_START = Pattern.compile("^(?:\\S+Z )?TEST: (\\S.*)$");
    private static final Pattern TEST_FAILED = Pattern.compile("^(?:\\S+Z )?TEST RESULT: (?:Failed|Error)\\b.*$");

    private CiLogExcerpt() {}

    private record Block(String name, int start, int end) {}

    static String excerpt(String log, int maxBytes) {
        byte[] bytes = log.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return log;
        }
        String[] lines = log.split("\n", -1);
        List<Block> blocks = failedBlocks(lines);
        if (blocks.isEmpty()) {
            return plainTail(bytes, maxBytes);
        }

        int tailBudget = maxBytes / 2;
        int tailStart = lines.length;
        int tailBytes = 0;
        while (tailStart > 0 && tailBytes + size(lines[tailStart - 1]) <= tailBudget) {
            tailStart--;
            tailBytes += size(lines[tailStart]);
        }

        StringBuilder out = new StringBuilder();
        out.append("[jchaos: the job log is ").append(bytes.length).append(" bytes; this is the list of the failed tests,")
                .append(" the output of each, and the end of the log]\n");
        out.append("[jchaos: failed tests: ").append(blocks.size()).append("]\n");
        for (Block block : blocks.stream().limit(MAX_NAMES).toList()) {
            out.append("  ").append(oneLine(limit(block.name()))).append('\n');
        }
        if (blocks.size() > MAX_NAMES) {
            out.append("  [jchaos: ").append(blocks.size() - MAX_NAMES).append(" more not listed]\n");
        }

        int used = size(out.toString());
        int omitted = 0;
        for (Block block : blocks) {
            if (block.start() >= tailStart) {
                continue; // the end of the log holds this block whole
            }
            String text = blockText(lines, block);
            int add = size("[jchaos: output of " + oneLine(limit(block.name())) + "]\n") + size(text);
            if (used + add > maxBytes - tailBytes - 200) {
                omitted++;
                continue;
            }
            out.append("[jchaos: output of ").append(oneLine(limit(block.name()))).append("]\n").append(text);
            used += add;
        }
        if (omitted > 0) {
            out.append("[jchaos: the output of ").append(omitted).append(" failed tests is left out for lack of room]\n");
        }
        out.append("[jchaos: the end of the log follows]\n");
        for (int i = tailStart; i < lines.length; i++) {
            out.append(lines[i]);
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    private static List<Block> failedBlocks(String[] lines) {
        List<Block> blocks = new ArrayList<>();
        int previousEnd = -1;
        for (int i = 0; i < lines.length; i++) {
            if (!TEST_FAILED.matcher(lines[i]).matches()) {
                continue;
            }
            int start = -1;
            String name = null;
            for (int j = i - 1; j > previousEnd && j >= i - MAX_BLOCK_LINES; j--) {
                Matcher m = TEST_START.matcher(lines[j]);
                if (m.matches()) {
                    start = j;
                    name = m.group(1);
                    break;
                }
            }
            if (start < 0) {
                start = Math.max(previousEnd + 1, i - NO_TEST_LINE_CONTEXT);
                name = lines[i];
            }
            blocks.add(new Block(name, start, i));
            previousEnd = i;
        }
        return blocks;
    }

    /** The lines of a block, each with its newline. A block over {@link #BLOCK_BYTES} keeps its first line and its end. */
    private static String blockText(String[] lines, Block block) {
        int total = 0;
        for (int i = block.start(); i <= block.end(); i++) {
            total += size(lines[i]);
        }
        if (total <= BLOCK_BYTES) {
            return join(lines, block.start(), block.end());
        }
        int budget = BLOCK_BYTES - size(lines[block.start()]) - 100;
        int from = block.end() + 1;
        while (from > block.start() + 1 && size(lines[from - 1]) <= budget) {
            from--;
            budget -= size(lines[from]);
        }
        return lines[block.start()] + "\n[jchaos: " + (from - block.start() - 1) + " lines of this test left out]\n"
                + join(lines, from, block.end());
    }

    private static String join(String[] lines, int from, int to) {
        StringBuilder out = new StringBuilder();
        for (int i = from; i <= to; i++) {
            out.append(lines[i]).append('\n');
        }
        return out.toString();
    }

    /** The last {@code maxBytes} of the bytes, without the tail of a character that the cut falls inside. */
    private static String plainTail(byte[] bytes, int maxBytes) {
        int start = bytes.length - maxBytes;
        while (start < bytes.length && (bytes[start] & 0xC0) == 0x80) {
            start++;
        }
        return new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
    }

    /** The bytes of a line and its newline. */
    private static int size(String line) {
        return line.getBytes(StandardCharsets.UTF_8).length + 1;
    }

    private static String limit(String name) {
        return name.length() <= MAX_NAME_CHARS ? name : name.substring(0, MAX_NAME_CHARS);
    }

    private static String oneLine(String name) {
        return name.replaceAll("[\\r\\n]+", " ");
    }
}
