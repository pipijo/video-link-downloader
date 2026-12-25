package com.mf.douyindl;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 快手解析（2026-12-14 实测）：
 * 主路线 H5 分享页 v.m.chenzhongtech.com/fw/photo/{photoId}，SSR 的 window.INIT_STATE
 * 里有 photo 对象，manifest.adaptationSet.representation 是分档画质（avgBitrate 单位 kbps）。
 * 备用路线 PC GraphQL visionVideoDetail。
 */
final class KuaishouParser {

    private KuaishouParser() {}

    static DouyinParser.VideoInfo parse(String input) throws Exception {
        String url = DouyinParser.extractUrl(input);
        if (url == null) throw new DouyinParser.ParseException("没找到快手链接，把分享文案整段粘进来就行");
        String photoId = photoIdFromUrl(url);
        if (photoId == null) photoId = resolveShortLink(url);
        if (photoId == null) {
            throw new DouyinParser.ParseException("没能从链接里找到快手作品 ID，确认链接是单个作品的分享链接");
        }
        Exception lastError = null;
        try {
            return fetchSharePage(photoId);
        } catch (Exception e) {
            lastError = e;
        }
        try {
            return fetchGraphQl(photoId);
        } catch (Exception e) {
            lastError = e;
        }
        throw lastError == null
                ? new DouyinParser.ParseException("快手解析失败") : lastError;
    }

    static String photoIdFromUrl(String url) {
        Matcher m = Pattern.compile(
                "/(?:short-video|fw/photo|fw/long-video|photo|video)/([A-Za-z0-9_-]{6,})")
                .matcher(url);
        if (m.find()) return m.group(1);
        m = Pattern.compile("[?&]photoId=([A-Za-z0-9_-]{6,})").matcher(url);
        if (m.find()) return m.group(1);
        return null;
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
                    String id = photoIdFromUrl(location);
                    if (id != null) return id;
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                return photoIdFromUrl(current);
            } finally {
                conn.disconnect();
            }
        }
        return null;
    }

    private static DouyinParser.VideoInfo fetchSharePage(String photoId) throws Exception {
        String url = "https://v.m.chenzhongtech.com/fw/photo/" + photoId
                + "?cc=share_copylink&photoId=" + photoId;
        HttpURLConnection conn = DouyinParser.open(url, DouyinParser.UA_IOS);
        conn.setRequestProperty("Referer", "https://www.kuaishou.com/");
        String html;
        try {
            html = DouyinParser.readBody(conn, 4 * 1024 * 1024);
        } finally {
            conn.disconnect();
        }
        DouyinParser.VideoInfo info = infoFromHtml(html, photoId);
        if (info == null) throw new DouyinParser.ParseException("快手分享页没有作品数据（可能已删除或私密）");
        return info;
    }

    /** 从 H5 分享页 HTML 解析（离线测试也走这里）。 */
    static DouyinParser.VideoInfo infoFromHtml(String html, String photoId) {
        JSONObject state = DouyinParser.extractJsonAfter(html, "window.INIT_STATE");
        if (state == null) return null;
        JSONObject photo = findPhoto(state);
        if (photo == null) return null;
        return infoFromPhoto(photoId, photo, null);
    }

    /** INIT_STATE 顶层键是混淆的，递归找带 mainMvUrls/manifest 的 photo 对象。 */
    private static JSONObject findPhoto(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject photo = obj.optJSONObject("photo");
            if (photo != null && (photo.has("mainMvUrls") || photo.has("manifest")
                    || photo.has("caption"))) {
                return photo;
            }
            if (obj.has("mainMvUrls") || (obj.has("manifest") && obj.has("caption"))) return obj;
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    JSONObject found = findPhoto(obj.opt(names.optString(i)));
                    if (found != null) return found;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject found = findPhoto(arr.opt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static DouyinParser.VideoInfo infoFromPhoto(String photoId, JSONObject photo,
                                                        String authorName) {
        DouyinParser.VideoInfo info = new DouyinParser.VideoInfo();
        info.platform = "kuaishou";
        info.platformLabel = "快手";
        info.awemeId = photoId;
        info.title = photo.optString("caption", "").trim();
        info.author = authorName != null ? authorName : photo.optString("userName", "");
        long duration = photo.optLong("duration", 0);
        info.durationMs = duration > 5000 ? duration : duration * 1000;
        JSONArray covers = photo.optJSONArray("coverUrls");
        if (covers != null && covers.length() > 0) {
            info.coverUrl = covers.optJSONObject(0) == null ? ""
                    : covers.optJSONObject(0).optString("url", "");
        }
        if (info.coverUrl.isEmpty()) info.coverUrl = photo.optString("coverUrl", "");

        // 分档画质：按分辨率分组，每组取码率最高的一条
        Map<String, DouyinParser.Quality> byResolution = new LinkedHashMap<>();
        JSONObject manifest = photo.optJSONObject("manifest");
        JSONArray sets = manifest == null ? null : manifest.optJSONArray("adaptationSet");
        if (sets != null) {
            for (int i = 0; i < sets.length(); i++) {
                JSONObject set = sets.optJSONObject(i);
                JSONArray reps = set == null ? null : set.optJSONArray("representation");
                if (reps == null) continue;
                for (int j = 0; j < reps.length(); j++) {
                    JSONObject rep = reps.optJSONObject(j);
                    if (rep == null || rep.optBoolean("hidden", false)) continue;
                    String repUrl = rep.optString("url", "");
                    if (!repUrl.startsWith("http")) continue;
                    int w = rep.optInt("width", 0);
                    int h = rep.optInt("height", 0);
                    long avgKbps = rep.optLong("avgBitrate", 0);
                    DouyinParser.Quality q = new DouyinParser.Quality();
                    q.width = w;
                    q.height = h;
                    q.label = (w > 0 && h > 0) ? DouyinParser.labelFor(w, h) : "默认画质";
                    q.bitrate = avgKbps * 1000;
                    if (avgKbps > 0 && info.durationMs > 0) {
                        q.sizeBytes = avgKbps * 1000 / 8 * info.durationMs / 1000;
                        q.note = "大小为估算";
                    }
                    String codecs = rep.optString("codecs", "");
                    q.h265 = codecs.contains("265") || codecs.contains("hevc")
                            || codecs.contains("hvc1");
                    q.urls.add(repUrl);
                    JSONArray backups = rep.optJSONArray("backupUrl");
                    if (backups != null) {
                        for (int k = 0; k < backups.length(); k++) {
                            String b = backups.optString(k, "");
                            if (b.startsWith("http") && !q.urls.contains(b)) q.urls.add(b);
                        }
                    }
                    String key = w + "x" + h;
                    DouyinParser.Quality existing = byResolution.get(key);
                    if (existing == null || q.bitrate > existing.bitrate) {
                        byResolution.put(key, q);
                    }
                }
            }
        }
        info.qualities = new ArrayList<>(byResolution.values());

        if (info.qualities.isEmpty()) {
            // 没有分档时用 mainMvUrls / photoUrl 单档兜底
            DouyinParser.Quality q = new DouyinParser.Quality();
            q.label = "默认画质";
            q.width = photo.optInt("width", 0);
            q.height = photo.optInt("height", 0);
            JSONArray mainUrls = photo.optJSONArray("mainMvUrls");
            if (mainUrls != null) {
                for (int i = 0; i < mainUrls.length(); i++) {
                    JSONObject entry = mainUrls.optJSONObject(i);
                    String u = entry == null ? "" : entry.optString("url", "");
                    if (u.startsWith("http")) q.urls.add(u);
                }
            }
            String photoUrl = photo.optString("photoUrl", "");
            if (photoUrl.startsWith("http") && !q.urls.contains(photoUrl)) q.urls.add(photoUrl);
            if (!q.urls.isEmpty()) info.qualities.add(q);
        }

        // 图集/单图只认 photoType（VIDEO 的 coverUrls 是封面多 CDN，不能当图集）
        String photoType = photo.optString("photoType", "");
        boolean pictureWork = photoType.contains("PICTURE") || photoType.contains("ATLAS");
        // 一张图配乐的作品 photoType 也是 VIDEO，但视频码率只有音频量级
        // （实测 128kbps，真视频 4784kbps），按图片处理
        if (!pictureWork && "VIDEO".equals(photoType) && !info.qualities.isEmpty()) {
            long maxBitrate = 0;
            for (DouyinParser.Quality q : info.qualities) {
                maxBitrate = Math.max(maxBitrate, q.bitrate);
            }
            if (maxBitrate > 0 && maxBitrate < 300_000) pictureWork = true;
        }
        info.imageUrls = dedupeImages(extractImages(photo, pictureWork));
        if (pictureWork && !info.imageUrls.isEmpty()) {
            info.qualities.clear();
            info.hasPostImages = true;
        } else if (!pictureWork) {
            info.imageUrls.clear();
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

    private static List<String> extractImages(JSONObject photo, boolean pictureWork) {
        List<String> images = new ArrayList<>();
        // ext_params.atlas / ext_params.single 里挂图集
        JSONObject ext = photo.optJSONObject("ext_params");
        if (ext != null) {
            // 图集：ext_params.atlas.list 是相对路径，配 cdn 主机拼完整地址
            JSONObject atlas = ext.optJSONObject("atlas");
            if (atlas != null) {
                JSONArray list = atlas.optJSONArray("list");
                JSONArray cdn = atlas.optJSONArray("cdn");
                String host = cdn != null && cdn.length() > 0
                        ? cdn.optString(0, "") : "";
                if (list != null && !host.isEmpty()) {
                    for (int i = 0; i < list.length(); i++) {
                        String path = list.optString(i, "");
                        if (path.startsWith("http")) images.add(path);
                        else if (path.startsWith("/")) {
                            images.add("https://" + host + path);
                        }
                    }
                    if (!images.isEmpty()) return images;
                }
            }
            for (String key : new String[]{"atlas", "single"}) {
                Object v = ext.opt(key);
                if (v instanceof JSONObject) collectImageUrls((JSONObject) v, images);
                else if (v instanceof JSONArray) collectImageUrls((JSONArray) v, images);
            }
            if (!images.isEmpty()) return images;
        }
        String[] fields = pictureWork
                ? new String[]{"atlas", "images", "imageUrls", "photoUrls", "coverUrls"}
                : new String[]{"atlas", "images", "imageUrls", "photoUrls"};
        for (String field : fields) {
            Object value = photo.opt(field);
            JSONArray list = null;
            if (value instanceof JSONArray) list = (JSONArray) value;
            else if (value instanceof JSONObject) {
                list = ((JSONObject) value).optJSONArray("list");
            }
            if (list == null) continue;
            for (int i = 0; i < list.length(); i++) {
                Object item = list.opt(i);
                String u = "";
                if (item instanceof String) u = (String) item;
                else if (item instanceof JSONObject) {
                    u = ((JSONObject) item).optString("url", "");
                    if (u.isEmpty()) {
                        JSONArray urls = ((JSONObject) item).optJSONArray("urlList");
                        if (urls != null && urls.length() > 0) u = urls.optString(0, "");
                    }
                }
                if (u.startsWith("http")) images.add(u);
            }
            if (!images.isEmpty()) break;
        }
        return images;
    }

    /** 同一张图多个 CDN 地址只留一个（按文件名/clientCacheKey 去重）。 */
    private static List<String> dedupeImages(List<String> urls) {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String u : urls) {
            String key = u;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("clientCacheKey=([^&]+)").matcher(u);
            if (m.find()) key = m.group(1);
            else {
                int slash = u.lastIndexOf('/');
                int q = u.indexOf('?', slash);
                key = q > slash ? u.substring(slash + 1, q) : u.substring(slash + 1);
            }
            if (seen.add(key)) out.add(u);
        }
        return out;
    }

    /** 递归收集图片 URL（atlas 结构各版本不一，防御性提取）。 */
    private static void collectImageUrls(Object node, List<String> out) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String u = o.optString("url", "");
            if (u.startsWith("http") && (u.contains(".jpg") || u.contains(".jpeg")
                    || u.contains(".png") || u.contains(".webp") || u.contains("image"))) {
                if (!out.contains(u)) out.add(u);
            }
            java.util.Iterator<String> keys = o.keys();
            while (keys.hasNext()) collectImageUrls(o.opt(keys.next()), out);
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) collectImageUrls(a.opt(i), out);
        } else if (node instanceof String) {
            String u = (String) node;
            if (u.startsWith("http") && (u.contains(".jpg") || u.contains(".png")
                    || u.contains(".webp")) && !out.contains(u)) out.add(u);
        }
    }

    // ---------------------------------------------------------------- 备用：GraphQL

    private static DouyinParser.VideoInfo fetchGraphQl(String photoId) throws Exception {
        String query = "query visionVideoDetail($photoId: String, $type: String, $page: String,"
                + " $webPageArea: String) { visionVideoDetail(photoId: $photoId, type: $type,"
                + " page: $page, webPageArea: $webPageArea) { status type"
                + " author { id name headerUrl }"
                + " photo { id duration caption coverUrl photoUrl videoRatio"
                + " manifest { adaptationSet { duration representation {"
                + " id defaultSelect backupUrl codecs url height width avgBitrate"
                + " qualityLabel hidden } } } } } }";
        JSONObject variables = new JSONObject();
        variables.put("photoId", photoId);
        variables.put("page", "detail");
        JSONObject payload = new JSONObject();
        payload.put("operationName", "visionVideoDetail");
        payload.put("variables", variables);
        payload.put("query", query);

        StringBuilder did = new StringBuilder("web_");
        Random random = new Random();
        for (int i = 0; i < 32; i++) did.append("0123456789abcdef".charAt(random.nextInt(16)));

        HttpURLConnection conn = DouyinParser.open(
                "https://www.kuaishou.com/graphql", DouyinParser.UA_DESKTOP);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Cookie", "kpf=PC_WEB; kpn=KUAISHOU_VISION; clientid=3; did="
                + did + "; didv=1700000000000");
        conn.setRequestProperty("Referer", "https://www.kuaishou.com/short-video/" + photoId);
        conn.setRequestProperty("Origin", "https://www.kuaishou.com");
        String body;
        try {
            OutputStream os = conn.getOutputStream();
            os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
            os.close();
            body = DouyinParser.readBody(conn, 2 * 1024 * 1024);
        } finally {
            conn.disconnect();
        }
        JSONObject root = new JSONObject(body);
        JSONObject detail = root.optJSONObject("data") == null ? null
                : root.optJSONObject("data").optJSONObject("visionVideoDetail");
        JSONObject photo = detail == null ? null : detail.optJSONObject("photo");
        if (photo == null) throw new DouyinParser.ParseException("快手解析失败（作品可能已删除或私密）");
        String author = detail.optJSONObject("author") == null ? ""
                : detail.optJSONObject("author").optString("name", "");
        DouyinParser.VideoInfo info = infoFromPhoto(photoId, photo, author);
        if (info == null) throw new DouyinParser.ParseException("快手作品没有可下载的视频");
        return info;
    }
}
