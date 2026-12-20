package org.vaylorm.mattikagent.discord.publish;

import java.util.regex.Pattern;

record PublishInput(Mode mode, String value, String instruction) {
    enum Mode { DRAFT, DIRECT, APPROVE, DENY, INVALID }
    private static final Pattern COMMAND = Pattern.compile("(?is)^!publish(?:\\s+(.*))?$");
    private static final Pattern DRAFT = Pattern.compile("(?s)^<#([1-9][0-9]{16,19})>\\s+(.+)$");
    private static final Pattern NATURAL = Pattern.compile("(?is)^(?:пожалуйста,?\\s+)?(?:опубликуй|publish)\\s+(.+)$");
    private static final Pattern MENTION = Pattern.compile("<#([1-9][0-9]{16,19})>");
    private static final Pattern CONFIRM = Pattern.compile("(?i)^(approve|deny)\\s+([0-9a-f]{32})$");

    static PublishInput parse(String text) {
        var command = COMMAND.matcher(text.strip());
        if (!command.matches()) {
            var natural = NATURAL.matcher(text.strip());
            if (!natural.matches()) return null;
            String instruction = natural.group(1).strip();
            var mention = MENTION.matcher(instruction);
            if (mention.find()) {
                String channel = mention.group(1);
                int start = mention.start();
                int end = mention.end();
                String phrasing = (instruction.substring(0, start) + " " + instruction.substring(end)).strip();
                if (mention.find() || phrasing.isBlank() || phrasing.length() > 8000) {
                    return new PublishInput(Mode.INVALID, null, null);
                }
                return new PublishInput(Mode.DRAFT, channel, phrasing);
            }
            return draft(instruction, false, true);
        }
        String remainder = command.group(1);
        if (remainder != null) {
            var confirm = CONFIRM.matcher(remainder);
            if (confirm.matches()) return new PublishInput(
                    confirm.group(1).equalsIgnoreCase("approve") ? Mode.APPROVE : Mode.DENY,
                    confirm.group(2).toLowerCase(java.util.Locale.ROOT), null);
            if (remainder.regionMatches(true, 0, "now ", 0, 4)) return draft(remainder.substring(4).strip(), true, false);
            return draft(remainder, false, false);
        }
        return new PublishInput(Mode.INVALID, null, null);
    }

    private static PublishInput draft(String text, boolean direct, boolean implicitOrigin) {
        var matcher = DRAFT.matcher(text);
        if (matcher.matches() && !matcher.group(2).isBlank() && matcher.group(2).length() <= 8000) {
            return new PublishInput(direct ? Mode.DIRECT : Mode.DRAFT, matcher.group(1), matcher.group(2));
        }
        if (implicitOrigin && !text.startsWith("<#") && !text.isBlank() && text.length() <= 8000) {
            return new PublishInput(Mode.DRAFT, null, text);
        }
        return new PublishInput(Mode.INVALID, null, null);
    }
}
