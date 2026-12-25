package com.mf.douyindl;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 小红书公开笔记解析：xhslink.com 短链 / xiaohongshu.com/explore 长链 /
 * rednote.com 链接 -> 桌面版笔记页 SSR __INITIAL_STATE__ -> noteDetailMap。
 * 视频笔记取 video.media.stream 分档（同分辨率优先 H.264），
 * 图文笔记取 imageList 全部图片。无需登录（2026-12-14 实测）。
 */
final class XiaohongshuParser {

    private XiaohongshuParser() {}

    private static final Pattern NOTE_ID =
            Pattern.compile("(?i)(?:explore|discovery/item)/([0-9a-f]{24})");

    static DouyinParser.VideoInfo parse(String input) throws Exception {
        String url = DouyinParser.extractUrl(input);
        if (url == null) {
            throw new DouyinParser.ParseException("没找到小红书链接，整段分享文案粘进来就行");
        }
        Map<String, String> cookies = new LinkedHashMap<>();
        // 短链逐跳跟随，拿到带 xsec_token 的最终地址
        String finalUrl = followRedirects(url, cookies);
        Matcher m = NOTE_ID.matcher(finalUrl);
        if (!m.find()) {
            throw new DouyinParser.ParseException(
                    "没从链接里认出笔记 ID，换一条小红书分享链接试试");
        }
        String noteId = m.group(1);
        String query = "";
        int q = finalUrl.indexOf('?');
        if (q >= 0) query = finalUrl.substring(q);
        Exception lastError = null;
        // 移动端页面优先（桌面页现在常跳登录墙，2026-12-14 实测移动端可拿数据），
        // 桌面页兜底；会话 Cookie 全程共用
        String[][] attempts = {
                {"/discovery/item/", DouyinParser.UA_IOS},
                {"/explore/", DouyinParser.UA_IOS},
                {"/explore/", DouyinParser.UA_DESKTOP},
                {"/discovery/item/", DouyinParser.UA_DESKTOP},
        };
        for (String[] attempt : attempts) {
            try {
                String html = httpGet("https://www.xiaohongshu.com" + attempt[0] + noteId
                        + query, cookies, attempt[1]);
                return infoFromNote(noteFromHtml(html, noteId), noteId);
            } catch (Exception e) {
                lastError = e;
            }
        }
        throw lastError == null
                ? new DouyinParser.ParseException("小红书解析失败") : lastError;
    }

    /** 从笔记页 HTML 的 __INITIAL_STATE__ 里取 note 对象。 */
    static JSONObject noteFromHtml(String html, String noteId) throws Exception {
        int idx = html.indexOf("__INITIAL_STATE__");
        if (idx < 0) {
            throw new DouyinParser.ParseException(
                    "小红书页面没返回笔记数据（可能需要登录或笔记已删除）");
        }
        int start = html.indexOf('{', idx);
        String raw = html.substring(start);
        // SSR 里混有 JS 表达式，清洗成合法 JSON
        raw = raw.replaceAll("([:\\[,])undefined(?=[,}\\]])", "$1null");
        raw = raw.replaceAll("new Set\\(\\[(.*?)\\]\\)", "[$1]");
        Object parsed = new JSONTokener(raw).nextValue();
        if (!(parsed instanceof JSONObject)) {
            throw new DouyinParser.ParseException("小红书页面数据解析失败");
        }
        JSONObject state = (JSONObject) parsed;
        // 移动端页面：noteData.data.noteData
        JSONObject noteData = state.optJSONObject("noteData");
        JSONObject data = noteData == null ? null : noteData.optJSONObject("data");
        JSONObject mobileNote = data == null ? null : data.optJSONObject("noteData");
        if (mobileNote != null && mobileNote.length() > 0) return mobileNote;
        // 桌面端页面：note.noteDetailMap
        JSONObject map = state.optJSONObject("note") == null ? null
                : state.optJSONObject("note").optJSONObject("noteDetailMap");
        if (map == null || map.length() == 0) {
            throw new DouyinParser.ParseException(
                    "没拿到这条笔记（可能已删除、仅自己可见，或小红书改版）");
        }
        JSONObject entry = map.optJSONObject(noteId);
        if (entry == null) {
            Iterator<String> keys = map.keys();
            if (keys.hasNext()) entry = map.optJSONObject(keys.next());
        }
        JSONObject note = entry == null ? null : entry.optJSONObject("note");
        if (note == null) note = entry;
        if (note == null) throw new DouyinParser.ParseException("没拿到这条笔记");
        return note;
    }

    static DouyinParser.VideoInfo infoFromNote(JSONObject note, String noteId)
            throws Exception {
        DouyinParser.VideoInfo info = new DouyinParser.VideoInfo();
        info.platform = "xiaohongshu";
        info.platformLabel = "小红书";
        info.awemeId = noteId;
        info.title = note.optString("title", "");
        if (info.title.isEmpty()) {
            String desc = note.optString("desc", "").trim();
            info.title = desc.length() > 40 ? desc.substring(0, 40) : desc;
        }
        JSONObject user = note.optJSONObject("user");
        info.author = user == null ? "" : user.optString("nickname",
                user.optString("nickName", ""));
        info.downloadReferer = "https://www.xiaohongshu.com/";
        info.downloadUserAgent = DouyinParser.UA_DESKTOP;

        // 图片（封面 + 图文）
        List<String> images = new ArrayList<>();
        JSONArray imageList = note.optJSONArray("imageList");
        if (imageList != null) {
            for (int i = 0; i < imageList.length(); i++) {
                JSONObject img = imageList.optJSONObject(i);
                if (img == null) continue;
                String best = "";
                JSONArray infoList = img.optJSONArray("infoList");
                if (infoList != null) {
                    for (int j = 0; j < infoList.length(); j++) {
                        JSONObject scene = infoList.optJSONObject(j);
                        if (scene == null) continue;
                        String u = scene.optString("url", "");
                        if (u.isEmpty()) continue;
                        if ("WB_DFT".equals(scene.optString("imageScene", ""))) {
                            best = u;
                            break;
                        }
                        if (best.isEmpty()) best = u;
                    }
                }
                if (best.isEmpty()) best = img.optString("urlDefault", "");
                if (best.isEmpty()) best = img.optString("url", "");
                if (!best.isEmpty()) images.add(noWatermark(img, best));
            }
        }
        if (!images.isEmpty()) info.coverUrl = images.get(0);

        // 视频分档
        JSONObject video = note.optJSONObject("video");
        JSONObject media = video == null ? null : video.optJSONObject("media");
        JSONObject capa = video == null ? null : video.optJSONObject("capa");
        if (capa != null) info.durationMs = capa.optLong("duration", 0) * 1000;
        JSONObject stream = media == null ? null : media.optJSONObject("stream");
        if (stream != null) {
            Map<Integer, DouyinParser.Quality> byHeight = new LinkedHashMap<>();
            for (String codec : new String[]{"h264", "h265"}) {
                JSONArray arr = stream.optJSONArray(codec);
                if (arr == null) continue;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject s = arr.optJSONObject(i);
                    if (s == null) continue;
                    String master = s.optString("masterUrl", "");
                    if (master.isEmpty()) continue;
                    int w = s.optInt("width", 0);
                    int h = s.optInt("height", 0);
                    int shortSide = Math.min(w, h);
                    DouyinParser.Quality existing = byHeight.get(shortSide);
                    if (existing != null && !existing.h265) continue; // 同档优先 H.264
                    DouyinParser.Quality q = new DouyinParser.Quality();
                    q.label = shortSide > 0 ? shortSide + "P" : "默认画质";
                    q.width = w;
                    q.height = h;
                    q.bitrate = s.optLong("videoBitrate", 0);
                    q.sizeBytes = s.optLong("size", 0);
                    q.h265 = "h265".equals(codec);
                    q.urls.add(toHttps(master));
                    JSONArray backups = s.optJSONArray("backupUrls");
                    if (backups != null) {
                        for (int j = 0; j < backups.length(); j++) {
                            String b = backups.optString(j, "");
                            if (!b.isEmpty()) q.urls.add(toHttps(b));
                        }
                    }
                    byHeight.put(shortSide, q);
                }
            }
            info.qualities.addAll(byHeight.values());
            info.qualities.sort((a, b) -> Integer.compare(
                    Math.min(b.width, b.height), Math.min(a.width, a.height)));
        }
        info.imageUrls.addAll(images);
        // 视频笔记的单张图只是封面；图文笔记（normal）或多图才是作品图片
        info.hasPostImages = images.size() > 1
                || !"video".equals(note.optString("type", ""));
        if (info.qualities.isEmpty() && info.imageUrls.isEmpty()) {
            throw new DouyinParser.ParseException(
                    "这条笔记没返回可下载的视频或图片（可能已删除或仅自己可见）");
        }
        return info;
    }

    /** 小红书图片直链带水印；用 fileId 拼 ci 原图地址则无水印（2026-12-14 实测）。 */
    private static String noWatermark(JSONObject img, String url) {
        String fileId = img.optString("fileId", "");
        if (fileId.isEmpty()) {
            // 从 .../<日期>/<签名>/<fileId>!场景 里抠 fileId
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("xhscdn\\.com/\\d+/[^/]+/(.+?)!").matcher(url);
            if (m.find()) fileId = m.group(1);
        }
        if (!fileId.isEmpty()) {
            return "https://ci.xiaohongshu.com/" + fileId
                    + "?imageView2/2/w/0/format/jpg";
        }
        return toHttps(url);
    }

    private static String toHttps(String url) {
        return url.startsWith("http://") ? "https://" + url.substring(7) : url;
    }

    private static String followRedirects(String url, Map<String, String> cookies)
            throws Exception {
        String current = url;
        for (int hop = 0; hop < 8; hop++) {
            HttpURLConnection conn = open(current, cookies);
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            collectCookies(conn, cookies);
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) break;
                current = new URL(new URL(current), loc).toString();
                if (NOTE_ID.matcher(current).find()) return current;
                continue;
            }
            conn.disconnect();
            break;
        }
        return current;
    }

    private static HttpURLConnection open(String url, Map<String, String> cookies)
            throws Exception {
        return open(url, cookies, DouyinParser.UA_DESKTOP);
    }

    private static HttpURLConnection open(String url, Map<String, String> cookies, String ua)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent", ua);
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        if (!cookies.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : cookies.entrySet()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(e.getKey()).append("=").append(e.getValue());
            }
            conn.setRequestProperty("Cookie", sb.toString());
        }
        return conn;
    }

    private static void collectCookies(HttpURLConnection conn, Map<String, String> cookies) {
        for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
            if (e.getKey() == null || !"Set-Cookie".equalsIgnoreCase(e.getKey())) continue;
            for (String v : e.getValue()) {
                String pair = v.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) cookies.put(pair.substring(0, eq).trim(),
                        pair.substring(eq + 1).trim());
            }
        }
    }

    private static String httpGet(String url, Map<String, String> cookies) throws Exception {
        return httpGet(url, cookies, DouyinParser.UA_DESKTOP);
    }

    private static String httpGet(String url, Map<String, String> cookies, String ua)
            throws Exception {
        HttpURLConnection conn = open(url, cookies, ua);
        int code = conn.getResponseCode();
        collectCookies(conn, cookies);
        if (code != 200) {
            conn.disconnect();
            throw new DouyinParser.ParseException("小红书页面返回 " + code + "，稍后再试");
        }
        InputStream in = conn.getInputStream();
        if ("gzip".equalsIgnoreCase(conn.getContentEncoding())) {
            in = new GZIPInputStream(in);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        conn.disconnect();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
