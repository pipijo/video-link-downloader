package com.mf.douyindl;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 抖音公开作品解析（纯 Java + org.json，Android 与 JVM 测试共用同一份代码）。
 *
 * 主路线：短链 302 拿 aweme_id -> www.douyin.com 详情接口（open.douyin.com 上下文，
 * 无需登录/Cookie）-> video.bit_rate 分档画质，每档带真实分辨率/码率/大小/直链。
 * 备用路线：详情接口失败时走 iesdouyin 分享页 SSR（匿名 ttwid + window._ROUTER_DATA），
 * 若分享页没有 bit_rate，就按 ratio 阶梯探测 play 端点、按文件大小去重得到画质档位。
 *
 * 只解析公开作品；私密/好友可见/已删除作品拿不到数据，会抛 ParseException 说明原因。
 */
public final class DouyinParser {

    public static final class Quality {
        public String label;          // 1080P / 720P / 默认画质
        public int width;
        public int height;
        public long bitrate;          // bps，未知为 0
        public long sizeBytes;        // 未知为 0
        public boolean h265;
        public List<String> urls = new ArrayList<>(); // 同档多个 CDN 地址，下载时依次尝试
        public String note = "";      // 如番剧「会员试看3分钟」

        public String describe() {
            StringBuilder sb = new StringBuilder(label);
            if (width > 0 && height > 0) sb.append(" · ").append(width).append("×").append(height);
            if (sizeBytes > 0) sb.append(" · ").append(formatSize(sizeBytes));
            if (bitrate > 0) sb.append(" · ").append(String.format("%.1f Mbps", bitrate / 1_000_000.0));
            sb.append(h265 ? " · H.265" : " · H.264");
            if (note != null && !note.isEmpty()) sb.append(" · ").append(note);
            return sb.toString();
        }
    }

    public static final class VideoInfo {
        public String platform = "douyin";      // douyin/kuaishou/tiktok
        public String platformLabel = "抖音";
        public String downloadCookie = "";      // TikTok CDN 需要页面 Cookie
        public String downloadReferer = "";
        public String downloadUserAgent = "";
        public String awemeId;
        public String title = "";
        public String author = "";
        public String coverUrl = "";
        public long durationMs;
        public List<Quality> qualities = new ArrayList<>(); // 高 -> 低
        public List<String> imageUrls = new ArrayList<>();  // 图文作品的图片
        public boolean hasPostImages;  // imageUrls 是作品图片（非视频封面）
        public boolean isImagePost() { return qualities.isEmpty() && !imageUrls.isEmpty(); }
    }

    public static final class ParseException extends Exception {
        public ParseException(String msg) { super(msg); }
    }

    static final String UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";
    static final String UA_IOS =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";

    private DouyinParser() {}

    // ---------------------------------------------------------------- 入口

    /** 输入可以是整段分享文案、短链、长链或纯作品 ID。 */
    public static VideoInfo parse(String input) throws ParseException {
        String awemeId = resolveAwemeId(input);
        Exception detailError = null;
        try {
            VideoInfo info = fetchDetail(awemeId);
            if (!info.qualities.isEmpty() || !info.imageUrls.isEmpty()) return info;
            detailError = new ParseException("详情接口没有返回可下载的视频流");
        } catch (Exception e) {
            detailError = e;
        }
        // 备用路线：分享页 SSR
        try {
            VideoInfo info = fetchSharePage(awemeId);
            if (!info.qualities.isEmpty() || !info.imageUrls.isEmpty()) return info;
        } catch (Exception ignored) {
            // 落到下面的统一报错
        }
        String why = detailError == null ? "" : detailError.getMessage();
        throw new ParseException("解析失败：" + why
                + "。可能是私密/好友可见作品、作品已删除，或抖音改版导致接口变化。");
    }

    // ---------------------------------------------------------------- 链接 -> aweme_id

    private static final Pattern URL_PATTERN =
            Pattern.compile("https?://[^\\s，。；、）】\"'<>]+");
    private static final Pattern ID_IN_PATH =
            Pattern.compile("/(?:video|note|slides)/(\\d{10,25})");
    private static final Pattern ID_IN_QUERY =
            Pattern.compile("[?&](?:modal_id|aweme_id|item_id)=(\\d{10,25})");
    private static final Pattern BARE_ID = Pattern.compile("(?<!\\d)(\\d{15,25})(?!\\d)");

    public static String extractUrl(String text) {
        if (text == null) return null;
        Matcher m = URL_PATTERN.matcher(text);
        if (!m.find()) return null;
        String url = m.group();
        while (url.length() > 0 && ".,;:!?)]>".indexOf(url.charAt(url.length() - 1)) >= 0) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private static String idFromUrl(String url) {
        if (url == null) return null;
        Matcher m = ID_IN_PATH.matcher(url);
        if (m.find()) return m.group(1);
        m = ID_IN_QUERY.matcher(url);
        if (m.find()) return m.group(1);
        return null;
    }

    public static String resolveAwemeId(String input) throws ParseException {
        if (input == null || input.trim().isEmpty()) {
            throw new ParseException("先粘贴抖音分享链接");
        }
        String url = extractUrl(input);
        if (url == null) {
            Matcher m = BARE_ID.matcher(input.trim());
            if (m.find()) return m.group(1);
            throw new ParseException("没找到链接，把抖音里「分享 → 复制链接」的整段文案粘进来就行");
        }
        if (url.contains("live.douyin.com")) {
            throw new ParseException("这是直播链接，暂不支持下载直播");
        }
        String id = idFromUrl(url);
        if (id != null) return id;
        // 短链：逐跳跟随 302，从 Location 里抠 ID
        String current = url;
        hopLoop:
        for (int hop = 0; hop < 6; hop++) {
            for (int attempt = 0; attempt < 2; attempt++) {
                HttpURLConnection conn = null;
                try {
                    conn = open(current, UA_IOS);
                    conn.setInstanceFollowRedirects(false);
                    int code = conn.getResponseCode();
                    String location = conn.getHeaderField("Location");
                    if (code >= 300 && code < 400 && location != null) {
                        if (location.startsWith("/")) {
                            URL base = new URL(current);
                            location = base.getProtocol() + "://" + base.getHost() + location;
                        }
                        id = idFromUrl(location);
                        if (id != null) return id;
                        current = location;
                        continue hopLoop;
                    }
                    // 没跳转：读一点正文找 ID（个别落地页）
                    String body = readBody(conn, 512 * 1024);
                    id = idFromUrl(body);
                    if (id != null) return id;
                    break hopLoop;
                } catch (Exception e) {
                    if (attempt == 1) {
                        throw new ParseException("打开链接失败（" + e.getMessage() + "），检查网络后再试");
                    }
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }
        throw new ParseException("这个链接里没找到作品 ID，确认是抖音视频的分享链接");
    }

    // ---------------------------------------------------------------- 主路线：详情接口

    private static final String[][] OPEN_PARAMS = {
            {"device_platform", "webapp"}, {"aid", "6383"}, {"channel", "channel_pc_web"},
            {"pc_client_type", "1"}, {"version_code", "290100"}, {"version_name", "29.1.0"},
            {"cookie_enabled", "true"}, {"screen_width", "1920"}, {"screen_height", "1080"},
            {"browser_language", "zh-CN"}, {"browser_platform", "Win32"},
            {"browser_name", "Chrome"}, {"browser_version", "130.0.0.0"},
            {"browser_online", "true"}, {"engine_name", "Blink"}, {"engine_version", "130.0.0.0"},
            {"os_name", "Windows"}, {"os_version", "10"}, {"cpu_core_num", "12"},
            {"device_memory", "8"}, {"platform", "PC"}, {"downlink", "10"},
            {"effective_type", "4g"}, {"round_trip_time", "50"},
    };

    public static VideoInfo fetchDetail(String awemeId) throws Exception {
        StringBuilder qs = new StringBuilder();
        for (String[] kv : OPEN_PARAMS) {
            if (qs.length() > 0) qs.append('&');
            qs.append(kv[0]).append('=').append(URLEncoder.encode(kv[1], "UTF-8"));
        }
        qs.append("&aweme_id=").append(awemeId);
        String url = "https://www.douyin.com/aweme/v1/web/aweme/detail/?" + qs;
        Exception lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = open(url, UA_DESKTOP);
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("Origin", "https://open.douyin.com");
            conn.setRequestProperty("Referer", "https://open.douyin.com/");
            try {
                int code = conn.getResponseCode();
                String body = readBody(conn, 4 * 1024 * 1024);
                if (code != 200) throw new ParseException("详情接口返回 HTTP " + code);
                JSONObject root = new JSONObject(body);
                JSONObject detail = root.optJSONObject("aweme_detail");
                if (detail == null) {
                    int sc = root.optInt("status_code", -1);
                    throw new ParseException(sc == 0 ? "作品不存在或已删除" : "详情接口 status_code=" + sc);
                }
                return infoFromDetail(awemeId, detail);
            } catch (ParseException e) {
                throw e;
            } catch (Exception e) {
                lastError = e; // 网络抖动重试一次
            } finally {
                conn.disconnect();
            }
        }
        throw lastError;
    }

    static VideoInfo infoFromDetail(String awemeId, JSONObject detail) {
        VideoInfo info = new VideoInfo();
        info.awemeId = awemeId;
        info.title = detail.optString("desc", "").trim();
        JSONObject author = detail.optJSONObject("author");
        if (author != null) info.author = author.optString("nickname", "").trim();

        JSONArray images = detail.optJSONArray("images");
        if (images != null) {
            for (int i = 0; i < images.length(); i++) {
                JSONObject img = images.optJSONObject(i);
                if (img == null) continue;
                String u = firstUrl(img.optJSONArray("url_list"));
                if (u == null) u = firstUrl(img.optJSONArray("download_url_list"));
                if (u != null) { info.imageUrls.add(u); info.hasPostImages = true; }
            }
        }

        JSONObject video = detail.optJSONObject("video");
        if (video != null) {
            info.durationMs = video.optLong("duration", 0);
            info.coverUrl = coverOf(video);
            info.qualities = qualitiesFromBitRate(video.optJSONArray("bit_rate"));
            if (info.qualities.isEmpty()) {
                JSONObject playAddr = video.optJSONObject("play_addr");
                if (playAddr != null) {
                    Quality q = qualityFromPlayAddr(playAddr, 0, false);
                    if (q != null && !q.urls.isEmpty()) {
                        q.label = "默认画质";
                        info.qualities.add(q);
                    }
                }
            }
        }
        if (info.coverUrl.isEmpty() && !info.imageUrls.isEmpty()) {
            info.coverUrl = info.imageUrls.get(0);
        }
        return info;
    }

    private static String coverOf(JSONObject video) {
        for (String key : new String[]{"cover", "origin_cover", "dynamic_cover"}) {
            JSONObject c = video.optJSONObject(key);
            if (c != null) {
                String u = firstUrl(c.optJSONArray("url_list"));
                if (u != null) return u;
            }
        }
        return "";
    }

    /**
     * bit_rate 数组 -> 按分辨率分组的画质列表。
     * 同分辨率优先 H.264（兼容性最好），其次码率最高；结果按像素数从高到低。
     */
    static List<Quality> qualitiesFromBitRate(JSONArray bitRate) {
        List<Quality> out = new ArrayList<>();
        if (bitRate == null) return out;
        Map<String, Quality> byResolution = new LinkedHashMap<>();
        for (int i = 0; i < bitRate.length(); i++) {
            JSONObject gear = bitRate.optJSONObject(i);
            if (gear == null) continue;
            JSONObject playAddr = gear.optJSONObject("play_addr");
            if (playAddr == null) continue;
            boolean h265 = gear.optInt("is_h265", 0) == 1 || gear.optInt("is_bytevc1", 0) == 1;
            Quality q = qualityFromPlayAddr(playAddr, gear.optLong("bit_rate", 0), h265);
            if (q == null || q.urls.isEmpty() || q.width <= 0 || q.height <= 0) continue;
            String key = q.width + "x" + q.height;
            Quality existing = byResolution.get(key);
            if (existing == null || betterThan(q, existing)) byResolution.put(key, q);
        }
        out.addAll(byResolution.values());
        for (Quality q : out) q.label = labelFor(q.width, q.height);
        Collections.sort(out, new Comparator<Quality>() {
            @Override public int compare(Quality a, Quality b) {
                long pa = (long) a.width * a.height, pb = (long) b.width * b.height;
                if (pa != pb) return Long.compare(pb, pa);
                return Long.compare(b.bitrate, a.bitrate);
            }
        });
        return out;
    }

    private static boolean betterThan(Quality candidate, Quality current) {
        if (candidate.h265 != current.h265) return !candidate.h265; // H.264 优先
        return candidate.bitrate > current.bitrate;
    }

    private static Quality qualityFromPlayAddr(JSONObject playAddr, long bitrate, boolean h265) {
        Quality q = new Quality();
        q.width = playAddr.optInt("width", 0);
        q.height = playAddr.optInt("height", 0);
        q.sizeBytes = playAddr.optLong("data_size", 0);
        q.bitrate = bitrate;
        q.h265 = h265;
        JSONArray urls = playAddr.optJSONArray("url_list");
        if (urls != null) {
            for (int i = 0; i < urls.length(); i++) {
                String u = urls.optString(i, "");
                if (u.startsWith("http")) q.urls.add(u);
            }
        }
        return q;
    }

    static String labelFor(int width, int height) {
        int shortEdge = Math.min(width, height);
        if (shortEdge >= 2000) return "4K";
        if (shortEdge >= 1300) return "2K";
        return shortEdge + "P";
    }

    // ---------------------------------------------------------------- 备用路线：分享页 SSR

    public static VideoInfo fetchSharePage(String awemeId) throws Exception {
        String ttwid = mintTtwid();
        String url = "https://www.iesdouyin.com/share/video/" + awemeId + "/";
        HttpURLConnection conn = open(url, UA_IOS);
        conn.setRequestProperty("Referer", "https://www.douyin.com/");
        if (ttwid != null) conn.setRequestProperty("Cookie", "ttwid=" + ttwid);
        String html;
        try {
            html = readBody(conn, 4 * 1024 * 1024);
        } finally {
            conn.disconnect();
        }
        JSONObject router = extractRouterData(html);
        if (router == null) throw new ParseException("分享页没有 _ROUTER_DATA");
        JSONObject item = findItem(router);
        if (item == null) throw new ParseException("分享页没有作品数据");
        VideoInfo info = infoFromDetail(awemeId, item);
        // 分享页实测：bit_rate 为 null，play_addr 只有一条 playwm（带水印）默认地址。
        // 只要没有分档画质，就用 play_addr.uri 按 ratio 阶梯探测 play 端点，
        // 拿到多档干净直链；探测不到才保留那条默认地址兜底。
        JSONObject video = item.optJSONObject("video");
        JSONArray bitRate = video == null ? null : video.optJSONArray("bit_rate");
        boolean hasGears = bitRate != null && bitRate.length() > 0;
        if (!hasGears) {
            JSONObject playAddr = video == null ? null : video.optJSONObject("play_addr");
            String uri = playAddr == null ? "" : playAddr.optString("uri", "");
            if (!uri.isEmpty()) {
                List<Quality> ladder = probeRatioLadder(uri);
                if (!ladder.isEmpty()) info.qualities = ladder;
            }
        }
        return info;
    }

    private static String mintTtwid() {
        HttpURLConnection conn = null;
        try {
            conn = open("https://ttwid.bytedance.com/ttwid/union/register/", UA_DESKTOP);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            String payload = "{\"region\":\"cn\",\"aid\":1768,\"needFid\":false,"
                    + "\"service\":\"www.ixigua.com\",\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},"
                    + "\"cbUrlProtocol\":\"https\",\"union\":true}";
            OutputStream os = conn.getOutputStream();
            os.write(payload.getBytes(StandardCharsets.UTF_8));
            os.close();
            conn.getResponseCode();
            Map<String, List<String>> headers = conn.getHeaderFields();
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
                for (String cookie : e.getValue()) {
                    Matcher m = Pattern.compile("ttwid=([^;]+)").matcher(cookie);
                    if (m.find()) return m.group(1);
                }
            }
        } catch (Exception ignored) {
            // 没有 ttwid 也试着抓分享页
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    static JSONObject extractRouterData(String html) {
        return extractJsonAfter(html, "window._ROUTER_DATA");
    }

    /** 在 HTML 里找标记后第一个完整 JSON 对象（括号配对，容忍字符串里的花括号）。 */
    static JSONObject extractJsonAfter(String html, String markerText) {
        if (html == null) return null;
        int marker = html.indexOf(markerText);
        if (marker < 0) return null;
        int start = html.indexOf('{', marker);
        if (start < 0) return null;
        int depth = 0;
        boolean inString = false, escaped = false;
        for (int i = start; i < html.length(); i++) {
            char c = html.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
            } else {
                if (c == '"') inString = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        try {
                            return new JSONObject(html.substring(start, i + 1));
                        } catch (Exception e) {
                            return null;
                        }
                    }
                }
            }
        }
        return null;
    }

    /** 在 _ROUTER_DATA 里递归找带 video/desc 的作品对象（item_list[0] 或 aweme_detail）。 */
    static JSONObject findItem(Object node) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject detail = obj.optJSONObject("aweme_detail");
            if (detail != null && detail.has("video")) return detail;
            JSONArray itemList = obj.optJSONArray("item_list");
            if (itemList != null && itemList.length() > 0) {
                JSONObject first = itemList.optJSONObject(0);
                if (first != null && (first.has("video") || first.has("images"))) return first;
            }
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    JSONObject found = findItem(obj.opt(names.optString(i)));
                    if (found != null) return found;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject found = findItem(arr.opt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    /** play 端点 ratio 阶梯探测，并行请求后按大小去重（规则见 dedupeLadder）。 */
    static List<Quality> probeRatioLadder(final String videoUri) {
        final String[] ratios = {"1080p", "720p", "540p", "360p"};
        ExecutorService pool = Executors.newFixedThreadPool(ratios.length);
        List<Future<Quality>> futures = new ArrayList<>();
        for (final String ratio : ratios) {
            futures.add(pool.submit(new Callable<Quality>() {
                @Override public Quality call() {
                    return probeRatio(videoUri, ratio);
                }
            }));
        }
        List<Quality> probed = new ArrayList<>(); // 保持 ratio 从高到低的顺序
        for (Future<Quality> f : futures) {
            try {
                Quality q = f.get();
                if (q != null) probed.add(q);
            } catch (Exception ignored) {
            }
        }
        pool.shutdown();
        return dedupeLadder(probed);
    }

    /**
     * 阶梯去重。实测 play 端点行为（2026-12-14）：
     * - 请求的 ratio 高于作品最高档时，返回最高档文件（如最高 540 时 1080/720/540 同一文件）；
     * - 请求不存在的低档（如没有 360 档）时，返回默认文件（实测等于 1080 档文件）。
     * 所以同一大小连续出现（高档连成一片）时标签取最小 ratio；
     * 同一大小隔着不同大小再次出现时，那是低档回退到默认文件，丢弃这次重复、保留高档标签。
     * 输入须按 ratio 从高到低排列。
     */
    static List<Quality> dedupeLadder(List<Quality> probed) {
        List<Quality> out = new ArrayList<>();
        List<Quality> unknownSize = new ArrayList<>();
        for (Quality q : probed) {
            if (q.sizeBytes <= 0) {
                unknownSize.add(q);
                continue;
            }
            Quality sameSize = null;
            for (Quality kept : out) {
                if (kept.sizeBytes == q.sizeBytes) { sameSize = kept; break; }
            }
            if (sameSize == null) {
                out.add(q);
            } else if (out.get(out.size() - 1) == sameSize) {
                // 与紧邻的上一档同文件：真实档位不超过这个更小的 ratio，改标签
                // urls 换成这个 ratio 的 play 地址，下载时请求更贴近真实档位
                sameSize.label = q.label;
                sameSize.urls = q.urls;
            }
            // 否则是低档回退到默认文件，丢弃
        }
        out.addAll(unknownSize);
        Collections.sort(out, new Comparator<Quality>() {
            @Override public int compare(Quality a, Quality b) {
                return Integer.compare(ratioValue(b.label), ratioValue(a.label));
            }
        });
        return out;
    }

    private static int ratioValue(String label) {
        try {
            return Integer.parseInt(label.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private static Quality probeRatio(String videoUri, String ratio) {
        String playUrl = "https://aweme.snssdk.com/aweme/v1/play/?video_id="
                + videoUri + "&ratio=" + ratio + "&line=0";
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = open(playUrl, UA_IOS);
                conn.setRequestProperty("Referer", "https://www.douyin.com/");
                conn.setRequestProperty("Range", "bytes=0-1");
                int code = conn.getResponseCode();
                if (code != 200 && code != 206) return null;
                Quality q = new Quality();
                q.label = ratio.toUpperCase().replace("P", "P");
                q.urls.add(playUrl); // 存 play 端点，下载时现跳 CDN，不怕直链过期
                String range = conn.getHeaderField("Content-Range");
                if (range != null && range.contains("/")) {
                    try {
                        q.sizeBytes = Long.parseLong(range.substring(range.indexOf('/') + 1).trim());
                    } catch (Exception ignored) {
                    }
                }
                if (q.sizeBytes == 0 && code == 200) {
                    q.sizeBytes = conn.getContentLengthLong();
                }
                return q;
            } catch (Exception e) {
                if (attempt == 1) return null;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- HTTP 工具

    static HttpURLConnection open(String url, String ua) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent", ua);
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        return conn;
    }

    static String readBody(HttpURLConnection conn, int maxBytes) throws Exception {
        InputStream in;
        try {
            in = conn.getInputStream();
        } catch (Exception e) {
            in = conn.getErrorStream();
            if (in == null) throw e;
        }
        if ("gzip".equalsIgnoreCase(conn.getContentEncoding())) {
            in = new GZIPInputStream(in);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > maxBytes) break;
        }
        in.close();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static String firstUrl(JSONArray urls) {
        if (urls == null) return null;
        for (int i = 0; i < urls.length(); i++) {
            String u = urls.optString(i, "");
            if (u.startsWith("http")) return u;
        }
        return null;
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.0f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / 1048576.0);
        return String.format("%.2f GB", bytes / 1073741824.0);
    }

    public static String formatDuration(long ms) {
        if (ms <= 0) return "";
        long sec = ms / 1000;
        if (sec < 60) return sec + "秒";
        return (sec / 60) + "分" + String.format("%02d", sec % 60) + "秒";
    }
}
