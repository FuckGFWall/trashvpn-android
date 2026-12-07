package com.leo.trashvpn;

import android.content.Context;
import android.content.SharedPreferences;

/** Independent of protocol, address family and preferred node. */
record RoutingPolicy(Mode mode, Country country) {
    static final String MODE="routing-mode", COUNTRY="routing-country";

    enum Mode {
        GLOBAL(R.string.route_global), SPLIT(R.string.route_split);
        final int label;
        Mode(int label) { this.label=label; }
        static Mode parse(String value) { return "GLOBAL".equals(value)?GLOBAL:SPLIT; }
    }

    enum Country {
        CN("cn",R.string.route_china), RU("ru",R.string.route_russia), IR("ir",R.string.route_iran);
        final String code;
        final int label;
        Country(String code,int label) { this.code=code; this.label=label; }
        static Country parse(String value) {
            for (Country country:values()) if(country.code.equals(value)) return country;
            return CN;
        }
    }

    static RoutingPolicy load(Context context) {
        return load(context.getSharedPreferences(NetworkSettings.PREFS,Context.MODE_PRIVATE));
    }
    static RoutingPolicy load(SharedPreferences prefs) {
        return new RoutingPolicy(Mode.parse(prefs.getString(MODE,null)),Country.parse(prefs.getString(COUNTRY,null)));
    }
}
