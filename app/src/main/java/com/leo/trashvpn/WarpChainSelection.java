package com.leo.trashvpn;

import android.content.Context;
import android.os.SystemClock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.leo.trashvpn.DiagnosticLog.Topic.SELECTION;

/** A desktop-style carrier scan, then one inner worker behind that exact carrier. Never opens TUN. */
final class WarpChainSelection {
    private static final int INNER_BATCH=4, CARRIER_RECHECK_LIMIT=3, CARRIER_RECHECK_MS=4_000;
    private static final long CLEANUP_MS=1_000;

    private final Context context;
    private final WarpChain.Hops hops;
    private final ScanIntensity level;
    private final DesktopSelection.Policy policy;
    private final NetworkSettings settings;
    private final WarpChain.Identities identities;
    private final AtomicBoolean stop;
    private final LocalSelection.Progress ui;
    private final int mtu;

    private WarpChainSelection(Context c,WarpChain.Hops hops,ScanIntensity level,AtomicBoolean stop,LocalSelection.Progress ui)
            throws Exception {
        this.context=c; this.hops=hops; this.level=level; this.stop=stop; this.ui=ui;
        policy=DesktopSelection.Policy.forLevel(level);
        settings=NetworkSettings.load(c);
        mtu=settings.effectiveMtu(NetworkSettings.linkMtu(c));
        identities=WarpChain.Identities.load(c);
    }

    static List<NodeSelection.Score> run(Context c,WarpChain.Hops hops,ScanIntensity level,boolean resample,
                                         AtomicBoolean stop,LocalSelection.Progress ui) throws Exception {
        ChainProbe.running(stop);
        long started=SystemClock.elapsedRealtime();
        ui.show(LocalSelection.Step.PREPARE,R.string.scan_load_history,new UiText(R.string.scan_continue_background),5);
        WarpChainSelection scan=new WarpChainSelection(c,hops,level,stop,ui);
        long stage=scan.policy.seconds()*1000L;
        DiagnosticLog.info(c,SELECTION,"CHAIN SCAN "+hops.key()+" "+level+" "+scan.policy.echoes()+" UDP samples, "
                +scan.policy.seconds()+"s per hop no-tun");
        WarpChain.Scope scope=scan.carrier(resample,started+stage-CLEANUP_MS);
        ChainProbe.running(stop);
        if (scope==null) return Collections.emptyList();
        long deadline=Math.min(started+2*stage,SystemClock.elapsedRealtime()+stage)-CLEANUP_MS;
        return scan.inner(scope,resample,deadline);
    }

    static boolean canContinue(Context context,WarpChain.Hops hops,ScanIntensity level) {
        WarpChain.Scope pending=WarpChain.pending(context,hops,level);
        return (pending!=null && ScanJournal.canContinue(context,innerKey(pending,level),level,DesktopSelection::allowed))
                || ScanJournal.canContinue(context,outerKey(hops,level),level,DesktopSelection::allowed);
    }

    private static String outerKey(WarpChain.Hops hops,ScanIntensity level) {
        return "wwarp.outer."+level.name()+"."+hops.key();
    }
    static String innerKey(WarpChain.Scope scope,ScanIntensity level) {
        return "wwarp.inner."+level.name()+"."+scope.key();
    }

    private WarpChain.Scope carrier(boolean resample,long deadline) throws Exception {
        SelectionCache cache=SelectionCache.carrier(context,hops.outer(),level);
        List<NodeSelection.Score> saved=cache.load();
        String key=outerKey(hops,level);
        WarpChain.Scope prior=WarpChain.pending(context,hops,level), active=WarpChain.active(context,hops,level);
        Set<String> rejected=new HashSet<>();
        if (resample) WarpChain.pending(context,hops,level,null);
        else {
            Set<String> shortlist=new LinkedHashSet<>();
            // An interrupted scan owns its old carrier until that carrier fails its live check.
            if (prior!=null && ScanJournal.canContinue(context,innerKey(prior,level),level,DesktopSelection::allowed))
                shortlist.add(prior.carrier());
            if (!ScanJournal.canContinue(context,key,level,DesktopSelection::allowed)) {
                if (active!=null && !SelectionCache.chain(context,active,level).load().isEmpty())
                    shortlist.add(active.carrier());
                for (NodeSelection.Score s:saved) shortlist.add(s.endpoint);
            }
            for (String ep:shortlist) {
                if (rejected.size()>=CARRIER_RECHECK_LIMIT || SystemClock.elapsedRealtime()+500>=deadline) break;
                ui.show(LocalSelection.Step.SCREEN,R.string.warp_chain_outer_scan,
                        new UiText(R.string.warp_chain_check_carrier,ep),12);
                Reachability reach=recheck(ep,deadline);
                if (reach==Reachability.VERIFIED) return new WarpChain.Scope(hops,ep);
                if (reach==Reachability.INCOMPLETE) break;
                rejected.add(ep);
            }
            if (!rejected.isEmpty()) {
                saved.removeIf(s->rejected.contains(s.endpoint));
                cache.save(saved);
            }
        }
        if (SystemClock.elapsedRealtime()>=deadline) return null;

        // A plain WG/AWG result used a different device. It is a hint, never a carrier proof.
        Set<String> hints=new LinkedHashSet<>();
        for (NodeSelection.Score s:cache.history()) hints.add(s.endpoint);
        for (NodeSelection.Score s:SelectionCache.loadAll(context,hops.outer())) hints.add(s.endpoint);
        hints.addAll(hops.outer().endpoints);
        hints.removeAll(rejected);
        ScanJournal state=ScanJournal.open(context,key,level,()->DesktopSelection.candidates(
                new ArrayList<>(hints),new Random(),level),DesktopSelection::allowed,resample);
        DiagnosticLog.info(context,SELECTION,"CHAIN PLAN outer "+hops.key()+" "+state.cursor+"/"+state.plan.size());
        Set<String> verified=new HashSet<>();
        // Reuse results committed for this exact plan across a pause, but still
        // require a fresh reachability check before adopting an earlier carrier.
        List<NodeSelection.Score> fromPlan=foundIn(state,saved);
        int rechecks=0;
        for (NodeSelection.Score s:fromPlan) {
            if (rejected.contains(s.endpoint)) continue;
            if (rechecks++>=CARRIER_RECHECK_LIMIT || SystemClock.elapsedRealtime()+500>=deadline) break;
            Reachability reach=recheck(s.endpoint,deadline);
            if (reach==Reachability.VERIFIED) verified.add(s.endpoint);
            else if (reach==Reachability.FAILED) rejected.add(s.endpoint);
            else break;
        }
        while (state.cursor<state.plan.size() && good(saved,verified)<level.goal
                && SystemClock.elapsedRealtime()+500<deadline) {
            ChainProbe.running(stop);
            int end=Math.min(state.cursor+level.workers(),state.plan.size());
            List<String> wave=new ArrayList<>(state.plan.subList(state.cursor,end));
            wave.removeIf(ep->verified.contains(ep) || rejected.contains(ep));
            if (wave.isEmpty()) { state.cursor=end; state.save(); continue; }
            ui.show(LocalSelection.Step.SCREEN,R.string.warp_chain_outer_scan,
                    new UiText(R.string.scan_candidate_range,state.cursor+1,end,state.plan.size()),12+30*state.cursor/state.plan.size());
            List<Outcome> outcomes=outerWave(wave,deadline,level.goal-good(saved,verified));
            ChainProbe.running(stop);
            boolean complete=true;
            for (int i=0;i<wave.size();i++) {
                Outcome r=outcomes.get(i);
                if (r==null) { complete=false; continue; }
                String ep=wave.get(i);
                replace(saved,ep,r.score);
                if (r.score!=null) {
                    verified.add(ep);
                    log("outer",r);
                }
            }
            cache.save(saved);
            if (!complete) break; // The unfinished part of the wave is replayed on resume.
            state.cursor=end;
            state.save();
        }
        ChainProbe.running(stop);
        Collections.sort(saved);
        for (NodeSelection.Score s:saved) if (verified.contains(s.endpoint)) {
            state.finish();
            return new WarpChain.Scope(hops,s.endpoint);
        }
        if (state.cursor==state.plan.size()) state.finish();
        return null;
    }

    private enum Reachability { VERIFIED, FAILED, INCOMPLETE }
    private Reachability recheck(String ep,long deadline) throws Exception {
        ChainProbe.running(stop);
        List<ChainProbe.Ports> ports=ChainProbe.allocate(1);
        try (MihomoSession session=new MihomoSession()) {
            String profile=ChainProbe.profile(hops.outer(),identities.outer(),null,Collections.singletonList(ep),ports,settings,mtu);
            if (!session.configureBefore(context,profile,deadline)) return Reachability.INCOMPLETE;
            int cap=Math.min(CARRIER_RECHECK_MS,settings.probeMillis());
            int timeout=ChainProbe.remaining(SystemClock::elapsedRealtime,deadline,cap);
            boolean ok=timeout>0 && ChainProbe.path(ports.get(0),stop).trace(timeout)>0;
            ChainProbe.running(stop);
            if (SystemClock.elapsedRealtime()>=deadline) return Reachability.INCOMPLETE;
            if (ok) return Reachability.VERIFIED;
            return timeout<cap?Reachability.INCOMPLETE:Reachability.FAILED;
        }
    }

    private record Outcome(NodeSelection.Score score) {}
    private record Completed(int index,Outcome outcome) {}

    private List<Outcome> outerWave(List<String> wave,long deadline,int goodNeeded) throws Exception {
        List<Outcome> results=new ArrayList<>(Collections.nCopies(wave.size(),null));
        List<ChainProbe.Ports> ports=ChainProbe.allocate(wave.size());
        try (MihomoSession session=new MihomoSession()) {
            if (!session.configureBefore(context,ChainProbe.profile(hops.outer(),identities.outer(),null,wave,ports,settings,mtu),
                    deadline)) return results;
            ExecutorService workers=Executors.newFixedThreadPool(wave.size());
            try {
                CompletionService<Completed> completed=new ExecutorCompletionService<>(workers);
                for (int i=0;i<wave.size();i++) {
                    int index=i;
                    String ep=wave.get(i);
                    ChainProbe.Ports pair=ports.get(i);
                    completed.submit(()->new Completed(index,measure(ep,pair,deadline)));
                }
                int newlyGood=0;
                for (int i=0;i<wave.size() && newlyGood<goodNeeded;i++) {
                    ChainProbe.running(stop);
                    Future<Completed> f=completed.poll(Math.max(0,deadline-SystemClock.elapsedRealtime()),TimeUnit.MILLISECONDS);
                    if (f==null) break;
                    Completed item=f.get();
                    Outcome r=item.outcome();
                    results.set(item.index(),r);
                    if (r!=null && r.score()!=null && policy.good(r.score().desktop)) newlyGood++;
                }
            } finally {
                workers.shutdownNow();
                // Cancelled JVM probes observe interrupts in the socket deadline timer/UDP poll.
                workers.awaitTermination(200,TimeUnit.MILLISECONDS);
            }
        }
        return results;
    }

    private List<NodeSelection.Score> inner(WarpChain.Scope scope,boolean resample,long deadline) throws Exception {
        WarpChain.Path chain=new WarpChain.Path(scope,identities);
        SelectionCache cache=SelectionCache.chain(context,scope,level);
        List<String> hints=new ArrayList<>();
        for (NodeSelection.Score s:cache.history()) hints.add(s.endpoint);
        ScanJournal state=ScanJournal.open(context,innerKey(scope,level),level,
                ()->DesktopSelection.candidates(hints,new Random(),level),DesktopSelection::allowed,resample);
        WarpChain.pending(context,hops,level,scope);
        List<NodeSelection.Score> results=cache.load();
        List<NodeSelection.Score> found=foundIn(state,results);
        int good=0;
        for (NodeSelection.Score score:found) if (policy.good(score.desktop)) good++;
        DiagnosticLog.info(context,SELECTION,"CHAIN PLAN inner "+scope.key()+" "+state.cursor+"/"+state.plan.size());
        boolean limited=false;
        while (!limited && state.cursor<state.plan.size() && good<level.goal && SystemClock.elapsedRealtime()+500<deadline) {
            ChainProbe.running(stop);
            List<String> batch=state.plan.subList(state.cursor,Math.min(state.plan.size(),state.cursor+INNER_BATCH));
            List<ChainProbe.Ports> ports=ChainProbe.allocate(batch.size());
            try (MihomoSession session=new MihomoSession()) {
                // Every inner candidate in this small batch shares one native outer
                // outbound. Only one inner probe is active at a time.
                if (!session.configureBefore(context,ChainProbe.profile(hops.inner(),identities.inner(),chain,batch,ports,settings,mtu),
                        deadline)) break;
                for (int i=0;i<batch.size() && good<level.goal;i++) {
                    String ep=batch.get(i);
                    ui.show(LocalSelection.Step.VERIFY,R.string.warp_chain_inner_scan,
                            new UiText(R.string.warp_chain_scan_inner_detail,scope.carrier(),ep,state.cursor+1,state.plan.size()),
                            48+Math.max(48*state.cursor/state.plan.size(),48*good/level.goal));
                    Outcome r=measure(ep,ports.get(i),deadline);
                    if (r==null) { limited=true; break; }
                    ChainProbe.running(stop);
                    replace(results,ep,r.score);
                    replace(found,ep,r.score);
                    if (r.score!=null) {
                        if (policy.good(r.score.desktop)) good++;
                        log("inner",r);
                    }
                    cache.save(results);
                    if (r.score!=null) WarpChain.activate(context,level,scope);
                    state.cursor++;
                    state.save();
                }
            }
        }
        ChainProbe.running(stop);
        if (good>=level.goal || state.cursor==state.plan.size()) {
            state.finish();
            WarpChain.pending(context,hops,level,null);
        }
        if (!found.isEmpty())
            ui.show(LocalSelection.Step.SUMMARY,R.string.scan_update_cache,new UiText(0),99);
        Collections.sort(found);
        return found;
    }

    private Outcome measure(String ep,ChainProbe.Ports ports,long deadline) throws InterruptedException {
        try {
            NodeSelection.Score s=ChainProbe.verify(ep,policy,settings.probeMillis(),deadline,stop,
                    SystemClock::elapsedRealtime,Thread::sleep,ChainProbe.path(ports,stop),System.currentTimeMillis());
            return new Outcome(s);
        } catch (SelectionVerification.BudgetReached e) { return null; }
    }
    private int good(List<NodeSelection.Score> scores,Set<String> verified) {
        int count=0;
        for (NodeSelection.Score s:scores) if (verified.contains(s.endpoint) && policy.good(s.desktop)) count++;
        return count;
    }
    private static List<NodeSelection.Score> foundIn(ScanJournal state,List<NodeSelection.Score> scores) {
        List<NodeSelection.Score> found=new ArrayList<>();
        for (NodeSelection.Score s:scores) if (s.time>=state.created && state.plan.contains(s.endpoint)) found.add(s);
        return found;
    }
    private static void replace(List<NodeSelection.Score> list,String ep,NodeSelection.Score score) {
        list.removeIf(s->s.endpoint.equals(ep));
        if (score!=null) list.add(score);
    }
    private void log(String hop,Outcome r) {
        NodeSelection.Score s=r.score;
        DiagnosticLog.info(context,SELECTION,"CHAIN PASS "+hop+" "+hops.key()+" "+s.endpoint+" warp=verified UDP="
                +s.desktop.replies()+"/"+s.desktop.sent()+" rtt="+s.desktop.rttMs()+"ms trace="+s.ms+"ms payload=131072");
    }
}
