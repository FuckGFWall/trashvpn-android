package com.leo.trashvpn;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.sec.SECObjectIdentifiers;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.leo.trashvpn.IpFamily.*;
import static com.leo.trashvpn.WarpProfile.Protocol.*;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class Ipv6DeviceTest {
    private static final String WG6="[2606:4700:d0::a29f:c001]:2408", V6ADDR="2001:db8:5741::2";
    private static final ScanIntensity TIER=ScanIntensity.MEDIUM;
    private static final String WG4="8.39.214.93:854";

    @Test public void cachesPinsAndSavedPlansNeverMixFamilies() throws Exception {
        Context c=fixture("family-cache");
        long time=System.currentTimeMillis();
        NodeSelection.Score v4=NodeSelection.Score.measured(WG4,new long[]{80,80,90,70},time);
        NodeSelection.Score v6=NodeSelection.Score.measured(WG6,new long[]{41,50,60,40},time);
        SelectionCache c4=new SelectionCache(c,WG,V4,TIER), c6=new SelectionCache(c,WG,V6,TIER);
        c4.save(Arrays.asList(v6,v4));
        assertTrue(c6.load().isEmpty());
        c6.save(Arrays.asList(v6,v4,v6));
        assertEquals(WG4,c4.load().get(0).endpoint);
        assertEquals(1,c6.load().size());
        assertEquals(WG6,c6.load().get(0).endpoint);
        assertTrue(new SelectionCache(c,AWG,V6,TIER).load().isEmpty());
        assertEquals(WG6,SelectionCache.loadAll(c,WG,V6).get(0).endpoint);
        assertNotEquals(HotRoute.fixedKey(WG,V4),HotRoute.fixedKey(WG,V6));
        ScanJournal j=ScanJournal.open(c,WG,V6,TIER,Collections.singletonList(WG6),false);
        j.cursor=5; j.pending.add(j.plan.get(3)); j.save();
        ScanJournal resumed=ScanJournal.open(c,WG,V6,TIER,Collections.emptyList(),false);
        assertEquals(j.plan,resumed.plan);
        assertEquals(j.pending,resumed.pending);
        assertEquals(5,resumed.cursor);
        assertEquals(0,ScanJournal.open(c,WG,V4,TIER,Collections.singletonList(WG4),false).cursor);
        ScanJournal resampled=ScanJournal.open(c,WG,V6,TIER,Collections.singletonList(WG6),true);
        assertEquals(WG6,resampled.plan.get(0));
        assertNotEquals(j.plan,resampled.plan);
        assertEquals(0,resampled.cursor);
    }

    @Test public void legacyIdentityRemainsUntouchedWhenIpv6UsesItsOwnEncryptedSlot() throws Exception {
        Context c=fixture("family-enrollment");
        WarpRegistration.Device base=WarpRegistration.Device.WIREGUARD, upgrade=WarpRegistration.Device.WIREGUARD_V6;
        SharedPreferences flags=c.getSharedPreferences("enrolled",Context.MODE_PRIVATE);
        assertEquals(base,WarpRegistration.ipv6Device(c,WG));
        write(c,base,wgIdentity(13,47),"");
        flags.edit().putBoolean("wg",true).commit();
        assertTrue(WarpRegistration.available(c,AWG,V4));
        assertFalse(WarpRegistration.available(c,AWG,V6));
        assertEquals(upgrade,WarpRegistration.ipv6Device(c,WG));
        assertThrows(WarpRegistration.MissingIpv6.class,()->WarpRegistration.identity(c,WG,V6));
        write(c,upgrade,wgIdentity(27,55),V6ADDR);
        flags.edit().putBoolean(upgrade.flag,true).putBoolean(upgrade.flag+".v6",true).commit();
        assertTrue(WarpRegistration.available(c,AWG,V6));
        assertEquals(V6ADDR,WarpRegistration.identity(c,WG,V6).ipv6Address);
        assertFalse(WarpRegistration.identity(c,WG,V4).hasIpv6());
        assertNotEquals(WarpRegistration.identity(c,WG,V4).privateKey,WarpRegistration.identity(c,WG,V6).privateKey);
        assertFalse(WarpRegistration.available(c,WWARP,V6));
        write(c,base,wgIdentity(13,47),V6ADDR);
        flags.edit().putBoolean("wg.v6",true).commit();
        assertEquals(base,WarpRegistration.ipv6Device(c,AWG)); // An identity already holding both addresses is reused.
        assertEquals(WarpRegistration.identity(c,WG,V4).privateKey,WarpRegistration.identity(c,AWG,V6).privateKey);
    }

    @Test public void noPhysicalIpv6RouteStopsBeforeRegistrationJournalOrTun() throws Exception {
        Context c=fixture("family-no-route");
        assumeTrue("This case needs a link without a routed IPv6 prefix",!NetworkSettings.hasIpv6Route(c));
        assertFalse(NodeDiagnostics.hasSystemVpn(c));
        assertThrows(NetworkSettings.NoIpv6Route.class,()->LocalSelection.run(c,WG,V6,TIER,true,
                new AtomicBoolean(),(step,title,detail,percent)->{}));
        assertTrue(c.getSharedPreferences("selection-progress-v1",Context.MODE_PRIVATE).getAll().isEmpty());
        assertTrue(c.getSharedPreferences("enrolled",Context.MODE_PRIVATE).getAll().isEmpty());
        assertFalse(NodeDiagnostics.hasSystemVpn(c));
    }

    @Test public void mihomoLoadsIpv6StandaloneAndNoTunProbeProfilesForAllProtocols() throws Exception {
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        NetworkSettings settings=ipv6Settings();
        assertFalse(NodeDiagnostics.hasSystemVpn(c));
        for (WarpProfile.Protocol p:Arrays.asList(WG,AWG,MASQUE)) {
            TunnelIdentity id=p==MASQUE?masqueIdentity():wgIdentity(13,47);
            String ep=p.seeds(V6).get(0);
            HotRoute route=HotRoute.allocate(Collections.singletonList(ep));
            for (boolean probe:new boolean[]{true,false}) try (MihomoSession session=new MihomoSession()) {
                session.configure(c,probe?ProbeWave.profile(p,id,Collections.singletonList(ep),
                        Collections.singletonList(route.nodes.get(ep).port),settings):route.profile(p,id,settings,true));
                if (!probe) session.select(route.nodes.get(ep).name);
            }
        }
        assertFalse(NodeDiagnostics.hasSystemVpn(c));
    }

    /** Optional synthetic localhost peer; no Cloudflare traffic, accounts or Android VPN. */
    @Test public void localWireGuardAndAwgCarryIpv6TcpThroughAnIpv6Peer() throws Exception {
        String ports=InstrumentationRegistry.getArguments().getString("localIpv6Peer","");
        assumeTrue("Provide the ports of two localhost synthetic peers",ports.matches("[1-9][0-9]{3,4},[1-9][0-9]{3,4}"));
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertFalse(NodeDiagnostics.hasSystemVpn(c));
        int index=0;
        for (WarpProfile.Protocol p:Arrays.asList(WG,AWG)) {
            int serverPort=Integer.parseInt(ports.split(",")[index++]);
            HotRoute route=HotRoute.allocate(Collections.singletonList(WG6));
            int localPort=route.nodes.get(WG6).port;
            String profile=route.profile(p,wgIdentity(13,47),ipv6Settings(),false)
                    .replace("server: 2606:4700:d0::a29f:c001","server: ::1")
                    .replace("port: 2408","port: "+serverPort)
                    .replace("'[2606:4700:4700::1111]:443'","'[2001:db8:5741::1]:18080'");
            try (MihomoSession session=new MihomoSession()) {
                session.configure(c,profile);
                String reply="";
                for (int attempt=0;attempt<2 && !reply.endsWith("fixture-ipv6-ok");attempt++) {
                    try (Socket local=new Socket(Proxy.NO_PROXY)) {
                        local.connect(new InetSocketAddress("127.0.0.1",localPort),1000);
                        local.setSoTimeout(7000);
                        local.getOutputStream().write("GET / HTTP/1.0\r\nHost: fixture\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        reply=new String(KeyStoreFile.readBounded(local.getInputStream()),StandardCharsets.US_ASCII);
                    } catch (java.io.IOException ignored) { }
                }
                assertTrue(p+" did not reach the test HTTP server via IPv6 WireGuard",
                        reply.startsWith("HTTP/1.0 200") && reply.endsWith("fixture-ipv6-ok"));
            }
        }
        assertFalse(NodeDiagnostics.hasSystemVpn(c));
    }

    private static NetworkSettings ipv6Settings() { return new NetworkSettings(7,0,"",true,false,V6); }

    private static Context fixture(String tag) throws Exception {
        Context base=InstrumentationRegistry.getInstrumentation().getTargetContext();
        String name=tag+"-"+UUID.randomUUID();
        File directory=Files.createTempDirectory(base.getCacheDir().toPath(),name).toFile();
        return new ContextWrapper(base) {
            @Override public File getNoBackupFilesDir() { return directory; }
            @Override public SharedPreferences getSharedPreferences(String store,int mode) {
                return super.getSharedPreferences("qa-"+name+"-"+store,mode);
            }
        };
    }

    private static void write(Context c,WarpRegistration.Device slot,TunnelIdentity identity,String ipv6) throws Exception {
        JSONObject ready=new JSONObject().put("state","ready").put("ip",identity.address)
                .put("ipv6",ipv6).put("private",identity.privateKey).put("peer",identity.peerKey);
        new KeyStoreFile(c,slot.file).writeRecord(ready);
    }

    private static TunnelIdentity wgIdentity(int local,int remote) {
        byte[] priv=new byte[32], peer=new byte[32];
        Arrays.fill(priv,(byte)local); Arrays.fill(peer,(byte)remote);
        return new TunnelIdentity(false,b64(priv),b64(new X25519PrivateKeyParameters(peer,0).generatePublicKey().getEncoded()),
                "172.16.0.2",V6ADDR,"");
    }

    private static TunnelIdentity masqueIdentity() throws Exception {
        KeyPairGenerator generator=KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keys=generator.generateKeyPair();
        byte[] point=SubjectPublicKeyInfo.getInstance(keys.getPublic().getEncoded()).getPublicKeyData().getBytes();
        byte[] sec1=new org.bouncycastle.asn1.sec.ECPrivateKey(256,((ECPrivateKey)keys.getPrivate()).getS(),
                new DERBitString(point),SECObjectIdentifiers.secp256r1).getEncoded();
        return new TunnelIdentity(true,b64(sec1),b64(generator.generateKeyPair().getPublic().getEncoded()),
                "172.16.0.2",V6ADDR,"");
    }
    private static String b64(byte[] key) { return Base64.getEncoder().encodeToString(key); }
}
