package com.hongguotv.phone;

import com.hongguotv.phone.app.AppPlayClient;
import com.hongguotv.phone.core.AppPlayback;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 片源解析对齐 hongguo-drama 官网通道：
 * - 搜索：/api/search/result?aid=8662&query=&page=
 * - 详情：/player/{seriesId} 提取完整 vid_list
 * - 播放：/video/public/{vid}/{quality}.mp4（公共源目前稳定 360p）
 * App 签名高清源需设备注册与 SM3，后续可按 preferredQuality 接入。
 */
public final class HongguoClient {
    public static final String ORIGIN = "https://hongguoduanju.com";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";

    public static JSONArray homeFeed() throws Exception {
        String html = get(ORIGIN + "/");
        return parseSeriesFromHtml(html);
    }

    public static JSONArray search(String keyword) throws Exception {
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) return homeFeed();
        AppLog.i("search kw=" + kw);

        // 1) openhongguo SDK（稳定、与播放同源）
        try {
            JSONArray ohg = com.hongguotv.phone.core.OpenhongguoBridge.search(kw);
            if (ohg != null && ohg.length() > 0) {
                AppLog.i("search ohg hit n=" + ohg.length());
                return ohg;
            }
            AppLog.w("search ohg empty");
        } catch (Exception e) {
            AppLog.w("search ohg fail: " + e.getMessage());
        }

        // 2) 官网搜索 API
        try {
            String q = URLEncoder.encode(kw, "UTF-8");
            String raw = get(ORIGIN + "/api/search/result?aid=8662&query=" + q + "&page=1");
            AppLog.i("search web rawLen=" + (raw == null ? -1 : raw.length()));
            if (raw != null && !raw.isEmpty()) {
                JSONArray out = parseWebSearch(raw);
                if (out.length() > 0) {
                    AppLog.i("search web hit n=" + out.length());
                    return out;
                }
                // 偶发空列表：再试 page=0 / 不带 aid
                String raw2 = get(ORIGIN + "/api/search/result?query=" + q + "&page=1");
                out = parseWebSearch(raw2);
                if (out.length() > 0) {
                    AppLog.i("search web2 hit n=" + out.length());
                    return out;
                }
                AppLog.w("search web empty bodyClip=" + AppLog.clip(raw, 120));
            }
        } catch (Exception e) {
            AppLog.w("search web fail: " + e.getMessage());
        }

        // 3) 推荐页标题过滤（弱兜底）
        JSONArray home = homeFeed();
        JSONArray out = new JSONArray();
        for (int i = 0; i < home.length(); i++) {
            JSONObject o = home.getJSONObject(i);
            String title = o.optString("title");
            String intro = o.optString("intro");
            if (title.contains(kw) || intro.contains(kw)) out.put(o);
        }
        AppLog.i("search homeFilter n=" + out.length());
        return out;
    }

    /** 解析官网 /api/search/result 多种字段形态 */
    private static JSONArray parseWebSearch(String raw) {
        JSONArray out = new JSONArray();
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONObject payload = new JSONObject(raw);
            JSONArray list = payload.optJSONArray("searchList");
            if (list == null) list = payload.optJSONArray("data");
            if (list == null) {
                JSONObject data = payload.optJSONObject("data");
                if (data != null) {
                    list = data.optJSONArray("searchList");
                    if (list == null) list = data.optJSONArray("list");
                }
            }
            if (list == null) return out;
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                JSONObject video = item.optJSONObject("video_data");
                if (video == null || video.length() == 0) video = item;
                String sid = firstNonEmpty(
                        video.optString("series_id"),
                        item.optString("series_id"),
                        item.optString("keyword"),
                        video.optString("book_id"),
                        item.optString("id"));
                String title = firstNonEmpty(
                        video.optString("series_title"),
                        video.optString("series_name"),
                        item.optString("name"),
                        item.optString("title"),
                        video.optString("title"));
                if (sid.isEmpty() || !sid.matches("\\d{6,}") || title.isEmpty()) continue;
                String cover = unescape(firstNonEmpty(
                        video.optString("series_cover"),
                        video.optString("cover"),
                        item.optString("cover")));
                int ep = video.optInt("episode_cnt", video.optInt("episode_count",
                        item.optInt("episode_cnt", 0)));
                String intro = video.optString("series_intro", item.optString("intro", ""));
                if (intro.length() > 80) intro = intro.substring(0, 80);
                JSONArray vids = video.optJSONArray("vid_list");
                out.put(new JSONObject()
                        .put("seriesId", sid)
                        .put("title", title)
                        .put("cover", cover == null ? "" : cover)
                        .put("intro", intro)
                        .put("episodeCnt", ep)
                        .put("vidList", vids == null ? new JSONArray() : vids)
                        .put("source", "api"));
            }
        } catch (Exception e) {
            AppLog.w("parseWebSearch: " + e.getMessage());
        }
        return out;
    }

    public static JSONObject detail(String seriesId) throws Exception {
        // 优先 openhongguo：完整数字 vid 分集列表
        try {
            JSONObject ohg = com.hongguotv.phone.core.OpenhongguoBridge.detail(seriesId);
            if (ohg != null && ohg.optJSONArray("episodes") != null
                    && ohg.optJSONArray("episodes").length() > 0) {
                return ohg;
            }
        } catch (Exception e) {
            AppLog.w("ohg detail fallback web: " + e.getMessage());
        }
        String html = get(ORIGIN + "/player/" + seriesId);
        if (html.isEmpty()) html = get(ORIGIN + "/detail?series_id=" + seriesId);
        html = unescape(html);
        String title = match(html, "\"series_name\"\\s*:\\s*\"([^\"]+)\"");
        if (title == null) title = match(html, "\"series_title\"\\s*:\\s*\"([^\"]+)\"");
        String cover = match(html, "\"series_cover\"\\s*:\\s*\"([^\"]+)\"");
        if (cover != null) cover = unescape(cover);
        int episodeCnt = parseInt(match(html, "\"episode_cnt\"\\s*:\\s*(\\d+)"), 1);
        int accessible = parseInt(match(html, "\"accessible_episode_cnt\"\\s*:\\s*(\\d+)"), Math.min(5, episodeCnt));

        List<String> webVids = extractVidList(html, seriesId);
        String quality = DeviceSettings.INSTANCE.preferredQuality;
        if (quality == null || quality.isEmpty() || "auto".equals(quality)) quality = "360p";
        String[] qualityTry = qualityOrder(quality);

        // 优先 App video_detail 拉全部分集（官网 SSR 往往只有 3~5 条预览）
        List<AppPlayback.EpisodeRow> appEps = null;
        try {
            appEps = AppPlayback.INSTANCE.fetchSeriesEpisodes(seriesId);
            AppLog.i("detail App分集 n=" + appEps.size() + " series=" + seriesId);
        } catch (Exception e) {
            AppLog.w("detail App分集失败: " + e.getMessage() + "，回退网页 vid_list");
        }

        JSONArray episodes = new JSONArray();
        if (appEps != null && !appEps.isEmpty()) {
            for (AppPlayback.EpisodeRow row : appEps) {
                String vid = row.getVid();
                int ep = Math.max(1, row.getIndex());
                boolean free = ep <= accessible && vid != null && !vid.isEmpty();
                String url = "";
                String usedQ = "360p";
                if (free) {
                    url = ORIGIN + "/video/public/" + vid + "/" + qualityTry[0] + ".mp4";
                    usedQ = qualityTry[0];
                }
                String epTitle = row.getTitle();
                if (epTitle == null || epTitle.isEmpty()) epTitle = "第" + ep + "集";
                episodes.put(new JSONObject()
                        .put("episode", ep)
                        .put("vid", vid)
                        .put("title", epTitle)
                        .put("url", url)
                        .put("quality", usedQ)
                        .put("locked", row.getLocked() || !free)
                        .put("cover", row.getCover() == null ? "" : row.getCover())
                        .put("seriesId", seriesId));
            }
            if (episodes.length() > episodeCnt) episodeCnt = episodes.length();
        } else {
            // 网页兜底：有多少 vid 展示多少；并按 episode_cnt 补齐占位（旧版行为）
            int n = Math.max(webVids.size(), Math.max(1, episodeCnt));
            if (webVids.isEmpty()) {
                AppLog.w("detail 无 vid_list series=" + seriesId + " episode_cnt=" + episodeCnt);
            } else if (webVids.size() < episodeCnt) {
                AppLog.w("detail 网页 vid=" + webVids.size() + " < episode_cnt=" + episodeCnt + "，后半集待 App 取流");
            }
            for (int i = 0; i < n; i++) {
                String vid = i < webVids.size() ? webVids.get(i) : "";
                boolean free = i < accessible && !vid.isEmpty();
                String url = "";
                String usedQ = "360p";
                if (free) {
                    url = ORIGIN + "/video/public/" + vid + "/" + qualityTry[0] + ".mp4";
                    usedQ = qualityTry[0];
                }
                episodes.put(new JSONObject()
                        .put("episode", i + 1)
                        .put("vid", vid)
                        .put("title", "第" + (i + 1) + "集")
                        .put("url", url)
                        .put("quality", usedQ)
                        .put("locked", !free)
                        .put("seriesId", seriesId));
            }
        }
        String note;
        if (accessible < episodeCnt) {
            note = "公共源可播前 " + accessible + " 集；锁定集将在播放时走 App 签名取流（无需登录）";
        } else {
            note = "公共源可播";
        }
        return new JSONObject()
                .put("seriesId", seriesId)
                .put("title", title == null ? ("剧集 " + seriesId) : title)
                .put("cover", cover == null ? "" : cover)
                .put("episodeCnt", Math.max(episodeCnt, episodes.length()))
                .put("accessible", accessible)
                .put("sourceChannel", "web+app-on-play")
                .put("note", note)
                .put("episodes", episodes);
    }

    /**
     * 单集取流策略：
     * 1) v1_ 网页预览 id → 只走公共源（App 不接受）
     * 2) 数字 vid → 先 App 签名（高清/锁定集），失败再公共源
     * 3) 公共源以 360p 为主（官网公开档），再试更高档
     */
    public static JSONObject resolveEpisode(String seriesId, String vid, int episode, String preferredQuality) throws Exception {
        if (vid == null || vid.isEmpty()) {
            throw new IllegalStateException("无 vid（片源未解析到视频 ID，请重新进入详情或换一部剧）");
        }
        String pref = preferredQuality == null || preferredQuality.isEmpty() ? "1080p" : preferredQuality;
        boolean webVid = vid.startsWith("v1_") || !vid.matches("\\d{6,30}");

        // —— 公共源（可先试，保证能播）——
        if (webVid) {
            JSONObject pub = tryPublicSources(seriesId, vid, episode, pref);
            if (pub != null) return pub;
            throw new IllegalStateException("公共源不可用 vid=" + vid);
        }

        // —— App / openhongguo（只试 1 次，失败立刻公共源）——
        Exception appErr = null;
        try {
            AppLog.i("AppPlayClient.fetchEpisode vid=" + vid + " pref=" + pref);
            org.json.JSONObject app = com.hongguotv.phone.app.AppPlayClient.fetchEpisode(vid, pref);
            if (app != null && app.optString("url").length() > 0) {
                String q = app.optString("quality", pref);
                AppLog.i("App 取流成功 q=" + q + " h=" + app.optInt("height")
                        + " src=" + app.optString("source"));
                return app.put("title", "第" + episode + "集")
                        .put("seriesId", seriesId)
                        .put("episode", episode)
                        .put("vid", vid);
            }
            AppLog.w("App 取流空 url");
        } catch (Exception e) {
            appErr = e;
            AppLog.e("App 取流异常: " + e.getMessage());
        }

        // —— App 失败：公共源兜底（数字 vid 也可能有公开档）——
        JSONObject pub = tryPublicSources(seriesId, vid, episode, pref);
        if (pub != null) {
            AppLog.w("App 失败后公共源成功 cause=" + (appErr != null ? appErr.getMessage() : "empty"));
            return pub;
        }
        throw new IllegalStateException("取流失败"
                + (appErr != null ? (": " + appErr.getMessage()) : "")
                + " last=" + com.hongguotv.phone.core.AppPlayback.lastError());
    }

    /** 公共源按 360 → 720 → 1080 探测，官网公开档以 360 最稳 */
    private static JSONObject tryPublicSources(String seriesId, String vid, int episode, String preferred) throws Exception {
        // 首选用户想要的档插到前面，但 360 永远作为保底
        java.util.LinkedHashSet<String> order = new java.util.LinkedHashSet<>();
        if (preferred != null) {
            String p = preferred.toLowerCase();
            if (p.contains("1080")) order.add("1080p");
            else if (p.contains("720")) order.add("720p");
            else if (p.contains("480")) order.add("480p");
        }
        order.add("360p");
        order.add("720p");
        order.add("1080p");
        for (String q : order) {
            String publicUrl = ORIGIN + "/video/public/" + vid + "/" + q + ".mp4";
            boolean ok = probePublic(publicUrl);
            AppLog.i("公共探测 " + q + " ok=" + ok + " vid=" + AppLog.clip(vid, 40));
            if (ok) {
                return new JSONObject()
                        .put("url", publicUrl)
                        .put("quality", q)
                        .put("vid", vid)
                        .put("source", "web-public")
                        .put("seriesId", seriesId)
                        .put("episode", episode)
                        .put("title", "第" + episode + "集");
            }
        }
        // 探测全失败仍返回 360 地址（部分网络禁 HEAD）
        String fallback = ORIGIN + "/video/public/" + vid + "/360p.mp4";
        AppLog.w("公共探测全失败，仍返回 360p " + AppLog.clip(fallback, 80));
        return new JSONObject()
                .put("url", fallback)
                .put("quality", "360p")
                .put("vid", vid)
                .put("source", "web-public")
                .put("seriesId", seriesId)
                .put("episode", episode)
                .put("title", "第" + episode + "集");
    }

    public static JSONObject resolvePlay(String seriesId, String vidOrEp) throws Exception {
        JSONObject d = detail(seriesId);
        JSONArray eps = d.optJSONArray("episodes");
        if (eps == null || eps.length() == 0) throw new IllegalStateException("无可用集数");
        int ep = 1;
        try { ep = Integer.parseInt(vidOrEp); } catch (Exception ignored) {}
        int idx = Math.max(0, Math.min(ep - 1, eps.length() - 1));
        JSONObject item = eps.getJSONObject(idx);
        if (item.optBoolean("locked") || item.optString("url").isEmpty()) {
            // try first free
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.getJSONObject(i);
                if (!e.optBoolean("locked") && !e.optString("url").isEmpty()) {
                    item = e;
                    break;
                }
            }
        }
        if (item.optString("url").isEmpty()) {
            throw new IllegalStateException("本集无公共播放地址（可能需 App 源）");
        }
        return new JSONObject()
                .put("url", item.optString("url"))
                .put("title", d.optString("title") + " " + item.optString("title"))
                .put("seriesId", seriesId)
                .put("vid", item.optString("vid"))
                .put("quality", item.optString("quality"))
                .put("cover", d.optString("cover"))
                .put("source", "web-public");
    }

    private static boolean probePublic(String urlSpec) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlSpec).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Range", "bytes=0-1");
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            // 200 / 206 视为可用
            return code == 200 || code == 206 || (code >= 200 && code < 400);
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    private static String[] qualityOrder(String preferred) {
        if ("1080p".equals(preferred)) return new String[]{"1080p", "720p", "360p"};
        if ("720p".equals(preferred)) return new String[]{"720p", "360p"};
        if ("360p".equals(preferred)) return new String[]{"360p"};
        return new String[]{"720p", "360p"}; // auto
    }

    private static List<String> extractVidList(String html, String seriesId) {
        List<String> vids = new ArrayList<>();
        if (html == null || html.isEmpty()) return vids;
        // 新版官网：vid_list 为 "v1_xxxx"；旧版为纯数字
        Matcher m = Pattern.compile("\"vid_list\"\\s*:\\s*\\[(.*?)]", Pattern.DOTALL).matcher(html);
        if (m.find()) {
            Matcher vm = Pattern.compile("\"([^\"]+)\"").matcher(m.group(1));
            while (vm.find()) {
                String v = vm.group(1).trim();
                if (v.isEmpty() || v.equals(seriesId) || vids.contains(v)) continue;
                if (v.startsWith("v1_") || v.matches("\\d{6,}")) {
                    vids.add(v);
                }
            }
        }
        // 页面散落 "vid":"..."
        if (vids.isEmpty()) {
            Matcher vm = Pattern.compile("\"vid\"\\s*:\\s*\"([^\"]+)\"").matcher(html);
            while (vm.find()) {
                String v = vm.group(1).trim();
                if (v.isEmpty() || v.equals(seriesId) || vids.contains(v)) continue;
                if (v.startsWith("v1_") || v.matches("\\d{6,}")) vids.add(v);
            }
        }
        // 公共播放路径
        if (vids.isEmpty()) {
            m = Pattern.compile("video/public/([^/\\s\"']+)/").matcher(html);
            while (m.find()) {
                String v = m.group(1).trim();
                if (v.isEmpty() || v.equals(seriesId) || vids.contains(v)) continue;
                if (v.startsWith("v1_") || v.matches("\\d{6,}")) vids.add(v);
            }
        }
        AppLog.i("extractVidList series=" + seriesId + " n=" + vids.size()
                + (vids.isEmpty() ? "" : (" first=" + vids.get(0))));
        return vids;
    }

    private static JSONArray parseSeriesFromHtml(String html) throws Exception {
        html = unescape(html);
        Map<String, JSONObject> map = new LinkedHashMap<>();
        Matcher m = Pattern.compile("\"series_id\"\\s*:\\s*\"(\\d+)\"").matcher(html);
        while (m.find()) {
            String sid = m.group(1);
            String window = html.substring(Math.max(0, m.start() - 200), Math.min(html.length(), m.start() + 900));
            String title = match(window, "\"series_name\"\\s*:\\s*\"([^\"]+)\"");
            if (title == null) title = match(window, "\"series_title\"\\s*:\\s*\"([^\"]+)\"");
            String cover = match(window, "\"series_cover\"\\s*:\\s*\"([^\"]+)\"");
            String intro = match(window, "\"series_intro\"\\s*:\\s*\"([^\"]*)\"");
            JSONObject o = map.get(sid);
            if (o == null) o = new JSONObject().put("seriesId", sid);
            if (title != null) o.put("title", title);
            if (cover != null) o.put("cover", unescape(cover));
            if (intro != null) o.put("intro", intro.length() > 80 ? intro.substring(0, 80) : intro);
            if (!o.has("title")) o.put("title", "剧集 " + sid);
            if (!o.has("cover")) o.put("cover", "");
            map.put(sid, o);
        }
        JSONArray arr = new JSONArray();
        for (JSONObject o : map.values()) arr.put(o);
        return arr;
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private static int parseInt(String s, int def) {
        try { return s == null ? def : Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private static String match(String s, String regex) {
        Matcher m = Pattern.compile(regex).matcher(s);
        return m.find() ? m.group(1) : null;
    }

    private static String unescape(String s) {
        if (s == null) return null;
        return s.replace("\\u002F", "/").replace("\\/", "/");
    }

    private static String get(String urlSpec) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlSpec).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json,text/html,*/*");
        c.setRequestProperty("Referer", ORIGIN + "/");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        c.setInstanceFollowRedirects(true);
        int code = c.getResponseCode();
        if (code >= 400) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = br.read(buf)) >= 0) {
                sb.append(buf, 0, n);
                if (sb.length() > 2_500_000) break;
            }
        }
        return sb.toString();
    }
}
