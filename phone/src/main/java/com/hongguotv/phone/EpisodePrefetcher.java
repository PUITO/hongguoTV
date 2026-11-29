package com.hongguotv.phone;

import com.hongguotv.phone.app.AppPlayClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 连播预缓存。注意：openhongguo 匿名设备「一机一次」取流，预缓存若走 App/ohg
 * 会把额度耗光导致正片 empty。因此默认只预热已有 file:// 或公共 http 直链，
 * 不主动 resolvePlayback。
 */
public final class EpisodePrefetcher {
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ep-prefetch");
        t.setDaemon(true);
        return t;
    });

    private EpisodePrefetcher() {}

    public static void prefetchAfter(JSONObject detail, int currentIndex) {
        if (detail == null) return;
        try {
            JSONArray eps = detail.optJSONArray("episodes");
            if (eps == null) return;
            JSONArray pl = new JSONArray();
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.optJSONObject(i);
                if (e == null) continue;
                pl.put(new JSONObject()
                        .put("vid", e.optString("vid"))
                        .put("url", e.optString("url"))
                        .put("quality", e.optString("quality", "1080p"))
                        .put("seriesId", detail.optString("seriesId"))
                        .put("episode", e.optInt("episode", i + 1)));
            }
            prefetchPlaylist(pl, currentIndex);
        } catch (Exception e) {
            AppLog.w("prefetchAfter: " + e.getMessage());
        }
    }

    public static void prefetchPlaylist(JSONArray playlist, int currentIndex) {
        if (playlist == null) return;
        int n = DeviceSettings.INSTANCE.prefetchEpisodes;
        if (n <= 0) return;
        EXEC.execute(() -> {
            for (int i = 1; i <= n; i++) {
                int idx = currentIndex + i;
                if (idx >= playlist.length()) break;
                try {
                    JSONObject item = playlist.optJSONObject(idx);
                    if (item == null) continue;
                    String url = item.optString("url");
                    // 仅预热已有可播地址；禁止 AppPlayClient/ohg 取流以免耗匿名额度
                    if (url.startsWith("file://") || url.startsWith("http")) {
                        if (CastServerService.CACHE != null) {
                            CastServerService.CACHE.prefetch(url);
                        }
                        AppLog.i("预缓存直链 ep=" + (idx + 1));
                    } else {
                        AppLog.i("预缓存跳过（需 ohg 取流）ep=" + (idx + 1)
                                + " — 避免匿名设备额度被预热耗尽");
                    }
                } catch (Exception e) {
                    AppLog.w("预缓存失败 ep=" + (idx + 1) + ": " + e.getMessage());
                }
            }
        });
    }

    public static void prefetchNextFromNow() {
        try {
            NowPlaying now = NowPlaying.get();
            if (now == null || now.playlist == null) return;
            prefetchPlaylist(now.playlist, now.index);
        } catch (Exception e) {
            AppLog.w("prefetchNextFromNow: " + e.getMessage());
        }
    }
}
