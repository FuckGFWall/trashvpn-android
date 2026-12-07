package com.leo.trashvpn;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.net.URL;

import javax.net.ssl.HttpsURLConnection;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class RoutingProxyLiveDeviceTest {
    @Test public void downloadsOfficialRulesThroughCachedWgWithoutSystemVpn() throws Exception {
        assumeTrue("Explicit live test only", "true".equals(InstrumentationRegistry.getArguments().getString("liveRuleProxy")));
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        var prefs=context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
        String old=prefs.getString("protocol",null), family=prefs.getString(NetworkSettings.FAMILY,null),
                intensity=prefs.getString("intensity",null);
        assertTrue(prefs.edit().putString("protocol","WG").putString(NetworkSettings.FAMILY,"V4")
                .putString("intensity","LOW").commit());
        try {
            assertNoVpn(context);
            try(RoutingRuleProxy proxy=RoutingRuleProxy.open(context)) {
                assertNotNull("Requires a fresh cached WG node and existing identity",proxy);
                IOException error=null;
                for(int i=0;i<proxy.size;i++) {
                    if(i>0) proxy.next(i);
                    try {
                        var ruleFiles=RoutingRules.download(RoutingPolicy.Country.CN,null,(path,limit,progress)->{
                            assertNoVpn(context);
                            HttpsURLConnection https=(HttpsURLConnection)new URL(RoutingRules.SOURCE+path).openConnection(proxy.http);
                            try {
                                https.setConnectTimeout(4500);
                                https.setReadTimeout(4500);
                                https.setInstanceFollowRedirects(false);
                                https.setUseCaches(false);
                                if(https.getResponseCode()!=200) throw new IOException("Source HTTP "+https.getResponseCode());
                                try(var in=https.getInputStream()) { return RoutingRules.read(in,limit,progress); }
                            } finally { https.disconnect(); }
                        },(done,total)->{});
                        assertEquals(5,ruleFiles.files().size());
                        assertNoVpn(context);
                        return;
                    } catch(IOException e) { error=e; }
                }
                throw new IOException("No cached WG node downloaded the rules",error);
            }
        } finally {
            assertTrue(prefs.edit().putString("protocol",old).putString(NetworkSettings.FAMILY,family)
                    .putString("intensity",intensity).commit());
        }
    }
    private static void assertNoVpn(Context context) {
        var connectivity=context.getSystemService(ConnectivityManager.class);
        var network=connectivity.getActiveNetwork();
        assertNotNull(network);
        var cap=connectivity.getNetworkCapabilities(network);
        assertNotNull(cap);
        assertFalse(cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
    }
}
