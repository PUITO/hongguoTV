package com.hongguotv.phone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 连播预缓存：仅预取「下一集」1 集（按需 ohg 取流），避免一次烧多台匿名设备。
 * 已有 file/http 地址则只做 MediaCache 预热。
 */
public final class EpisodePrefetcher {
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ep-prefetch");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean busy = new AtomicBoolean(false);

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
            // 把 detail 引用带上，便于写回 url
            prefetchPlaylist(pl, currentIndex, detail);
        } catch (Exception e) {
            AppLog.w("prefetchAfter: " + e.getMessage());
        }
    }

    public static void prefetchPlaylist(JSONArray playlist, int currentIndex) {
        prefetchPlaylist(playlist, currentIndex, null);
    }

    public static void prefetchPlaylist(JSONArray playlist, int currentIndex, JSONObject detail) {
        if (playlist == null) return;
        if (!DeviceSettings.INSTANCE.autoNext) return;
        // 只预取下一集，不论设置里写了几集，避免额度浪费
        final int idx = currentIndex + 1;
        if (idx >= playlist.length()) return;
        if (!busy.compareAndSet(false, true)) {
            AppLog.i("预缓存跳过：已有任务在跑");
            return;
        }
        EXEC.execute(() -> {
            try {
                JSONObject item = playlist.optJSONObject(idx);
                if (item == null) return;
                String url = item.optString("url");
                if (url.startsWith("file://") || url.startsWith("http") || url.startsWith("/")) {
                    if (CastServerService.CACHE != null) {
                        try { CastServerService.CACHE.prefetch(url); } catch (Exception ignored) {}
                    }
                    AppLog.i("预缓存直链 ep=" + (idx + 1));
                    return;
                }
                String vid = item.optString("vid");
                if (vid == null || vid.isEmpty()) {
                    AppLog.w("预缓存跳过 ep=" + (idx + 1) + " 无 vid");
                    return;
                }
                String sid = item.optString("seriesId");
                if ((sid == null || sid.isEmpty()) && detail != null) sid = detail.optString("seriesId");
                String pref = DeviceSettings.INSTANCE.preferredQuality;
                if (pref == null || pref.isEmpty()) pref = "1080p";
                int epNo = item.optInt("episode", idx + 1);
                AppLog.i("预缓存取流 ep=" + epNo + " vid=" + vid + " q=" + pref);
                JSONObject resolved = HongguoClient.resolveEpisode(sid, vid, epNo, pref);
                String nu = resolved.optString("url", "");
                if (nu.isEmpty()) {
                    AppLog.w("预缓存取流空 ep=" + epNo);
                    return;
                }
                item.put("url", nu);
                item.put("quality", resolved.optString("quality", pref));
                item.put("source", resolved.optString("source", "app"));
                // 写回 detail.episodes，连播可直接播
                if (detail != null) {
                    try {
                        JSONArray eps = detail.optJSONArray("episodes");
                        if (eps != null && idx < eps.length()) {
                            JSONObject ep = eps.optJSONObject(idx);
                            if (ep != null) {
                                ep.put("url", nu);
                                ep.put("quality", resolved.optString("quality", pref));
                                ep.put("source", resolved.optString("source", "app"));
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (CastServerService.CACHE != null
                        && !nu.startsWith("file://") && !nu.startsWith("/")) {
                    try { CastServerService.CACHE.prefetch(nu); } catch (Exception ignored) {}
                }
                AppLog.i("预缓存完成 ep=" + epNo + " " + AppLog.clip(nu, 60));
            } catch (Exception e) {
                AppLog.w("预缓存失败 ep=" + (idx + 1) + ": " + e.getMessage());
            } finally {
                busy.set(false);
            }
        });
    }

    public static void prefetchNextFromNow() {
        try {
            NowPlaying now = CastServerService.NOW;
            if (now == null || now.playlist == null) return;
            prefetchPlaylist(now.playlist, now.index, null);
        } catch (Exception e) {
            AppLog.w("prefetchNextFromNow: " + e.getMessage());
        }
    }
}
