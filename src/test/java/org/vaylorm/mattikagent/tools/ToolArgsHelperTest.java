package org.vaylorm.mattikagent.tools;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ToolArgsHelperTest {

    @Test
    void извлекаетПутьИзРазныхАлиасов() {
        JsonObject args = new JsonObject();
        args.addProperty("file_path", "plugins/config.yml");
        assertEquals("plugins/config.yml", ToolArgsHelper.getPath(args));

        JsonObject args2 = new JsonObject();
        args2.addProperty("path", "  plugins/a.yml  ");
        assertEquals("plugins/a.yml", ToolArgsHelper.getPath(args2));

        JsonObject args3 = new JsonObject();
        args3.addProperty("file", "   ");
        assertNull(ToolArgsHelper.getPath(args3));

        assertNull(ToolArgsHelper.getPath(null));
    }

    @Test
    void извлекаетOldNewTextИContent() {
        JsonObject args = new JsonObject();
        args.addProperty("old_string", "a");
        args.addProperty("new_string", "b");
        assertEquals("a", ToolArgsHelper.getOldText(args));
        assertEquals("b", ToolArgsHelper.getNewText(args));

        JsonObject args2 = new JsonObject();
        args2.addProperty("search", "x");
        args2.addProperty("replace", "y");
        assertEquals("x", ToolArgsHelper.getOldText(args2));
        assertEquals("y", ToolArgsHelper.getNewText(args2));

        JsonObject args3 = new JsonObject();
        args3.addProperty("text", "hello");
        assertEquals("hello", ToolArgsHelper.getContent(args3));
        assertNull(ToolArgsHelper.getContent(new JsonObject()));
    }
}
