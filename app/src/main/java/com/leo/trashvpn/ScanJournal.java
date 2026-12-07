package com.leo.trashvpn;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.json.*;

/** Persist an immutable plan and the boundary between waves. In-flight work may replay, never skip. */
final class ScanJournal {
    private static final String PREFS="selection-progress-v1";
    final List<String> plan, pending;
    int cursor;
    final long created;
    private final SharedPreferences prefs;
    private final String key;
    private boolean finished;
    private ScanJournal(SharedPreferences prefs,String key,List<String> plan,List<String> pending,
                        int cursor,long created,boolean finished) {
        this.prefs=prefs; this.key=key; this.plan=Collections.unmodifiableList(plan); this.pending=pending;
        this.cursor=cursor; this.created=created; this.finished=finished;
    }
    private static String key(WarpProfile.Protocol p,IpFamily family,ScanIntensity level) {
        return p.name()+".true"+family.keySuffix+"."+level.name();
    }

    static synchronized ScanJournal open(Context c,WarpProfile.Protocol p,ScanIntensity level,
                                         List<String> hints,boolean resample) throws Exception {
        return open(c,p,IpFamily.V4,level,hints,resample);
    }
    static synchronized ScanJournal open(Context c,WarpProfile.Protocol p,IpFamily family,ScanIntensity level,
                                         List<String> hints,boolean resample) throws Exception {
        int cap=family==IpFamily.V6?Ipv6Candidates.limit(p,level):level.poolSize();
        return open(c,key(p,family,level),cap,()->NodeSelection.candidates(p,family,hints,new Random(),level,cap),
                ep->NodeSelection.allowed(p,family,ep),resample);
    }

    static synchronized ScanJournal open(Context c,String key,ScanIntensity level,Supplier<List<String>> plan,
                                        Predicate<String> allowed,boolean resample) throws Exception {
        return open(c,key,level.poolSize(),plan,allowed,resample);
    }

    private static ScanJournal open(Context c,String key,int cap,Supplier<List<String>> plan,
                                    Predicate<String> allowed,boolean resample) throws Exception {
        SharedPreferences prefs=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
        long now=System.currentTimeMillis();
        if (!resample) {
            ScanJournal prior=read(prefs,key,cap,allowed,now);
            if (prior!=null) {
                if (prior.finished) {
                    prior.finished=false; // Automatic fallback may continue an already successful run.
                    prior.save();
                }
                return prior;
            }
        }
        ScanJournal fresh=new ScanJournal(prefs,key,plan.get(),
                new ArrayList<>(),0,now,false);
        fresh.save();
        return fresh;
    }

    static boolean canContinue(Context c,WarpProfile.Protocol p,ScanIntensity level) {
        return canContinue(c,p,IpFamily.V4,level);
    }
    static boolean canContinue(Context c,WarpProfile.Protocol p,IpFamily family,ScanIntensity level) {
        return canContinue(c,key(p,family,level),family==IpFamily.V6?Ipv6Candidates.limit(p,level):level.poolSize(),
                ep->NodeSelection.allowed(p,family,ep));
    }
    static boolean canContinue(Context c,String key,ScanIntensity level,Predicate<String> allowed) {
        return canContinue(c,key,level.poolSize(),allowed);
    }
    private static boolean canContinue(Context c,String key,int cap,Predicate<String> allowed) {
        SharedPreferences prefs=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
        ScanJournal journal=read(prefs,key,cap,allowed,System.currentTimeMillis());
        return journal!=null && !journal.finished;
    }

    private static ScanJournal read(SharedPreferences prefs,String key,int cap,Predicate<String> allowed,long now) {
        try {
            JSONObject j=new JSONObject(prefs.getString(key,"{}"));
            long created=j.getLong("created");
            if (created<=0 || created>now || now-created>=NodeSelection.TTL) return null;
            int cursor=j.getInt("cursor");
            List<String> plan=list(j.getJSONArray("plan"),allowed,cap),pending=list(j.getJSONArray("pending"),allowed,cap);
            if (cursor>=0 && cursor<=plan.size() && plan.subList(0,cursor).containsAll(pending)
                    && (cursor<plan.size() || !pending.isEmpty()))
                return new ScanJournal(prefs,key,plan,pending,cursor,created,j.optBoolean("finished"));
        } catch (JSONException | IllegalArgumentException ignored) { }
        return null;
    }
    private static List<String> list(JSONArray a,Predicate<String> allowed,int max) throws JSONException {
        if(a.length()>max) throw new JSONException("Oversize plan");
        Set<String> unique=new LinkedHashSet<>();
        for(int i=0;i<a.length();i++) {
            String ep=a.getString(i);
            if (!allowed.test(ep) || !unique.add(ep)) throw new JSONException("Invalid plan");
        }
        return new ArrayList<>(unique);
    }
    void finish() throws Exception {
        finished=true;
        save();
    }
    void save() throws Exception {
        String value=new JSONObject().put("created",created).put("cursor",cursor).put("finished",finished)
            .put("plan",new JSONArray(plan)).put("pending",new JSONArray(pending)).toString();
        if(!prefs.edit().putString(key,value).commit()) throw new java.io.IOException("Failed to persist selection");
    }
}
