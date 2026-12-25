package com.mf.douyindl;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TikTok 解析（2026-12-14 实测）：
 * 作品页 HTML 的 __UNIVERSAL_DATA_FOR_REHYDRATION__ 里有 itemStruct，
 * video.bitrateInfo 是分档画质；CDN 下载必须带页面下发的 Cookie，否则 403。
 */
final class TikTokParser {

    private TikTokParser() {}

    static DouyinParser.VideoInfo parse(String input) throws Exception {
        String url = DouyinParser.extractUrl(input);
        if (url == null) throw new DouyinParser.ParseException("没找到 TikTok 链接，把分享文案整段粘进来就行");
        String id = idFromUrl(url);
        if (id == null) id = resolveShortLink(url);
        if (id == null) {
            throw new DouyinParser.ParseException("没能从链接里找到 TikTok 作品 ID，确认链接是单个作品的分享链接");
        }
        String pageUrl = "https://www.tiktok.com/@i/video/" + id;
        HttpURLConnection conn = DouyinParser.open(pageUrl, DouyinParser.UA_DESKTOP);
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        String html;
        StringBuilder cookies = new StringBuilder();
        try {
            int code = conn.getResponseCode();
            Map<String, List<String>> headers = conn.getHeaderFields();
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
                for (String cookie : e.getValue()) {
                    String pair = cookie.split(";")[0].trim();
                    if (!pair.isEmpty()) {
                        if (cookies.length() > 0) cookies.append("; ");
                        cookies.append(pair);
                    }
                }
            }
            html = DouyinParser.readBody(conn, 6 * 1024 * 1024);
            if (code == 403 || code == 429) {
                throw new DouyinParser.ParseException(
                        "TikTok 拒绝了访问（HTTP " + code + "），国内网络需要能访问 TikTok 才能下");
            }
        } finally {
            conn.disconnect();
        }
        DouyinParser.VideoInfo info = infoFromHtml(html, id, cookies.toString());
        if (info == null) {
            throw new DouyinParser.ParseException(
                    "TikTok 解析失败（作品可能已删除、私密，或当前网络访问不了 TikTok）");
        }
        return info;
    }

    static String idFromUrl(String url) {
        Matcher m = Pattern.compile("/(?:video|photo|embed|v)/(\\d{8,})").matcher(url);
        return m.find() ? m.group(1) : null;
    }

    private static String resolveShortLink(String url) throws Exception {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = DouyinParser.open(current, DouyinParser.UA_IOS);
            conn.setInstanceFollowRedirects(false);
            try {
                int code = conn.getResponseCode();
                String location = conn.getHeaderField("Location");
                if (code >= 300 && code < 400 && location != null) {
                    String id = idFromUrl(location);
                    if (id != null) return id;
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                return idFromUrl(current);
            } finally {
                conn.disconnect();
            }
        }
        return null;
    }

    /** 从作品页 HTML 解析（离线测试也走这里）。 */
    static DouyinParser.VideoInfo infoFromHtml(String html, String id, String cookies) {
        JSONObject data = DouyinParser.extractJsonAfter(
                html, "__UNIVERSAL_DATA_FOR_REHYDRATION__");
        if (data == null) return null;
        JSONObject scope = data.optJSONObject("__DEFAULT_SCOPE__");
        JSONObject detail = scope == null ? null : scope.optJSONObject("webapp.video-detail");
        if (detail == null) return null;
        if (detail.optInt("statusCode", 0) != 0) return null;
        JSONObject itemInfo = detail.optJSONObject("itemInfo");
        JSONObject item = itemInfo == null ? null : itemInfo.optJSONObject("itemStruct");
        if (item == null) return null;

        DouyinParser.VideoInfo info = new DouyinParser.VideoInfo();
        info.platform = "tiktok";
        info.platformLabel = "TikTok";
        info.awemeId = id;
        info.title = item.optString("desc", "").trim();
        JSONObject author = item.optJSONObject("author");
        info.author = author == null ? "" : author.optString("nickname", "");
        if (info.author.isEmpty() && author != null) info.author = author.optString("uniqueId", "");
        info.downloadCookie = cookies == null ? "" : cookies;
        info.downloadReferer = "https://www.tiktok.com/";
        info.downloadUserAgent = DouyinParser.UA_DESKTOP;

        JSONObject video = item.optJSONObject("video");
        if (video != null) {
            info.durationMs = video.optLong("duration", 0) * 1000;
            info.coverUrl = video.optString("cover", "");
            if (info.coverUrl.isEmpty()) info.coverUrl = video.optString("originCover", "");

            Map<String, DouyinParser.Quality> byResolution = new LinkedHashMap<>();
            JSONArray bitrateInfo = video.optJSONArray("bitrateInfo");
            if (bitrateInfo != null) {
                for (int i = 0; i < bitrateInfo.length(); i++) {
                    JSONObject entry = bitrateInfo.optJSONObject(i);
                    JSONObject playAddr = entry == null ? null : entry.optJSONObject("PlayAddr");
                    if (playAddr == null) continue;
                    JSONArray urlList = playAddr.optJSONArray("UrlList");
                    if (urlList == null || urlList.length() == 0) continue;
                    DouyinParser.Quality q = new DouyinParser.Quality();
                    q.width = playAddr.optInt("Width", 0);
                    q.height = playAddr.optInt("Height", 0);
                    q.label = (q.width > 0 && q.height > 0)
                            ? DouyinParser.labelFor(q.width, q.height) : "默认画质";
                    q.bitrate = entry.optLong("Bitrate", 0);
                    q.sizeBytes = playAddr.optLong("DataSize", 0);
                    String codec = entry.optString("CodecType", "");
                    q.h265 = codec.contains("265") || codec.contains("bytevc1")
                            || codec.contains("hvc1");
                    for (int j = 0; j < urlList.length(); j++) {
                        String u = urlList.optString(j, "");
                        if (u.startsWith("http") && !q.urls.contains(u)) q.urls.add(u);
                    }
                    if (q.urls.isEmpty()) continue;
                    String key = q.width + "x" + q.height;
                    DouyinParser.Quality existing = byResolution.get(key);
                    if (existing == null || q.bitrate > existing.bitrate) {
                        byResolution.put(key, q);
                    }
                }
            }
            info.qualities = new ArrayList<>(byResolution.values());

            if (info.qualities.isEmpty()) {
                String playAddr = video.optString("playAddr", "");
                if (playAddr.startsWith("http")) {
                    DouyinParser.Quality q = new DouyinParser.Quality();
                    q.label = "默认画质";
                    q.width = video.optInt("width", 0);
                    q.height = video.optInt("height", 0);
                    q.sizeBytes = video.optLong("size", 0);
                    q.bitrate = video.optLong("bitrate", 0);
                    q.urls.add(playAddr);
                    info.qualities.add(q);
                }
            }
        }

        // 图文（photo mode）：imagePost.images[].imageURL.urlList
        JSONObject imagePost = item.optJSONObject("imagePost");
        if (imagePost != null) {
            JSONArray images = imagePost.optJSONArray("images");
            if (images != null) {
                for (int i = 0; i < images.length(); i++) {
                    JSONObject image = images.optJSONObject(i);
                    JSONObject imageUrl = image == null ? null : image.optJSONObject("imageURL");
                    JSONArray urlList = imageUrl == null ? null : imageUrl.optJSONArray("urlList");
                    if (urlList != null && urlList.length() > 0) {
                        String u = urlList.optString(0, "");
                        if (u.startsWith("http")) { info.imageUrls.add(u); info.hasPostImages = true; }
                    }
                }
            }
            if (!info.imageUrls.isEmpty()) {
                // 图文作品按图片下载（video 里的是幻灯片合成视频，不下那个）
                info.qualities.clear();
            }
        }

        Collections.sort(info.qualities, new Comparator<DouyinParser.Quality>() {
            @Override public int compare(DouyinParser.Quality a, DouyinParser.Quality b) {
                long pa = (long) a.width * a.height;
                long pb = (long) b.width * b.height;
                if (pa != pb) return Long.compare(pb, pa);
                return Long.compare(b.bitrate, a.bitrate);
            }
        });
        if (info.qualities.isEmpty() && info.imageUrls.isEmpty()) return null;
        return info;
    }
}
