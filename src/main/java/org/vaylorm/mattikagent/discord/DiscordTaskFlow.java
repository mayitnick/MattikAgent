package org.vaylorm.mattikagent.discord;

import org.vaylorm.mattikagent.agent.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** Shared task identity, serial channel queue and single live card for either JDA version. */
final class DiscordTaskFlow implements AutoCloseable {
    static final String PREFIX = "mattik:task:";
    private static final Set<String> FILE_TOOLS = Set.of("read_config","write_config","edit_file",
            "delete_file","rollback_file","patch_yaml_config","inspect_archive");
    private final ConcurrentHashMap<String,Task> tasks = new ConcurrentHashMap<>();
    private final Map<String,CompletedDetail> completed = new LinkedHashMap<>();
    private static final int MAX_COMPLETED_DETAILS=100;
    private record CompletedDetail(String guild,String channel,String owner,String message,String summary,String checkpoint,boolean verification) {}
    record Verification(String cardId,String checkpoint,String guild,String channel,String owner,String message) {}
    private final Set<String> claimedVerification = new HashSet<>();
    private final Map<String,Long> pendingVerificationInput = new HashMap<>();
    static final String WORKS_FEEDBACK="Проверено: работает";
    static final int MAX_FIX_CHARS=1900;
    private static final long INPUT_TTL_NANOS=TimeUnit.MINUTES.toNanos(10);
    private final ConcurrentHashMap<String,CompletableFuture<Void>> pipelines = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r,"Mattik-Discord-progress"); t.setDaemon(true); return t;
    });
    private volatile boolean closed;
    interface Observer {
        void accepted(Task task);
        void finished(Task task, QueryResult result, Throwable error);
    }
    private volatile Observer observer;
    void setObserver(Observer observer) { this.observer = observer; }
    private void notifyAccepted(Task task) {
        Observer listener = observer;
        if (listener != null) try { listener.accepted(task); } catch (RuntimeException | LinkageError ignored) { }
    }
    private void notifyFinished(Task task, QueryResult result, Throwable error) {
        Observer listener = observer;
        if (listener != null) try { listener.finished(task,result,error); } catch (RuntimeException | LinkageError ignored) { }
    }

    record Card(String title,String description,String footer,int color,boolean terminal,
                boolean stopping,boolean summarizeAvailable,String resumeId,boolean waitingVerification,boolean detailsAvailable,List<String> overflow) {}
    interface Transport {
        CompletableFuture<String> create(Card card,String taskId);
        CompletableFuture<Void> edit(Card card,String taskId);
        void overflow(List<String> parts);
    }

    DiscordTaskFlow() {
        // Real elapsed-time updates even while the provider has produced no response.
        scheduler.scheduleWithFixedDelay(() -> tasks.values().forEach(Task::refresh),2,2,TimeUnit.SECONDS);
    }

    Task submit(String guild,String channel,String owner,String author,boolean attachment,
                Transport transport,Function<Task,CompletableFuture<QueryResult>> runner,Consumer<QueryResult> accounting) {
        return submit(guild,channel,owner,author,attachment,transport,runner,accounting,"","");
    }

    Task submit(String guild,String channel,String owner,String author,boolean attachment,
                Transport transport,Function<Task,CompletableFuture<QueryResult>> runner,Consumer<QueryResult> accounting,
                String modeBadge,String model) {
        Task task = new Task(guild,channel,owner,author,attachment,transport,modeBadge,model);
        if (closed) { accounting.accept(null); return task; }
        tasks.put(task.id(),task);
        task.admitted=true;
        notifyAccepted(task);
        // ACK queued requests immediately; work still serializes by channel.
        CompletableFuture<String> sent;
        try { sent = Objects.requireNonNull(transport.create(task.card(),task.id())); }
        catch (RuntimeException ex) { sent = CompletableFuture.failedFuture(ex); }
        CompletableFuture<Void> bound = sent.handle((messageId,error) -> {task.bind(messageId);return null;});
        pipelines.compute(channel,(key,previous) -> {
            CompletableFuture<Void> start=previous==null?CompletableFuture.completedFuture(null):previous;
            return start.handle((v,e)->null).thenComposeAsync(v->bound).thenCompose(v->{
                CompletableFuture<QueryResult> work;
                try { work=task.begin(closed,runner); }
                catch(RuntimeException ex){work=CompletableFuture.failedFuture(ex);}
                return work.handle((result,error)->{
                    try{accounting.accept(result);}finally{task.finish(result,error);rememberDetails(task);tasks.remove(task.id(),task);notifyFinished(task,result,error);}
                    return (Void)null;
                });
            });
        }).whenComplete((v,e)->pipelines.computeIfPresent(channel,(k,current)->current.isDone()?null:current));
        return task;
    }
    boolean hasTasks(String channel) {
        return tasks.values().stream().anyMatch(t->t.channel.equals(channel)&&!t.isTerminal());
    }
    static String component(String taskId,String action){return PREFIX+taskId+":"+action;}
    // Resume uses the durable engine ID, not the ephemeral card ID. The engine
    // must recheck the checkpoint's actor and session before replay; gateways recheck ACL.
    static String resumeComponentId(String componentId){
        if(componentId==null||!componentId.startsWith(PREFIX)||!componentId.endsWith(":resume"))return null;
        String id=componentId.substring(PREFIX.length(),componentId.length()-":resume".length());
        return isTaskId(id)?id:null;
    }
    static boolean isTaskId(String id){
        return id!=null&&id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    private synchronized void rememberDetails(Task task){
        CompletedDetail d=task.completedDetail();
        if(d==null)return;
        // The same engine task may park again; controls from an earlier card cannot resume it.
        if(!d.checkpoint().isBlank()) invalidateVerification(d.guild(),d.channel(),d.owner(),d.checkpoint());
        completed.put(task.id(),d);
        if(completed.size()>MAX_COMPLETED_DETAILS){
            String oldest=completed.keySet().iterator().next();
            completed.remove(oldest);claimedVerification.remove(oldest);pendingVerificationInput.remove(oldest);
        }
    }
    static String verificationComponentId(String componentId,String action){
        String suffix=":"+action;
        if(componentId==null||!componentId.startsWith(PREFIX)||!componentId.endsWith(suffix))return null;
        String id=componentId.substring(PREFIX.length(),componentId.length()-suffix.length());
        return isTaskId(id)?id:null;
    }
    private Verification verification(String cardId,String guild,String channel,String message,String actor,boolean allowed){
        CompletedDetail d=completed.get(cardId);
        if(closed||!allowed||d==null||!d.verification()||claimedVerification.contains(cardId)
                ||!d.guild().equals(guild)||!d.channel().equals(channel)||!d.owner().equals(actor)
                ||!d.message().equals(message)||!isTaskId(d.checkpoint()))return null;
        return new Verification(cardId,d.checkpoint(),guild,channel,actor,message);
    }
    synchronized Verification openVerificationInput(String cardId,String guild,String channel,String message,String actor,boolean allowed){
        Verification v=verification(cardId,guild,channel,message,actor,allowed);
        if(v!=null)pendingVerificationInput.put(cardId,System.nanoTime()+INPUT_TTL_NANOS);
        return v;
    }
    synchronized Verification claimWorks(String cardId,String guild,String channel,String message,String actor,boolean allowed){
        Verification v=verification(cardId,guild,channel,message,actor,allowed);
        if(v!=null){claimedVerification.add(cardId);pendingVerificationInput.remove(cardId);}
        return v;
    }
    synchronized Verification claimFix(String cardId,String guild,String channel,String message,String actor,boolean allowed,String text){
        if(!validFix(text))return null;
        CompletedDetail d=completed.get(cardId);
        // Modals may omit the origin message; only a still-live, previously opened card grants scope.
        if(d==null)return null;
        Verification v=verification(cardId,guild,channel,message==null?d.message():message,actor,allowed);
        Long expiry=pendingVerificationInput.get(cardId);
        if(v==null||expiry==null||System.nanoTime()-expiry>=0)return null;
        claimedVerification.add(cardId);pendingVerificationInput.remove(cardId);
        return v;
    }
    /** Identifies only a reply to a known verification card; ordinary channel messages are untouched. */
    synchronized boolean isVerificationReply(String guild,String channel,String message){
        return completed.values().stream().anyMatch(d->d.verification()&&d.guild().equals(guild)
                &&d.channel().equals(channel)&&d.message().equals(message));
    }
    synchronized Verification claimFixReply(String guild,String channel,String message,String actor,boolean allowed,String text){
        if(!validFix(text))return null;
        for(var e:completed.entrySet()){
            if(e.getValue().message().equals(message))return claimFix(e.getKey(),guild,channel,message,actor,allowed,text);
        }
        return null;
    }
    synchronized void releaseVerification(Verification v){
        if(v!=null&&completed.containsKey(v.cardId())){
            claimedVerification.remove(v.cardId());
            // Re-open the input using the card after any failed admission.
        }
    }
    synchronized void invalidateVerification(String guild,String channel,String owner,String checkpoint){
        if(checkpoint.isBlank())return;
        completed.forEach((id,d)->{
            if(d.guild().equals(guild)&&d.channel().equals(channel)&&d.owner().equals(owner)&&d.checkpoint().equals(checkpoint)){
                claimedVerification.add(id);pendingVerificationInput.remove(id);
            }
        });
    }
    static boolean validFix(String text){return text!=null&&!text.isBlank()&&text.strip().length()<=MAX_FIX_CHARS;}
    static String fixFeedback(String text){return "При проверке в игре обнаружена проблема: "+text.strip();}

    private synchronized String details(String id,String guild,String channel,String message,String actor,boolean allowed){
        CompletedDetail d=completed.get(id);
        if(!allowed||d==null||!d.guild().equals(guild)||!d.channel().equals(channel)
                ||!d.message().equals(message)||!d.owner().equals(actor))return "Подробности недоступны.";
        return d.summary();
    }

    /** Null means another plugin's component; unauthorized controls disclose no task data. */
    String click(String componentId,String guild,String channel,String message,String actor,boolean currentlyAllowed) {
        if(componentId==null||!componentId.startsWith(PREFIX))return null;
        String suffix=componentId.substring(PREFIX.length());
        int colon=suffix.lastIndexOf(':');
        if(colon<1)return "Эта панель больше не активна.";
        String taskId=suffix.substring(0,colon), action=suffix.substring(colon+1);
        if("details".equals(action))return details(taskId,guild,channel,message,actor,currentlyAllowed);
        Task task=tasks.get(taskId);
        if(task==null||task.isTerminal())return "Эта задача уже завершена или панель устарела.";
        if(!currentlyAllowed||!task.matches(guild,channel,message,actor))
            return "Управлять задачей может только её автор с текущим доступом к MattikAgent.";
        return task.act(action);
    }
    String textControl(String channel,String actor,boolean summarize){
        Task task=tasks.values().stream().filter(t->t.channel.equals(channel)&&t.owner.equals(actor)&&!t.isTerminal())
                .min(Comparator.comparingLong(t->t.startedNanos)).orElse(null);
        return task==null?"У вас нет активной задачи в этом канале.":task.act(summarize?"summary":"stop");
    }
    String textSteer(String guild,String channel,String actor,String taskId,String text,boolean currentlyAllowed){
        Task task=tasks.get(taskId);
        if(!currentlyAllowed || task==null || !task.guild.equals(guild) || !task.channel.equals(channel)
                || !task.owner.equals(actor)) return "Задача недоступна или принадлежит другому автору.";
        return task.steer(text);
    }
    @Override public void close(){
        closed=true;scheduler.shutdownNow();
        tasks.values().forEach(task->{task.act("stop");task.finish(null,null);});
        tasks.clear();
        synchronized(this){completed.clear();claimedVerification.clear();pendingVerificationInput.clear();}
    }

    static final class Task {
        final String id=UUID.randomUUID().toString();
        final String guild,channel,owner,author,modeBadge,model;
        final boolean attachment;
        private boolean admitted;
        boolean admitted() { return admitted; }
        final long startedNanos=System.nanoTime();
        final AgentEngine.PlayerTaskControl control=new AgentEngine.PlayerTaskControl();
        private final Transport transport;
        private String messageId="",lastPhase="В очереди",memory="";
        private List<ActionStep> steps=List.of();
        private Runnable attachmentStop=()->{};
        private boolean bound,running,stopRequested,summarizeRequested,terminal,terminalSent;
        private QueryResult result;
        private Throwable error;
        private CompletableFuture<Void> edits=CompletableFuture.completedFuture(null);

        Task(String guild,String channel,String owner,String author,boolean attachment,Transport transport){
            this(guild,channel,owner,author,attachment,transport,"","");
        }
        Task(String guild,String channel,String owner,String author,boolean attachment,Transport transport,String modeBadge,String model){
            this.guild=guild;this.channel=channel;this.owner=owner;this.author=author;this.attachment=attachment;this.transport=transport;
            this.modeBadge=Objects.toString(modeBadge,"");this.model=Objects.toString(model,"");
        }
        String id(){return id;}
        AgentEngine.PlayerTaskControl control(){return control;}
        synchronized long completedOperations(){return steps.size();}
        synchronized void onAttachmentStop(Runnable stop){attachmentStop=Objects.requireNonNull(stop);}
        synchronized void bind(String message){
            bound=true;
            if(message!=null)messageId=message;
            if(terminal)sendTerminal();
        }
        synchronized boolean matches(String guild,String channel,String message,String actor){
            return !terminal&&!messageId.isBlank()&&this.guild.equals(guild)&&this.channel.equals(channel)
                    &&this.messageId.equals(message)&&this.owner.equals(actor);
        }
        synchronized boolean isTerminal(){return terminal;}
        AgentProgressListener listener(){return this::update;}
        synchronized void update(String status,List<ActionStep> completed){
            if(terminal)return;
            if(status!=null&&!status.isBlank()){
                lastPhase=safe(status,130);
                if(lastPhase.startsWith("Контекст проекта:"))memory=lastPhase;
            }
            if(completed!=null)steps=List.copyOf(completed);
        }
        synchronized CompletableFuture<QueryResult> begin(boolean closed,Function<Task,CompletableFuture<QueryResult>> runner){
            // Register exact task control and attachment cancel callback under the same lock as stop.
            if(closed||terminal||stopRequested||summarizeRequested){
                stopRequested=true;
                return CompletableFuture.completedFuture(new QueryResult("Задача остановлена до запуска. Действия не выполнялись.",List.of(),0));
            }
            running=true;lastPhase=attachment?"Разбор вложений":"Подготовка запроса";
            refresh();
            return Objects.requireNonNull(runner.apply(this));
        }
        synchronized String steer(String text){
            if(terminal||attachment||stopRequested||summarizeRequested) return "Эту задачу уже нельзя уточнить.";
            String answer=control.steer(text);
            refresh();
            return answer;
        }
        synchronized String act(String action){
            if(terminal)return "Задача уже завершена.";
            if("status".equals(action))return statusText();
            if("steer".equals(action)) {
                if (attachment || stopRequested || summarizeRequested) return "Эту задачу уже нельзя уточнить.";
                return "Отправьте в этот канал команду: `!steer " + id + " ваше уточнение`";
            }
            if(!"stop".equals(action)&&!"summary".equals(action))return "Неизвестное действие панели.";
            if(stopRequested||summarizeRequested)return "Остановка уже запрошена. "+statusText();
            boolean summarize="summary".equals(action)&&!attachment&&running;
            if(summarize){summarizeRequested=true;control.requestSummary();}
            else{stopRequested=true;control.cancel();if(attachment&&running)attachmentStop.run();}
            refresh();
            return summarize?"Запрошена пауза. Уже начатый шаг может закончиться; состояние будет сохранено."
                    :"Остановка запрошена. Уже выполненные изменения не откатываются автоматически.";
        }
        synchronized String statusText(){
            return phase()+" · "+elapsed()+" · "+TaskPresentation.counts(steps).compact();
        }

        private String phase(){
            if(stopRequested)return "Остановка запрошена";
            if(summarizeRequested)return "Пауза запрошена";
            if(!running||attachment)return lastPhase;
            String value=control.phase();
            return value==null||value.isBlank()?lastPhase:safe(value,130);
        }
        private String elapsed(){
            long seconds=TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-startedNanos);
            return seconds<60?seconds+" с":seconds/60+" мин "+seconds%60+" с";
        }
        /** One outstanding progress edit, then terminal edit; stale heartbeats cannot overwrite it. */
        synchronized void refresh(){
            if(terminal||messageId.isBlank()||!edits.isDone())return;
            try{edits=Objects.requireNonNull(transport.edit(card(),id));}
            catch(RuntimeException ignored){edits=CompletableFuture.completedFuture(null);}
        }
        synchronized void finish(QueryResult result,Throwable error){
            if(terminal)return;
            terminal=true;this.result=result;this.error=error;
            if(result!=null&&result.steps()!=null)steps=List.copyOf(result.steps());
            if(error!=null)java.util.logging.Logger.getLogger(DiscordTaskFlow.class.getName())
                    .warning("MattikAgent task "+diagnosticId()+" failed: "+TaskPresentation.unwrap(error).getClass().getSimpleName());
            sendTerminal();
        }
        // If shutdown occurs before initial message receipt, wait for binding so the
        // actual queued card is cleared instead of creating a second orphaned panel.
        private void sendTerminal(){
            if(!bound||terminalSent)return;
            terminalSent=true;
            Card finalCard=card();
            edits=edits.handle((v,e)->null).thenCompose(v->{
                try{return transport.edit(finalCard,id);}
                catch(RuntimeException ex){return CompletableFuture.failedFuture(ex);}
            }).whenComplete((v,e)->transport.overflow(finalCard.overflow()));
        }
        synchronized Card card(){
            String title;int color=0x3B82F6;StringBuilder desc=new StringBuilder();
            if(!terminal){
                title=!running?"⏳ Mattik AI Agent • В очереди":stopRequested||summarizeRequested?"⏸️ Mattik AI Agent • Остановка...":"⚡ Mattik AI Agent • Выполнение задачи...";
                desc.append("🔍 *").append(phase()).append("*\n\n");
                if(!running)desc.append("Запрос принят, ждёт предыдущую задачу канала.\n");
                else if(steps.isEmpty())desc.append("Инструменты ещё не завершали действий.\n");
                if(stopRequested||summarizeRequested)color=0xF59E0B;
            }else{
                AgentEngine.PlayerTaskState state=control.state();
                if(error!=null||result==null&&!stopRequested){title="❌ Ошибка Mattik AI Agent";color=0xEF4444;}
                else if(stopRequested&&(!running||attachment||result==null)){title="⏹️ Mattik AI Agent • Остановлено";color=0xF59E0B;}
                else if(attachment){title="💬 Ответ Mattik AI Agent • Вложения";color=0xF59E0B;}
                else{
                    title=switch(state){
                        case DONE->"💬 Ответ Mattik AI Agent";case STOPPED->"⏹️ Mattik AI Agent • Остановлено";
                        case SUMMARY->"📋 Итог Mattik AI Agent";case PAUSED->"⏸️ Mattik AI Agent • Приостановлена";case LIMITED->"⚠️ Mattik AI Agent • Неполный результат";
                        case WAITING_VERIFICATION->"🧪 Mattik AI Agent • Готово к проверке в игре";
                        case ERROR->"❌ Ошибка Mattik AI Agent";
                    };
                    color=state==AgentEngine.PlayerTaskState.ERROR?0xEF4444:0xF59E0B;
                }

            }
            if(!terminal&&!memory.isBlank())desc.append(memory).append("\n");
            var steering=control.steeringStatus();
            if(steering.accepted()>0)desc.append("**Уточнения:** принято ").append(steering.accepted())
                    .append(" · применено ").append(steering.applied()).append(terminal?" · не применено ":" · ожидает ")
                    .append(terminal?steering.accepted()-steering.applied():steering.waiting()).append("\n");
            if(!terminal)appendOperations(desc);
            else if(TaskPresentation.counts(steps).unverified()>0)
                desc.append("⚠️ Часть действий ещё не проверена.\n");
            List<String> overflow=new ArrayList<>();
            if(terminal){
                String taskId=diagnosticId();
                String text=result!=null?Objects.toString(result.content(),""):"";
                if(error!=null || result==null&&!stopRequested || control.state()==AgentEngine.PlayerTaskState.ERROR){
                    String diagnostic=TaskPresentation.errorText(error,control.terminalReason(),taskId);
                    text=diagnostic+(text.isBlank()?"":"\n\n"+text);
                }else if(result==null)text="Задача остановлена при выключении сервиса.";
                if(control.resumable() && isTaskId(control.taskId()) && !attachment
                        && control.state()!=AgentEngine.PlayerTaskState.WAITING_VERIFICATION)
                    text=TaskPresentation.pauseReason(control.terminalReason())+"\n\n"+text+"\n\nПродолжить сохранённую задачу: !resume "+taskId;
                if(control.resumable() && isTaskId(control.taskId()) && control.state()==AgentEngine.PlayerTaskState.WAITING_VERIFICATION && !attachment)
                    text=TaskPresentation.verificationNotice()+"\n\n"+text
                            +"\n\nПосле проверки нажмите «Всё работает» или «Нужно исправить».";
                desc.append(control.state()==AgentEngine.PlayerTaskState.WAITING_VERIFICATION&&!attachment
                        ?"\n**🧪 Что дальше:**\n":"\n**💬 Результат:**\n");
                int limit=Math.max(500,3900-desc.length()),end=slice(text,limit);
                desc.append(text,0,end);
                for(String rest=text.substring(end);!rest.isEmpty();){int n=slice(rest,1900);overflow.add(rest.substring(0,n));rest=rest.substring(n);}
            }
            boolean paused=terminal&&!attachment&&control.resumable()&&isTaskId(control.taskId());
            String footer=(modeBadge.isBlank()?"":safe(modeBadge,30)+" • ")+"@"+safe(author,80)+" • Время: "+elapsed()
                    +" • Операций: "+steps.size()+" • "+(paused?"Состояние сохранено":terminal?"Запуск завершён":"В процессе...");
            if(terminal&&result!=null)footer+=" • Токены: "+compactTokens(result.totalTokens());
            return new Card(title,desc.toString(),footer,color,terminal,stopRequested||summarizeRequested,running&&!attachment,
                    paused?diagnosticId():"",paused&&control.state()==AgentEngine.PlayerTaskState.WAITING_VERIFICATION,terminal&&!attachment&&!messageId.isBlank(),List.copyOf(overflow));
        }
        private void appendOperations(StringBuilder desc){
            desc.append("**📋 Лог действий (всего: ").append(steps.size()).append("):**\n");
            if(steps.size()>10)desc.append("*(Ранее: ").append(steps.size()-10).append(" операций)*\n");
            for(int i=Math.max(0,steps.size()-10);i<steps.size();i++){
                ActionStep step=steps.get(i);
                desc.append(TaskPresentation.receipt(step).icon).append(" ").append(safeToolName(step.toolName()));
                String target=safeTarget(step);
                if(!target.isBlank())desc.append(" · ").append(target);
                String observation=step.observation();
                if(observation!=null&&!observation.isBlank())desc.append(" · ").append(safe(observation,120));
                desc.append("\n");
            }
        }
        synchronized CompletedDetail completedDetail(){
            if(!terminal||attachment||messageId.isBlank())return null;
            StringBuilder desc=new StringBuilder("Идентификатор: "+diagnosticId()+"\n");
            if(!model.isBlank())desc.append("Модель: ").append(safe(model,100)).append("\n");
            if(result!=null)desc.append("Обработано: ").append(result.totalTokens()).append(" токенов (вход + выход, не стоимость)\n");
            if(!memory.isBlank())desc.append(memory).append("\n");
            desc.append(TaskPresentation.counts(steps).compact()).append("\nПроверки не доказывают выполнение всей цели.\n");
            appendOperations(desc);
            String text=desc.toString();
            var terminalCard=card();
            return new CompletedDetail(guild,channel,owner,messageId,text.substring(0,slice(text,1900)),terminalCard.resumeId(),terminalCard.waitingVerification());
        }
        private String diagnosticId(){String value=control.taskId();return value==null||value.isBlank()?id:value;}
    }

    private static String compactTokens(long total){
        if(total>=1_000_000)return String.format(Locale.ROOT,"%.1fM",total/1_000_000.0);
        if(total>=1_000)return String.format(Locale.ROOT,"%.1fk",total/1_000.0);
        return Long.toString(total);
    }
    private static int slice(String text,int limit){int n=Math.min(text.length(),limit);if(n>0&&n<text.length()&&Character.isHighSurrogate(text.charAt(n-1)))n--;return n;}
    private static String safe(String value,int limit){
        String s=Objects.toString(value,"").replaceAll("[\\p{Cntrl}]+"," ")
            .replace("@","＠").replace((char)96,(char)39).replace("*","").replace("_"," ");
        return s.substring(0,slice(s,limit));
    }
    private static String safeToolName(String tool){
        return switch(Objects.toString(tool,"")){
            case "read_config"->"Чтение файла";case "write_config"->"Запись файла";
            case "edit_file","patch_yaml_config"->"Правка файла";case "delete_file"->"Удаление файла";
            case "rollback_file"->"Откат файла";case "execute_command"->"Команда сервера";
            case "player_action"->"Действие в мире";case "list_directory","search_files","grep_files"->"Поиск";
            case "validate_artifact"->"Проверка артефакта";case "get_server_logs"->"Проверка журналов";case "get_server_stats"->"Состояние сервера";
            case "load_skill","find_skills"->"Поиск навыка";case "save_skill"->"Сохранение навыка";
            case "search_docs","open_docs","docs_search","docs_open"->"Документация";case "web_search","web_open","web_fetch"->"Интернет"; case "list_plugin_jars","list_jar_classes","inspect_jar_class"->"Анализ JAR";default->"Инструмент";
        };
    }
    private static String safeTarget(ActionStep step){
        if(step.toolName()==null||!FILE_TOOLS.contains(step.toolName())||step.target()==null)return "";
        String path=step.target().replace('\\','/'),leaf=path.substring(path.lastIndexOf('/')+1);
        // Only a plausible basename, never a command/URL/query or content.
        if(!leaf.matches("[\\p{L}\\p{N}_. -]{1,90}")||
                leaf.toLowerCase(Locale.ROOT).matches(".*(password|passwd|secret|token|credential|api.?key|authorization).*"))return "";
        return String.valueOf((char)96)+leaf+(char)96;
    }
}
