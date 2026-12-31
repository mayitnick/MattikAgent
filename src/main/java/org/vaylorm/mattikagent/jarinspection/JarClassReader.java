package org.vaylorm.mattikagent.jarinspection;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Reads class metadata without loading classes, evaluating constants or returning code/strings. */
final class JarClassReader {
    private static final Pattern INTERNAL = Pattern.compile("[\\p{L}\\p{N}_$-]+(?:/[\\p{L}\\p{N}_$-]+)*");
    private static final Pattern MEMBER = Pattern.compile("(?:[\\p{L}\\p{N}_$-]{1,160}|<init>|<clinit>)");
    private static final Pattern SIGNATURE = Pattern.compile("[\\p{L}\\p{N}_$./;:<>+*()\\[\\]^-]{1,400}");
    private static final int MAX_ROWS = 20_000;
    private static final int MAX_INTERFACES = 256;
    private final DataInputStream in;
    private int[] tags, a, b;
    private String[] utf;
    private final List<JsonObject> members = new ArrayList<>(), refs = new ArrayList<>(), calls = new ArrayList<>();
    private boolean callsTruncated;
    private final String section;
    private JarClassReader(byte[] bytes, String section) {
        this.in = new DataInputStream(new ByteArrayInputStream(bytes));
        this.section = section;
    }

    static Result parse(byte[] bytes, String section) throws IOException {
        return new JarClassReader(bytes, section).read();
    }
    record Result(JsonObject metadata, List<JsonObject> rows, boolean inputTruncated) {}

    static boolean validBinaryName(String s) {
        return s != null && s.length() <= 240 && s.indexOf('/') < 0 && INTERNAL.matcher(s.replace('.', '/')).matches();
    }
    static boolean validInternalName(String s) { return s != null && s.length() <= 240 && INTERNAL.matcher(s).matches(); }

    private Result read() throws IOException {
        if (in.readInt() != 0xcafebabe) throw malformed();
        int minor = in.readUnsignedShort(), major = in.readUnsignedShort();
        pool();
        JsonObject metadata = new JsonObject();
        int flags = in.readUnsignedShort(), thisClass = in.readUnsignedShort(), superClass = in.readUnsignedShort();
        metadata.addProperty("class", className(thisClass));
        metadata.addProperty("major_version", major);
        metadata.addProperty("minor_version", minor);
        metadata.addProperty("access_flags", flags);
        if (superClass != 0) metadata.addProperty("superclass", className(superClass));
        int interfaces = in.readUnsignedShort();
        JsonArray interfaceNames = new JsonArray();
        for (int i = 0; i < interfaces; i++) {
            String name = className(in.readUnsignedShort());
            if (i < MAX_INTERFACES) interfaceNames.add(name);
        }
        metadata.add("interfaces", interfaceNames);
        metadata.addProperty("interface_count", interfaces);
        int fields = in.readUnsignedShort();
        metadata.addProperty("field_count", fields);
        for (int i = 0; i < fields; i++) member(false);
        int methods = in.readUnsignedShort();
        metadata.addProperty("method_count", methods);
        for (int i = 0; i < methods; i++) member(true);
        attributes(metadata, false, "");
        if (in.available() != 0) throw malformed();
        if (section.equals("references")) references();
        return new Result(metadata, List.copyOf(switch (section) {
            case "references" -> refs;
            case "calls" -> calls;
            default -> members;
        }), callsTruncated);
    }

    private void pool() throws IOException {
        int n = in.readUnsignedShort();
        if (n == 0) throw malformed();
        tags = new int[n]; a = new int[n]; b = new int[n]; utf = new String[n];
        for (int i = 1; i < n; i++) {
            int tag = tags[i] = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf[i] = in.readUTF();
                case 3, 4 -> in.skipNBytes(4);
                case 5, 6 -> { in.skipNBytes(8); if (++i >= n) throw malformed(); }
                case 7, 8, 16, 19, 20 -> a[i] = in.readUnsignedShort();
                case 9, 10, 11, 12, 17, 18 -> { a[i] = in.readUnsignedShort(); b[i] = in.readUnsignedShort(); }
                case 15 -> { a[i] = in.readUnsignedByte(); b[i] = in.readUnsignedShort(); }
                default -> throw malformed();
            }
        }
    }

    private int tag(int i) throws IOException {
        if (i <= 0 || i >= tags.length || tags[i] == 0) throw malformed();
        return tags[i];
    }
    private String string(int i) throws IOException {
        if (tag(i) != 1) throw malformed();
        return utf[i];
    }
    private String className(int i) throws IOException {
        if (tag(i) != 7) throw malformed();
        String name = string(a[i]);
        if (validInternalName(name)) return name.replace('/', '.');
        // CONSTANT_Class can describe an array. It is not a class name.
        if (name.startsWith("[") && validDescriptor(name, false)) return name.replace('/', '.');
        throw malformed();
    }

    private void member(boolean method) throws IOException {
        int flags = in.readUnsignedShort();
        String name = string(in.readUnsignedShort()), descriptor = string(in.readUnsignedShort());
        if (!MEMBER.matcher(name).matches() || !validDescriptor(descriptor, method)) throw malformed();
        JsonObject row = new JsonObject();
        row.addProperty("kind", method ? "method" : "field");
        row.addProperty("name", name);
        row.addProperty("descriptor", descriptor);
        row.addProperty("access_flags", flags);
        attributes(row, method, name + descriptor);
        if (section.equals("members")) { if (members.size() < MAX_ROWS) members.add(row); else callsTruncated = true; }
    }

    private void attributes(JsonObject target, boolean method, String caller) throws IOException {
        int n = in.readUnsignedShort();
        for (int i = 0; i < n; i++) {
            String name = string(in.readUnsignedShort());
            long size = Integer.toUnsignedLong(in.readInt());
            if (size > in.available()) throw malformed();
            if ("Signature".equals(name)) {
                if (size != 2) throw malformed();
                String signature = string(in.readUnsignedShort());
                if (SIGNATURE.matcher(signature).matches()) target.addProperty("generic_signature", signature);
            } else if (method && section.equals("calls") && "Code".equals(name)) {
                byte[] attribute = in.readNBytes((int) size);
                if (attribute.length != size) throw malformed();
                readCode(attribute, caller);
            } else in.skipNBytes(size);
        }
    }

    private JsonObject memberRef(int i) throws IOException {
        int type = tag(i);
        if (type != 9 && type != 10 && type != 11 && type != 18) throw malformed();
        JsonObject row = new JsonObject();
        row.addProperty("kind", switch (type) {
            case 9 -> "field_ref"; case 10 -> "method_ref"; case 11 -> "interface_method_ref"; default -> "dynamic_callsite";
        });
        if (type == 18) row.addProperty("bootstrap_index", a[i]);
        else row.addProperty("owner", className(a[i]));
        int nt = b[i];
        if (tag(nt) != 12) throw malformed();
        String n = string(a[nt]), desc = string(b[nt]);
        if (!MEMBER.matcher(n).matches() || !validDescriptor(desc, type != 9)) throw malformed();
        row.addProperty("name", n);
        row.addProperty("descriptor", desc);
        return row;
    }

    private void references() throws IOException {
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 1; i < tags.length; i++) {
            JsonObject row;
            switch (tags[i]) {
                case 7 -> { row = new JsonObject(); row.addProperty("kind", "class_ref"); row.addProperty("owner", className(i)); }
                case 9, 10, 11, 18 -> row = memberRef(i);
                default -> { continue; }
            }
            if (refs.size() >= MAX_ROWS) { callsTruncated = true; break; } if (seen.add(row.toString())) refs.add(row);
        }
    }

    private void readCode(byte[] attribute, String caller) throws IOException {
        DataInputStream codeIn = new DataInputStream(new ByteArrayInputStream(attribute));
        codeIn.readUnsignedShort();
        codeIn.readUnsignedShort();
        long length = Integer.toUnsignedLong(codeIn.readInt());
        if (length == 0 || length > 65535 || length > codeIn.available()) throw malformed();
        byte[] code = codeIn.readNBytes((int) length);
        if (code.length != length) throw malformed();
        scan(code, caller);
        int exceptionCount = codeIn.readUnsignedShort();
        codeIn.skipNBytes((long) exceptionCount * 8);
        int subattrs = codeIn.readUnsignedShort();
        for (int i = 0; i < subattrs; i++) {
            string(codeIn.readUnsignedShort());
            long bytes = Integer.toUnsignedLong(codeIn.readInt());
            if (bytes > codeIn.available()) throw malformed();
            codeIn.skipNBytes(bytes);
        }
        if (codeIn.available() != 0) throw malformed();
    }

    /** Exact invoke instructions in this method's bytecode, not execution/reachability proof. */
    private void scan(byte[] code, String caller) throws IOException {
        int pc = 0;
        while (pc < code.length) {
            int op = code[pc] & 255;
            int len;
            if (op == 170 || op == 171) { // tableswitch / lookupswitch, aligned to code start
                int pad = (4 - ((pc + 1) & 3)) & 3, base = pc + 1 + pad;
                if (op == 170) {
                    int low = intAt(code, base + 4), high = intAt(code, base + 8);
                    long n = (long) high - low + 1;
                    if (n <= 0 || n > 16384) throw malformed();
                    len = 1 + pad + 12 + (int)n * 4;
                } else {
                    int pairs = intAt(code, base + 4);
                    if (pairs < 0 || pairs > 8192) throw malformed();
                    len = 1 + pad + 8 + pairs * 8;
                }
            } else if (op == 196) { // wide
                if (pc + 1 >= code.length) throw malformed();
                int widened = code[pc + 1] & 255;
                if (widened == 132) len = 6;
                else if ((widened >= 21 && widened <= 25) || (widened >= 54 && widened <= 58) || widened == 169) len = 4;
                else throw malformed();
            } else len = fixedLength(op);
            if (len <= 0 || len > code.length - pc) throw malformed();
            if (op >= 182 && op <= 186) {
                int index = ((code[pc + 1] & 255) << 8) | (code[pc + 2] & 255);
                int type = tag(index);
                if ((op == 182 && type != 10) || ((op == 183 || op == 184) && type != 10 && type != 11)
                        || (op == 185 && (type != 11 || code[pc + 3] == 0 || code[pc + 4] != 0))
                        || (op == 186 && (type != 18 || code[pc + 3] != 0 || code[pc + 4] != 0))) throw malformed();
                JsonObject row = memberRef(index);
                row.addProperty("caller", caller);
                row.addProperty("bytecode_offset", pc);
                row.addProperty("opcode", switch (op) {
                    case 182 -> "invokevirtual"; case 183 -> "invokespecial"; case 184 -> "invokestatic";
                    case 185 -> "invokeinterface"; default -> "invokedynamic";
                });
                if (calls.size() < MAX_ROWS) calls.add(row);
                else callsTruncated = true;
            }
            pc += len;
        }
    }
    private static int intAt(byte[] code, int i) throws IOException {
        if (i < 0 || i + 4 > code.length) throw malformed();
        return ((code[i] & 255) << 24) | ((code[i+1] & 255) << 16) | ((code[i+2] & 255) << 8) | (code[i+3] & 255);
    }
    private static int fixedLength(int op) {
        if (op < 0 || op > 201) return -1;
        if (op == 16 || op == 18 || (op >= 21 && op <= 25) || (op >= 54 && op <= 58) || op == 169 || op == 188) return 2;
        if (op == 17 || op == 19 || op == 20 || op == 132 || (op >= 153 && op <= 168)
                || (op >= 178 && op <= 184) || op == 187 || op == 189 || op == 192 || op == 193 || op == 198 || op == 199) return 3;
        if (op == 185 || op == 186 || op == 200 || op == 201) return 5;
        if (op == 197) return 4;
        if (op == 170 || op == 171 || op == 196) return -1;
        return 1;
    }

    private static boolean validDescriptor(String desc, boolean method) {
        if (desc == null || desc.length() > 400 || desc.isEmpty()) return false;
        int pos = 0;
        if (method) {
            if (desc.charAt(pos++) != '(') return false;
            while (pos < desc.length() && desc.charAt(pos) != ')') {
                pos = typeEnd(desc, pos, false);
                if (pos < 0) return false;
            }
            if (pos >= desc.length() || desc.charAt(pos++) != ')') return false;
        }
        return typeEnd(desc, pos, method) == desc.length();
    }
    private static int typeEnd(String s, int p, boolean allowVoid) {
        int arrays = 0;
        while (p < s.length() && s.charAt(p) == '[') { p++; if (++arrays > 255) return -1; }
        if (p >= s.length()) return -1;
        char c = s.charAt(p++);
        if ("BCDFIJSZ".indexOf(c) >= 0 || (c == 'V' && allowVoid && arrays == 0)) return p;
        if (c != 'L') return -1;
        int end = s.indexOf(';', p);
        return end >= 0 && validInternalName(s.substring(p, end)) ? end + 1 : -1;
    }
    private static IOException malformed() { return new IOException("Malformed or unsupported class file"); }
}
