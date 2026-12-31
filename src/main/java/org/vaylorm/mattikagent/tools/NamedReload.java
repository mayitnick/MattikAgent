package org.vaylorm.mattikagent.tools;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Only an unambiguous exact Skript basename or exact Denizen command.
 * Parsing identifies receipt scope; it never authorizes or invokes a command. */
public final class NamedReload {
    private static final Pattern SKRIPT = Pattern.compile("(?iu)^/?(?:skript:)?(?:sk|skript)\\s+reload\\s+(.+)$");
    private static final Pattern DENIZEN = Pattern.compile("(?iu)^/?(?:denizen:)?denizen\\s+reload\\s+scripts$");
    private NamedReload() {}
    public static boolean denizenScripts(String command) {
        return DENIZEN.matcher(Objects.toString(command, "").strip()).matches();
    }
    public static String skriptBasename(String command) {
        var match=SKRIPT.matcher(Objects.toString(command, "").strip());
        if (!match.matches()) return "";
        String name=match.group(1).strip();
        if (name.length() >= 2 && ((name.charAt(0)==34 && name.charAt(name.length()-1)==34)
                || (name.charAt(0)==39 && name.charAt(name.length()-1)==39))) name=name.substring(1,name.length()-1);
        if (name.isBlank() || name.length()>180 || name.equals(".") || name.equals("..")
                || name.codePoints().anyMatch(c->Character.isISOControl(c)||c==47||c==92||c==58||c==42||c==63||c==34||c==60||c==62||c==124)) return "";
        String lower=name.toLowerCase(Locale.ROOT);
        if (Set.of("all","scripts","config","aliases").contains(lower)) return "";
        return lower.endsWith(".sk") ? name : name+".sk";
    }
}
