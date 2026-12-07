package com.leo.trashvpn;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.*;
import java.util.*;

final class SelectionCache {
    private final SharedPreferences prefs;
    private final String key;
    private final WarpProfile.Protocol protocol;
    private final ScanIntensity level;
    private final IpFamily family;
    SelectionCache(Context context, WarpProfile.Protocol protocol, ScanIntensity level) {
        this(context,protocol,IpFamily.V4,level);
    }
    SelectionCache(Context context,WarpProfile.Protocol protocol,IpFamily family,ScanIntensity level) {
        // v0.2.0 measured two traces per candidate. Its existing data belongs to medium.
        this(context,protocol,family,level,protocol==WarpProfile.Protocol.WWARP?chainKey(WarpChain.active(context,level),level):
                protocol.name()+".device"+family.keySuffix+(level==ScanIntensity.MEDIUM?"":"."+level.name()));
    }
    private SelectionCache(Context context,WarpProfile.Protocol protocol,IpFamily family,ScanIntensity level,String key) {
        if (!family.supported(protocol)) throw new IllegalArgumentException("Unsupported cache family");
        this.protocol=protocol; this.level=level; this.key=key; this.family=family;
        prefs=context.getSharedPreferences(protocol==WarpProfile.Protocol.WWARP?"warp-chain-scores-v1":"node-scores-v2",
                Context.MODE_PRIVATE);
    }
    private static String chainKey(WarpChain.Scope scope,ScanIntensity level) {
        return scope==null?null:"inner."+level.name()+"."+scope.key();
    }
    static SelectionCache chain(Context c,WarpChain.Scope scope,ScanIntensity level) {
        return new SelectionCache(c,WarpProfile.Protocol.WWARP,IpFamily.V4,level,chainKey(scope,level));
    }
    static SelectionCache carrier(Context c,WarpProfile.Protocol outer,ScanIntensity level) {
        if (!WarpChain.wireGuard(outer)) throw new IllegalArgumentException("Invalid carrier protocol");
        return new SelectionCache(c,WarpProfile.Protocol.WWARP,IpFamily.V4,level,"outer."+level.name()+"."+outer.name());
    }
    List<NodeSelection.Score> load() {
        return load(System.currentTimeMillis(),true);
    }
    List<NodeSelection.Score> history() {
        return load(System.currentTimeMillis(),false);
    }
    private List<NodeSelection.Score> load(long now,boolean freshOnly) {
        List<NodeSelection.Score> scores = new ArrayList<>();
        if (key==null) return scores;
        Set<String> seen=new HashSet<>();
        try {
            JSONArray array = new JSONArray(prefs.getString(key,"[]"));
            for (int i=0; i<Math.min(array.length(),level.cacheSize); i++) {
                try {
                    JSONObject o = array.getJSONObject(i);
                    String ep=o.getString("ep");
                    if (!NodeSelection.allowed(protocol,family,ep)) continue;
                    long time=o.getLong("t");
                    NodeSelection.Score s;
                    if (protocol==WarpProfile.Protocol.WWARP) {
                        if (o.getInt("n")!=DesktopSelection.Policy.forLevel(level).echoes()) continue;
                        s=NodeSelection.Score.desktop(ep,o.getLong("ms"),
                                new DesktopSelection.Quality(o.getInt("ok"),o.getInt("n"),o.getLong("udp")),time);
                    } else if (o.has("samples")) {
                        JSONArray raw=o.getJSONArray("samples");
                        if (raw.length()>ScanIntensity.HIGH.samples) continue;
                        long[] samples=new long[raw.length()];
                        for (int j=0; j<samples.length; j++) samples[j]=raw.getLong(j);
                        s=NodeSelection.Score.measured(ep,samples,time);
                    } else {
                        // No invented percentiles/jitter for data saved by older versions.
                        s=new NodeSelection.Score(ep,o.getInt("ok"),o.getInt("n"),o.getLong("ms"),time);
                    }
                    if (family==IpFamily.V6 && !verifiedIpv6Samples(s)) continue;
                    if ((freshOnly?s.fresh(now):s.time>0 && s.time<=now) && seen.add(ep)) scores.add(s);
                } catch (JSONException | IllegalArgumentException ignored) { }
            }
        } catch (JSONException ignored) { }
        Collections.sort(scores);
        return scores;
    }
    static List<NodeSelection.Score> loadAll(Context context,WarpProfile.Protocol protocol) {
        return loadAll(context,protocol,IpFamily.V4);
    }
    static List<NodeSelection.Score> loadAll(Context context,WarpProfile.Protocol protocol,IpFamily family) {
        if (protocol==WarpProfile.Protocol.WWARP) throw new IllegalArgumentException("WARP chain cache requires an exact scope");
        List<NodeSelection.Score> scores=new ArrayList<>();
        long now=System.currentTimeMillis();
        for(ScanIntensity level:ScanIntensity.values())
            scores.addAll(new SelectionCache(context,protocol,family,level).load(now,true));
        Collections.sort(scores);
        Set<String> seen=new HashSet<>();
        scores.removeIf(score->!seen.add(score.endpoint));
        return scores;
    }
    void save(List<NodeSelection.Score> scores) throws JSONException {
        if (key==null) throw new JSONException("WARP carrier not selected");
        List<NodeSelection.Score> sorted=new ArrayList<>(scores);
        Collections.sort(sorted);
        JSONArray arr=new JSONArray();
        Set<String> seen=new HashSet<>();
        for (NodeSelection.Score s:sorted) {
            if (arr.length()==level.cacheSize) break;
            boolean desktop=protocol==WarpProfile.Protocol.WWARP;
            if (!NodeSelection.allowed(protocol,family,s.endpoint) || desktop!=(s.desktop!=null)
                    || (desktop && s.desktop.sent()!=DesktopSelection.Policy.forLevel(level).echoes())
                    || (family==IpFamily.V6 && !verifiedIpv6Samples(s))
                    || !seen.add(s.endpoint)) continue;
            JSONObject row=new JSONObject().put("ep",s.endpoint).put("ok",s.successes).put("n",s.attempts)
                    .put("ms",s.ms).put("t",s.time);
            // Persist the tiny raw sample set, not a hardcoded score. Any future ranking
            // change can recompute its metrics; the original count/mean fields remain readable.
            long[] samples=s.samples();
            if (desktop) {
                row.put("udp",s.desktop.rttMs());
            } else if (samples!=null) {
                JSONArray raw=new JSONArray();
                for (long sample:samples) raw.put(sample);
                row.put("samples",raw);
            }
            arr.put(row);
        }
        // Write verified results before the journal advances past the corresponding endpoint.
        if (!prefs.edit().putString(key,arr.toString()).commit()) throw new JSONException("Could not persist rankings");
    }
    private boolean verifiedIpv6Samples(NodeSelection.Score score) {
        long[] points=score.samples();
        return points!=null && points.length==level.samples && score.successes>=2 && points[points.length-1]>0;
    }
}
