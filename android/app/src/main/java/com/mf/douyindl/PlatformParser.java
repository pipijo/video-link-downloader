package com.mf.douyindl;

import java.util.Locale;

/** 按链接域名自动识别平台并分发解析：抖音 / 快手 / TikTok / 小红书。 */
final class PlatformParser {

    private PlatformParser() {}

    static DouyinParser.VideoInfo parse(String input) throws Exception {
        String platform = detect(input);
        if (platform == null) {
            throw new DouyinParser.ParseException(
                    "没认出这个链接。支持抖音、快手、TikTok、小红书的分享链接，整段文案粘进来就行");
        }
        switch (platform) {
            case "kuaishou":
                return KuaishouParser.parse(input);
            case "tiktok":
                return TikTokParser.parse(input);
            case "xiaohongshu":
                return XiaohongshuParser.parse(input);
            default:
                return DouyinParser.parse(input);
        }
    }

    /** 返回平台标识，认不出返回 null。 */
    static String detect(String input) {
        if (input == null) return null;
        String url = DouyinParser.extractUrl(input);
        if (url != null) {
            String host = hostOf(url);
            if (host.contains("douyin.com") || host.contains("iesdouyin.com")) return "douyin";
            if (host.contains("kuaishou.com") || host.contains("kwai.com")
                    || host.contains("chenzhongtech.com") || host.contains("gifshow.com")) {
                return "kuaishou";
            }
            if (host.contains("tiktok.com")) return "tiktok";
            if (host.contains("xiaohongshu.com") || host.contains("xhslink.com")
                    || host.contains("xhslink.cn")
                    || host.contains("rednote.com")) return "xiaohongshu";
            return null;
        }
        String trimmed = input.trim();
        if (trimmed.matches("\\d{10,}")) return "douyin";          // 抖音纯作品 ID
        return null;
    }

    static boolean isSupported(String text) {
        return detect(text) != null;
    }

    private static String hostOf(String url) {
        String lower = url.toLowerCase(Locale.US);
        int scheme = lower.indexOf("://");
        String rest = scheme >= 0 ? lower.substring(scheme + 3) : lower;
        int slash = rest.indexOf('/');
        return slash >= 0 ? rest.substring(0, slash) : rest;
    }
}
