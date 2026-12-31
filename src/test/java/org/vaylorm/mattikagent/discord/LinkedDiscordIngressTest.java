package org.vaylorm.mattikagent.discord;

import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.agent.QueryResult;
import org.vaylorm.mattikagent.linked.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class LinkedDiscordIngressTest {
    @Test void authenticatedMockDiscordIngressMirrorsOnlyToOwnerAndPreservesPrimaryResult() throws Exception {
        UUID player=UUID.randomUUID(), other=UUID.randomUUID();
        DiscordTaskScope scope=new DiscordTaskScope("11","22","33");
        var links=new VerifiedAccountLinks(new VerifiedAccountLinks.Directory() {
            public String discordFor(UUID p) { return p.equals(player)?"33":p.equals(other)?"44":null; }
            public UUID playerFor(String d) { return d.equals("33")?player:d.equals("44")?other:null; }
        });
        var enabled=new AtomicBoolean(true);
        var bridge=new LinkedTaskContinuity(links,scope::equals,enabled::get);
        var taskResult=new CompletableFuture<QueryResult>();
        var terminalCard=new AtomicBoolean();
        var mirrored=new CountDownLatch(1);
        var notice=new AtomicReference<LinkedTaskContinuity.Terminal>();
        var transport=new DiscordTaskFlow.Transport() {
            public CompletableFuture<String> create(DiscordTaskFlow.Card card,String taskId) {
                return CompletableFuture.completedFuture("card-message");
            }
            public CompletableFuture<Void> edit(DiscordTaskFlow.Card card,String taskId) {
                if(card.terminal())terminalCard.set(true);
                return CompletableFuture.completedFuture(null);
            }
            public void overflow(List<String> parts) { }
        };
        try(var flow=new DiscordTaskFlow()) {
            flow.setObserver(new DiscordTaskFlow.Observer() {
                public void accepted(DiscordTaskFlow.Task task) {
                    bridge.track(task.id(),new DiscordTaskScope(task.guild,task.channel,task.owner),
                            task.control()::taskId,task.control()::totalTokens,task.control()::totalTokens);
                }
                public void finished(DiscordTaskFlow.Task task,QueryResult result,Throwable error) {
                    // Same transport-independent observer sequence as production gateway.
                    var item=bridge.finish(task.id(),"Done",result.content(),false,result.totalTokens()).orElseThrow();
                    notice.set(item);
                    mirrored.countDown();
                }
            });
            var task=flow.submit("11","22","33","admin",false,transport,t->taskResult,r->{});
            assertEquals(1,bridge.progressFor(player,true).size());
            assertTrue(bridge.progressFor(other,true).isEmpty());
            assertTrue(bridge.progressFor(player,false).isEmpty());
            taskResult.complete(new QueryResult("private result",List.of(),100,20,5));
            assertTrue(mirrored.await(3,TimeUnit.SECONDS));
            assertTrue(terminalCard.get(),"original Discord terminal card was still sent");
            assertEquals(25,notice.get().totalTaskTokens());
            assertEquals(player,bridge.recipient(notice.get()).orElseThrow());
            assertEquals("private result",notice.get().privatePreview());
            assertTrue(bridge.progressFor(player,true).isEmpty());
            assertTrue(bridge.continuationFor(player,true,task.id()).isEmpty());
        }
    }
}
