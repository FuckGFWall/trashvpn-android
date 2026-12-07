package com.leo.trashvpn;

import android.content.Context;
import android.util.Base64;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import static com.leo.trashvpn.RoutingPolicy.Country.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class RoutingDeviceTest {
    // Synthetic fixtures from Mihomo convert-ruleset; no third-party lists or Internet access.
    // tunnel.country.example, lan.example, 127.0.0.2/fd00::2, +.country.example, 192.0.2.1/2001:db8::1.
    private static final String[] ASSETS={
            "KLUv/QQA1QEApAJNUlMBAEAAAQAAGqqqqqqqAAAAFmVscG1heGUueXJ0bnVvYy5sZW5udXQFACCgTnI0h2CZANdpAZwSg8A=",
            "KLUv/QQANQEAZAFNUlMBAAhqqqoAC2VscG1heGUubmFsBQBgmJ3yaLrBMgGu0wJFj0IM",
            "KLUv/QQAJQEAeE1SUwEBAAIAAAAA//9//QgAYAJVAkC5mSQQZWiaE1UwY3BwMHI5pw==",
            "KLUv/QQAhQEABAJNUlMBAAKABqqqqqoAABFlbHBtYXhlLnlydG51b2MuKwUAQNA7OdIcgmUCXKcFlsdVBw==",
            "KLUv/QQAVQEARAFNUlMBAQACAAAAAP//wAACIAENuAgAYAJPAcCgmQXsJAzNiSqYMTg4Rj+d0w=="};

    @Test public void fileProvidersActuallyDispatchTrafficAndGlobalRemovesDirectExceptions() throws Exception {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        RoutingRuleStore.Bundle bundle=fixture(CN,1,123,true);
        try (Peer direct=new Peer(false); Peer egress=new Peer(true); MihomoSession core=new MihomoSession()) {
            int socks;
            try (ServerSocket free=listen()) { socks=free.getLocalPort(); }
            core.routeProfile(context,profile(socks,egress.port(),CN),bundle,null);
            File active=new File(context.getCacheDir(),"mihomo/"+RoutingRules.ACTIVE_DIR+"/tvpn-local-domain.mrs");
            assertTrue(active.isFile());
            assertEquals('D',request(socks,"local.country.example",direct.port()));
            assertEquals('D',request(socks,"lan.example",direct.port()));
            assertEquals('W',request(socks,"tunnel.country.example",direct.port())); // Must beat country suffix.
            assertEquals('W',request(socks,"unknown.example",direct.port()));
            assertThrows(MihomoSession.RulesUnavailable.class,()->core.routeProfile(context,
                    profile(socks,egress.port(),IR),fixture(IR,2,124,false),null));
            core.routeProfile(context,profile(socks,egress.port(),null),null,null);
            assertFalse(active.exists());
            assertEquals('W',request(socks,"local.country.example",direct.port()));
            assertEquals('W',request(socks,"lan.example",direct.port()));
        }
    }

    @Test public void persistsSameCountryRollbackButPrunesAndRejectsStaleWritesAfterSwitch() throws Exception {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        String name="routing-test-"+System.nanoTime();
        File path=new File(context.getCacheDir(),name);
        var selected=new AtomicReference<>(CN);
        var meta=context.getSharedPreferences(name,0);
        RoutingRuleStore store=new RoutingRuleStore(path,meta,null,selected::get);
        var china=fixture(CN,1,123,true);
        var newer=fixture(CN,2,124,false);
        var russia=fixture(RU,3,125,true);
        save(store,china);
        store.confirmed(store.current(CN));
        save(store,newer);
        assertEquals(newer.key(),store.current(CN).key());
        store.reject(newer);
        assertEquals(123L,store.updatedAt(CN));
        assertEquals(china.key(),new RoutingRuleStore(path,meta,null,selected::get).current(CN).key());
        assertThrows(IOException.class,()->save(store,newer));
        assertTrue(new File(path,"cn.latest").isFile());
        assertTrue(new File(path,"cn.good").isFile());

        selected.set(RU);
        store.pruneUnselected();
        assertNull(store.current(RU)); // No China fallback while Russia is downloading.
        assertNull(store.current(CN));
        assertFalse(new File(path,"cn.latest").exists());
        assertFalse(new File(path,"cn.good").exists());
        assertEquals(0L,store.checkedAt(CN));
        assertEquals(0L,store.updatedAt(CN));
        assertThrows(IOException.class,()->save(store,china));
        store.confirmed(china); // Native completion from an old profile must not resurrect the country.
        assertFalse(new File(path,"cn.good").exists());
        save(store,russia);
        store.confirmed(russia);
        assertEquals(russia.key(),store.current(RU).key());

        selected.set(CN);
        store.pruneUnselected();
        assertFalse(new File(path,"ru.latest").exists());
        assertFalse(new File(path,"ru.good").exists());
        assertThrows(IOException.class,()->store.acceptDownload(CN,new RoutingRules.Download(china.manifest(),china.files()),
                200,()->true));
        assertNull(store.current(CN));
    }

    @Test public void packagedChinaIsUsableByMihomoOfflineAndIsNeverUsedForOtherCountries() throws Exception {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        String name="routing-built-in-test-"+System.nanoTime();
        File path=new File(context.getCacheDir(),name);
        var selected=new AtomicReference<>(CN);
        RoutingRuleStore store=new RoutingRuleStore(path,context.getSharedPreferences(name,0),context.getAssets(),selected::get);
        var snapshot=store.current(CN);
        assertNotNull(snapshot);
        assertTrue(snapshot.packaged());
        assertEquals(5,snapshot.files().size()); // Each asset was already verified against its size and SHA-256.
        assertFalse(path.exists());
        try(Peer direct=new Peer(false); Peer egress=new Peer(true); MihomoSession core=new MihomoSession()) {
            int socks;
            try(ServerSocket free=listen()) { socks=free.getLocalPort(); }
            core.routeProfile(context,profile(socks,egress.port(),CN),snapshot,null);
            assertEquals('D',request(socks,"www.baidu.com",direct.port()));
            assertEquals('W',request(socks,"www.youtube.com",direct.port()));
        }
        store.confirmed(snapshot);
        assertFalse(path.exists()); // Never persist another copy of the packaged snapshot.
        selected.set(IR);
        assertNull(store.current(IR));
        selected.set(CN);
        var rejected=fixture(CN,2,124,false);
        var rollback=fixture(CN,1,123,true);
        save(store,rollback);
        store.confirmed(rollback);
        save(store,rejected);
        store.reject(rejected);
        assertEquals(rollback.key(),store.current(CN).key());
        assertTrue(store.fallback(CN,new java.util.HashSet<>(List.of(rejected.key(),rollback.key()))).packaged());
    }

    private static void save(RoutingRuleStore store,RoutingRuleStore.Bundle bundle) throws IOException {
        store.acceptDownload(bundle.country(),new RoutingRules.Download(bundle.manifest(),bundle.files()),
                bundle.updatedAt(),()->false);
    }

    @Test public void cachedRulesWorkDoesNotReplaceAnOccupiedCore() throws Exception {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        String reject="mode: rule\nlog-level: silent\ngeo-auto-update: false\nrules:\n  - MATCH,REJECT\n";
        try (MihomoSession scan=new MihomoSession(); MihomoSession proxy=new MihomoSession()) {
            scan.configure(context,reject);
            assertFalse(proxy.tryConfigure(context,reject));
        }
        try (MihomoSession proxy=new MihomoSession()) {
            assertTrue(proxy.tryConfigure(context,reject));
        }
    }

    private static RoutingRuleStore.Bundle fixture(RoutingPolicy.Country country,int id,long installed,boolean correct) throws Exception {
        List<RoutingRules.Asset> meta=new ArrayList<>();
        List<byte[]> bins=new ArrayList<>();
        for(int i=0;i<ASSETS.length;i++) {
            byte[] file=!correct && i==4?new byte[]{0x28,(byte)0xb5,0x2f,(byte)0xfd,0}:Base64.decode(ASSETS[i],Base64.NO_WRAP);
            StringBuilder digest=new StringBuilder(64);
            for(byte b:MessageDigest.getInstance("SHA-256").digest(file)) digest.append(String.format(Locale.ROOT,"%02x",b&255));
            meta.add(new RoutingRules.Asset(file.length,digest.toString()));
            bins.add(file);
        }
        return new RoutingRuleStore.Bundle(country,new RoutingRules.Manifest(String.format(Locale.ROOT,"%064x",id),meta),bins,installed);
    }

    private static String profile(int entry,int upstream,RoutingPolicy.Country country) {
        StringBuilder yaml=new StringBuilder("""
                mode: rule
                log-level: silent
                geo-auto-update: false
                hosts:
                  local.country.example: 127.0.0.1
                  lan.example: 127.0.0.1
                  www.baidu.com: 127.0.0.1
                """);
        yaml.append("socks-port: ").append(entry).append("\nproxies:\n  - name: ").append(WarpProfile.PROXY)
                .append("\n    type: socks5\n    server: 127.0.0.1\n    port: ").append(upstream).append('\n');
        RoutingRules.appendYaml(yaml,true,country,IpFamily.V4);
        return yaml.toString();
    }

    private static ServerSocket listen() throws IOException { return new ServerSocket(0,8,InetAddress.getByName("127.0.0.1")); }
    private static int request(int entry,String host,int port) throws IOException {
        try (Socket client=new Socket("127.0.0.1",entry)) {
            client.setSoTimeout(2500);
            var in=new DataInputStream(client.getInputStream());
            var out=new DataOutputStream(client.getOutputStream());
            out.write(new byte[]{5,1,0});
            assertEquals(0x0500,in.readUnsignedShort());
            byte[] name=host.getBytes(StandardCharsets.US_ASCII);
            out.write(new byte[]{5,1,0,3,(byte)name.length});
            out.write(name);
            out.writeShort(port);
            assertEquals(0x0500,in.readUnsignedShort());
            in.readUnsignedByte(); skipAddress(in);
            return in.readUnsignedByte();
        }
    }
    private static void skipAddress(DataInputStream in) throws IOException {
        int type=in.readUnsignedByte();
        int length=type==3?in.readUnsignedByte():type==1?4:16;
        in.readFully(new byte[length+2]);
    }
    private static final class Peer implements AutoCloseable {
        final ServerSocket listener=listen();
        final Thread thread;
        Peer(boolean proxy) throws IOException {
            thread=new Thread(()->{
                while(!listener.isClosed()) try (Socket socket=listener.accept()) {
                    socket.setSoTimeout(2000);
                    var in=new DataInputStream(socket.getInputStream());
                    var out=socket.getOutputStream();
                    if(proxy) {
                        if(in.readUnsignedByte()!=5) continue;
                        in.readFully(new byte[in.readUnsignedByte()]);
                        out.write(new byte[]{5,0});
                        if(in.readUnsignedShort()!=0x0501) continue;
                        in.readUnsignedByte(); skipAddress(in);
                        out.write(new byte[]{5,0,0,1,127,0,0,1,0,1});
                    }
                    out.write(proxy?'W':'D');
                } catch(IOException ignored) { /* sockets are loopback fixtures */ }
            },"routing-peer");
            thread.start();
        }
        int port() { return listener.getLocalPort(); }
        @Override public void close() throws Exception { listener.close(); thread.join(2500); }
    }
}
