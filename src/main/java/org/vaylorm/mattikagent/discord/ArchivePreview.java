package org.vaylorm.mattikagent.discord;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Read-only ZIP index and a few UTF-8 previews. Entry paths never become filesystem paths. */
final class ArchivePreview {
    private static final int MAX_ENTRIES = 150;
    private static final int MAX_LISTED = 60;
    private static final int MAX_PREVIEWS = 4;
    private static final int MAX_ENTRY_BYTES = 64 * 1024;
    private static final int MAX_EXCERPT = 2_500;

    record Preview(String text, int listed, int total, int read) {}

    private ArchivePreview() {}

    static Preview read(Path file, String caption, Predicate<String> isText) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile(), StandardCharsets.UTF_8)) {
            int total = zip.size();
            var entries = zip.entries();
            var found = new ArrayList<ZipEntry>();
            for (int i = 0; i < MAX_ENTRIES && entries.hasMoreElements(); i++) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory() && usableName(entry.getName())) found.add(entry);
            }

            String question = caption.toLowerCase(Locale.ROOT);
            found.sort(Comparator.comparingInt((ZipEntry entry) -> {
                String name = entry.getName().toLowerCase(Locale.ROOT);
                String leaf = name.substring(name.lastIndexOf('/') + 1);
                return question.contains(name) || question.contains(leaf) ? 0 : 1;
            }));

            StringBuilder output = new StringBuilder("Оглавление ZIP (всего записей, включая папки: ")
                    .append(total).append("):\n");
            int listed = Math.min(MAX_LISTED, found.size());
            for (ZipEntry entry : found.subList(0, listed)) {
                output.append("- ").append(entry.getName()).append('\n');
            }
            if (listed < total) output.append("[Список может быть неполным.]\n");

            List<ZipEntry> previews = found.stream().filter(entry -> isText.test(entry.getName()))
                    .filter(entry -> entry.getSize() >= 0 && entry.getSize() <= MAX_ENTRY_BYTES)
                    .limit(MAX_PREVIEWS).toList();
            int read = 0;
            for (ZipEntry entry : previews) {
                try (var in = zip.getInputStream(entry)) {
                    byte[] data = in.readNBytes(MAX_ENTRY_BYTES + 1);
                    if (data.length > MAX_ENTRY_BYTES) continue;
                    String body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
                    if (body.indexOf('\0') >= 0) continue;
                    int end = Math.min(body.length(), MAX_EXCERPT);
                    if (end > 0 && Character.isHighSurrogate(body.charAt(end - 1))) end--;
                    output.append("\nДанные из записи ZIP: ").append(entry.getName()).append('\n')
                            .append(body, 0, end).append('\n');
                    if (end < body.length()) output.append("[Показано только начало записи.]\n");
                    read++;
                } catch (IOException ignored) {
                    // A corrupt or non-UTF-8 member does not make the index unusable.
                }
            }
            output.append("\nРазобрано текстовых записей: ").append(read)
                    .append(". Не делай выводов о содержимом записей, которые не были прочитаны.");
            return new Preview(output.toString(), listed, total, read);
        }
    }

    private static boolean usableName(String name) {
        if (name.isBlank() || name.length() > 200 || name.contains("\\") || name.contains(":")
                || name.codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT)) return false;
        for (String part : name.split("/", -1)) {
            if (part.isBlank() || part.equals(".") || part.equals("..")) return false;
        }
        return true;
    }
}
