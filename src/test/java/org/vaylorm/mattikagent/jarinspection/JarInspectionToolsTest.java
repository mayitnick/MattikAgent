package org.vaylorm.mattikagent.jarinspection;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

class JarInspectionToolsTest {
    @TempDir Path root;
    static class Fixture {
        List<String> list;
        int calculate(int a) {
            switch(a) { case 0: a++; break; case 1: a--; break; case 2: a *= 2; break; }
            switch(a) { case 12: a++; break; case 600: a--; break; case 2000: a *= 2; break; }
            Runnable runnable = () -> System.out.println("secret-literal-not-for-model");
            if (a == 5) runnable.run();
            return Math.abs(a);
        }
    }
    static String binary = Fixture.class.getName();
    private ToolRegistry registry() throws Exception {
        Path plugins=Files.createDirectories(root.resolve("plugins"));
        try(ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(plugins.resolve("Fixture.jar")))) {
            String entry=binary.replace('.','/')+".class";
            try(InputStream in=Fixture.class.getResourceAsStream("/"+entry)) { put(zip,entry,in.readAllBytes()); }
            put(zip,"config.yml","password: hidden-config-not-for-model".getBytes());
            put(zip,"Bad.class",new byte[]{1,2,3,4});
            put(zip,"Large.class",new byte[2*1024*1024+1]);
            try(InputStream in=Fixture.class.getResourceAsStream("/"+entry)) { put(zip,"Wrong.class",in.readAllBytes()); }
            put(zip,"../Escape.class",new byte[]{1});
            put(zip,"META-INF/versions/21/Future.class",new byte[]{1});
        }
        try(ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(root.resolve("Outside.jar")))) {
            put(zip,"Secret.class",new byte[]{1});
        }
        ToolRegistry registry=new ToolRegistry(); JarInspectionTools.register(registry,root.toFile()); return registry;
    }
    private static void put(ZipOutputStream out,String n,byte[] content) throws IOException {
        out.putNextEntry(new ZipEntry(n)); out.write(content); out.closeEntry();
    }
    static JsonObject args(String... pairs) {
        JsonObject j=new JsonObject(); for(int i=0;i<pairs.length;i+=2) j.addProperty(pairs[i],pairs[i+1]); return j;
    }
    @Test void listsOnlyInstalledJarsAndClasses() throws Exception {
        ToolRegistry r=registry();
        JsonObject j=r.get("list_plugin_jars").execute(new JsonObject());
        assertTrue(j.get("success").getAsBoolean()); assertEquals(1,j.get("total_found").getAsInt());
        j=r.get("list_jar_classes").execute(args("jar","Fixture.jar","query","fiXTurE"));
        assertTrue(j.get("success").getAsBoolean()); assertEquals(1,j.get("total_found").getAsInt());
        assertTrue(j.toString().contains(binary));
        j=r.get("list_jar_classes").execute(args("jar","Fixture.jar"));
        assertTrue(j.get("success").getAsBoolean()); assertFalse(j.toString().contains("config.yml")); assertFalse(j.toString().contains("Escape")); assertFalse(j.toString().contains("Future"));
    }
    @Test void membersAndCallsitesAreSymbolicNotLiteral() throws Exception {
        ToolRegistry r=registry();
        for(String section:List.of("members","references","calls")) {
            JsonObject j=r.get("inspect_jar_class").execute(args("jar","Fixture.jar","class_name",binary,"section",section));
            assertTrue(j.get("success").getAsBoolean(),j.toString());
            assertFalse(j.toString().contains("secret-literal")); assertFalse(j.toString().contains("hidden-config"));
            assertEquals(binary,j.getAsJsonObject("metadata").get("class").getAsString());
            if(section.equals("members")) { assertTrue(j.toString().contains("(I)I")); assertTrue(j.toString().contains("generic_signature")); }
            if(section.equals("references")) { assertTrue(j.toString().contains("java.lang.Math")); assertFalse(j.toString().contains("bytecode_offset")); }
            if(section.equals("calls")) { assertTrue(j.toString().contains("java.lang.Math")); assertTrue(j.toString().contains("bytecode_offset")); assertTrue(j.toString().contains("invokedynamic")); assertTrue(j.toString().contains("invokestatic")); }
        }
    }
    @Test void rejectsTraversalMalformedAndOversized() throws Exception {
        ToolRegistry r=registry();
        for(String jar:List.of("../Outside.jar","D:/Outside.jar","Outside.jar","Fixture.JAR"))
            assertFalse(r.get("list_jar_classes").execute(args("jar",jar)).get("success").getAsBoolean());
        for(String n:List.of("Bad","Wrong","Large","../Escape","config.yml"))
            assertFalse(r.get("inspect_jar_class").execute(args("jar","Fixture.jar","class_name",n)).get("success").getAsBoolean(),n);
    }
    @Test void boundedPagingAndLiveDisable() throws Exception {
        ToolRegistry r=registry(); JsonObject p=args("jar","Fixture.jar"); p.addProperty("limit",1);
        JsonObject j=r.get("list_jar_classes").execute(p);
        assertEquals(1,j.getAsJsonArray("classes").size()); assertEquals(1,j.get("next_offset").getAsInt());
        p.addProperty("offset",1); JsonObject next=r.get("list_jar_classes").execute(p);
        assertNotEquals(j.getAsJsonArray("classes"),next.getAsJsonArray("classes"));
        AtomicBoolean enabled=new AtomicBoolean(true);
        JarInspectionTools.register(r,root.toFile(),enabled::get);
        enabled.set(false);
        assertEquals("disabled",r.get("list_plugin_jars").execute(new JsonObject()).get("error_code").getAsString());
    }
    @Test void invalidArgumentsFailAndSymlinksAreNotFollowed() throws Exception {
        ToolRegistry r=registry();
        assertFalse(r.get("list_jar_classes").execute(args("jar","Fixture.jar","path","C:/")).get("success").getAsBoolean());
        JsonObject bad=args("jar","Fixture.jar"); bad.addProperty("limit",100);
        assertFalse(r.get("list_jar_classes").execute(bad).get("success").getAsBoolean());
        try {
            Files.createSymbolicLink(root.resolve("plugins/Link.jar"),root.resolve("Outside.jar"));
            assertFalse(r.get("list_jar_classes").execute(args("jar","Link.jar")).get("success").getAsBoolean());
        } catch (IOException | UnsupportedOperationException cannotCreateSymlink) { /* Windows often disables creation */ }
    }
}