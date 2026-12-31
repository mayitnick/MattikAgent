package org.vaylorm.mattikagent.diagnostics;

import java.util.*;
import java.util.function.LongSupplier;

/** One-use proof of interactive command ingress. No identity assumptions about Paper's sender wrappers. */
public final class InteractivePanelCommandGate {
    private static final long TTL_NANOS=2_000_000_000L;
    private static final Set<String> LABELS=Set.of("agent","ai","magent","mattikagent:agent","mattikagent:ai","mattikagent:magent");
    private record Grant(List<String> args,long issued){}
    private final Map<String,Grant> grants=new HashMap<>();
    private final LongSupplier now;
    public InteractivePanelCommandGate(){this(System::nanoTime);}
    InteractivePanelCommandGate(LongSupplier now){this.now=now;}
    public static boolean isPanelCommand(String line){
        if(line==null)return false;
        String cleaned=line.strip();if(cleaned.startsWith("/"))cleaned=cleaned.substring(1).strip();
        String[] parts=cleaned.split("\\s+");
        return parts.length>=2&&LABELS.contains(parts[0].toLowerCase(Locale.ROOT))&&"webpanel".equalsIgnoreCase(parts[1]);
    }
    public synchronized void offer(String actor,String line){
        if(actor==null||!isPanelCommand(line))return;
        String cleaned=line.strip();if(cleaned.startsWith("/"))cleaned=cleaned.substring(1).strip();
        String[] parts=cleaned.split("\\s+");
        List<String> args=normalize(Arrays.copyOfRange(parts,1,parts.length));
        if(args.size()<2)return;
        long time=now.getAsLong();grants.values().removeIf(g->time-g.issued()>=TTL_NANOS);
        if(grants.size()>=256&&!grants.containsKey(actor))return;
        grants.put(actor,new Grant(args,time));
    }
    private static List<String> normalize(String[] args){
        var result=new ArrayList<>(Arrays.asList(args));
        if(!result.isEmpty())result.set(0,result.getFirst().toLowerCase(Locale.ROOT));
        if(result.size()>1)result.set(1,result.get(1).toLowerCase(Locale.ROOT));
        return List.copyOf(result);
    }
    public synchronized boolean consume(String actor,String[] args){
        Grant g=grants.remove(actor);
        return g!=null&&now.getAsLong()-g.issued()<TTL_NANOS&&g.args().equals(normalize(args));
    }
}
