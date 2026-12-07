package com.leo.trashvpn;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.test.platform.app.InstrumentationRegistry;

/** Baseline UI fixtures use Chinese labels and the default standalone protocol. */
final class SimplifiedUiRule extends OfflineStartupRule {
    private SharedPreferences prefs;
    private String original, originalProtocol, originalFamily;
    @Override protected void before() {
        super.before();
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        prefs=context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE);
        original=prefs.getString(AppLanguage.PREF,null);
        originalProtocol=prefs.getString("protocol",null);
        originalFamily=prefs.getString(NetworkSettings.FAMILY,null);
        prefs.edit().putString(AppLanguage.PREF,AppLanguage.SIMPLIFIED.locale.toLanguageTag())
                .putString("protocol",WarpProfile.Protocol.AWG.name()).putString(NetworkSettings.FAMILY,IpFamily.V4.name()).commit();
    }
    @Override protected void after() {
        prefs.edit().putString(AppLanguage.PREF,original).putString("protocol",originalProtocol)
                .putString(NetworkSettings.FAMILY,originalFamily).commit();
        super.after();
    }
}
