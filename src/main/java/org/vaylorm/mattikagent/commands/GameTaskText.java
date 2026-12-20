package org.vaylorm.mattikagent.commands;

import java.util.ArrayList;
import java.util.List;

final class GameTaskText {
    static final int PAGE_LINES = 7;

    private GameTaskText() {}

    static String preview(String text) {
        String body = clean(text).replaceFirst("(?s)^\\s*#+\\s*", "")
                .replaceAll("[*`]", "").replaceAll("\\s+", " ").strip();
        int characters = body.codePointCount(0, body.length());
        return characters > 170 ? body.substring(0, body.offsetByCodePoints(0, 167)).stripTrailing() + "…" : body;
    }

    static List<String> reportLines(String report) {
        String text = clean(report);
        if (text.codePointCount(0, text.length()) > 40_000) {
            text = text.substring(0, text.offsetByCodePoints(0, 40_000)) + "\n[Отчёт сокращён: превышен лимит текста.]";
        }
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\\R", -1)) {
            String rest = line;
            while (rest.codePointCount(0, rest.length()) > 68) {
                int limit = rest.offsetByCodePoints(0, 68);
                int space = rest.lastIndexOf(' ', limit);
                int end = space >= 30 ? space : limit;
                lines.add(rest.substring(0, end));
                rest = rest.substring(end).stripLeading();
            }
            lines.add(rest);
        }
        return List.copyOf(lines);
    }

    static String clean(String text) {
        if (text == null) return "";
        return text.replaceAll("[\\p{Cc}&&[^\\n\\r\\t]]", "").replace('§', ' ').replace("\t", "    ");
    }
}
