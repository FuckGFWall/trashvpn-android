package com.leo.trashvpn;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.Rule;
import org.junit.runner.RunWith;
import java.util.Map;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class SettingsDeviceTest {
    @Rule public final SimplifiedUiRule language=new SimplifiedUiRule();

    @Test public void addressFamilyUpdatesHomeDnsAndRespectsTheChainRestriction() {
        Instrumentation tester=InstrumentationRegistry.getInstrumentation();
        Context context=tester.getTargetContext();
        SharedPreferences prefs=context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
        String v4dns=prefs.getString(NetworkSettings.DNS,null), v6key=NetworkSettings.dnsKey(IpFamily.V6),
                v6dns=prefs.getString(v6key,null);
        prefs.edit().putString(NetworkSettings.DNS,"9.9.9.9").putString(v6key,"2606:4700:4700::1001").commit();
        MainActivity activity=(MainActivity)tester.startActivitySync(new Intent(context,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            tester.waitForIdleSync();
            tester.runOnMainSync(()->find(activity.getWindow().getDecorView(),"设置",true).performClick());
            SystemClock.sleep(420);
            tester.runOnMainSync(()->{
                View family=activity.findViewById(R.id.settings_address_family);
                TextView home=activity.findViewById(R.id.home_address_family);
                EditText dns=activity.findViewById(R.id.settings_dns);
                assertNotNull(family);
                assertTrue(family.isEnabled());
                assertEquals("IPv4",home.getText().toString());
                assertEquals("9.9.9.9",dns.getText().toString());
                activity.switchFamily(IpFamily.V6);
                assertEquals("V6",prefs.getString(NetworkSettings.FAMILY,null));
                assertEquals("IPv6",home.getText().toString());
                assertNotNull(find(family,activity.getString(R.string.settings_dropdown,"IPv6"),false));
                assertEquals("2606:4700:4700::1001",dns.getText().toString());
                activity.switchProtocol(WarpProfile.Protocol.WWARP);
                assertFalse(family.isEnabled());
                assertEquals("IPv4",home.getText().toString());
                assertEquals("9.9.9.9",dns.getText().toString());
                assertEquals("V6",prefs.getString(NetworkSettings.FAMILY,null));
                activity.switchProtocol(WarpProfile.Protocol.MASQUE);
                assertTrue(family.isEnabled());
                assertEquals("IPv6",home.getText().toString());
                assertEquals("2606:4700:4700::1001",dns.getText().toString());
                assertNotNull(find(activity.getWindow().getDecorView(),ScanIntensity.parse(prefs.getString("intensity",null))
                        .description(activity,Ipv6Candidates.limit(WarpProfile.Protocol.MASQUE,
                                ScanIntensity.parse(prefs.getString("intensity",null)))),false));
            });
        } finally {
            tester.runOnMainSync(activity::finish);
            prefs.edit().putString(NetworkSettings.DNS,v4dns).putString(v6key,v6dns).commit();
        }
    }

    @Test public void doubleWarpOptionsOnlyAppearForDoubleWarp() {
        Instrumentation tester=InstrumentationRegistry.getInstrumentation();
        Context context=tester.getTargetContext();
        SharedPreferences prefs=context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
        String old=prefs.getString("protocol",null), outer=prefs.getString(WarpChain.OUTER,null),
                inner=prefs.getString(WarpChain.INNER,null), tier=prefs.getString("intensity",null);
        prefs.edit().putString("protocol","AWG").putString("intensity","MEDIUM")
                .remove(WarpChain.OUTER).remove(WarpChain.INNER).commit();
        MainActivity a=(MainActivity)tester.startActivitySync(new Intent(context,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            tester.waitForIdleSync();
            tester.runOnMainSync(()->find(a.getWindow().getDecorView(),"设置",true).performClick());
            SystemClock.sleep(420); // Allow the slide-in animation to attach and show the settings page.
            tester.runOnMainSync(()->{
                View root=a.getWindow().getDecorView();
                View group=root.findViewById(R.id.settings_chain_protocols);
                View carrier=a.findViewById(R.id.settings_warp_outer), exit=a.findViewById(R.id.settings_warp_inner);
                assertEquals(View.GONE,group.getVisibility());
                assertFalse(carrier.isShown());
                assertFalse(exit.isShown());
                a.switchProtocol(WarpProfile.Protocol.WWARP);
                assertEquals(View.VISIBLE,group.getVisibility());
                assertTrue(carrier.isShown());
                assertTrue(exit.isShown());
                assertTrue(carrier.isEnabled() && exit.isEnabled());
                assertNotNull(find(carrier,a.getString(R.string.settings_dropdown,"WireGuard"),false));
                assertNotNull(find(exit,a.getString(R.string.settings_dropdown,"WireGuard"),false));
                assertNotNull(find(root,a.getString(R.string.warp_chain_intensity,112,4,7,38),false));
                a.switchProtocol(WarpProfile.Protocol.MASQUE);
                assertEquals(View.GONE,group.getVisibility());
                assertFalse(carrier.isShown());
                assertNotNull(find(root,ScanIntensity.MEDIUM.description(a),false));
            });
        } finally {
            tester.runOnMainSync(a::finish);
            prefs.edit().putString("protocol",old).putString("intensity",tier)
                    .putString(WarpChain.OUTER,outer).putString(WarpChain.INNER,inner).commit();
        }
    }

    @Test public void exportFormatDropdownIsAvailableEvenWithOnlyClash() {
        Instrumentation tester=InstrumentationRegistry.getInstrumentation();
        MainActivity activity=(MainActivity)tester.startActivitySync(new Intent(tester.getTargetContext(),MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            tester.runOnMainSync(()->{
                android.widget.LinearLayout parent=new android.widget.LinearLayout(activity);
                HomeStyle style=new HomeStyle(activity,HomeStyle.DEFAULT_THEME);
                NodeExportSettings export=new NodeExportSettings(activity,parent,style,WarpProfile.Protocol.AWG);
                TextView format=parent.findViewById(R.id.settings_node_export_format);
                assertTrue(format.isEnabled());
                assertTrue(format.isClickable());
                assertEquals(activity.getString(R.string.settings_dropdown,"Clash"),format.getText().toString());
                android.view.Menu menu=export.formatMenu(format).getMenu();
                assertEquals(1,menu.size());
                assertEquals("Clash",menu.getItem(0).getTitle().toString());
                export.refresh(WarpProfile.Protocol.MASQUE);
                assertTrue(format.isEnabled());
                assertEquals(1,export.formatMenu(format).getMenu().size());
                export.refresh(WarpProfile.Protocol.WG);
                assertEquals(3,export.formatMenu(format).getMenu().size());
                TextView count=parent.findViewById(R.id.settings_node_export_count);
                assertFalse(count.getText().toString().contains("\n"));
            });
        } finally {
            tester.runOnMainSync(activity::finish);
        }
    }

    @Test public void availableUpdateIsTheFirstSettingsRowAndUsesTheOfficialDownloadUrl() throws Exception {
        Instrumentation tester=InstrumentationRegistry.getInstrumentation();
        MainActivity activity=(MainActivity)tester.startActivitySync(new Intent(tester.getTargetContext(),MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        android.content.IntentFilter url=new android.content.IntentFilter(Intent.ACTION_VIEW);
        url.addCategory(Intent.CATEGORY_BROWSABLE);
        url.addDataScheme("https");
        url.addDataAuthority("itmanager.top",null);
        url.addDataPath("/download.html",android.os.PatternMatcher.PATTERN_LITERAL);
        Instrumentation.ActivityMonitor browser=tester.addMonitor(url,null,true);
        try {
            tester.runOnMainSync(()->{
                find(activity.getWindow().getDecorView(),"设置",true).performClick();
                TextView update=activity.findViewById(R.id.settings_update);
                activity.showAvailableUpdate("v1.1.0");
                assertSame(update,((ViewGroup)update.getParent()).getChildAt(0));
                assertEquals(View.VISIBLE,update.getVisibility());
                assertEquals("有新版本：v1.1.0",update.getText().toString());
                assertTrue(update.performClick());
                activity.showAvailableUpdate(null);
                assertEquals(View.GONE,update.getVisibility());
            });
            assertEquals(1,browser.getHits());
        } finally {
            tester.removeMonitor(browser);
            tester.runOnMainSync(activity::finish);
        }
    }

    @Test public void versionCheckShowsTheVersionAndHintBelowAndUsesAnAccessibleRedRetryIcon() {
        Instrumentation tester=InstrumentationRegistry.getInstrumentation();
        MainActivity activity=(MainActivity)tester.startActivitySync(new Intent(tester.getTargetContext(),MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            tester.runOnMainSync(()->{
                android.widget.LinearLayout parent=new android.widget.LinearLayout(activity);
                HomeStyle style=new HomeStyle(activity,HomeStyle.DEFAULT_THEME);
                int[] taps={0}, downloads={0};
                SettingsAbout about=SettingsAbout.add(activity,parent,style,()->taps[0]++,()->downloads[0]++);
                SettingsTransferAction button=parent.findViewById(R.id.settings_version_check);
                assertCompactAction(button);
                TextView installed=parent.findViewById(R.id.settings_version_number);
                TextView hint=parent.findViewById(R.id.settings_version_status);
                assertSame(installed.getParent(),hint.getParent());
                ViewGroup card=(ViewGroup)installed.getParent().getParent();
                assertEquals(card.indexOfChild((View)button.getParent())+1,card.indexOfChild((View)installed.getParent()));
                assertTrue(installed.getText().toString().matches("\\d+\\.\\d+\\.\\d+ \\(\\d+\\)"));
                assertEquals("会自动检查更新",hint.getText().toString());
                assertEquals("检查",button.getContentDescription().toString());
                assertTrue(button.performClick());
                assertEquals(1,taps[0]);

                about.renderUpdate(UpdateChecker.Phase.CHECKING);
                assertFalse(button.isEnabled());
                assertEquals("正在检查更新…",hint.getText().toString());
                about.renderUpdate(UpdateChecker.Phase.PROXY);
                assertEquals("正在通过缓存节点重试…",hint.getText().toString());
                about.renderUpdate(UpdateChecker.Phase.FAILED);
                assertTrue(button.isEnabled());
                assertEquals("重试检查更新",button.getContentDescription().toString());
                assertEquals(View.INVISIBLE,button.getChildAt(0).getVisibility());
                HomeStyle.Symbol icon=(HomeStyle.Symbol)button.getChildAt(1);
                assertEquals(View.VISIBLE,icon.getVisibility());
                assertEquals(HomeStyle.Symbol.Kind.RETRY,icon.kind);
                assertEquals(style.error,icon.ink);
                assertEquals(style.error,hint.getCurrentTextColor());
                assertEquals(style.muted,installed.getCurrentTextColor());
                assertTrue(button.performClick());
                assertEquals(2,taps[0]);

                about.renderUpdate(UpdateChecker.Phase.CURRENT);
                assertEquals("已是最新版本",hint.getText().toString());
                assertEquals(style.muted,hint.getCurrentTextColor());
                assertEquals(View.GONE,icon.getVisibility());
                assertEquals("检查",button.getContentDescription().toString());

                about.renderUpdate(UpdateChecker.Phase.AVAILABLE);
                assertEquals("发现新版本",hint.getText().toString());
                assertEquals("更新",button.getContentDescription().toString());
                assertEquals("更新",((TextView)button.getChildAt(0)).getText().toString());
                assertTrue(button.performClick());
                assertEquals(1,downloads[0]);
                assertEquals(2,taps[0]);
            });
        } finally {
            tester.runOnMainSync(activity::finish);
        }
    }

    @Test public void configuredProbeDeadlineInterruptsStalledTls() throws Exception {
        // A local peer accepts TCP but never answers ClientHello. No outside service is used.
        try(java.net.ServerSocket server=new java.net.ServerSocket(0,1,java.net.InetAddress.getByName("127.0.0.1"))) {
            long start=android.os.SystemClock.elapsedRealtime();
            assertThrows(java.io.IOException.class,()->LocalSelection.trace(server.getLocalPort(),true,600,
                    new java.util.concurrent.atomic.AtomicBoolean()));
            long elapsed=android.os.SystemClock.elapsedRealtime()-start;
            assertTrue("Didn't wait for the configured timeout: "+elapsed,elapsed>=400);
            assertTrue("Probe ignored the short timeout: "+elapsed,elapsed<3500);
        }
    }

    @Test public void controlsPersistValidatedValuesAndReflectDnsOverride() {
        Instrumentation tester=InstrumentationRegistry.getInstrumentation();
        Context context=tester.getTargetContext();
        SharedPreferences prefs=context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
        Map<String,?> original=prefs.getAll();
        assertTrue(prefs.edit().remove(NetworkSettings.AUTO_CONNECT).remove(HomeStyle.THEME_PREF).commit());
        MainActivity activity=(MainActivity)tester.startActivitySync(new Intent(context,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        tester.runOnMainSync(()->{
            try {
                find(activity.getWindow().getDecorView(),"设置",true).performClick();
                View root=activity.getWindow().getDecorView();
                assertEquals(View.GONE,root.<View>findViewById(R.id.settings_chain_protocols).getVisibility());
                assertEquals("协议, AWG",root.<View>findViewById(R.id.home_protocol).getContentDescription());
                assertNotNull(find(root,"外观",false));
                assertNotNull(find(root,activity.getString(R.string.settings_dropdown,"跟随系统"),false));
                assertNotNull(find(root,"网络",false));
                assertNotNull(find(root,"DNS",false));
                assertNull(find(root,"管理设备凭据  ›",false));
                Switch auto=root.findViewById(R.id.settings_auto_connect);
                assertFalse(auto.isChecked());
                auto.setChecked(true);
                assertTrue(prefs.getBoolean(NetworkSettings.AUTO_CONNECT,false));
                auto.setChecked(false);
                assertFalse(prefs.getBoolean(NetworkSettings.AUTO_CONNECT,true));
                IntensitySlider slider=root.findViewById(R.id.settings_intensity);
                slider.select(ScanIntensity.HIGH);
                assertEquals("HIGH",prefs.getString("intensity",""));
                assertNotNull(find(root,ScanIntensity.HIGH.description(activity),false));

                EditText timeout=root.findViewById(R.id.settings_timeout);
                timeout.setText("14");
                timeout.onEditorAction(EditorInfo.IME_ACTION_DONE);
                assertEquals(14,NetworkSettings.load(context).probeSeconds);
                timeout.setText("61");
                timeout.onEditorAction(EditorInfo.IME_ACTION_DONE);
                assertNotNull(timeout.getError());
                assertEquals(14,NetworkSettings.load(context).probeSeconds);

                EditText mtu=root.findViewById(R.id.settings_mtu);
                mtu.setText("1200");
                mtu.onEditorAction(EditorInfo.IME_ACTION_DONE);
                assertEquals(1200,NetworkSettings.load(context).mtu);
                Switch leak=(Switch)find(root,"DNS 防泄漏",false);
                Switch noDns=(Switch)find(root,"不向隧道下发 DNS",false);
                noDns.setChecked(false);
                EditText dns=root.findViewById(R.id.settings_dns);
                assertTrue(dns.isEnabled());
                assertTrue(dns.getHint().toString().contains("1.1.1.1"));
                dns.setText("9.9.9.9");
                dns.onEditorAction(EditorInfo.IME_ACTION_DONE);
                assertEquals("9.9.9.9",NetworkSettings.load(context).resolver());
                leak.setChecked(true);
                noDns.setChecked(true);
                assertFalse(dns.isEnabled());
                assertFalse(leak.isEnabled());
                assertNull(NetworkSettings.load(context).advertisedDns());
                noDns.setChecked(false);
                assertTrue(leak.isChecked());
                assertTrue(dns.isEnabled());
            } finally {
                activity.finish();
                SharedPreferences.Editor edit=prefs.edit();
                for(String key:new String[]{"intensity",NetworkSettings.TIMEOUT,NetworkSettings.MTU,NetworkSettings.DNS,
                        NetworkSettings.PROTECT,NetworkSettings.NO_DNS,NetworkSettings.AUTO_CONNECT,HomeStyle.THEME_PREF}) {
                    Object value=original.get(key);
                    if(value instanceof String) edit.putString(key,(String)value);
                    else if(value instanceof Integer) edit.putInt(key,(Integer)value);
                    else if(value instanceof Boolean) edit.putBoolean(key,(Boolean)value);
                    else edit.remove(key);
                }
                assertTrue(edit.commit());
            }
        });
    }
    @Test public void routingControlsDefaultToChinaAndSplitAndPersistIndependently() {
        Instrumentation tester=InstrumentationRegistry.getInstrumentation();
        Context context=tester.getTargetContext();
        SharedPreferences prefs=context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
        String savedCountry=prefs.getString(RoutingPolicy.COUNTRY,null), savedMode=prefs.getString(RoutingPolicy.MODE,null);
        prefs.edit().remove(RoutingPolicy.COUNTRY).remove(RoutingPolicy.MODE).commit();
        MainActivity a=(MainActivity)tester.startActivitySync(new Intent(context,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            tester.runOnMainSync(()->{
                View routing=a.findViewById(R.id.home_routing), protocol=a.findViewById(R.id.home_protocol);
                assertSame(routing.getParent().getParent(),protocol.getParent().getParent());
                assertEquals(1,((ViewGroup)routing).getChildCount()); // No visible title in either capsule.
                assertEquals(1,((ViewGroup)protocol).getChildCount());
                assertNotNull(find(routing,a.getString(R.string.settings_dropdown,"分流"),false));
                assertNotNull(find(protocol,a.getString(R.string.settings_dropdown,"AWG"),false));
                a.changeRoutingMode(RoutingPolicy.Mode.GLOBAL);
                assertNotNull(find(routing,a.getString(R.string.settings_dropdown,"全局"),false));
                find(a.getWindow().getDecorView(),"设置",true).performClick();
                View routingGroup=a.findViewById(R.id.settings_routing), network=a.findViewById(R.id.settings_network);
                ViewGroup form=(ViewGroup)network.getParent();
                assertEquals(form.indexOfChild(network)-1,form.indexOfChild(routingGroup));
                View country=a.findViewById(R.id.settings_routing_country);
                assertNotNull(find(country,a.getString(R.string.settings_dropdown,"中国"),false));
                if(RoutingRuleUpdates.get(a).store.updatedAt(RoutingPolicy.Country.CN)==0)
                    assertEquals("内置中国规则",a.<TextView>findViewById(R.id.settings_routing_date).getText().toString());
                assertCompactAction(a.findViewById(R.id.settings_routing_update));
                assertTrue(a.<View>findViewById(R.id.settings_routing_update).isEnabled());
                assertEquals(View.GONE,a.<View>findViewById(R.id.settings_routing_progress).getVisibility());
                a.changeRoutingCountry(RoutingPolicy.Country.RU);
                assertNotNull(find(country,a.getString(R.string.settings_dropdown,"俄罗斯"),false));
                a.changeRoutingCountry(RoutingPolicy.Country.IR);
                assertEquals(new RoutingPolicy(RoutingPolicy.Mode.GLOBAL,RoutingPolicy.Country.IR),RoutingPolicy.load(prefs));
                assertNotNull(find(country,a.getString(R.string.settings_dropdown,"伊朗"),false));
                assertEquals("AWG",prefs.getString("protocol",null));
            });
        } finally {
            tester.runOnMainSync(a::finish);
            prefs.edit().putString(RoutingPolicy.MODE,savedMode).putString(RoutingPolicy.COUNTRY,savedCountry).commit();
        }
    }
    @Test public void strengthThumbTracksContinuousTouchAndSavesOnlyOnRelease() {
        Instrumentation tester=InstrumentationRegistry.getInstrumentation();
        Context context=tester.getTargetContext();
        SharedPreferences prefs=context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
        String original=prefs.getString("intensity",null);
        assertTrue(prefs.edit().putString("intensity",ScanIntensity.MEDIUM.name()).commit());
        MainActivity activity=(MainActivity)tester.startActivitySync(new Intent(context,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            tester.waitForIdleSync();
            tester.runOnMainSync(()->find(activity.getWindow().getDecorView(),"设置",true).performClick());
            SystemClock.sleep(420);
            int[] position=new int[4];
            tester.runOnMainSync(()->{
                IntensitySlider slider=activity.findViewById(R.id.settings_intensity);
                float density=slider.getResources().getDisplayMetrics().density;
                assertEquals(Math.round(30*density),
                        slider.getThumb().getIntrinsicWidth());
                assertWhiteThumbWithShadow(slider,density);
                android.graphics.drawable.LayerDrawable track=
                        (android.graphics.drawable.LayerDrawable)slider.getProgressDrawable();
                int thickness=Math.round(5*slider.getResources().getDisplayMetrics().density);
                assertEquals(thickness,track.findDrawableByLayerId(android.R.id.background).getBounds().height());
                assertEquals(thickness,track.findDrawableByLayerId(android.R.id.progress).getBounds().height());
                slider.getLocationOnScreen(position);
                position[0]+=slider.getPaddingLeft();
                position[1]+=slider.getHeight()/2;
                position[2]=slider.getWidth()-slider.getPaddingLeft()-slider.getPaddingRight();
                position[3]=slider.getProgress();
                assertEquals(slider.getMax()/2,position[3]);
            });
            long down=SystemClock.uptimeMillis();
            touch(tester,down,MotionEvent.ACTION_DOWN,position,.50f);
            touch(tester,down,MotionEvent.ACTION_MOVE,position,.65f);
            tester.runOnMainSync(()->{
                IntensitySlider slider=activity.findViewById(R.id.settings_intensity);
                assertTrue(slider.getProgress()>position[3] && slider.getProgress()<slider.getMax());
                position[3]=slider.getProgress();
                assertEquals("MEDIUM",prefs.getString("intensity",null));
            });
            touch(tester,down,MotionEvent.ACTION_MOVE,position,.88f);
            tester.runOnMainSync(()->{
                IntensitySlider slider=activity.findViewById(R.id.settings_intensity);
                assertTrue(slider.getProgress()>position[3] && slider.getProgress()<slider.getMax());
                assertEquals("MEDIUM",prefs.getString("intensity",null));
            });
            touch(tester,down,MotionEvent.ACTION_UP,position,.88f);
            tester.runOnMainSync(()->{
                IntensitySlider slider=activity.findViewById(R.id.settings_intensity);
                assertEquals(slider.getMax(),slider.getProgress());
                assertEquals("HIGH",prefs.getString("intensity",null));
                assertTrue(slider.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,null));
                assertEquals("MEDIUM",prefs.getString("intensity",null));
            });
        } finally {
            tester.runOnMainSync(()->{
                activity.finish();
                prefs.edit().putString("intensity",original).apply();
            });
        }
    }
    private static void touch(Instrumentation tester,long down,int action,int[] position,float fraction) {
        MotionEvent event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,position[0]+position[2]*fraction,position[1],0);
        try { tester.sendPointerSync(event); }
        finally { event.recycle(); }
    }
    private static void assertCompactAction(SettingsTransferAction button) {
        float density=button.getResources().getDisplayMetrics().density;
        android.graphics.Rect padding=new android.graphics.Rect();
        assertTrue(button.getBackground() instanceof android.graphics.drawable.InsetDrawable);
        button.getBackground().getPadding(padding);
        assertEquals(Math.round(7*density),padding.top);
        assertEquals(padding.top,padding.bottom);
        assertEquals(Math.round(48*density),button.getMinimumHeight());
    }
    private static void assertWhiteThumbWithShadow(IntensitySlider slider,float density) {
        var thumb=slider.getThumb();
        var bounds=thumb.getBounds();
        var image=android.graphics.Bitmap.createBitmap(bounds.width(),bounds.height(),android.graphics.Bitmap.Config.ARGB_8888);
        try {
            var canvas=new android.graphics.Canvas(image);
            canvas.translate(-bounds.left,-bounds.top);
            thumb.draw(canvas);
            int x=bounds.width()/2, y=bounds.height()/2;
            assertEquals(android.graphics.Color.WHITE,image.getPixel(x,y));
            int shadow=image.getPixel(x,y+Math.round(12*density));
            assertTrue(android.graphics.Color.alpha(shadow)>0);
            assertEquals(0,android.graphics.Color.red(shadow));
        } finally { image.recycle(); }
    }
    @Test public void defaultThemeUsesTheSystemConfiguration() {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Configuration light=new Configuration(context.getResources().getConfiguration());
        light.uiMode=(light.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | Configuration.UI_MODE_NIGHT_NO;
        Configuration dark=new Configuration(light);
        dark.uiMode=(dark.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | Configuration.UI_MODE_NIGHT_YES;
        assertFalse(new HomeStyle(context.createConfigurationContext(light),HomeStyle.DEFAULT_THEME).dark);
        assertTrue(new HomeStyle(context.createConfigurationContext(dark),HomeStyle.DEFAULT_THEME).dark);
        assertFalse(new HomeStyle(context.createConfigurationContext(dark),"light").dark);
    }
    private static View find(View v,String name,boolean desc) {
        CharSequence value=desc?v.getContentDescription():v instanceof TextView?((TextView)v).getText():null;
        if(value!=null&&name.contentEquals(value)) return v;
        if(v instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)v;
            for(int n=0;n<g.getChildCount();n++) {
                View match=find(g.getChildAt(n),name,desc);
                if(match!=null) return match;
            }
        }
        return null;
    }
}
