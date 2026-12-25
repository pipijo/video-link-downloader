package com.mf.douyindl;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 离线验证：用真实抓回的抖音详情 JSON 跑 App 里同一份解析代码。
 * 用法: java com.mf.douyindl.FixtureTest /tmp/jsontest
 */
public class FixtureTest {
    static int failures = 0;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " | " + detail);
        if (!ok) failures++;
    }

    static String read(java.io.File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    static DouyinParser.Quality ladderQuality(String label, long size) {
        DouyinParser.Quality q = new DouyinParser.Quality();
        q.label = label;
        q.sizeBytes = size;
        q.urls.add("https://aweme.snssdk.com/aweme/v1/play/?ratio=" + label);
        return q;
    }

    static String labels(java.util.List<DouyinParser.Quality> qualities) {
        StringBuilder sb = new StringBuilder();
        for (DouyinParser.Quality q : qualities) {
            if (sb.length() > 0) sb.append("/");
            sb.append(q.label).append("(").append(q.sizeBytes).append(")");
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "/tmp/jsontest";

        // 横屏广告类作品
        JSONObject root1 = new JSONObject(new String(
                Files.readAllBytes(Paths.get(dir, "detail-7717138960216034570.json")),
                StandardCharsets.UTF_8));
        DouyinParser.VideoInfo info = DouyinParser.infoFromDetail(
                "7717138960216034570", root1.getJSONObject("aweme_detail"));
        check("横屏标题/作者", info.author.equals("疯狂水世界") && !info.title.isEmpty(),
                info.title + " / " + info.author);
        check("横屏时长", DouyinParser.formatDuration(info.durationMs).equals("2分57秒"),
                DouyinParser.formatDuration(info.durationMs));
        check("横屏画质档数", info.qualities.size() == 3, info.qualities.size() + " 档");
        for (DouyinParser.Quality q : info.qualities) System.out.println("   " + q.describe());
        check("横屏最高1080P H.264", info.qualities.get(0).label.equals("1080P")
                && !info.qualities.get(0).h265
                && info.qualities.get(0).width == 1920, info.qualities.get(0).describe());
        check("横屏档位降序", info.qualities.get(0).height > info.qualities.get(1).height
                && info.qualities.get(1).height > info.qualities.get(2).height, "1080>720>540");
        check("每档有直链", info.qualities.stream().allMatch(q -> !q.urls.isEmpty()
                && q.urls.get(0).startsWith("https://")), "url_list 齐全");
        check("封面", info.coverUrl.startsWith("https://"), info.coverUrl.substring(0, 50));

        // 竖屏普通作品
        JSONObject root2 = new JSONObject(new String(
                Files.readAllBytes(Paths.get(dir, "detail-7652965784625268883.json")),
                StandardCharsets.UTF_8));
        DouyinParser.VideoInfo info2 = DouyinParser.infoFromDetail(
                "7652965784625268883", root2.getJSONObject("aweme_detail"));
        for (DouyinParser.Quality q : info2.qualities) System.out.println("   " + q.describe());
        check("竖屏最高1080x1920", info2.qualities.get(0).width == 1080
                && info2.qualities.get(0).height == 1920
                && info2.qualities.get(0).label.equals("1080P"),
                info2.qualities.get(0).describe());
        check("竖屏含720/540档", info2.qualities.stream().anyMatch(q -> q.label.equals("720P"))
                && info2.qualities.stream().anyMatch(q -> q.label.equals("540P")),
                info2.qualities.size() + " 档");

        // 链接提取（无网络）
        check("分享文案抠链接", "https://v.douyin.com/a_uxfajWG1U/".equals(
                DouyinParser.extractUrl("2.30 复制打开抖音 https://v.douyin.com/a_uxfajWG1U/ 复制此链接")),
                DouyinParser.extractUrl("x https://v.douyin.com/a_uxfajWG1U/ y"));
        check("长链抠ID", "7652965784625268883".equals(
                DouyinParser.resolveAwemeId("看看这个 https://www.douyin.com/video/7652965784625268883?previous_page=app_code_link 好看")),
                "video path");
        check("modal_id抠ID", "7652965784625268883".equals(
                DouyinParser.resolveAwemeId("https://www.douyin.com/?modal_id=7652965784625268883")),
                "modal_id");
        check("纯ID", "7652965784625268883".equals(
                DouyinParser.resolveAwemeId("7652965784625268883")), "bare id");
        try {
            DouyinParser.resolveAwemeId("这不是链接");
            check("错误输入", false, "没抛异常");
        } catch (DouyinParser.ParseException e) {
            check("错误输入", true, e.getMessage());
        }
        try {
            DouyinParser.resolveAwemeId("https://live.douyin.com/123456");
            check("直播链接", false, "没抛异常");
        } catch (DouyinParser.ParseException e) {
            check("直播链接", true, e.getMessage());
        }

        // _ROUTER_DATA 抽取（构造样本：嵌套+字符串里的花括号）
        String html = "<script>window._ROUTER_DATA = {\"loaderData\":{\"video_(id)/page\":"
                + "{\"videoInfoRes\":{\"item_list\":[{\"desc\":\"标题{带括号}\",\"author\":{\"nickname\":\"作者\"},"
                + "\"video\":{\"duration\":61000,\"cover\":{\"url_list\":[\"https://x/cover.jpg\"]},"
                + "\"play_addr\":{\"uri\":\"v123\",\"url_list\":[\"https://aweme.snssdk.com/aweme/v1/playwm/?video_id=v123\"]}}}]}}}}"
                + "</script>";
        JSONObject router = DouyinParser.extractRouterData(html);
        JSONObject item = router == null ? null : DouyinParser.findItem(router);
        check("_ROUTER_DATA抽取", item != null && item.optString("desc").equals("标题{带括号}"),
                item == null ? "null" : item.optString("desc"));

        // 备用路线：真实分享页 HTML（若已抓取）
        java.nio.file.Path sharePath = Paths.get(dir, "share-7652965784625268883.html");
        if (Files.exists(sharePath)) {
            String shareHtml = new String(Files.readAllBytes(sharePath), StandardCharsets.UTF_8);
            JSONObject shareRouter = DouyinParser.extractRouterData(shareHtml);
            JSONObject shareItem = shareRouter == null ? null : DouyinParser.findItem(shareRouter);
            check("分享页_ROUTER_DATA", shareItem != null,
                    shareItem == null ? "null" : shareItem.optString("desc"));
            if (shareItem != null) {
                DouyinParser.VideoInfo shareInfo =
                        DouyinParser.infoFromDetail("7652965784625268883", shareItem);
                JSONObject video = shareItem.optJSONObject("video");
                JSONObject playAddr = video == null ? null : video.optJSONObject("play_addr");
                String uri = playAddr == null ? "" : playAddr.optString("uri", "");
                System.out.println("   分享页标题: " + shareInfo.title + " / " + shareInfo.author);
                System.out.println("   分享页画质档数: " + shareInfo.qualities.size()
                        + " | play_addr.uri=" + uri);
                for (DouyinParser.Quality q : shareInfo.qualities) {
                    System.out.println("   分享页画质: " + q.describe());
                }
                check("分享页有标题或画质或uri",
                        !shareInfo.title.isEmpty()
                                && (!shareInfo.qualities.isEmpty() || !uri.isEmpty()),
                        "qualities=" + shareInfo.qualities.size() + " uri=" + uri);
                // 把 uri 写出来给 ratio 探测脚本用
                Files.write(Paths.get(dir, "share-uri.txt"), uri.getBytes(StandardCharsets.UTF_8));
            }
        } else {
            System.out.println("SKIP 分享页测试（无 share html fixture）");
        }

        // 阶梯去重：2026-12-14 实测数据（360 不存在时回退到 1080 文件）
        java.util.List<DouyinParser.Quality> probed = new java.util.ArrayList<>();
        probed.add(ladderQuality("1080P", 37750652L));
        probed.add(ladderQuality("720P", 27037943L));
        probed.add(ladderQuality("540P", 30978684L));
        probed.add(ladderQuality("360P", 37750652L));
        java.util.List<DouyinParser.Quality> deduped = DouyinParser.dedupeLadder(probed);
        check("阶梯去重-低档回退", deduped.size() == 3
                        && deduped.get(0).label.equals("1080P")
                        && deduped.get(1).label.equals("720P")
                        && deduped.get(2).label.equals("540P"),
                labels(deduped));
        // 最高只有 540：1080/720/540 同一文件，标签应落到 540
        java.util.List<DouyinParser.Quality> probed2 = new java.util.ArrayList<>();
        probed2.add(ladderQuality("1080P", 1000L));
        probed2.add(ladderQuality("720P", 1000L));
        probed2.add(ladderQuality("540P", 1000L));
        probed2.add(ladderQuality("360P", 500L));
        java.util.List<DouyinParser.Quality> deduped2 = DouyinParser.dedupeLadder(probed2);
        check("阶梯去重-最高540", deduped2.size() == 2
                        && deduped2.get(0).label.equals("540P")
                        && deduped2.get(1).label.equals("360P"),
                labels(deduped2));


        // ---- 快手：真实 H5 分享页 fixture
        java.nio.file.Path ksPath = Paths.get(dir, "ks-page-v-m-chenzhongtech-com.html");
        if (Files.exists(ksPath)) {
            String ksHtml = new String(Files.readAllBytes(ksPath), StandardCharsets.UTF_8);
            DouyinParser.VideoInfo ks = KuaishouParser.infoFromHtml(ksHtml, "3xtdqvdnqd3psuc");
            check("快手分享页解析", ks != null && ks.author.equals("大腕娱乐")
                    && ks.qualities.size() >= 2, ks == null ? "null"
                    : ks.author + " / " + ks.qualities.size() + "档");
            if (ks != null) {
                for (DouyinParser.Quality q : ks.qualities) {
                    System.out.println("   快手画质: " + q.describe());
                }
                check("快手最高1080P", ks.qualities.get(0).label.equals("1080P")
                        && !ks.qualities.get(0).urls.isEmpty(), ks.qualities.get(0).describe());
            }
        } else {
            System.out.println("SKIP 快手 fixture");
        }

        // ---- TikTok：真实作品页 fixture
        java.nio.file.Path ttPath = Paths.get(dir, "tt-6768504823336815877.html");
        if (Files.exists(ttPath)) {
            String ttHtml = new String(Files.readAllBytes(ttPath), StandardCharsets.UTF_8);
            DouyinParser.VideoInfo tt = TikTokParser.infoFromHtml(
                    ttHtml, "6768504823336815877", "ttwid=test");
            check("TikTok作品页解析", tt != null && tt.author.equals("Zach King")
                    && tt.qualities.size() >= 3, tt == null ? "null"
                    : tt.author + " / " + tt.qualities.size() + "档");
            if (tt != null) {
                for (DouyinParser.Quality q : tt.qualities) {
                    System.out.println("   TikTok画质: " + q.describe());
                }
                check("TikTok最高1080P带Cookie", tt.qualities.get(0).label.equals("1080P")
                        && tt.downloadCookie.equals("ttwid=test"),
                        tt.qualities.get(0).describe());
            }
        } else {
            System.out.println("SKIP TikTok fixture");
        }

        check("平台识别", "douyin".equals(PlatformParser.detect("https://v.douyin.com/abc/"))
                && "kuaishou".equals(PlatformParser.detect("https://v.kuaishou.com/KDh1s1j1 复制此消息"))
                && "tiktok".equals(PlatformParser.detect("https://vt.tiktok.com/ZSabcdefg/"))
                && PlatformParser.detect("https://youtu.be/dQw4w9WgXcQ") == null
                && PlatformParser.detect("https://example.com/video/1") == null,
                "douyin/kuaishou/tiktok");
        // ---- 哔哩哔哩：真实 view/playurl fixture
        java.io.File biliView = new java.io.File(dir, "bili_view.json");
        if (biliView.exists()) {
            java.util.Map<Integer, org.json.JSONObject> playurls =
                    new java.util.LinkedHashMap<>();
            playurls.put(64, new org.json.JSONObject(
                    read(new java.io.File(dir, "bili_playurl_qn80.json"))));
            playurls.put(16, new org.json.JSONObject(
                    read(new java.io.File(dir, "bili_playurl_qn16.json"))));
            DouyinParser.VideoInfo bili = BilibiliParser.infoFromJson(
                    new org.json.JSONObject(read(biliView)), playurls, 1);
            check("B站解析", bili.qualities.size() == 2
                            && "720P".equals(bili.qualities.get(0).label)
                            && bili.qualities.get(0).sizeBytes > 0,
                    bili.author + " / " + bili.qualities.size() + "档");
            for (DouyinParser.Quality q : bili.qualities) {
                System.out.println("   B站画质: " + q.describe());
            }
            // 回归：accept_quality 含 80 但实际返回 64 时不能出现两个 720P
            java.util.Map<Integer, org.json.JSONObject> dup =
                    new java.util.LinkedHashMap<>();
            dup.put(80, new org.json.JSONObject(
                    read(new java.io.File(dir, "bili_playurl_qn80.json"))));
            dup.put(64, new org.json.JSONObject(
                    read(new java.io.File(dir, "bili_playurl_qn80.json"))));
            dup.put(16, new org.json.JSONObject(
                    read(new java.io.File(dir, "bili_playurl_qn16.json"))));
            DouyinParser.VideoInfo biliDup = BilibiliParser.infoFromJson(
                    new org.json.JSONObject(read(biliView)), dup, 1);
            check("B站画质去重", biliDup.qualities.size() == 2
                            && "720P".equals(biliDup.qualities.get(0).label)
                            && "360P".equals(biliDup.qualities.get(1).label),
                    biliDup.qualities.size() + "档");
        } else {
            System.out.println("SKIP B站 fixture");
        }
        check("B站 BV提取", "BV1iGCmzQEPQ".equals(BilibiliParser.extractBvid(
                        "https://www.bilibili.com/video/BV1iGCmzQEPQ?p=2"))
                        && BilibiliParser.extractPage(
                        "https://www.bilibili.com/video/BV1iGCmzQEPQ?p=2") == 2
                        && "bilibili".equals(PlatformParser.detect("https://b23.tv/abc123")),
                "bv/page/b23");
        check("B站番剧识别", "3854828".equals(BilibiliParser.extractEpId(
                        "https://bili2233.cn/ep3854828"))
                        && "bilibili".equals(PlatformParser.detect(
                        "【凡人修仙传】https://bili2233.cn/ep3854828")),
                "ep/bili2233");
        java.io.File seasonFile = new java.io.File(dir, "bili_season.json");
        if (seasonFile.exists()) {
            org.json.JSONObject result = new org.json.JSONObject(read(seasonFile))
                    .getJSONObject("result");
            org.json.JSONArray eps = result.getJSONArray("episodes");
            org.json.JSONObject episode = null;
            for (int i = 0; i < eps.length(); i++) {
                if (eps.getJSONObject(i).optLong("id") == 3854828L) {
                    episode = eps.getJSONObject(i);
                    break;
                }
            }
            java.util.Map<Integer, org.json.JSONObject> pgc =
                    new java.util.LinkedHashMap<>();
            pgc.put(32, new org.json.JSONObject(
                    read(new java.io.File(dir, "bili_pgc_playurl.json"))));
            DouyinParser.VideoInfo bangumi =
                    BilibiliParser.bangumiInfoFromJson(result, episode, pgc);
            check("B站番剧解析", bangumi.title.contains("凡人修仙传")
                            && bangumi.qualities.size() == 1
                            && bangumi.qualities.get(0).note.contains("试看"),
                    bangumi.title + " / " + bangumi.qualities.get(0).describe());
        }
        java.io.File xhsFile = new java.io.File(dir, "xhs_explore.html");
        if (xhsFile.exists()) {
            org.json.JSONObject xhsNote = XiaohongshuParser.noteFromHtml(
                    read(xhsFile), "69e49f3f00000000230044ba");
            DouyinParser.VideoInfo xhs = XiaohongshuParser.infoFromNote(
                    xhsNote, "69e49f3f00000000230044ba");
            check("小红书视频笔记解析", xhs.platform.equals("xiaohongshu")
                            && !xhs.title.isEmpty() && !xhs.author.isEmpty()
                            && xhs.qualities.size() >= 1
                            && xhs.qualities.get(0).label.equals("720P")
                            && xhs.qualities.get(0).urls.size() >= 2
                            && xhs.durationMs == 70000,
                    xhs.title + " / " + xhs.author + " / " + labels(xhs.qualities));
        }
        check("小红书平台识别", "xiaohongshu".equals(PlatformParser.detect(
                        "http://xhslink.com/o/abc123"))
                        && "xiaohongshu".equals(PlatformParser.detect(
                        "https://www.xiaohongshu.com/explore/69e49f3f00000000230044ba")),
                "xhslink/explore");
        check("TikTok ID提取", "6768504823336815877".equals(TikTokParser.idFromUrl(
                "https://www.tiktok.com/@zachking/video/6768504823336815877")), "video id");

        System.out.println(failures == 0 ? "ALL_PASS" : "FAILURES=" + failures);
        System.exit(failures == 0 ? 0 : 1);
    }
}
