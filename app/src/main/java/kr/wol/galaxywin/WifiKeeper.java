package kr.wol.galaxywin;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.util.List;

/**
 * Wi-Fi watchdog for Android 4.2.2 (API 17).
 *
 * <p>Android 4.2 backs off its own scan / auto-reconnect attempts (roughly 15s -> 1min -> 5min)
 * once it loses the association, so after a power cut the phone can stay idle long after the
 * router is back. While the gateway service is running this thread wakes every 15 seconds,
 * checks whether Wi-Fi is associated and, if not, asks the framework to scan and reconnect.
 * It remembers the SSID it was last connected to and retries that saved network first.</p>
 */
final class WifiKeeper {
    interface Listener {
        /** Called when Wi-Fi comes back after being disconnected. */
        void onWifiReconnected();
    }

    static final long RETRY_INTERVAL_MS = 15000L;
    private static final String TAG = "WolWifiKeeper";
    private static final String PREF_LAST_SSID = "lastWifiSsid";
    /** Log one line per this many attempts (~1 minute) so logcat is not flooded. */
    private static final int LOG_EVERY_ATTEMPTS = 4;

    private final Context app;
    private final WifiManager wifi;
    private final SharedPreferences prefs;
    private final Listener listener;
    private Thread thread;
    private volatile boolean stopping;

    WifiKeeper(Context context, Listener listener) {
        this.app = context.getApplicationContext();
        this.wifi = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
        this.prefs = Config.prefs(app);
        this.listener = listener;
    }

    static boolean isWifiConnected(Context context) {
        Context app = context.getApplicationContext();
        ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            NetworkInfo info = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
            if (info != null && info.isConnected()) return true;
        }
        // Fallback for old firmwares where NetworkInfo lags behind the supplicant state.
        WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            WifiInfo wi = wm.getConnectionInfo();
            if (wi != null && wi.getNetworkId() != -1 && wi.getIpAddress() != 0) return true;
        }
        return false;
    }

    void start() {
        if (thread != null) return;
        stopping = false;
        thread = new Thread(new Runnable() {
            public void run() { loop(); }
        }, "wol-wifi-keeper");
        thread.start();
    }

    void stop() {
        stopping = true;
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
    }

    private void loop() {
        boolean wasConnected = isWifiConnected(app);
        if (wasConnected) rememberSsid(currentInfo());
        int failures = 0;          // consecutive reconnect nudges since Wi-Fi dropped
        boolean loggedRadioOff = false;

        while (!stopping && !Thread.currentThread().isInterrupted()) {
            boolean connected = isWifiConnected(app);
            if (connected) {
                if (!wasConnected) {
                    Log.i(TAG, "Wi-Fi reconnected after " + failures + " retry attempt(s)");
                    failures = 0;
                    if (listener != null) listener.onWifiReconnected();
                }
                wasConnected = true;
                loggedRadioOff = false;
                rememberSsid(currentInfo());
            } else {
                if (wasConnected) {
                    Log.i(TAG, "Wi-Fi disconnected; retrying every " + (RETRY_INTERVAL_MS / 1000) + "s");
                    wasConnected = false;
                    failures = 0;
                }
                boolean radioOn = wifi != null && wifi.isWifiEnabled();
                if (radioOn) {
                    nudge(failures);
                    failures++;
                    if (failures == 1 || failures % LOG_EVERY_ATTEMPTS == 0) {
                        Log.i(TAG, "Wi-Fi still disconnected; scan/reconnect attempt #" + failures
                                + " (target: " + describeTarget() + ")");
                    }
                } else if (!loggedRadioOff) {
                    Log.i(TAG, "Wi-Fi radio is off; automatic reconnect skipped");
                    loggedRadioOff = true;
                }
            }
            try {
                Thread.sleep(RETRY_INTERVAL_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    /** One reconnect nudge. Never throws; failures are just logged sparsely by the caller. */
    private void nudge(int attempt) {
        try {
            wifi.startScan();
        } catch (Exception e) {
            if (attempt == 0) Log.w(TAG, "startScan failed: " + e.getClass().getSimpleName());
        }
        try {
            wifi.reconnect();
        } catch (Exception e) {
            if (attempt == 0) Log.w(TAG, "reconnect failed: " + e.getClass().getSimpleName());
        }
        // Normally the framework auto-joins from the fresh scan results. On some 4.2 firmwares
        // wpa_supplicant stays stuck on a stale candidate, so every third attempt (~30s, ~75s, ...)
        // also re-enable the saved network we last used (disableOthers=false: other saved networks
        // keep their status) and ask the supplicant to reconnect again.
        if (attempt >= 2 && attempt % 3 == 2) {
            int netId = pickSavedNetworkId();
            if (netId != -1) {
                try {
                    wifi.enableNetwork(netId, false);
                    wifi.reconnect();
                } catch (Exception e) {
                    Log.w(TAG, "enableNetwork/reconnect failed: " + e.getClass().getSimpleName());
                }
            }
        }
    }

    private WifiInfo currentInfo() {
        try {
            return wifi == null ? null : wifi.getConnectionInfo();
        } catch (Exception e) {
            return null;
        }
    }

    private void rememberSsid(WifiInfo info) {
        if (info == null) return;
        String ssid;
        try {
            ssid = normalizeSsid(info.getSSID());
        } catch (Exception e) {
            return;
        }
        if (ssid.isEmpty()) return;
        if (!ssid.equals(prefs.getString(PREF_LAST_SSID, ""))) {
            prefs.edit().putString(PREF_LAST_SSID, ssid).apply();
        }
    }

    /**
     * Saved network to retry: the SSID we were last associated with if it is still configured and
     * not disabled, otherwise the highest priority saved network that is enabled.
     */
    private int pickSavedNetworkId() {
        List<WifiConfiguration> networks;
        try {
            networks = wifi.getConfiguredNetworks();
        } catch (Exception e) {
            return -1;
        }
        if (networks == null || networks.isEmpty()) return -1;
        String last = prefs.getString(PREF_LAST_SSID, "");
        int bestId = -1;
        int bestPriority = Integer.MIN_VALUE;
        for (int i = 0; i < networks.size(); i++) {
            WifiConfiguration c = networks.get(i);
            if (c == null || c.SSID == null) continue;
            if (c.status == WifiConfiguration.Status.DISABLED) continue;
            String ssid = normalizeSsid(c.SSID);
            if (ssid.isEmpty()) continue;
            if (!last.isEmpty() && ssid.equals(last)) return c.networkId;
            if (c.priority > bestPriority) {
                bestPriority = c.priority;
                bestId = c.networkId;
            }
        }
        return bestId;
    }

    private String describeTarget() {
        String last = prefs.getString(PREF_LAST_SSID, "");
        return last.isEmpty() ? "highest-priority saved network" : last;
    }

    static String normalizeSsid(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            s = s.substring(1, s.length() - 1);
        }
        if (s.equals("<unknown ssid>")) return "";
        return s;
    }
}
