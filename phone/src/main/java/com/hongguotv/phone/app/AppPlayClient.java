package com.hongguotv.phone.app;

import com.hongguotv.phone.AppLog;
import com.hongguotv.phone.core.OpenhongguoBridge;

import org.json.JSONObject;

/**
 * 取流入口：底层统一走 openhongguo SDK（V5 签名 + 匿名设备 + 自动换机）。
 */
public final class AppPlayClient {
    private AppPlayClient() {}

    public static JSONObject fetchEpisode(String vid, String preferredQuality) throws Exception {
        return fetchEpisode(vid, preferredQuality, true);
    }

    public static JSONObject fetchEpisode(String vid, String preferredQuality, boolean decrypt) throws Exception {
        if (vid == null || vid.isEmpty()) {
            throw new IllegalStateException("vid 为空");
        }
        if (vid.startsWith("v1_") || !vid.matches("\\d{6,30}")) {
            throw new IllegalStateException("非数字 vid，请走公共源: " + vid);
        }
        AppLog.i("AppPlayClient → openhongguo vid=" + vid + " pref=" + preferredQuality);
        return OpenhongguoBridge.fetchEpisode(vid, preferredQuality, decrypt);
    }
}
