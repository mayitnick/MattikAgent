package org.vaylorm.mattikagent.skills;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.tools.impl.FindSkillsTool;
import org.vaylorm.mattikagent.tools.impl.LoadSkillTool;
import org.vaylorm.mattikagent.tools.impl.SaveSkillTool;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SkillManagerTest {
    @TempDir Path root;
    final AtomicReference<String> env = new AtomicReference<>("jars-v1");
    SkillManager manager() { return new SkillManager(root.toFile(), env::get); }
    Path dir() { return root.resolve("plugins/MattikAgent/skills"); }
    void file(String relative, String text) throws Exception {
        Path p = dir().resolve(relative); Files.createDirectories(p.getParent()); Files.writeString(p, text);
    }
    static String header(String name, String desc) { return "---\nname: \""+name+"\"\ndescription: \""+desc+"\"\n---\n\n"; }
    @Test void importsLegacyAndPrefersCanonicalWithoutDeletingEither() throws Exception {
        var m = manager(); file("origin.md", "# Legacy\nold"); file("origin/SKILL.md", header("origin","Current")+"new");
        file("alpha.md", "# Alpha\nbody");
        assertEquals(2,m.listSkills().size()); assertEquals("alpha",m.listSkills().getFirst().name());
        var skill=m.loadSkill("origin"); assertEquals("new",skill.content()); assertTrue(skill.info().legacyDuplicate());
        assertEquals(SkillManager.Status.NEEDS_REVIEW,skill.info().status());
        assertTrue(Files.exists(dir().resolve("origin.md"))); assertEquals("# Legacy\nold", Files.readString(dir().resolve("origin.md")));
    }
    @Test void repeatedFrontMatterIsStrippedAndModelCannotSelfVerify() throws Exception {
        var m=manager(); String injected=header("foreign","False")+header("foreign","False")+"# Recipe\nactual";
        var saved=m.save("Example","Current",injected,null,"Denizen 1.3.4","test statement");
        assertTrue(saved.success()); assertEquals(SkillManager.Status.DRAFT,saved.info().status());
        assertEquals("# Recipe\nactual",m.loadSkill("example").content());
        String disk=Files.readString(dir().resolve("example/SKILL.md")); assertEquals(1,disk.lines().filter(line->line.startsWith("description:")).count());
        assertFalse(disk.contains("name: \"foreign\""));
        assertTrue(m.save("example","Current",disk,saved.info().version(),"Denizen 1.3.4","test statement").unchanged());
    }
    @Test void updateRequiresCurrentVersionAndArchivesExactBytes() throws Exception {
        var a=manager();file("test/SKILL.md",header("test","Old")+"historical content\r\n");
        var old=a.loadSkill("test"); byte[] before=Files.readAllBytes(old.info().file().toPath());
        assertFalse(a.save("test","New","changed",null,"","").success());
        var result=manager().save("test","New","changed",old.info().version(),"Skript 2.16", "Observed parse");
        assertTrue(result.success()); assertNotEquals(old.info().version(),result.info().version());
        assertArrayEquals(before, Files.readAllBytes(dir().resolve(".history/test/"+old.info().version()+".md")));
        assertFalse(a.save("test","Bad","stale overwrite",old.info().version(),"","").success());
        assertEquals("changed",manager().loadSkill("test").content());
    }
    @Test void exactDuplicatesDeniedAndSearchReturnsStableCatalog() {
        var m=manager(); assertTrue(m.save("b","Denizen console","same recipe",null,"Denizen","").success());
        assertFalse(m.save("x","Other","same recipe",null,"","").success());
        assertTrue(m.save("a","Skript console","different",null,"Skript","").success());
        assertEquals("a",m.listSkills().getFirst().name()); assertEquals(1,m.findSkills("denizen console").size());
        assertEquals("b",m.findSkills("denizen").getFirst().name());
    }
    @Test void manualVerificationExpiresOnInventoryOrContentChange() throws Exception {
        var m=manager();var draft=m.save("x","Recipe","body",null,"Skript","");
        assertFalse(m.verify("x","bad","operator","Checked on server").success());
        assertFalse(m.verify("x",draft.info().version(),"operator","").success());
        var reviewed=m.verify("x",draft.info().version().substring(0,12),"operator","Validated in test world");
        assertTrue(reviewed.success()); assertEquals(SkillManager.Status.VERIFIED,manager().loadSkill("x").info().status());
        env.set("jars-v2"); assertEquals(SkillManager.Status.NEEDS_REVIEW,m.loadSkill("x").info().status());
        env.set("jars-v1"); Files.writeString(dir().resolve("x/SKILL.md"),"\nchanged",StandardOpenOption.APPEND);
        assertEquals(SkillManager.Status.NEEDS_REVIEW,m.loadSkill("x").info().status());
        var recent=m.loadSkill("x");var newDraft=m.save("x","Recipe","new body",recent.info().version(),"Skript","");
        assertEquals(SkillManager.Status.DRAFT,newDraft.info().status());
    }
    @Test void unknownEnvironmentCannotApprove() {
        var m=manager();var draft=m.save("x","Recipe","body",null,"","");env.set("");
        assertFalse(m.verify("x",draft.info().version(),"operator","test").success());
    }
    @Test void outOfBandJarChangesInvalidateApproval() throws Exception {
        Files.writeString(root.resolve("server.jar"),"server v1"); var m=new SkillManager(root.toFile());
        var d=m.save("x","Recipe","body",null,"","");assertTrue(d.success());
        assertTrue(m.verify("x",d.info().version(),"operator","test").success());
        Path jar=root.resolve("plugins/test.jar");Files.writeString(jar,"plugin v2");
        assertEquals(SkillManager.Status.NEEDS_REVIEW,m.loadSkill("x").info().status());
    }
    @Test void pathTraversalRejectedAndIndirectDuplicateNotIndexed() throws Exception {
        var m=manager(); Files.writeString(root.resolve("secret.md"),"confidential");
        assertNull(m.loadSkill("../../../secret"));assertFalse(m.save("../secret","Bad","bad",null,"","").success());
        assertNull(m.loadSkill("a/b"));assertFalse(m.save("bad name","Bad","bad",null,"","").success());
        assertFalse(m.save("x","bad\nheader","body",null,"","").success());
        assertFalse(m.save("x","desc","x".repeat(24_001),null,"","").success());
        assertEquals("confidential",Files.readString(root.resolve("secret.md")));
    }
    @Test void concurrentUpdatesSameRevisionOnlyOneWins() throws Exception {
        var m=manager();var first=m.save("x","desc","body",null,"","");
        try(var ex=Executors.newVirtualThreadPerTaskExecutor()) {
            var f=ex.submit(()->manager().save("x","desc","body1",first.info().version(),"","").success());
            var g=ex.submit(()->manager().save("x","desc","body2",first.info().version(),"","").success());
            assertNotEquals(f.get(),g.get());
        }
        assertTrue(m.loadSkill("x").content().matches("body[12]"));
    }
    @Test void toolRoundTripShowsStatusAndVersionAndIgnoresClaimedVerification() {
        var m=manager();var write=new SaveSkillTool(m);var read=new LoadSkillTool(m);
        JsonObject args=new JsonObject();args.addProperty("name","denizen-test");args.addProperty("description","Denizen recipe");args.addProperty("content","sample");args.addProperty("status","VERIFIED");
        var saved=write.execute(args);assertTrue(saved.get("success").getAsBoolean());assertEquals("DRAFT",saved.get("status").getAsString());
        assertTrue(saved.get("created").getAsBoolean());
        var loaded=read.execute(args);assertEquals("sample",loaded.get("content").getAsString());assertEquals(saved.get("version"),loaded.get("version"));
        assertFalse(write.execute(args).get("success").getAsBoolean());args.addProperty("expected_version",saved.get("version").getAsString());
        assertTrue(write.execute(args).get("unchanged").getAsBoolean());
        JsonObject q=new JsonObject();q.addProperty("query","denizen");assertEquals(1,new FindSkillsTool(m).execute(q).getAsJsonArray("matches").size());
    }
    @Test void boundedCatalogEscapesMarkup() {
        var m=manager(); assertTrue(m.save("x","<fake> & bad","body",null,"","").success());
        var catalog=m.buildSkillsPromptSnippet();assertTrue(catalog.contains("&lt;fake&gt; &amp; bad"));assertFalse(catalog.contains("<fake>"));
        assertTrue(catalog.contains("DRAFT"));
    }
    @Test void damagedLegacyUtf8CannotBeSilentlyOverwritten() throws Exception {
        var m=manager(); Path path=dir().resolve("bad/SKILL.md"); Files.createDirectories(path.getParent());
        byte[] raw={(byte)0xC3, 0x28}; Files.write(path,raw);
        assertNull(m.loadSkill("bad")); assertFalse(m.save("bad","desc","new body",null,"","").success());
        assertArrayEquals(raw,Files.readAllBytes(path));
    }
}