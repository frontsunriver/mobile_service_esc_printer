package com.example.caposbackground.escpos;

import android.content.Context;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.example.caposbackground.escpos.EscPosCommands.*;

/**
 * ESC/POS printer module for Android. Sends commands and text to a network thermal printer (TCP port 9100).
 *
 * <h3>How to use</h3>
 * <pre>
 * // 1) Connect by IP and port (default 9100)
 * EscPosPrinter printer = EscPosPrinter.connect("192.168.2.100", 9100);
 *
 * // 2) Print a full receipt (thermal: header + table content + footer + cut)
 * printer.printReceipt(header, content, footer, new int[]{34, 6, 8});
 *
 * // 3) Or print kitchen-style (all formatted lines + cut)
 * printer.printKitchenReceipt(header, content, footer);
 *
 * // 4) Or low-level: raw commands and text
 * printer.init();
 * printer.write(ALIGN_CENTER);
 * printer.text("Hello\n");
 * printer.cut();
 *
 * // 5) Always close when done
 * printer.close();
 * </pre>
 *
 * <p>Line formatting (same as Node module): use [L] left, [C] center, [R] right; &lt;b&gt;&lt;/b&gt; for bold,
 * &lt;u&gt;&lt;/u&gt; for underline, &lt;font size="mid"&gt; for tall text,
 * &lt;font size="medium"&gt; for normal text, &lt;font size="big"&gt; for large text,
 * &lt;font color="bg-black"&gt; for white text on a black background.
 * [C]&lt;nvlogo&gt; prints the logo stored in the printer (NV bit image 1) on customer receipts only.
 * Table lines: [L]col1[R]col2[R]col3.
 * Split lines: [L]label [R]value prints label left and value right on one row.
 */
public class EscPosPrinter {

    private static final String TAG = "EscPosPrinter";
    /** Connection timeout (ms). Increase if printer is slow to wake or network is slow. */
    private static final int DEFAULT_TIMEOUT_MS = 20000;
    private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]*>");
    private static final Pattern ALIGN_MARKER = Pattern.compile("\\[(L|R|C)\\]");

    /** Characters per line (80 mm, normal / mid font). Matches {@link #DEFAULT_COL_WIDTHS} total. */
    private static final int LINE_WIDTH = 48;
    private static final int LINE_WIDTH_BIG = 24;

    /** ESC/POS has no 1.5x; size="mid" is double-height only, size="big" is double-width + double-height. */
    private static final int SIZE_NORMAL = 0;
    private static final int SIZE_MEDIUM = 1;
    private static final int SIZE_BIG = 2;

    /** Default column widths for receipt table (Name, QTY, Price). */
    public static final int[] DEFAULT_COL_WIDTHS = {34, 6, 8};

    private final OutputStream out;
    private final Charset charset;

    public EscPosPrinter(OutputStream out) {
        this(out, StandardCharsets.UTF_8);
    }

    public EscPosPrinter(OutputStream out, Charset charset) {
        this.out = out;
        this.charset = charset != null ? charset : StandardCharsets.UTF_8;
    }

    /**
     * Connect to a network printer.
     *
     * @param host Printer IP (e.g. "192.168.2.100")
     * @param port Usually 9100 for raw TCP printing
     * @return printer instance; call {@link #close()} when done
     */
    public static EscPosPrinter connect(String host, int port) throws IOException {
        return connect(host, port, DEFAULT_TIMEOUT_MS);
    }

    public static EscPosPrinter connect(String host, int port, int timeoutMs) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), timeoutMs);
        socket.setSoTimeout(timeoutMs);
        return new EscPosPrinter(socket.getOutputStream());
    }

    /**
     * Connect to a USB ESC/POS printer attached to this Android device
     * (customer thermal or primary kitchen, depending on config).
     */
    public static EscPosPrinter connectUsb(Context context) throws IOException {
        return new EscPosPrinter(UsbEscPosConnection.open(context));
    }

    // --- Raw command API ---

    public EscPosPrinter write(byte[] cmd) throws IOException {
        out.write(cmd);
        return this;
    }

    public EscPosPrinter init() throws IOException {
        out.write(INIT);
        out.write(CANCEL_CONDENSED);
        out.write(FONT_NORMAL);
        out.write(REVERSE_OFF);
        out.flush();
        return this;
    }

    public EscPosPrinter text(String s) throws IOException {
        if (s != null && !s.isEmpty()) {
            out.write(s.getBytes(charset));
            out.flush();
        }
        return this;
    }

    public EscPosPrinter feedLine() throws IOException {
        out.write(FEED_LINE);
        out.flush();
        return this;
    }

    public EscPosPrinter cut() throws IOException {
        out.write(CUT_FULL);
        out.flush();
        return this;
    }

    public EscPosPrinter cutPartial() throws IOException {
        out.write(CUT_PARTIAL);
        out.flush();
        return this;
    }

    /** Pulse the cash drawer. Does not feed or cut paper. */
    public void openCashDrawer() throws IOException {
        out.write(OPEN_CASH_DRAWER);
        out.flush();
    }

    public void close() {
        try {
            out.close();
        } catch (IOException e) {
            Log.w(TAG, "close", e);
        }
    }

    // --- Formatted print (header/footer with [L]/[C]/[R], bold, underline, big) ---

    private static String stripTags(String s) {
        return s == null ? "" : TAG_PATTERN.matcher(s).replaceAll("");
    }

    /** Remove trailing spaces/tabs only; keep leading spaces for indent. */
    private static String rtrim(String s) {
        if (s == null || s.isEmpty()) return s == null ? "" : s;
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (c != ' ' && c != '\t' && c != '\r') break;
            end--;
        }
        return s.substring(0, end);
    }

    private static int countLeadingSpaces(String s) {
        if (s == null) return 0;
        int i = 0;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        return i;
    }

    private static boolean hasBgBlack(String line) {
        if (line == null) return false;
        String lower = line.toLowerCase();
        return lower.contains("color=\"bg-black\"")
                || lower.contains("color='bg-black'")
                || lower.contains("color=bg-black");
    }

    private static int parseFontSize(String line) {
        if (line == null) return SIZE_NORMAL;
        String lower = line.toLowerCase();
        if (lower.contains("size=\"big\"") || lower.contains("size='big'")) return SIZE_BIG;
        // size="medium" is normal (POS alias). Only size="mid" is double-height.
        if (lower.contains("size=\"medium\"") || lower.contains("size='medium'")) return SIZE_NORMAL;
        if (lower.contains("size=\"mid\"") || lower.contains("size='mid'")) return SIZE_MEDIUM;
        return SIZE_NORMAL;
    }

    private static void parseLine(String line, int[] outAlign, boolean[] outBold,
                                  boolean[] outUnderline, int[] outSize, boolean[] outBgBlack) {
        outBold[0] = line != null && line.contains("<b>") && line.contains("</b>");
        outUnderline[0] = line != null && (line.contains("<u>") && line.contains("</u>"));
        outSize[0] = parseFontSize(line);
        outBgBlack[0] = hasBgBlack(line);
        String clean = stripTags(line);
        int lead = countLeadingSpaces(clean);
        String marked = clean.substring(lead);
        if (marked.startsWith("[L]")) {
            outAlign[0] = 0;
        } else if (marked.startsWith("[R]")) {
            outAlign[0] = 2;
        } else if (marked.startsWith("[C]")) {
            outAlign[0] = 1;
        } else {
            outAlign[0] = 0;
        }
    }

    /**
     * Drop [L]/[C]/[R] if present. Keep leading spaces after the marker so indent is printed.
     */
    private static String stripPrefix(String clean) {
        if (clean == null) return "";
        String s = rtrim(clean);
        int lead = countLeadingSpaces(s);
        String marked = s.substring(lead);
        if (marked.startsWith("[L]") || marked.startsWith("[R]") || marked.startsWith("[C]")) {
            return marked.substring(3);
        }
        return s;
    }

    /** True when the line mixes left content with a later [R] (e.g. "[L]test [R]100" or "test [R]100"). */
    private static boolean needsCompositeLine(String clean) {
        if (clean == null || clean.isEmpty()) return false;
        int rPos = clean.indexOf("[R]");
        if (rPos < 0) return false;
        if (rPos > 0) return true;
        return clean.indexOf("[R]", 3) >= 0
                || clean.indexOf("[L]", 3) >= 0
                || clean.indexOf("[C]", 3) >= 0;
    }

    /** Collect text before/after align markers; [R] segments go to the right side. */
    private static String[] parseCompositeLine(String clean) {
        StringBuilder left = new StringBuilder();
        StringBuilder right = new StringBuilder();
        Matcher m = ALIGN_MARKER.matcher(clean);
        int lastEnd = 0;
        int currentAlign = 0;

        while (m.find()) {
            if (m.start() > lastEnd) {
                appendCompositeChunk(clean.substring(lastEnd, m.start()).trim(), currentAlign, left, right);
            }
            currentAlign = alignCharToInt(m.group(1));
            lastEnd = m.end();
        }
        if (lastEnd < clean.length()) {
            appendCompositeChunk(clean.substring(lastEnd).trim(), currentAlign, left, right);
        }
        return new String[]{left.toString(), right.toString()};
    }

    private static void appendCompositeChunk(String chunk, int align, StringBuilder left, StringBuilder right) {
        if (chunk.isEmpty()) return;
        StringBuilder target = align == 2 ? right : left;
        if (target.length() > 0) target.append(' ');
        target.append(chunk);
    }

    private static int alignCharToInt(String c) {
        if ("C".equals(c)) return 1;
        if ("R".equals(c)) return 2;
        return 0;
    }

    /** Pad left and right text to opposite ends of the line (ESC/POS has no true split alignment). */
    private static String buildLeftRightLine(String left, String right, int width) {
        left = left == null ? "" : left.trim();
        right = right == null ? "" : right.trim();
        if (left.isEmpty() && right.isEmpty()) return "";
        if (left.isEmpty()) return right;
        if (right.isEmpty()) return left;
        if (left.length() + right.length() >= width) {
            int maxLeft = width - right.length() - 1;
            if (maxLeft < 1) {
                return right.length() <= width ? right : right.substring(0, width);
            }
            if (left.length() > maxLeft) left = left.substring(0, maxLeft);
        }
        int spaces = width - left.length() - right.length();
        if (spaces < 1) spaces = 1;
        StringBuilder sb = new StringBuilder(width);
        sb.append(left);
        for (int i = 0; i < spaces; i++) sb.append(' ');
        sb.append(right);
        return sb.toString();
    }

    private void align(int a) throws IOException {
        if (a == 1) out.write(ALIGN_CENTER);
        else if (a == 2) out.write(ALIGN_RIGHT);
        else out.write(ALIGN_LEFT);
    }

    /** Combine size + underline in one ESC ! n so underline does not reset character size. */
    private void writeFontMode(int size, boolean underline) throws IOException {
        int n = 0;
        if (size == SIZE_MEDIUM) n |= 0x10;
        else if (size == SIZE_BIG) n |= 0x30;
        if (underline) n |= 0x80;
        out.write(new byte[]{0x1B, 0x21, (byte) n});
    }

    /** [C]&lt;nvlogo&gt; — print the logo stored in the printer, not a file from the POS. */
    private static boolean isNvLogoLine(String line) {
        return line != null && line.toLowerCase().contains("<nvlogo");
    }

    /** FS p 1 0, centered. Safe to call only on the customer receipt. */
    private void printStoredNvLogo() throws IOException {
        out.write(ALIGN_CENTER);
        out.write(PRINT_NV_LOGO);
        out.write(ALIGN_LEFT);
        out.write(FONT_NORMAL);
        out.flush();
        feedLine();
    }

    /** Print lines with [L]/[C]/[R], &lt;b&gt;, &lt;u&gt;, &lt;font size="mid"|"medium"|"big"&gt;, &lt;font color="bg-black"&gt;. Optionally cut at end. Call init() once before if starting a new receipt. */
    public void printFormatted(String[] lines, boolean cutAtEnd) throws IOException {
        printFormatted(lines, cutAtEnd, false);
    }

    private void printFormatted(String[] lines, boolean cutAtEnd, boolean printNvLogo) throws IOException {
        if (lines == null) return;
        for (String line : lines) {
            if (line == null) continue;
            if (isNvLogoLine(line)) {
                if (printNvLogo) {
                    printStoredNvLogo();
                }
                continue;
            }
            if (line.isEmpty()) {
                feedLine();
                continue;
            }
            int[] align = {0};
            boolean[] bold = {false}, underline = {false}, bgBlack = {false};
            int[] size = {SIZE_NORMAL};
            parseLine(line, align, bold, underline, size, bgBlack);
            String clean = stripTags(line);
            String text;
            if (needsCompositeLine(clean)) {
                String[] parts = parseCompositeLine(clean);
                int width = size[0] == SIZE_BIG ? LINE_WIDTH_BIG : LINE_WIDTH;
                text = buildLeftRightLine(parts[0], parts[1], width);
                align[0] = 0;
            } else {
                text = stripPrefix(clean);
            }
            if (text.isEmpty()) {
                feedLine();
                continue;
            }
            writeFontMode(size[0], underline[0]);
            if (bold[0]) out.write(BOLD_ON);
            else out.write(BOLD_OFF);
            align(align[0]);
            int indent = countLeadingSpaces(text);
            if (indent > 0) {
                out.write(text.substring(0, indent).getBytes(charset));
                text = text.substring(indent);
            }
            if (bgBlack[0]) out.write(REVERSE_ON);
            if (!text.isEmpty()) out.write(text.getBytes(charset));
            if (bgBlack[0]) out.write(REVERSE_OFF);
            out.write('\n');
            out.flush();
            out.write(REVERSE_OFF);
            out.write(FONT_NORMAL);
            out.write(BOLD_OFF);
            out.write(ALIGN_LEFT);
        }
        if (cutAtEnd) {
            for (int i = 0; i < 6; i++) {
                feedLine();
            }
            cut();
        }
    }

    /** Print table: each line "[L]col1[R]col2[R]col3", padded to colWidths. Call init() once before if starting a new receipt. */
    public void printTable(String[] contentLines, int[] colWidths) throws IOException {
        if (contentLines == null || colWidths == null) return;
        out.write(FONT_NORMAL);
        out.write(BOLD_OFF);
        out.write(ALIGN_LEFT);
        for (String line : contentLines) {
            if (line == null || line.trim().isEmpty()) continue;
            String[] parts = parseTableLine(line);
            StringBuilder row = new StringBuilder();
            for (int i = 0; i < colWidths.length; i++) {
                String cell = i < parts.length ? parts[i] : "";
                int w = colWidths[i];
                if (cell.length() > w) cell = cell.substring(0, w);
                else while (cell.length() < w) cell = cell + " ";
                row.append(cell);
            }
            out.write((row.toString() + "\n").getBytes(charset));
            out.flush();
        }
    }

    private static String[] parseTableLine(String line) {
        String s = stripTags(line);
        if (s.startsWith("[L]")) s = s.substring(3);
        return s.split("\\[R\\]");
    }

    /** Thermal receipt: header (formatted) + content (table) + footer (formatted + cut). */
    public void printReceipt(String header, String content, String footer, int[] colWidths) throws IOException {
        init();
        if (header != null && !header.trim().isEmpty()) {
            printFormatted(header.split("\n"), false, true);
        }
        if (content != null && !content.trim().isEmpty()) {
            printTable(content.split("\n"), colWidths != null ? colWidths : DEFAULT_COL_WIDTHS);
        }
        if (footer != null && !footer.trim().isEmpty()) {
            printFormatted(footer.split("\n"), true);
        } else {
            cut();
        }
    }

    /** Kitchen receipt: header + content (formatted) + footer (with cut). */
    public void printKitchenReceipt(String header, String content, String footer) throws IOException {
        init();
        if (header != null && !header.trim().isEmpty()) {
            printFormatted(header.split("\n"), false);
        }
        if (content != null && !content.trim().isEmpty()) {
            printFormatted(content.split("\n"), false);
        }
        if (footer != null && !footer.trim().isEmpty()) {
            printFormatted(footer.split("\n"), true);
        } else {
            cut();
        }
    }
}
