package org.vaylorm.mattikagent.diagnostics;

import com.google.gson.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** Strict metadata projection. Never stores arbitrary text, targets, arguments, identifiers of users,
 * provider payloads, content or reasoning. Unknown fields and enum values are omitted. */
final class DeveloperEventBuffer {
    private static final Set<String> EVENTS=Set.of("task.started","task.ended","context.initial_budget","llm.request",
            "llm.attempt","llm.response","llm.error","tool.execution","tool.batch.rejected","loop.detected",
            "task.waiting_provider","task.model_limits","economy.pruned","smart.compact","context.shape");
    private static final Set<String> NUMBERS=Set.of("iteration","attempt","status","duration_ms","attempt_duration_ms",
            "timeout_ms","message_count","tool_count","request_chars","response_chars","estimated_input_tokens",
            "max_output_tokens_effective","max_output_tokens_ceiling","prompt_tokens","completion_tokens","cached_tokens",
            "total_tokens","history_size","steps","executed_tools","planned_tools","model_calls","iterations","result_chars",
            "retry","delay_ms","raw_chars","sent_chars","saved_chars","context_tokens","output_tokens",
            "estimated_input_budget","history_messages","system_policy_chars","system_policy_estimated_tokens",
            "skill_index_chars","skill_index_estimated_tokens","operator_instructions_chars","operator_instructions_estimated_tokens","server_context_chars","server_context_estimated_tokens","stable_prefix_chars",
            "history_json_chars","history_json_estimated_tokens","current_goal_chars","current_goal_estimated_tokens",
            "project_recall_chars","project_recall_estimated_tokens","external_recall_chars","external_recall_estimated_tokens",
            "tool_schema_json_chars","tool_schema_json_estimated_tokens","output_content_chars","output_tool_calls",
            "system_messages","system_chars","user_messages","user_chars","assistant_messages","assistant_chars",
            "tool_messages","tool_chars","max_task_tokens","max_tool_calls","max_model_calls");
    private static final Set<String> BOOLS=Set.of("success","executed","retryable","severe","resumed","usage_partial");
    private static final Set<String> STATES=Set.of("DONE","PAUSED","WAITING_VERIFICATION","STOPPED","ERROR","LIMITED","ABANDONED_ON_SHUTDOWN","RUNNING");
    private static final Set<String> REASONS=Set.of("normal","clear","compact","loop_no_progress","soft_stop","cancelled","cancelled_before_start",
            "budget_tokens","quota_budget","budget_time","budget_model_calls","budget_tools","budget_iterations","gameplay_feedback_unresolved",
            "gameplay_load_unconfirmed","gameplay_verification_pending","gameplay_admin_confirmed","queue_full","engine_unavailable",
            "engine_shutdown_in_flight","checkpoint_changed","checkpoint_unavailable","feedback_too_long","unexpected_exit","session_busy");
    private static final Set<String> ERRORS=Set.of("PROVIDER_UNAVAILABLE","RATE_LIMIT","RATE_LIMITED","QUOTA_EXCEEDED","QUOTA_EXHAUSTED","BAD_REQUEST","AUTHENTICATION_FAILED","ENDPOINT_OR_MODEL_NOT_FOUND","HTTP_ERROR","PROVIDER_API_ERROR","AUTHENTICATION",
            "UNAUTHORIZED","FORBIDDEN","NETWORK_ERROR","TIMEOUT","CONNECTION_ERROR","INVALID_RESPONSE","INVALID_CHOICES",
            "INVALID_MESSAGE","INVALID_MESSAGE_FIELD","INVALID_MESSAGE_ROLE","MALFORMED_PROVIDER_RESPONSE","INVALID_TOOL_CALLS",
            "INVALID_TOOL_CALL","INVALID_FINISH_REASON","HTTP_401","HTTP_403","HTTP_429","HTTP_500","HTTP_502","HTTP_503","HTTP_504");
    private static final Set<String> TOOLS=Set.of("read_config","validate_artifact","list_directory","search_files","grep_files",
            "edit_file","write_config","delete_file","rollback_file","patch_yaml_config","plugin_control","get_server_stats",
            "get_server_logs","execute_command","player_action","inspect_archive","load_skill","save_skill","find_skills",
            "search_docs","open_docs","web_search","web_open","web_fetch","list_plugin_jars","list_jar_classes","inspect_jar_class",
            "developer_feedback","discover_tools", "inspect_ei_access");
    private record Entry(long inserted, JsonObject data){}
    private final Deque<Entry> entries=new ArrayDeque<>();
    private final Clock clock;
    private final int capacity;
    private final long ttlMillis;
    private final boolean details;
    private long sequence;
    private boolean closed;
    DeveloperEventBuffer(Clock clock,int capacity,long ttlMillis,boolean details){
        this.clock=clock;this.capacity=Math.clamp(capacity,1,1000);this.ttlMillis=Math.clamp(ttlMillis,1000,3_600_000);this.details=details;
    }
    boolean details(){return details;}
    synchronized void accept(String type,JsonElement value){
        if(closed||!EVENTS.contains(type)||!value.isJsonObject()||("context.shape".equals(type)&&!details))return;
        JsonObject in=value.getAsJsonObject(),data=new JsonObject();
        String id=str(in,"task_id");
        if(id.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))data.addProperty("task_id",id);
        else return; // diagnostics not explicitly attached to a task are excluded
        String req=str(in,"request_id");
        if(req.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))data.addProperty("request_id",req);
        for(String key:NUMBERS){
            JsonElement v=in.get(key);
            if(v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isNumber()){
                try {long n=v.getAsLong();if(n>=0&&n<=1_000_000_000_000L)data.addProperty(key,n);}catch(RuntimeException ignored){}
            }
        }
        for(String key:BOOLS){
            JsonElement v=in.get(key);if(v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isBoolean())data.addProperty(key,v.getAsBoolean());
        }
        enumValue(in,data,"mode",Set.of("economy","tiger"));
        enumValue(in,data,"tool",TOOLS);
        enumValue(in,data,"finish_reason",Set.of("stop","tool_calls","length","content_filter","function_call","error","empty"));
        enumValue(in,data,"status",STATES);
        enumValue(in,data,"error_code",ERRORS);
        String error=str(in,"error_code");int colon=error.indexOf(':');if(colon>0&&error.substring(0,colon).matches("HTTP_[1-5][0-9]{2}")&&ERRORS.contains(error.substring(colon+1)))data.addProperty("error_code",error);
        String reason=str(in,"reason");
        if(REASONS.contains(reason))data.addProperty("reason",reason);
        else if(reason.startsWith("provider:"))data.addProperty("reason","provider");
        else if(reason.startsWith("exception:"))data.addProperty("reason","exception");
        // Guard text is deliberately mapped to a fixed broad category rather than copied.
        if(type.equals("loop.detected"))data.addProperty("reason",data.has("severe")&&data.get("severe").getAsBoolean()?"no_progress_stop":"no_progress_warning");
        if(type.equals("tool.batch.rejected"))data.addProperty("reason","batch_rejected");
        if(type.equals("llm.error")||type.equals("task.waiting_provider")) {
            if(!data.has("error_code"))data.addProperty("error_code","OTHER_PROVIDER_ERROR");
        }
        long now=clock.millis();prune(now);
        JsonObject row=new JsonObject();row.addProperty("sequence",++sequence);row.addProperty("timestamp",Instant.ofEpochMilli(now).toString());
        row.addProperty("event",type);row.add("data",data);
        entries.addLast(new Entry(now,row));
        while(entries.size()>capacity)entries.removeFirst();
    }
    private static String str(JsonObject in,String k){
        JsonElement v=in.get(k);return v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isString()?v.getAsString():"";
    }
    private static void enumValue(JsonObject in,JsonObject out,String key,Set<String> allowed){
        String s=str(in,key);if(allowed.contains(s))out.addProperty(key,s);
    }
    private void prune(long now){while(!entries.isEmpty()&&now-entries.getFirst().inserted()>=ttlMillis)entries.removeFirst();}
    synchronized void prune(){prune(clock.millis());}
    synchronized JsonObject snapshot(){
        prune(clock.millis());
        JsonArray result=new JsonArray();for(var e:entries)result.add(e.data().deepCopy());
        JsonObject out=new JsonObject();out.add("events",result);out.addProperty("capacity",capacity);out.addProperty("ttl_seconds",ttlMillis/1000);
        out.addProperty("details",details);return out;
    }
    synchronized void close(){closed=true;entries.clear();}
}
