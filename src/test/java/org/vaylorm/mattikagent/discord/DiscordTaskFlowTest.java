package org.vaylorm.mattikagent.discord;

import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.agent.ActionStep;
import org.vaylorm.mattikagent.agent.QueryResult;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class DiscordTaskFlowTest {
    private static final class FakeTransport implements DiscordTaskFlow.Transport {
        final String message;
        final List<DiscordTaskFlow.Card> cards = new CopyOnWriteArrayList<>();
        final CompletableFuture<Void> firstProgress = new CompletableFuture<>();
        final boolean delay;
        final AtomicInteger updates = new AtomicInteger();
        FakeTransport(String message, boolean delay){this.message=message;this.delay=delay;}
        public CompletableFuture<String> create(DiscordTaskFlow.Card card,String taskId){
            cards.add(card);return CompletableFuture.completedFuture(message);
        }
        public CompletableFuture<Void> edit(DiscordTaskFlow.Card card,String taskId){
            cards.add(card);
            return delay&&updates.getAndIncrement()==0?firstProgress:CompletableFuture.completedFuture(null);
        }
        public void overflow(List<String> parts){}
        boolean terminal(){return cards.stream().anyMatch(DiscordTaskFlow.Card::terminal);}
    }
    private static void waitFor(java.util.function.BooleanSupplier condition) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(!condition.getAsBoolean()&&System.nanoTime()<end)Thread.sleep(10);
        assertTrue(condition.getAsBoolean(),"asynchronous condition not reached");
    }

    @Test void ownerPermissionMessageAndTaskIdentityAreAllRequired() throws Exception {
        try(var flow=new DiscordTaskFlow()){
            var transport=new FakeTransport("card1",false);
            var result=new CompletableFuture<QueryResult>();
            var started=new CountDownLatch(1);
            var task=flow.submit("guild","channel","owner","Admin",false,transport,t->{started.countDown();return result;},r->{});
            assertTrue(started.await(3,TimeUnit.SECONDS));
            String stop=DiscordTaskFlow.component(task.id(),"stop");
            assertNull(flow.click("unrelated:button","guild","channel","card1","owner",true));
            flow.click(stop,"guild","channel","card1","other",true);
            flow.click(stop,"guild","channel","card1","owner",false);
            flow.click(stop,"guild","channel","wrong-card","owner",true);
            flow.click(stop,"guild","wrong-channel","card1","owner",true);
            flow.click(stop,"wrong-guild","channel","card1","owner",true);
            assertFalse(task.control().isStopping());
            String status=flow.click(DiscordTaskFlow.component(task.id(),"status"),"guild","channel","card1","owner",true);
            assertNotNull(status);
            assertFalse(task.control().isStopping());
            flow.click(stop,"guild","channel","card1","owner",true);
            assertTrue(task.control().isStopping());
            result.complete(new QueryResult("Stopped",List.of(),1));
            waitFor(transport::terminal);
            var nextResult=new CompletableFuture<QueryResult>();
            var nextStarted=new CountDownLatch(1);
            var next=flow.submit("guild","channel","owner","Admin",false,new FakeTransport("card2",false),
                    t->{nextStarted.countDown();return nextResult;},r->{});
            assertTrue(nextStarted.await(3,TimeUnit.SECONDS));
            flow.click(stop,"guild","channel","card1","owner",true);
            assertFalse(next.control().isStopping(),"expired button must never affect the next run");
            nextResult.complete(new QueryResult("OK",List.of(),1));
        }
    }

    @Test void queuedCardStartsImmediatelyAndCancelDoesNotTouchOtherAdmin() throws Exception {
        try(var flow=new DiscordTaskFlow()){
            var firstResult=new CompletableFuture<QueryResult>();
            var firstStarted=new CountDownLatch(1);
            var first=flow.submit("g","c","alice","Alice",false,new FakeTransport("a",false),
                t->{firstStarted.countDown();return firstResult;},r->{});
            assertTrue(firstStarted.await(3,TimeUnit.SECONDS));
            var secondTransport=new FakeTransport("b",false);
            var secondRuns=new AtomicInteger();
            var second=flow.submit("g","c","bob","Bob",false,secondTransport,
                t->{secondRuns.incrementAndGet();return CompletableFuture.completedFuture(new QueryResult("unexpected",List.of(),1));},r->{});
            assertEquals(1,secondTransport.cards.size()); // visible before prior task completes
            assertEquals(0,secondRuns.get());
            flow.click(DiscordTaskFlow.component(second.id(),"stop"),"g","c","b","bob",true);
            assertFalse(first.control().isStopping());
            assertTrue(second.control().isStopping());
            firstResult.complete(new QueryResult("OK",List.of(),1));
            waitFor(secondTransport::terminal);
            assertEquals(0,secondRuns.get());
        }
    }

    @Test void delayedProgressCannotOverwriteFinalCard() throws Exception {
        try(var flow=new DiscordTaskFlow()){
            var transport=new FakeTransport("m",true);
            var result=new CompletableFuture<QueryResult>();
            var started=new CountDownLatch(1);
            var task=flow.submit("g","c","u","Admin",false,transport,t->{started.countDown();return result;},r->{});
            assertTrue(started.await(3,TimeUnit.SECONDS));
            result.complete(new QueryResult("OK",List.of(),1));
            waitFor(task::isTerminal);
            assertFalse(transport.terminal(),"final waits for outstanding edit");
            transport.firstProgress.complete(null);
            waitFor(transport::terminal);
            int after=transport.cards.size();
            task.refresh();
            assertEquals(after,transport.cards.size());
            assertTrue(transport.cards.getLast().terminal());
        }
    }

    @Test void taskCardDoesNotLeakCommandsToolOutputOrSensitiveFileNames() {
        var task=new DiscordTaskFlow.Task("g","c","u","Admin",false,new FakeTransport("m",false));
        task.update("Контекст проекта: 2 запросов · 3 файловых свидетельств",List.of(
                new ActionStep("execute_command","auth token supersecret",true,"RAW_COMMAND_OUTPUT","Команда отправлена"),
                new ActionStep("read_config","plugins/MattikAgent/token.yml",true,"SECRET_PAYLOAD","Прочитано"),
                new ActionStep("read_config","plugins/Example/items.yml",true,"FULL_FILE_DATA","Прочитано")));
        String description=task.card().description();
        assertTrue(description.contains("items.yml"));
        assertTrue(description.contains("Контекст проекта: 2"));
        assertTrue(description.contains("Команда отправлена"));
        assertFalse(description.contains("supersecret"));
        assertFalse(description.contains("token.yml"));
        assertFalse(description.contains("RAW_COMMAND_OUTPUT"));
        assertFalse(description.contains("SECRET_PAYLOAD"));
        assertFalse(description.contains("FULL_FILE_DATA"));
    }

    @Test void steeringRequiresExactOwnerGuildChannelAndCurrentPermission() throws Exception {
        try(var flow=new DiscordTaskFlow()){
            var result=new CompletableFuture<QueryResult>();
            var started=new CountDownLatch(1);
            var transport=new FakeTransport("card",false);
            var task=flow.submit("guild","channel","owner","Admin",false,transport,t->{started.countDown();return result;},r->{});
            assertTrue(started.await(3,TimeUnit.SECONDS));
            flow.textSteer("guild","channel","other",task.id(),"bad",true);
            flow.textSteer("guild","channel","owner",task.id(),"bad",false);
            flow.textSteer("wrong","channel","owner",task.id(),"bad",true);
            flow.textSteer("guild","wrong","owner",task.id(),"bad",true);
            assertEquals(0,task.control().steeringStatus().accepted());
            assertTrue(flow.click(DiscordTaskFlow.component(task.id(),"steer"),"guild","channel","card","owner",true).contains(task.id()));
            assertTrue(flow.textSteer("guild","channel","owner",task.id(),"valid",true).contains("принято"));
            assertEquals(1,task.control().steeringStatus().accepted());
            assertTrue(task.card().description().contains("принято 1"));
            result.complete(new QueryResult("OK",List.of(),1));
            waitFor(transport::terminal);
            assertFalse(flow.textSteer("guild","channel","owner",task.id(),"late",true).contains("принято"));
        }
    }
    @Test void providerFailureCardContainsTaskIdNotNullOrRawSecrets() {
        var task=new DiscordTaskFlow.Task("g","c","u","Admin",false,new FakeTransport("card",false));
        task.update("Разбираю",List.of(new ActionStep("execute_command","op secret",true,"RAW","Команда отправлена; эффект не проверен")));
        task.finish(null,new CompletionException(new RuntimeException("secret password")));
        var card=task.card();
        assertTrue(card.title().contains("Ошибка"));
        assertTrue(card.description().contains(task.id()));
        assertTrue(card.description().contains("Часть действий ещё не проверена"));
        assertFalse(card.description().contains("secret password"));
        assertFalse(card.description().contains("null"));
        assertTrue(card.resumeId().isBlank());
    }

    @Test void resumeComponentRequiresCanonicalCheckpointIdentifier() {
        String id="cb9e6264-3db8-425d-a410-c271c4bb914b";
        assertEquals(id,DiscordTaskFlow.resumeComponentId(DiscordTaskFlow.component(id,"resume")));
        assertNull(DiscordTaskFlow.resumeComponentId(DiscordTaskFlow.component(id,"stop")));
        assertNull(DiscordTaskFlow.resumeComponentId(DiscordTaskFlow.component("../other","resume")));
    }

    @Test void pausedCardPreservesPartialReportAndDurableResumeId() throws Exception {
        var task=new DiscordTaskFlow.Task("g","c","u","Admin",false,new FakeTransport("card",false));
        var control=task.control();
        // Engine contract fixture: simulate the completed safe checkpoint, not a local model run.
        String checkpoint="cb9e6264-3db8-425d-a410-c271c4bb914b";
        var type=control.getClass();
        var state=type.getDeclaredField("state");state.setAccessible(true);
        state.set(control,org.vaylorm.mattikagent.agent.AgentEngine.PlayerTaskState.PAUSED);
        var resumable=type.getDeclaredField("resumable");resumable.setAccessible(true);resumable.setBoolean(control,true);
        var id=type.getDeclaredField("taskId");id.setAccessible(true);id.set(control,checkpoint);
        var reason=type.getDeclaredField("terminalReason");reason.setAccessible(true);reason.set(control,"soft_stop");
        task.finish(new QueryResult("Проверены журналы; исправление ещё не проверено.",
                List.of(new ActionStep("get_server_logs","logs/latest.log",true,"RAW","Инструмент сообщил успех")),125),null);
        var card=task.card();
        assertTrue(card.terminal()); // end this run, not the durable task
        assertTrue(card.title().contains("Приостановлена"));
        assertTrue(card.footer().contains("Состояние сохранено"));
        assertTrue(card.description().contains("исправление ещё не проверено"));
        assertTrue(card.description().contains("!resume "+checkpoint));
        assertEquals(checkpoint,card.resumeId());
        assertFalse(card.footer().contains("закрыта"));
    }

    @Test void incompleteCardOffersResumeOnlyWhenCheckpointReallyExists() throws Exception {
        String checkpoint="cb9e6264-3db8-425d-a410-c271c4bb914b";
        for (boolean persisted : new boolean[]{false,true}) {
            var task=new DiscordTaskFlow.Task("g","c","u","Admin",false,new FakeTransport("card",false));
            var control=task.control();var type=control.getClass();
            var state=type.getDeclaredField("state");state.setAccessible(true);
            state.set(control,org.vaylorm.mattikagent.agent.AgentEngine.PlayerTaskState.LIMITED);
            var id=type.getDeclaredField("taskId");id.setAccessible(true);id.set(control,checkpoint);
            var resumable=type.getDeclaredField("resumable");resumable.setAccessible(true);resumable.setBoolean(control,persisted);
            task.finish(new QueryResult("Пока не удалось закончить",List.of(),1),null);
            assertEquals(persisted?checkpoint:"",task.card().resumeId());
            assertEquals(persisted,task.card().footer().contains("Состояние сохранено"));
            assertEquals(persisted,task.card().description().contains("!resume "+checkpoint));
        }
    }

    @Test void verificationCardIsWarmPlainAndDoesNotClaimGameplaySuccess() throws Exception {
        var task=new DiscordTaskFlow.Task("g","c","u","Admin",false,new FakeTransport("card",false),"🍃 Economy","test-model");
        task.bind("card");
        assertTrue(task.card().title().contains("В очереди"));
        var control=task.control();
        var type=control.getClass();
        var state=type.getDeclaredField("state");state.setAccessible(true);
        state.set(control,org.vaylorm.mattikagent.agent.AgentEngine.PlayerTaskState.WAITING_VERIFICATION);
        var resumable=type.getDeclaredField("resumable");resumable.setAccessible(true);resumable.setBoolean(control,true);
        var id=type.getDeclaredField("taskId");id.setAccessible(true);
        String checkpoint="cb9e6264-3db8-425d-a410-c271c4bb914b";id.set(control,checkpoint);
        task.finish(new QueryResult("1. Возьмите предмет в основную руку.\\n2. Нажмите ПКМ.\\nОжидается эффект на 17 секунд.",
                List.of(new ActionStep("validate_artifact","example.yml",true,"RAW","Статическая проверка: OK")),125,100,20),null);
        var card=task.card();
        assertTrue(card.title().startsWith("🧪 Mattik AI Agent"));
        assertTrue(card.title().contains("Готово к проверке в игре"));
        assertEquals(0xF59E0B,card.color());
        assertTrue(card.description().contains("ещё не проверяли"));
        assertTrue(card.description().contains("Нажмите ПКМ"));
        assertTrue(card.description().contains("17 секунд"));
        assertFalse(card.description().contains("Лог действий"));
        assertEquals(checkpoint,card.resumeId());
        assertTrue(card.detailsAvailable());
        assertTrue(card.footer().contains("🍃 Economy"));
        assertTrue(card.footer().contains("Токены: 120"));
    }

    @Test void finalDetailsRequireOriginalOwnerChannelMessageAndCurrentPermission() throws Exception {
        try(var flow=new DiscordTaskFlow()){
            var transport=new FakeTransport("final-card",false);
            var task=flow.submit("guild","channel","owner","Admin",false,transport,
                    t->CompletableFuture.completedFuture(new QueryResult("Краткий ответ",List.of(
                            new ActionStep("execute_command","raw secret",true,"RAW","Команда отправлена; эффект не проверен")),15,100,20)),
                    r->{});
            String button=DiscordTaskFlow.component(task.id(),"details");
            waitFor(()->flow.click(button,"guild","channel","final-card","owner",true).contains("без проверки: 1"));
            assertNotNull(transport.cards.getLast());
            assertEquals("💬 Ответ Mattik AI Agent",transport.cards.getLast().title());
            assertFalse(transport.cards.getLast().description().contains("Лог действий"));
            var details=flow.click(button,"guild","channel","final-card","owner",true);
            assertTrue(details.contains("Лог действий"));
            assertTrue(details.contains("120 токенов"));
            assertFalse(details.contains("raw secret"));
            assertEquals("Подробности недоступны.",flow.click(button,"guild","channel","final-card","other",true));
            assertEquals("Подробности недоступны.",flow.click(button,"guild","wrong","final-card","owner",true));
            assertEquals("Подробности недоступны.",flow.click(button,"guild","channel","wrong","owner",true));
            assertEquals("Подробности недоступны.",flow.click(button,"guild","channel","final-card","owner",false));
        }
    }


    private static DiscordTaskFlow.Task parkedVerification(DiscordTaskFlow flow,String message,String checkpoint) throws Exception {
        var task=flow.submit("guild","channel","owner","Admin",false,new FakeTransport(message,false),t->{
            try {
                var control=t.control();
                var state=control.getClass().getDeclaredField("state");state.setAccessible(true);
                state.set(control,org.vaylorm.mattikagent.agent.AgentEngine.PlayerTaskState.WAITING_VERIFICATION);
                var resumable=control.getClass().getDeclaredField("resumable");resumable.setAccessible(true);resumable.setBoolean(control,true);
                var id=control.getClass().getDeclaredField("taskId");id.setAccessible(true);id.set(control,checkpoint);
            } catch (ReflectiveOperationException ex) {throw new AssertionError(ex);}
            return CompletableFuture.completedFuture(new QueryResult("Проверьте предмет",List.of(),1));
        },r->{});
        waitFor(()->!flow.click(DiscordTaskFlow.component(task.id(),"details"),"guild","channel",message,"owner",true)
                .equals("Подробности недоступны."));
        return task;
    }
    @Test void verificationWorksRequiresExactOriginalCardAndIsSingleUse() throws Exception {
        try(var flow=new DiscordTaskFlow()){
            String checkpoint="cb9e6264-3db8-425d-a410-c271c4bb914b";
            var task=parkedVerification(flow,"card",checkpoint);
            assertTrue(task.card().waitingVerification());
            assertFalse(task.card().description().contains("!resume"));
            assertNull(flow.claimWorks(task.id(),"guild","channel","card","other",true));
            assertNull(flow.claimWorks(task.id(),"guild","channel","card","owner",false));
            assertNull(flow.claimWorks(task.id(),"guild","wrong","card","owner",true));
            assertNull(flow.claimWorks(task.id(),"wrong","channel","card","owner",true));
            assertNull(flow.claimWorks(task.id(),"guild","channel","wrong","owner",true));
            var claimed=flow.claimWorks(task.id(),"guild","channel","card","owner",true);
            assertNotNull(claimed);assertEquals(checkpoint,claimed.checkpoint());
            assertEquals("Проверено: работает",DiscordTaskFlow.WORKS_FEEDBACK);
            assertNull(flow.claimWorks(task.id(),"guild","channel","card","owner",true));
            flow.releaseVerification(claimed);
            assertNotNull(flow.claimWorks(task.id(),"guild","channel","card","owner",true));
        }
    }

    @Test void verificationFixRequiresOpenedInputAndBoundedFeedback() throws Exception {
        try(var flow=new DiscordTaskFlow()){
            String checkpoint="cb9e6264-3db8-425d-a410-c271c4bb914b";
            var task=parkedVerification(flow,"card",checkpoint);
            assertNull(flow.claimFix(task.id(),"guild","channel",null,"owner",true,"broken"));
            assertNull(flow.openVerificationInput(task.id(),"guild","channel","wrong","owner",true));
            assertNotNull(flow.openVerificationInput(task.id(),"guild","channel","card","owner",true));
            assertNull(flow.claimFix(task.id(),"guild","channel","wrong","owner",true,"broken"));
            assertNull(flow.claimFix(task.id(),"guild","channel",null,"owner",false,"broken"));
            assertNull(flow.claimFix(task.id(),"guild","channel",null,"other",true,"broken"));
            assertNull(flow.claimFix(task.id(),"guild","channel",null,"owner",true," "));
            assertNull(flow.claimFix(task.id(),"guild","channel",null,"owner",true,"x".repeat(1901)));
            assertNotNull(flow.claimFix(task.id(),"guild","channel",null,"owner",true,"broken"));
            assertNull(flow.claimFix(task.id(),"guild","channel",null,"owner",true,"broken again"));
            assertFalse(DiscordTaskFlow.fixFeedback("Проверено: работает").equals(DiscordTaskFlow.WORKS_FEEDBACK));
        }
    }

    @Test void discordSrvReplyCannotTargetOtherCardAndOldCardCannotResumeNewCheckpointGeneration() throws Exception {
        try(var flow=new DiscordTaskFlow()){
            String checkpoint="cb9e6264-3db8-425d-a410-c271c4bb914b";
            var task=parkedVerification(flow,"old-card",checkpoint);
            assertTrue(flow.isVerificationReply("guild","channel","old-card"));
            assertFalse(flow.isVerificationReply("guild","channel","unrelated"));
            assertFalse(flow.isVerificationReply("guild","wrong","old-card"));
            assertFalse(flow.isVerificationReply("wrong","channel","old-card"));
            assertNull(flow.claimFixReply("guild","channel","old-card","owner",true,"plain text before opening"));
            assertNotNull(flow.openVerificationInput(task.id(),"guild","channel","old-card","owner",true));
            assertNull(flow.claimFixReply("guild","channel","wrong-card","owner",true,"broken"));
            assertNull(flow.claimFixReply("guild","channel","old-card","other",true,"broken"));
            var next=parkedVerification(flow,"new-card",checkpoint);
            assertNull(flow.claimFixReply("guild","channel","old-card","owner",true,"broken"));
            assertNull(flow.claimWorks(task.id(),"guild","channel","old-card","owner",true));
            assertNotNull(flow.openVerificationInput(next.id(),"guild","channel","new-card","owner",true));
            assertNotNull(flow.claimFixReply("guild","channel","new-card","owner",true,"Обычный текст без команды"));
        }
    }
}
