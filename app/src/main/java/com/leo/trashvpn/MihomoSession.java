package com.leo.trashvpn;

import android.content.Context;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.github.oviron.libmihomo.Clash;
import io.github.oviron.libmihomo.InvokeInterface;
import io.github.oviron.libmihomo.TunInterface;

final class MihomoSession implements AutoCloseable {
    // JNI core is process-wide. Never let a cancelled Activity scan retire a later VPN profile.
    private static final java.util.concurrent.Semaphore OWNER = new java.util.concurrent.Semaphore(1, true);
    private static final long OWNER_WAIT_MS = 15_000;
    private static final long MIN_SCAN_SETUP_MS = 500;
    private boolean owned;
    private final Clash core = Clash.INSTANCE;
    private Context context;
    private boolean tunStarted;

    void configure(Context context, String yaml) throws Exception {
        if (!configureBefore(context,yaml,Long.MAX_VALUE)) throw new IOException("Mihomo busy");
    }

    /** Opportunistic work may never wait for or evict a scan or VPN owner. */
    boolean tryConfigure(Context context,String yaml) throws Exception {
        if(!OWNER.tryAcquire(0,TimeUnit.MILLISECONDS)) return false;
        owned=true;
        this.context=context.getApplicationContext();
        applyProfile(this.context,yaml,null,null);
        return true;
    }

    /** Do not wait for a prior owner or start a new profile at the expense of the scan deadline. */
    boolean configureBefore(Context context,String yaml,long deadline) throws Exception {
        return configureBefore(context,yaml,deadline,null,null);
    }
    private boolean configureBefore(Context context,String yaml,long deadline,RoutingRuleStore.Bundle rules,String selected) throws Exception {
        long wait=deadline-SystemClock.elapsedRealtime()-MIN_SCAN_SETUP_MS;
        if (wait<=0 || !OWNER.tryAcquire(Math.min(wait,OWNER_WAIT_MS),TimeUnit.MILLISECONDS)) return false;
        owned = true;
        if (deadline-SystemClock.elapsedRealtime()<=MIN_SCAN_SETUP_MS) return false;
        this.context = context.getApplicationContext();
        applyProfile(context,yaml,rules,selected);
        // Applying/retiring a native profile must finish under this owner even if no probe time remains.
        return SystemClock.elapsedRealtime()<deadline;
    }

    // For reuse only by the single owner, with the Android TUN reader paused across the swap.
    void routeProfile(Context context,String yaml,RoutingRuleStore.Bundle rules,String selected) throws Exception {
        if(!owned) {
            if(!configureBefore(context,yaml,Long.MAX_VALUE,rules,selected)) throw new IOException("Mihomo busy");
        } else {
            if(tunStarted || this.context==null) throw new IllegalStateException("Pause the TUN before applying rules");
            applyProfile(this.context,yaml,rules,selected);
        }
        if(rules!=null) verifyProviders(rules.country());
    }

    private void applyProfile(Context context,String yaml,RoutingRuleStore.Bundle rules,String selected) throws Exception {
        core.load(context.getApplicationInfo().nativeLibraryDir);
        core.assertReady();
        File home = new File(context.getCacheDir(), "mihomo");
        if (!home.isDirectory() && !home.mkdirs()) throw new IOException("Cannot create core directory");
        if(rules!=null) writeProviders(home,rules);
        String init = new JSONObject().put("home-dir", home.getAbsolutePath())
                .put("version", Build.VERSION.SDK_INT).toString();
        String setup=selected==null?"{}":new JSONObject().put("selected-map",
                new JSONObject().put(WarpProfile.PROXY,selected)).toString();

        // This bridge version reads home-dir/config.yaml; serve it from an anonymous
        // pipe via a private symlink rather than write key material to a file.
        byte[] data = yaml.getBytes(StandardCharsets.UTF_8);
        if (data.length > 65536) {
            Arrays.fill(data, (byte) 0);
            throw new IOException("Probe batch exceeds size limit");
        }
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        Thread feeder = new Thread(() -> {
            try (OutputStream writer = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                writer.write(data);
            } catch (IOException ignored) { /* reader closed after setup failure */ }
            finally { Arrays.fill(data, (byte) 0); }
        }, "mihomo-profile");
        try (ParcelFileDescriptor readFd = pipe[0]) {
            feeder.start();
            File profile = new File(home, "config.yaml");
            linkProfile(home, profile, "/proc/self/fd/" + readFd.getFd());
            try {
                CompletableFuture<String> applied = new CompletableFuture<>();
                core.quickSetup(init, setup, (InvokeInterface) applied::complete);
                String result = applied.get(12, TimeUnit.SECONDS);
                if (result != null && !result.isEmpty()) {
                    if(rules!=null) throw new RulesUnavailable(true);
                    throw new IOException("Mihomo rejected the profile");
                }
            } finally {
                linkProfile(home, profile, "/dev/null");
            }
        }
        if(rules==null) clearMaterialized(home);
    }

    static final class RulesUnavailable extends IOException {
        final boolean rejected;
        RulesUnavailable(boolean rejected) { super("Mihomo could not load the full rule set"); this.rejected=rejected; }
    }
    private static void writeProviders(File home,RoutingRuleStore.Bundle bundle) throws RulesUnavailable {
        try {
            File dir=new File(home,RoutingRules.ACTIVE_DIR);
            if(!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create provider directory");
            var providers=RoutingRules.providers(bundle.country());
            for(int i=0;i<providers.size();i++) {
                AtomicFile target=new AtomicFile(new File(dir,providers.get(i).file()));
                FileOutputStream out=target.startWrite();
                try {
                    out.write(bundle.files().get(i));
                    target.finishWrite(out);
                } catch (IOException | RuntimeException e) {
                    target.failWrite(out);
                    throw e;
                }
                try (var stored=target.openRead()) {
                    // AtomicFile can log a failed replacement without throwing. Do not accept old/mixed files.
                    if(!bundle.manifest().assets().get(i).matches(RoutingRules.read(stored,bundle.files().get(i).length,n->{})))
                        throw new IOException("Materialized rules do not match the bundle");
                }
            }
        } catch(IOException e) { throw new RulesUnavailable(false); }
    }
    static void clearMaterializedIfIdle(Context context) {
        if(!OWNER.tryAcquire()) return;
        try { clearMaterialized(new File(context.getCacheDir(),"mihomo")); }
        finally { OWNER.release(); }
    }
    private static void clearMaterialized(File home) {
        File dir=new File(home,RoutingRules.ACTIVE_DIR);
        if(!dir.isDirectory()) return;
        // File names are shared across countries and come only from local provider definitions.
        for(var provider:RoutingRules.providers(RoutingPolicy.Country.CN))
            new AtomicFile(new File(dir,provider.file())).delete();
    }
    private void verifyProviders(RoutingPolicy.Country country) throws Exception {
        JSONArray loaded=new JSONArray(action("queryExternalProviders",JSONObject.NULL).getString("data"));
        for(var expected:RoutingRules.providers(country)) {
            boolean found=false;
            for(int i=0;i<loaded.length();i++) {
                JSONObject provider=loaded.getJSONObject(i);
                if(expected.name().equals(provider.optString("name")) && provider.optInt("count",0)>0) {
                    found=true;
                    break;
                }
            }
            if(!found) throw new RulesUnavailable(true);
        }
    }

    private static void linkProfile(File home, File profile, String target) throws Exception {
        String path = new File(home, "profile-" + UUID.randomUUID() + ".link").getAbsolutePath();
        Os.symlink(target, path);
        Os.rename(path, profile.getAbsolutePath());
    }

    void start(ParcelFileDescriptor tun, TunInterface callbacks, int mtu, String dnsHijack) {
        start(tun,callbacks,mtu,dnsHijack,IpFamily.V4);
    }
    void start(ParcelFileDescriptor tun,TunInterface callbacks,int mtu,String dnsHijack,IpFamily family) {
        // Keep the service's original VPN handle; the native bridge owns this duplicate.
        // detachFd transfers responsibility; it must not be closed again by this caller.
        core.startTUN(tun.detachFd(), callbacks, "trashvpn", "gvisor",
                family.tunCidr(), dnsHijack, mtu);
        tunStarted = true;
    }

    void pauseTun() {
        if(tunStarted) {
            tunStarted=false;
            core.stopTun();
        }
    }

    void select(String node) throws Exception {
        action("changeProxy",new JSONObject().put("group-name",WarpProfile.PROXY).put("proxy-name",node).toString());
    }
    void closeConnections() throws Exception { action("closeAllConnections",JSONObject.NULL); }

    private JSONObject action(String name,Object data) throws Exception {
        String id=UUID.randomUUID().toString();
        CompletableFuture<String> result=new CompletableFuture<>();
        core.invokeAction(new JSONObject().put("id",id).put("method",name).put("data",data).toString(),
                (InvokeInterface)result::complete);
        JSONObject response=new JSONObject(result.get(3,TimeUnit.SECONDS));
        if(!id.equals(response.optString("id"))||response.optInt("code",-1)!=0)
            throw new IOException("Mihomo action rejected: "+name);
        return response;
    }

    @Override
    public void close() throws Exception {
        if (!owned) return;
        try { closeOwned(); } finally { owned = false; OWNER.release(); }
    }

    private void closeOwned() throws Exception {
        try {
            pauseTun();
        } finally {
            if (context != null) {
                Context app = context;
                context = null;
                try {
                    CompletableFuture<String> closed = new CompletableFuture<>();
                    core.invokeAction("{\"id\":\"shutdown\",\"method\":\"closeAllConnections\",\"data\":null}",
                            (InvokeInterface) closed::complete);
                    closed.get(2, TimeUnit.SECONDS);
                } finally {
                    // Drop active proxy/DNS references so Mihomo can retire old WG/QUIC sockets.
                    applyProfile(app, """
                            log-level: silent
                            ipv6: false
                            geo-auto-update: false
                            rules:
                              - MATCH,REJECT
                            """,null,null);
                    core.forceGC();
                }
            }
        }
    }
}
