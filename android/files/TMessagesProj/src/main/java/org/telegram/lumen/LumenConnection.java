/*
 * This file is part of LumenGram, a modification of Telegram for Android.
 * It is licensed under GNU GPL v. 2 or later.
 */
package org.telegram.lumen;

import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

// Connection through the LumenGram MTProxy for networks where Telegram is blocked.
// Never touches a proxy the user set up: it only switches its own proxy on and off.
public final class LumenConnection {

    private static final String[] LIST_URLS = {
        "https://tunexa.ru/api/lumengram/proxies.json",
        "https://tg.tunexa.ru/lumengram/proxies.json",
    };
    private static final long UNREACHABLE_TIMEOUT = 8000;
    private static final long REFRESH_INTERVAL = 6 * 60 * 60 * 1000L;
    private static final String PREF_LIST = "proxyList";
    private static final String PREF_LIST_TIME = "proxyListTime";
    private static final String PREF_APPLIED = "proxyApplied";
    // `host:port:secret` of the proxy LumenGram switched on, so a changed address is still recognized as ours
    private static final String PREF_APPLIED_KEY = "proxyAppliedKey";
    // Hosts of LumenGram proxies from versions that stored only `PREF_APPLIED`
    private static final List<String> LEGACY_HOSTS = Arrays.asList("tg.tunexa.ru");

    // Used until a list is downloaded for the first time, so the proxy works
    // even when the list servers cannot be resolved or reached: the WEB proxy
    // (MTProto inside an ordinary HTTPS site) first, then the classic MTProxy
    private static final String FALLBACK_LIST = "{\"proxies\":["
        + "{\"type\":\"web\",\"server\":\"tg.tunexa.ru/uzintnjoxti2wapz\",\"secret\":\"add8295397340c496416f8501e4c4c20\"},"
        + "{\"server\":\"82.148.254.102\",\"port\":443,\"secret\":\"eed8bf7a6c4b9890b893c1bb1773f467ae74756e6578612e7275\"}"
        + "]}";
    // How long a LumenGram server may stay without a connection before the next one is tried.
    // WEB proxies start a hidden WebView first.
    private static final long FAILOVER_TIMEOUT = 25000;

    private static final ArrayList<ProxySettings> proxies = new ArrayList<>();
    private static int proxyIndex = 0;
    private static boolean started;
    private static final Runnable unreachableCheck = LumenConnection::onUnreachable;
    private static final Runnable failoverCheck = LumenConnection::onFailover;
    private static final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refreshList();
            AndroidUtilities.runOnUIThread(this, REFRESH_INTERVAL);
        }
    };

    private LumenConnection() {
    }

    public static void start() {
        if (started) {
            return;
        }
        started = true;
        parseList(LumenConfig.getString(PREF_LIST, ""));
        if (proxies.isEmpty()) {
            parseList(FALLBACK_LIST);
        }
        NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> onStateChanged(),
            NotificationCenter.proxySettingsChanged);
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            NotificationCenter.getInstance(a).addObserver((id, acc, args) -> onStateChanged(),
                NotificationCenter.didUpdateConnectionState);
        }
        applyMode();
        // Fetch the list on every start (and then every REFRESH_INTERVAL), so a changed
        // server or proxy type reaches the app right away instead of after hours
        refreshTask.run();
    }

    public static boolean hasServer() {
        return !proxies.isEmpty();
    }

    public static String serverHost() {
        if (proxies.isEmpty()) {
            return "";
        }
        // A WEB proxy address is host/base-path: show only the host
        final String address = proxies.get(0).getAddress();
        final int slash = address.indexOf('/');
        return slash >= 0 ? address.substring(0, slash) : address;
    }

    // True while Telegram traffic goes through a LumenGram proxy, including one with an outdated address.
    public static boolean isActive() {
        return SharedConfig.isProxyEnabled()
            && SharedConfig.currentProxy != null
            && isLumenProxy(SharedConfig.currentProxy.settings);
    }

    // True while Telegram traffic goes through the current LumenGram proxy from the list.
    private static boolean isCurrentActive() {
        final ProxySettings ours = ourProxy();
        return ours != null
            && SharedConfig.isProxyEnabled()
            && SharedConfig.currentProxy != null
            && proxyKey(ours).equals(proxyKey(SharedConfig.currentProxy.settings));
    }

    private static String proxyKey(ProxySettings settings) {
        return settings.getAddress() + ":" + settings.getPort() + ":" + settings.getSecret();
    }

    private static boolean isLumenProxy(ProxySettings settings) {
        if (settings == null) {
            return false;
        }
        final String key = proxyKey(settings);
        final ProxySettings ours = ourProxy();
        if (ours != null && proxyKey(ours).equals(key)) {
            return true;
        }
        final String applied = LumenConfig.getString(PREF_APPLIED_KEY, "");
        if (!TextUtils.isEmpty(applied)) {
            return applied.equals(key);
        }
        return LumenConfig.getBool(PREF_APPLIED) && LEGACY_HOSTS.contains(settings.getAddress());
    }

    public static int connectionState() {
        return ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
    }

    public static void setMode(String mode) {
        LumenConfig.setString(LumenConfig.RELAY_MODE, mode);
        applyMode();
    }

    private static ProxySettings ourProxy() {
        if (proxies.isEmpty()) {
            return null;
        }
        if (proxyIndex < 0 || proxyIndex >= proxies.size()) {
            proxyIndex = 0;
        }
        return proxies.get(proxyIndex);
    }

    private static boolean userProxyEnabled() {
        return SharedConfig.isProxyEnabled() && !isActive();
    }

    private static void applyMode() {
        final String mode = LumenConfig.relayMode();
        if (LumenConfig.RELAY_OFF.equals(mode)) {
            release();
        } else if (LumenConfig.RELAY_ALWAYS.equals(mode)) {
            apply();
        } else if (isActive() && !isCurrentActive()) {
            // Keep using the LumenGram proxy, but follow a changed address or secret
            apply();
        } else {
            onStateChanged();
        }
    }

    private static void onStateChanged() {
        AndroidUtilities.cancelRunOnUIThread(unreachableCheck);
        if (isActive() && !LumenConfig.RELAY_OFF.equals(LumenConfig.relayMode())) {
            if (connectionState() == ConnectionsManager.ConnectionStateConnecting) {
                AndroidUtilities.cancelRunOnUIThread(failoverCheck);
                AndroidUtilities.runOnUIThread(failoverCheck, FAILOVER_TIMEOUT);
            } else {
                AndroidUtilities.cancelRunOnUIThread(failoverCheck);
            }
            return;
        }
        AndroidUtilities.cancelRunOnUIThread(failoverCheck);
        if (!LumenConfig.RELAY_AUTO.equals(LumenConfig.relayMode()) || userProxyEnabled()) {
            return;
        }
        final int state = connectionState();
        if (state == ConnectionsManager.ConnectionStateConnecting) {
            AndroidUtilities.runOnUIThread(unreachableCheck, UNREACHABLE_TIMEOUT);
        }
    }

    // The selected LumenGram server gives no connection: try the next one from the list
    private static void onFailover() {
        if (LumenConfig.RELAY_OFF.equals(LumenConfig.relayMode())
            || !isActive()
            || proxies.size() < 2
            || connectionState() != ConnectionsManager.ConnectionStateConnecting) {
            return;
        }
        proxyIndex = (proxyIndex + 1) % proxies.size();
        FileLog.d("Lumen proxy: no connection through the server, trying the next one");
        apply();
    }

    private static void onUnreachable() {
        if (LumenConfig.RELAY_AUTO.equals(LumenConfig.relayMode())
            && connectionState() == ConnectionsManager.ConnectionStateConnecting
            && !userProxyEnabled()) {
            apply();
        }
    }

    private static void apply() {
        final ProxySettings settings = ourProxy();
        if (settings == null || isCurrentActive() || userProxyEnabled()) {
            return;
        }
        removeOutdatedProxies(settings);
        final SharedConfig.ProxyInfo info = SharedConfig.addProxy(new SharedConfig.ProxyInfo(settings));
        SharedConfig.currentProxy = info;
        final SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
        settings.toSharedPreferences(editor);
        editor.putBoolean("proxy_enabled", true);
        editor.commit();
        LumenConfig.setBool(PREF_APPLIED, true);
        LumenConfig.setString(PREF_APPLIED_KEY, proxyKey(settings));
        ConnectionsManager.setProxySettings(true, settings);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
    }

    // Drops LumenGram proxies with an old address from the list; proxies the user added stay
    private static void removeOutdatedProxies(ProxySettings current) {
        SharedConfig.loadProxyList();
        final String currentKey = proxyKey(current);
        boolean changed = false;
        for (SharedConfig.ProxyInfo info : new ArrayList<>(SharedConfig.proxyList)) {
            if (isLumenProxy(info.settings) && !currentKey.equals(proxyKey(info.settings))) {
                SharedConfig.proxyList.remove(info);
                changed = true;
            }
        }
        if (changed) {
            SharedConfig.saveProxyList();
        }
    }

    private static void release() {
        if (!LumenConfig.getBool(PREF_APPLIED) && TextUtils.isEmpty(LumenConfig.getString(PREF_APPLIED_KEY, ""))) {
            return;
        }
        final boolean active = isActive();
        LumenConfig.setBool(PREF_APPLIED, false);
        LumenConfig.setString(PREF_APPLIED_KEY, null);
        if (!active) {
            return;
        }
        final SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
        editor.putBoolean("proxy_enabled", false);
        editor.commit();
        ConnectionsManager.setProxySettings(false, null);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
    }

    private static void refreshList() {
        Utilities.globalQueue.postRunnable(() -> {
            for (String url : LIST_URLS) {
                try {
                    final String text = new String(LumenServer.download(url), StandardCharsets.UTF_8);
                    if (parseListSafe(text)) {
                        AndroidUtilities.runOnUIThread(() -> {
                            parseList(text);
                            proxyIndex = 0;
                            LumenConfig.setString(PREF_LIST, text);
                            LumenConfig.setLong(PREF_LIST_TIME, System.currentTimeMillis());
                            applyMode();
                        });
                        return;
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        });
    }

    private static boolean parseListSafe(String text) {
        return !readList(text).isEmpty();
    }

    private static void parseList(String text) {
        final ArrayList<ProxySettings> list = readList(text);
        if (!list.isEmpty()) {
            proxies.clear();
            proxies.addAll(list);
        }
    }

    private static ArrayList<ProxySettings> readList(String text) {
        final ArrayList<ProxySettings> result = new ArrayList<>();
        if (TextUtils.isEmpty(text)) {
            return result;
        }
        try {
            final JSONArray list = new JSONObject(text).optJSONArray("proxies");
            for (int i = 0; list != null && i < list.length(); i++) {
                final JSONObject entry = list.getJSONObject(i);
                final String server = entry.optString("server", "").trim();
                final int port = entry.optInt("port", 0);
                final String secret = entry.optString("secret", "").trim();
                final ProxySettings settings;
                if ("web".equals(entry.optString("type", ""))) {
                    // MTProto carried by a hidden WebView over HTTPS: host[/base-path]
                    if (server.isEmpty() || secret.isEmpty()) {
                        continue;
                    }
                    settings = ProxySettings.builder()
                        .setType(ProxySettings.Type.WEB)
                        .setAddress(server)
                        .setSecret(secret)
                        .build();
                } else {
                    if (server.isEmpty() || port <= 0 || port > 65535 || !secret.matches("[0-9a-fA-F]{32,}")) {
                        continue;
                    }
                    settings = ProxySettings.builder()
                        .setType(ProxySettings.Type.MTPROTO)
                        .setAddress(server)
                        .setPort(port)
                        .setSecret(secret)
                        .build();
                }
                if (settings.isValid()) {
                    result.add(settings);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return result;
    }
}
