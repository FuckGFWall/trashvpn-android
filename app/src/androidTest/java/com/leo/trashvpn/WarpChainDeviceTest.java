package com.leo.trashvpn;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.leo.trashvpn.WarpProfile.Protocol.*;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class WarpChainDeviceTest {
    private static final String OUTER="162.159.192.1:2408", ALTERNATE="162.159.192.1:854",
            INNER="162.159.195.1:878";

    @Test public void cacheIsScopedToExactCarrierBothProtocolsAndTier() throws Exception {
        Context c=fixture("chain-store");
        WarpChain.Hops both=new WarpChain.Hops(WG,WG);
        WarpChain.Scope a=new WarpChain.Scope(both,OUTER), b=new WarpChain.Scope(both,ALTERNATE);
        WarpChain.Scope swapped=new WarpChain.Scope(new WarpChain.Hops(WG,AWG),OUTER);
        long now=System.currentTimeMillis();
        NodeSelection.Score latency=NodeSelection.Score.desktop(INNER,103,new DesktopSelection.Quality(6,7,42),now);
        NodeSelection.Score fallback=NodeSelection.Score.desktop("162.159.195.1:859",55,new DesktopSelection.Quality(0,7,0),now);
        NodeSelection.Score invalid=NodeSelection.Score.desktop("10.0.0.1:854",20,new DesktopSelection.Quality(7,7,1),now);
        NodeSelection.Score legacy=new NodeSelection.Score("162.159.195.1:864",3,3,1,now);
        ScanIntensity l=ScanIntensity.MEDIUM;
        SelectionCache.chain(c,a,l).save(Arrays.asList(fallback,invalid,legacy,latency));
        assertTrue(new SelectionCache(c,WWARP,l).load().isEmpty()); // An uncommitted carrier is not visible.
        assertTrue(SelectionCache.chain(c,b,l).load().isEmpty());
        assertTrue(SelectionCache.chain(c,swapped,l).load().isEmpty());
        assertTrue(SelectionCache.chain(c,a,ScanIntensity.HIGH).load().isEmpty());
        assertTrue(SelectionCache.carrier(c,WG,l).load().isEmpty());
        assertTrue(new SelectionCache(c,WG,l).load().isEmpty());
        WarpChain.activate(c,l,a);
        List<NodeSelection.Score> active=new SelectionCache(c,WWARP,l).load();
        assertEquals(2,active.size());
        assertEquals(INNER,active.get(0).endpoint);
        assertEquals(latency.desktop,active.get(0).desktop);
        assertEquals(fallback.desktop,active.get(1).desktop);
        WarpChain.activate(c,l,b);
        assertTrue(new SelectionCache(c,WWARP,l).load().isEmpty());
        assertEquals(2,SelectionCache.chain(c,a,l).load().size());
        c.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE).edit().putString(WarpChain.INNER,AWG.name()).commit();
        assertNull(WarpChain.active(c,l));
    }

    @Test public void resumesTheSameInnerPlanOnlyWithItsPinnedCarrier() throws Exception {
        Context c=fixture("chain-resume");
        ScanIntensity l=ScanIntensity.LOW;
        WarpChain.Hops hops=new WarpChain.Hops(WG,AWG);
        WarpChain.Scope a=new WarpChain.Scope(hops,OUTER), b=new WarpChain.Scope(hops,ALTERNATE);
        String key=WarpChainSelection.innerKey(a,l);
        List<String> hints=Collections.singletonList(INNER);
        ScanJournal plan=ScanJournal.open(c,key,l,()->DesktopSelection.candidates(hints,new Random(1),l),
                DesktopSelection::allowed,false);
        plan.cursor=3; plan.save();
        WarpChain.pending(c,hops,l,a);
        assertTrue(WarpChainSelection.canContinue(c,hops,l));
        ScanJournal resume=ScanJournal.open(c,key,l,
                ()->{ throw new AssertionError("Must not redraw a valid plan"); },DesktopSelection::allowed,false);
        assertEquals(plan.plan,resume.plan);
        assertEquals(3,resume.cursor);
        WarpChain.pending(c,hops,l,b);
        assertFalse(WarpChainSelection.canContinue(c,hops,l));
        ScanJournal resampled=ScanJournal.open(c,key,l,()->DesktopSelection.candidates(hints,new Random(2),l),
                DesktopSelection::allowed,true);
        assertNotEquals(plan.plan,resampled.plan);
        assertEquals(INNER,resampled.plan.get(0));
        assertEquals(0,resampled.cursor);
        WarpChain.pending(c,hops,l,a);
        assertTrue(WarpChainSelection.canContinue(c,hops,l));
        resampled.finish();
        assertFalse(WarpChainSelection.canContinue(c,hops,l));
    }

    @Test public void pinnedMihomoAcceptsAllFourRenderedChainCombinations() throws Exception {
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        WarpChain.Identities ids=new WarpChain.Identities(fakeIdentity(),fakeIdentity());
        for (WarpProfile.Protocol outer:Arrays.asList(WG,AWG)) for (WarpProfile.Protocol inner:Arrays.asList(WG,AWG)) {
            WarpChain.Path path=new WarpChain.Path(new WarpChain.Scope(new WarpChain.Hops(outer,inner),OUTER),ids);
            HotRoute probe=HotRoute.allocate(Collections.singletonList(INNER));
            try (MihomoSession session=new MihomoSession()) {
                session.configure(c,probe.profile(WWARP,null,path,NetworkSettings.defaults(),1280,false));
                session.select(probe.nodes.get(INNER).name);
            }
        }
    }

    /** Uses existing enrolled identities; does not enroll or launch a system VPN. */
    @Test public void liveSelectionUsesBothHopsWithoutSystemVpn() throws Exception {
        var args=InstrumentationRegistry.getArguments();
        assumeTrue("Opt in with -e liveChain true","true".equals(args.getString("liveChain")));
        Context base=InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertTrue("Enroll the second debug WARP identity first",WarpRegistration.available(base,WWARP));
        assertFalse("Disconnect the VPN before a live scan",NodeDiagnostics.hasSystemVpn(base));
        Context c=fixture("chain-live");
        WarpChain.Hops hops=new WarpChain.Hops(args.getString("outer","WG").equals("AWG")?AWG:WG,
                args.getString("inner","WG").equals("AWG")?AWG:WG);
        ScanIntensity level=ScanIntensity.parse(args.getString("intensity","MEDIUM"));
        Map<String,?> original=base.getSharedPreferences("node-scores-v2",Context.MODE_PRIVATE).getAll();
        // Verified results from the ordinary app are hints, not results.
        new SelectionCache(c,hops.outer(),level).save(new SelectionCache(base,hops.outer(),level).load());
        long start=SystemClock.elapsedRealtime();
        AtomicBoolean stop=new AtomicBoolean();
        List<NodeSelection.Score> passed=WarpChainSelection.run(c,hops,level,true,stop,(step,title,detail,percent)->{
            if (NodeDiagnostics.hasSystemVpn(base)) stop.set(true);
        });
        assertFalse(stop.get() || NodeDiagnostics.hasSystemVpn(base));
        assertTrue("Scan exceeded its two stage budgets",
                SystemClock.elapsedRealtime()-start<=2_000L*DesktopSelection.Policy.forLevel(level).seconds()+2_000);
        assertFalse("No verified inner endpoint this run",passed.isEmpty());
        WarpChain.Scope active=WarpChain.active(c,hops,level);
        assertNotNull(active);
        List<NodeSelection.Score> ranked=SelectionCache.chain(c,active,level).load();
        assertFalse(ranked.isEmpty());
        for (int i=0;i<ranked.size();i++) {
            NodeSelection.Score s=ranked.get(i);
            assertEquals(DesktopSelection.Policy.forLevel(level).echoes(),s.desktop.sent());
            if (i>0) assertTrue(ranked.get(i-1).compareTo(s)<=0);
        }
        assertEquals(original,base.getSharedPreferences("node-scores-v2",Context.MODE_PRIVATE).getAll());
        Log.i("WarpChainAudit","PASS "+active.key()+" -> "+ranked.get(0).endpoint
                +" found="+passed.size()+" elapsedMs="+(SystemClock.elapsedRealtime()-start)+" no-tun");
    }

    private static Context fixture(String prefix) {
        Context base=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Set<String> isolated=new HashSet<>(Arrays.asList(NetworkSettings.PREFS,"warp-chain-carriers-v1","warp-chain-scores-v1",
                "selection-progress-v1","node-scores-v2"));
        for (String name:isolated) assertTrue(base.getSharedPreferences("qa-"+prefix+"-"+name,Context.MODE_PRIVATE)
                .edit().clear().commit());
        return new ContextWrapper(base) {
            @Override public SharedPreferences getSharedPreferences(String name,int mode) {
                return super.getSharedPreferences(isolated.contains(name)?"qa-"+prefix+"-"+name:name,mode);
            }
        };
    }

    private static TunnelIdentity fakeIdentity() {
        X25519PrivateKeyParameters key=new X25519PrivateKeyParameters(new SecureRandom());
        return new TunnelIdentity(false,Base64.getEncoder().encodeToString(key.getEncoded()),
                Base64.getEncoder().encodeToString(key.generatePublicKey().getEncoded()),"172.16.0.2","");
    }
}
