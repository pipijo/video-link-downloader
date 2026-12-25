package main

// 视频链接下载 Windows 版解析器：抖音 / 快手 / TikTok / 小红书
// 逻辑与安卓版一致（2026-12-14 实测路线）。

import (
	"compress/gzip"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

const uaDesktop = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
const uaIOS = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

type Quality struct {
	Label     string
	Width     int
	Height    int
	Bitrate   int64
	SizeBytes int64
	H265      bool
	URLs      []string
}

func (q *Quality) Describe() string {
	s := q.Label
	if q.Width > 0 && q.Height > 0 {
		s += fmt.Sprintf(" · %d×%d", q.Width, q.Height)
	}
	if q.SizeBytes > 0 {
		s += " · " + formatSize(q.SizeBytes)
	}
	if q.Bitrate > 0 {
		s += fmt.Sprintf(" · %.1f Mbps", float64(q.Bitrate)/1e6)
	}
	if q.H265 {
		s += " · H.265"
	} else {
		s += " · H.264"
	}
	return s
}

type VideoInfo struct {
	Platform        string
	PlatformLabel   string
	Title           string
	Author          string
	CoverURL        string
	DurationMs      int64
	Qualities       []*Quality
	ImageURLs       []string
	HasPostImages   bool
	DownloadCookie  string
	DownloadReferer string
	DownloadUA      string
}

func formatSize(n int64) string {
	if n < 1024 {
		return fmt.Sprintf("%d B", n)
	}
	if n < 1024*1024 {
		return fmt.Sprintf("%.0f KB", float64(n)/1024)
	}
	if n < 1024*1024*1024 {
		return fmt.Sprintf("%.1f MB", float64(n)/1024/1024)
	}
	return fmt.Sprintf("%.2f GB", float64(n)/1024/1024/1024)
}

func labelFor(w, h int) string {
	short := w
	if h < short {
		short = h
	}
	return fmt.Sprintf("%dP", short)
}

// ---------- 通用 JSON 辅助 ----------

type obj = map[string]interface{}

func asObj(v interface{}) obj {
	if m, ok := v.(map[string]interface{}); ok {
		return m
	}
	return nil
}
func asArr(v interface{}) []interface{} {
	if a, ok := v.([]interface{}); ok {
		return a
	}
	return nil
}
func asStr(v interface{}) string {
	if s, ok := v.(string); ok {
		return s
	}
	return ""
}
func asInt(v interface{}) int64 {
	switch n := v.(type) {
	case float64:
		return int64(n)
	case json.Number:
		i, _ := n.Int64()
		return i
	case string:
		i, _ := strconv.ParseInt(n, 10, 64)
		return i
	}
	return 0
}

// ---------- HTTP ----------

var httpClient = &http.Client{Timeout: 30 * time.Second}

func httpGet(rawurl, ua string, headers map[string]string, cookies map[string]string) (string, int, http.Header, error) {
	req, err := http.NewRequest("GET", rawurl, nil)
	if err != nil {
		return "", 0, nil, err
	}
	req.Header.Set("User-Agent", ua)
	req.Header.Set("Accept-Language", "zh-CN,zh;q=0.9")
	req.Header.Set("Accept-Encoding", "gzip")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	if len(cookies) > 0 {
		var parts []string
		for k, v := range cookies {
			parts = append(parts, k+"="+v)
		}
		req.Header.Set("Cookie", strings.Join(parts, "; "))
	}
	resp, err := httpClient.Do(req)
	if err != nil {
		return "", 0, nil, err
	}
	defer resp.Body.Close()
	collectCookies(resp.Header, cookies)
	var reader io.Reader = resp.Body
	if resp.Header.Get("Content-Encoding") == "gzip" {
		if gz, err := gzip.NewReader(resp.Body); err == nil {
			defer gz.Close()
			reader = gz
		}
	}
	body, err := io.ReadAll(io.LimitReader(reader, 8<<20))
	return string(body), resp.StatusCode, resp.Header, err
}

func collectCookies(h http.Header, cookies map[string]string) {
	if cookies == nil {
		return
	}
	for _, v := range h["Set-Cookie"] {
		pair := strings.SplitN(v, ";", 2)[0]
		if eq := strings.Index(pair, "="); eq > 0 {
			cookies[strings.TrimSpace(pair[:eq])] = strings.TrimSpace(pair[eq+1:])
		}
	}
}

var urlRe = regexp.MustCompile(`https?://[^\s，。；、）】"'<>]+`)

func extractURL(text string) string {
	return urlRe.FindString(text)
}

// ---------- 平台识别 ----------

func detectPlatform(input string) string {
	u := extractURL(input)
	if u == "" {
		if regexp.MustCompile(`^\d{10,}$`).MatchString(strings.TrimSpace(input)) {
			return "douyin"
		}
		return ""
	}
	host := ""
	if parsed, err := url.Parse(u); err == nil {
		host = strings.ToLower(parsed.Host)
	}
	switch {
	case strings.Contains(host, "douyin.com"), strings.Contains(host, "iesdouyin.com"):
		return "douyin"
	case strings.Contains(host, "kuaishou.com"), strings.Contains(host, "kwai.com"),
		strings.Contains(host, "chenzhongtech.com"), strings.Contains(host, "gifshow.com"):
		return "kuaishou"
	case strings.Contains(host, "tiktok.com"):
		return "tiktok"
	case strings.Contains(host, "xiaohongshu.com"), strings.Contains(host, "xhslink.com"),
		strings.Contains(host, "xhslink.cn"), strings.Contains(host, "rednote.com"):
		return "xiaohongshu"
	}
	return ""
}

func Parse(input string) (*VideoInfo, error) {
	switch detectPlatform(input) {
	case "douyin":
		return parseDouyin(input)
	case "kuaishou":
		return parseKuaishou(input)
	case "tiktok":
		return parseTikTok(input)
	case "xiaohongshu":
		return parseXiaohongshu(input)
	}
	return nil, fmt.Errorf("没认出这个链接。支持抖音、快手、TikTok、小红书的分享链接，整段文案粘进来就行")
}

// ---------- 抖音 ----------

func parseDouyin(input string) (*VideoInfo, error) {
	id := ""
	if m := regexp.MustCompile(`/(?:video|note|slides)/(\d{10,25})`).FindStringSubmatch(input); m != nil {
		id = m[1]
	} else if m := regexp.MustCompile(`[?&](?:modal_id|aweme_id|item_id)=(\d{10,25})`).FindStringSubmatch(input); m != nil {
		id = m[1]
	} else if regexp.MustCompile(`^\d{10,25}$`).MatchString(strings.TrimSpace(input)) {
		id = strings.TrimSpace(input)
	} else if u := extractURL(input); u != "" {
		// 短链逐跳
		current := u
		client := &http.Client{Timeout: 20 * time.Second,
			CheckRedirect: func(req *http.Request, via []*http.Request) error {
				return http.ErrUseLastResponse
			}}
		for hop := 0; hop < 6 && id == ""; hop++ {
			req, _ := http.NewRequest("GET", current, nil)
			req.Header.Set("User-Agent", uaIOS)
			resp, err := client.Do(req)
			if err != nil {
				break
			}
			loc := resp.Header.Get("Location")
			resp.Body.Close()
			if loc == "" {
				break
			}
			if m := regexp.MustCompile(`/(?:video|note|slides)/(\d{10,25})`).FindStringSubmatch(loc); m != nil {
				id = m[1]
				break
			}
			if parsed, err := url.Parse(current); err == nil {
				if ref, err := url.Parse(loc); err == nil {
					current = parsed.ResolveReference(ref).String()
					continue
				}
			}
			break
		}
	}
	if id == "" {
		return nil, fmt.Errorf("没从链接里认出抖音作品 ID")
	}
	params := url.Values{}
	for k, v := range map[string]string{
		"device_platform": "webapp", "aid": "6383", "channel": "channel_pc_web",
		"pc_client_type": "1", "version_code": "290100", "version_name": "29.1.0",
		"cookie_enabled": "true", "screen_width": "1920", "screen_height": "1080",
		"browser_language": "zh-CN", "browser_platform": "Win32",
		"browser_name": "Chrome", "browser_version": "130.0.0.0",
		"browser_online": "true", "engine_name": "Blink", "engine_version": "130.0.0.0",
		"os_name": "Windows", "os_version": "10", "cpu_core_num": "8",
		"device_memory": "8", "platform": "PC", "downlink": "10",
		"effective_type": "4g", "round_trip_time": "50", "aweme_id": id,
	} {
		params.Set(k, v)
	}
	api := "https://www.douyin.com/aweme/v1/web/aweme/detail/?" + params.Encode()
	body, code, _, err := httpGet(api, uaDesktop, map[string]string{
		"Accept": "application/json, text/plain, */*",
		"Origin": "https://open.douyin.com", "Referer": "https://open.douyin.com/",
	}, nil)
	if err != nil || code != 200 {
		return nil, fmt.Errorf("抖音详情接口请求失败（HTTP %d）", code)
	}
	var root obj
	if err := json.Unmarshal([]byte(body), &root); err != nil {
		return nil, fmt.Errorf("抖音数据解析失败")
	}
	detail := asObj(root["aweme_detail"])
	if detail == nil {
		return nil, fmt.Errorf("作品不存在、已删除或私密")
	}
	info := &VideoInfo{Platform: "douyin", PlatformLabel: "抖音",
		Title: strings.TrimSpace(asStr(detail["desc"])), DownloadUA: uaDesktop}
	if author := asObj(detail["author"]); author != nil {
		info.Author = strings.TrimSpace(asStr(author["nickname"]))
	}
	for _, item := range asArr(detail["images"]) {
		img := asObj(item)
		if img == nil {
			continue
		}
		u := firstURL(img["url_list"])
		if u == "" {
			u = firstURL(img["download_url_list"])
		}
		if u != "" {
			info.ImageURLs = append(info.ImageURLs, u)
			info.HasPostImages = true
		}
	}
	if video := asObj(detail["video"]); video != nil {
		info.DurationMs = asInt(video["duration"])
		for _, key := range []string{"cover", "origin_cover", "dynamic_cover"} {
			if c := asObj(video[key]); c != nil && info.CoverURL == "" {
				info.CoverURL = firstURL(c["url_list"])
			}
		}
		info.Qualities = douyinQualities(asArr(video["bit_rate"]))
		if len(info.Qualities) == 0 {
			if play := asObj(video["play_addr"]); play != nil {
				if u := firstURL(play["url_list"]); u != "" {
					info.Qualities = append(info.Qualities, &Quality{
						Label: "默认画质", Width: int(asInt(play["width"])),
						Height: int(asInt(play["height"])),
						SizeBytes: asInt(play["data_size"]), URLs: allURLs(play["url_list"])})
				}
			}
		}
	}
	if info.CoverURL == "" && len(info.ImageURLs) > 0 {
		info.CoverURL = info.ImageURLs[0]
	}
	if len(info.Qualities) == 0 && len(info.ImageURLs) == 0 {
		return nil, fmt.Errorf("没返回可下载的视频或图片")
	}
	return info, nil
}

func firstURL(v interface{}) string {
	for _, u := range allURLs(v) {
		return u
	}
	return ""
}
func allURLs(v interface{}) []string {
	var out []string
	for _, item := range asArr(v) {
		if s := asStr(item); strings.HasPrefix(s, "http") {
			out = append(out, s)
		}
	}
	return out
}

func douyinQualities(bitRate []interface{}) []*Quality {
	byRes := map[string]*Quality{}
	for _, item := range bitRate {
		br := asObj(item)
		if br == nil {
			continue
		}
		play := asObj(br["play_addr"])
		if play == nil {
			continue
		}
		urls := allURLs(play["url_list"])
		if len(urls) == 0 {
			continue
		}
		w, h := int(asInt(play["width"])), int(asInt(play["height"]))
		h265 := asInt(br["is_h265"]) == 1 || asInt(br["is_bytevc1"]) == 1
		q := &Quality{Label: labelFor(w, h), Width: w, Height: h,
			Bitrate: asInt(br["bit_rate"]), SizeBytes: asInt(play["data_size"]),
			H265: h265, URLs: urls}
		key := fmt.Sprintf("%dx%d", w, h)
		existing := byRes[key]
		if existing == nil || (existing.H265 && !q.H265) ||
			(existing.H265 == q.H265 && q.Bitrate > existing.Bitrate) {
			byRes[key] = q
		}
	}
	var out []*Quality
	for _, q := range byRes {
		out = append(out, q)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].Width*out[i].Height > out[j].Width*out[j].Height
	})
	return out
}

// ---------- 快手 ----------

func parseKuaishou(input string) (*VideoInfo, error) {
	u := extractURL(input)
	if u == "" {
		return nil, fmt.Errorf("没找到快手链接")
	}
	photoID := kuaishouPhotoID(u)
	if photoID == "" {
		current := u
		client := &http.Client{Timeout: 20 * time.Second,
			CheckRedirect: func(req *http.Request, via []*http.Request) error {
				return http.ErrUseLastResponse
			}}
		for hop := 0; hop < 6 && photoID == ""; hop++ {
			req, _ := http.NewRequest("GET", current, nil)
			req.Header.Set("User-Agent", uaIOS)
			resp, err := client.Do(req)
			if err != nil {
				break
			}
			loc := resp.Header.Get("Location")
			resp.Body.Close()
			if loc == "" {
				break
			}
			photoID = kuaishouPhotoID(loc)
			if parsed, err := url.Parse(current); err == nil {
				if ref, err := url.Parse(loc); err == nil {
					current = parsed.ResolveReference(ref).String()
				}
			}
		}
	}
	if photoID == "" {
		return nil, fmt.Errorf("没从链接里认出快手作品 ID")
	}
	page := "https://v.m.chenzhongtech.com/fw/photo/" + photoID +
		"?cc=share_copylink&photoId=" + photoID
	body, code, _, err := httpGet(page, uaIOS, nil, nil)
	if err != nil || code != 200 {
		return nil, fmt.Errorf("快手页面请求失败（HTTP %d）", code)
	}
	state := extractStateJSON(body, "INIT_STATE")
	if state == nil {
		return nil, fmt.Errorf("快手页面没返回作品数据")
	}
	photo := findKuaishouPhoto(state)
	if photo == nil {
		return nil, fmt.Errorf("没拿到这个作品（可能已删除）")
	}
	return kuaishouInfo(photo)
}

func kuaishouPhotoID(u string) string {
	if m := regexp.MustCompile(`/(?:short-video|fw/photo|fw/long-video|photo|video)/([A-Za-z0-9_-]{6,})`).FindStringSubmatch(u); m != nil {
		return m[1]
	}
	if m := regexp.MustCompile(`[?&]photoId=([A-Za-z0-9_-]{6,})`).FindStringSubmatch(u); m != nil {
		return m[1]
	}
	return ""
}

func findKuaishouPhoto(node interface{}) obj {
	switch v := node.(type) {
	case map[string]interface{}:
		if _, ok := v["mainMvUrls"]; ok {
			return v
		}
		if _, ok := v["photoType"]; ok {
			return v
		}
		for _, child := range v {
			if r := findKuaishouPhoto(child); r != nil {
				return r
			}
		}
	case []interface{}:
		for _, child := range v {
			if r := findKuaishouPhoto(child); r != nil {
				return r
			}
		}
	}
	return nil
}

func kuaishouInfo(photo obj) (*VideoInfo, error) {
	info := &VideoInfo{Platform: "kuaishou", PlatformLabel: "快手",
		Title: strings.TrimSpace(asStr(photo["caption"])),
		Author: asStr(photo["userName"]), DurationMs: asInt(photo["duration"]),
		DownloadUA: uaIOS}
	for _, item := range asArr(photo["coverUrls"]) {
		if c := asObj(item); c != nil && info.CoverURL == "" {
			info.CoverURL = asStr(c["url"])
		}
	}
	// 分档
	byRes := map[string]*Quality{}
	if manifest := asObj(photo["manifest"]); manifest != nil {
		for _, setItem := range asArr(manifest["adaptationSet"]) {
			set := asObj(setItem)
			if set == nil {
				continue
			}
			for _, repItem := range asArr(set["representation"]) {
				rep := asObj(repItem)
				if rep == nil {
					continue
				}
				repURL := asStr(rep["url"])
				if !strings.HasPrefix(repURL, "http") {
					continue
				}
				w, h := int(asInt(rep["width"])), int(asInt(rep["height"]))
				avgKbps := asInt(rep["avgBitrate"])
				q := &Quality{Width: w, Height: h, Bitrate: avgKbps * 1000,
					URLs: []string{repURL}}
				if w > 0 && h > 0 {
					q.Label = labelFor(w, h)
				} else {
					q.Label = "默认画质"
				}
				if avgKbps > 0 && info.DurationMs > 0 {
					q.SizeBytes = avgKbps * 1000 / 8 * info.DurationMs / 1000
				}
				codecs := asStr(rep["codecs"])
				q.H265 = strings.Contains(codecs, "265") || strings.Contains(codecs, "hevc")
				for _, b := range asArr(rep["backupUrl"]) {
					if s := asStr(b); strings.HasPrefix(s, "http") {
						q.URLs = append(q.URLs, s)
					}
				}
				key := fmt.Sprintf("%dx%d", w, h)
				if existing := byRes[key]; existing == nil || q.Bitrate > existing.Bitrate {
					byRes[key] = q
				}
			}
		}
	}
	for _, q := range byRes {
		info.Qualities = append(info.Qualities, q)
	}
	if len(info.Qualities) == 0 {
		q := &Quality{Label: "默认画质", Width: int(asInt(photo["width"])),
			Height: int(asInt(photo["height"]))}
		if q.Width > 0 && q.Height > 0 {
			q.Label = labelFor(q.Width, q.Height)
		}
		for _, item := range asArr(photo["mainMvUrls"]) {
			if e := asObj(item); e != nil {
				if s := asStr(e["url"]); strings.HasPrefix(s, "http") {
					q.URLs = append(q.URLs, s)
				}
			}
		}
		if len(q.URLs) > 0 {
			info.Qualities = append(info.Qualities, q)
		}
	}
	sort.Slice(info.Qualities, func(i, j int) bool {
		return info.Qualities[i].Width*info.Qualities[i].Height >
			info.Qualities[j].Width*info.Qualities[j].Height
	})

	photoType := asStr(photo["photoType"])
	pictureWork := strings.Contains(photoType, "PICTURE") || strings.Contains(photoType, "ATLAS")
	// 一张图配乐：VIDEO 但码率只有音频量级
	if !pictureWork && photoType == "VIDEO" && len(info.Qualities) > 0 {
		var maxBitrate int64
		for _, q := range info.Qualities {
			if q.Bitrate > maxBitrate {
				maxBitrate = q.Bitrate
			}
		}
		if maxBitrate > 0 && maxBitrate < 300000 {
			pictureWork = true
		}
	}
	if pictureWork {
		info.ImageURLs = dedupeImages(kuaishouImages(photo))
		if len(info.ImageURLs) > 0 {
			info.Qualities = nil
			info.HasPostImages = true
		}
	}
	if len(info.Qualities) == 0 && len(info.ImageURLs) == 0 {
		return nil, fmt.Errorf("没返回可下载的视频或图片")
	}
	return info, nil
}

func kuaishouImages(photo obj) []string {
	var images []string
	if ext := asObj(photo["ext_params"]); ext != nil {
		if atlas := asObj(ext["atlas"]); atlas != nil {
			list := asArr(atlas["list"])
			cdn := asArr(atlas["cdn"])
			host := ""
			if len(cdn) > 0 {
				host = asStr(cdn[0])
			}
			for _, item := range list {
				path := asStr(item)
				if strings.HasPrefix(path, "http") {
					images = append(images, path)
				} else if strings.HasPrefix(path, "/") && host != "" {
					images = append(images, "https://"+host+path)
				}
			}
			if len(images) > 0 {
				return images
			}
		}
		collectImageURLs(ext["atlas"], &images)
		collectImageURLs(ext["single"], &images)
		if len(images) > 0 {
			return images
		}
	}
	for _, field := range []string{"atlas", "images", "imageUrls", "photoUrls", "coverUrls"} {
		collectImageURLs(photo[field], &images)
		if len(images) > 0 {
			break
		}
	}
	return images
}

func collectImageURLs(node interface{}, out *[]string) {
	switch v := node.(type) {
	case map[string]interface{}:
		if u := asStr(v["url"]); strings.HasPrefix(u, "http") &&
			(strings.Contains(u, ".jpg") || strings.Contains(u, ".png") ||
				strings.Contains(u, ".webp") || strings.Contains(u, "image")) {
			*out = append(*out, u)
		}
		for _, child := range v {
			collectImageURLs(child, out)
		}
	case []interface{}:
		for _, child := range v {
			collectImageURLs(child, out)
		}
	case string:
		if strings.HasPrefix(v, "http") &&
			(strings.Contains(v, ".jpg") || strings.Contains(v, ".png") ||
				strings.Contains(v, ".webp")) {
			*out = append(*out, v)
		}
	}
}

func dedupeImages(urls []string) []string {
	var out []string
	seen := map[string]bool{}
	for _, u := range urls {
		key := u
		if m := regexp.MustCompile(`clientCacheKey=([^&]+)`).FindStringSubmatch(u); m != nil {
			key = m[1]
		} else if slash := strings.LastIndex(u, "/"); slash >= 0 {
			key = u[slash+1:]
			if q := strings.Index(key, "?"); q >= 0 {
				key = key[:q]
			}
		}
		if !seen[key] {
			seen[key] = true
			out = append(out, u)
		}
	}
	return out
}

// ---------- TikTok ----------

func parseTikTok(input string) (*VideoInfo, error) {
	u := extractURL(input)
	if u == "" {
		return nil, fmt.Errorf("没找到 TikTok 链接")
	}
	id := tiktokID(u)
	if id == "" {
		current := u
		client := &http.Client{Timeout: 20 * time.Second,
			CheckRedirect: func(req *http.Request, via []*http.Request) error {
				return http.ErrUseLastResponse
			}}
		for hop := 0; hop < 6 && id == ""; hop++ {
			req, _ := http.NewRequest("GET", current, nil)
			req.Header.Set("User-Agent", uaDesktop)
			resp, err := client.Do(req)
			if err != nil {
				break
			}
			loc := resp.Header.Get("Location")
			resp.Body.Close()
			if loc == "" {
				break
			}
			id = tiktokID(loc)
			if parsed, err := url.Parse(current); err == nil {
				if ref, err := url.Parse(loc); err == nil {
					current = parsed.ResolveReference(ref).String()
				}
			}
		}
	}
	if id == "" {
		return nil, fmt.Errorf("没从链接里认出 TikTok 作品 ID")
	}
	cookies := map[string]string{}
	body, code, _, err := httpGet("https://www.tiktok.com/@i/video/"+id, uaDesktop, nil, cookies)
	if err != nil || code != 200 {
		return nil, fmt.Errorf("TikTok 页面请求失败（HTTP %d），需要能访问 TikTok 的网络", code)
	}
	state := extractStateJSON(body, "__UNIVERSAL_DATA_FOR_REHYDRATION__")
	if state == nil {
		return nil, fmt.Errorf("TikTok 页面没返回作品数据")
	}
	scope := asObj(state["__DEFAULT_SCOPE__"])
	detail := asObj(scope["webapp.video-detail"])
	if detail == nil || asInt(detail["statusCode"]) != 0 {
		return nil, fmt.Errorf("作品不存在、私密或地区不可见")
	}
	itemInfo := asObj(detail["itemInfo"])
	item := asObj(itemInfo["itemStruct"])
	if item == nil {
		return nil, fmt.Errorf("没拿到这个作品")
	}
	info := &VideoInfo{Platform: "tiktok", PlatformLabel: "TikTok",
		Title: strings.TrimSpace(asStr(item["desc"])), DownloadUA: uaDesktop,
		DownloadReferer: "https://www.tiktok.com/"}
	if author := asObj(item["author"]); author != nil {
		info.Author = asStr(author["nickname"])
		if info.Author == "" {
			info.Author = asStr(author["uniqueId"])
		}
	}
	var cookieParts []string
	for k, v := range cookies {
		cookieParts = append(cookieParts, k+"="+v)
	}
	info.DownloadCookie = strings.Join(cookieParts, "; ")

	if video := asObj(item["video"]); video != nil {
		info.DurationMs = asInt(video["duration"]) * 1000
		info.CoverURL = asStr(video["cover"])
		byRes := map[string]*Quality{}
		for _, item2 := range asArr(video["bitrateInfo"]) {
			br := asObj(item2)
			if br == nil {
				continue
			}
			play := asObj(br["PlayAddr"])
			if play == nil {
				continue
			}
			urls := allURLs(play["UrlList"])
			if len(urls) == 0 {
				continue
			}
			w, h := int(asInt(play["Width"])), int(asInt(play["Height"]))
			q := &Quality{Label: labelFor(w, h), Width: w, Height: h,
				Bitrate: asInt(br["Bitrate"]), SizeBytes: asInt(play["DataSize"]),
				H265: strings.Contains(strings.ToLower(asStr(br["CodecType"])), "265"),
				URLs: urls}
			key := fmt.Sprintf("%dx%d", w, h)
			if existing := byRes[key]; existing == nil || q.Bitrate > existing.Bitrate {
				byRes[key] = q
			}
		}
		for _, q := range byRes {
			info.Qualities = append(info.Qualities, q)
		}
		if len(info.Qualities) == 0 {
			if play := asStr(video["playAddr"]); strings.HasPrefix(play, "http") {
				w, h := int(asInt(video["width"])), int(asInt(video["height"]))
				info.Qualities = append(info.Qualities, &Quality{
					Label: labelFor(w, h), Width: w, Height: h,
					SizeBytes: asInt(video["size"]), Bitrate: asInt(video["bitrate"]),
					URLs: []string{play}})
			}
		}
	}
	sort.Slice(info.Qualities, func(i, j int) bool {
		return info.Qualities[i].Width*info.Qualities[i].Height >
			info.Qualities[j].Width*info.Qualities[j].Height
	})
	if imagePost := asObj(item["imagePost"]); imagePost != nil {
		for _, imgItem := range asArr(imagePost["images"]) {
			img := asObj(imgItem)
			if img == nil {
				continue
			}
			if imageURL := asObj(img["imageURL"]); imageURL != nil {
				if urls := allURLs(imageURL["urlList"]); len(urls) > 0 {
					info.ImageURLs = append(info.ImageURLs, urls[0])
					info.HasPostImages = true
				}
			}
		}
		if len(info.ImageURLs) > 0 {
			info.Qualities = nil // 图文只存图片
		}
	}
	if len(info.Qualities) == 0 && len(info.ImageURLs) == 0 {
		return nil, fmt.Errorf("没返回可下载的视频或图片")
	}
	return info, nil
}

func tiktokID(u string) string {
	if m := regexp.MustCompile(`/(?:video|photo|embed)/(\d{10,25})`).FindStringSubmatch(u); m != nil {
		return m[1]
	}
	if m := regexp.MustCompile(`/v/(\d{10,25})`).FindStringSubmatch(u); m != nil {
		return m[1]
	}
	return ""
}

// ---------- 小红书 ----------

func parseXiaohongshu(input string) (*VideoInfo, error) {
	u := extractURL(input)
	if u == "" {
		return nil, fmt.Errorf("没找到小红书链接")
	}
	cookies := map[string]string{}
	finalURL := u
	client := &http.Client{Timeout: 20 * time.Second,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		}}
	for hop := 0; hop < 8; hop++ {
		req, _ := http.NewRequest("GET", finalURL, nil)
		req.Header.Set("User-Agent", uaDesktop)
		resp, err := client.Do(req)
		if err != nil {
			break
		}
		collectCookies(resp.Header, cookies)
		loc := resp.Header.Get("Location")
		resp.Body.Close()
		if resp.StatusCode < 300 || resp.StatusCode >= 400 || loc == "" {
			break
		}
		if parsed, err := url.Parse(finalURL); err == nil {
			if ref, err := url.Parse(loc); err == nil {
				finalURL = parsed.ResolveReference(ref).String()
			}
		}
		if regexp.MustCompile(`(?i)(?:explore|discovery/item)/[0-9a-f]{24}`).MatchString(finalURL) {
			break
		}
	}
	m := regexp.MustCompile(`(?i)(?:explore|discovery/item)/([0-9a-f]{24})`).FindStringSubmatch(finalURL)
	if m == nil {
		return nil, fmt.Errorf("没从链接里认出笔记 ID")
	}
	noteID := m[1]
	query := ""
	if idx := strings.Index(finalURL, "?"); idx >= 0 {
		query = finalURL[idx:]
	}
	var lastErr error
	for _, attempt := range [][2]string{
		{"/discovery/item/", uaIOS}, {"/explore/", uaIOS},
		{"/explore/", uaDesktop}, {"/discovery/item/", uaDesktop},
	} {
		body, code, _, err := httpGet(
			"https://www.xiaohongshu.com"+attempt[0]+noteID+query, attempt[1], nil, cookies)
		if err != nil || code != 200 {
			lastErr = fmt.Errorf("小红书页面返回 %d", code)
			continue
		}
		note := xhsNoteFromHTML(body, noteID)
		if note == nil {
			lastErr = fmt.Errorf("没拿到这条笔记（可能已删除或仅自己可见）")
			continue
		}
		return xhsInfo(note, noteID)
	}
	return nil, lastErr
}

func xhsNoteFromHTML(html, noteID string) obj {
	state := extractStateJSON(html, "__INITIAL_STATE__")
	if state == nil {
		return nil
	}
	if noteData := asObj(state["noteData"]); noteData != nil {
		if data := asObj(noteData["data"]); data != nil {
			if note := asObj(data["noteData"]); note != nil && len(note) > 0 {
				return note
			}
		}
	}
	if note := asObj(state["note"]); note != nil {
		if noteMap := asObj(note["noteDetailMap"]); noteMap != nil {
			entry := asObj(noteMap[noteID])
			if entry == nil {
				for _, v := range noteMap {
					entry = asObj(v)
					break
				}
			}
			if entry != nil {
				if n := asObj(entry["note"]); n != nil {
					return n
				}
				return entry
			}
		}
	}
	return nil
}

func xhsInfo(note obj, noteID string) (*VideoInfo, error) {
	info := &VideoInfo{Platform: "xiaohongshu", PlatformLabel: "小红书",
		Title: asStr(note["title"]), DownloadUA: uaDesktop,
		DownloadReferer: "https://www.xiaohongshu.com/"}
	if info.Title == "" {
		desc := strings.TrimSpace(asStr(note["desc"]))
		if len([]rune(desc)) > 40 {
			desc = string([]rune(desc)[:40])
		}
		info.Title = desc
	}
	if user := asObj(note["user"]); user != nil {
		info.Author = asStr(user["nickname"])
		if info.Author == "" {
			info.Author = asStr(user["nickName"])
		}
	}
	var images []string
	for _, item := range asArr(note["imageList"]) {
		img := asObj(item)
		if img == nil {
			continue
		}
		best := ""
		for _, sceneItem := range asArr(img["infoList"]) {
			scene := asObj(sceneItem)
			if scene == nil {
				continue
			}
			u := asStr(scene["url"])
			if u == "" {
				continue
			}
			if asStr(scene["imageScene"]) == "WB_DFT" {
				best = u
				break
			}
			if best == "" {
				best = u
			}
		}
		if best == "" {
			best = asStr(img["urlDefault"])
		}
		if best == "" {
			best = asStr(img["url"])
		}
		if best != "" {
			images = append(images, xhsNoWatermark(img, best))
		}
	}
	if len(images) > 0 {
		info.CoverURL = images[0]
	}
	if video := asObj(note["video"]); video != nil {
		if capa := asObj(video["capa"]); capa != nil {
			info.DurationMs = asInt(capa["duration"]) * 1000
		}
		if media := asObj(video["media"]); media != nil {
			if stream := asObj(media["stream"]); stream != nil {
				byShort := map[int]*Quality{}
				for _, codec := range []string{"h264", "h265"} {
					for _, item := range asArr(stream[codec]) {
						s := asObj(item)
						if s == nil {
							continue
						}
						master := asStr(s["masterUrl"])
						if master == "" {
							continue
						}
						w, h := int(asInt(s["width"])), int(asInt(s["height"]))
						short := w
						if h < short {
							short = h
						}
						if existing := byShort[short]; existing != nil && !existing.H265 {
							continue
						}
						q := &Quality{Label: fmt.Sprintf("%dP", short), Width: w, Height: h,
							Bitrate: asInt(s["videoBitrate"]), SizeBytes: asInt(s["size"]),
							H265: codec == "h265", URLs: []string{toHTTPS(master)}}
						for _, b := range asArr(s["backupUrls"]) {
							if bs := asStr(b); bs != "" {
								q.URLs = append(q.URLs, toHTTPS(bs))
							}
						}
						byShort[short] = q
					}
				}
				for _, q := range byShort {
					info.Qualities = append(info.Qualities, q)
				}
				sort.Slice(info.Qualities, func(i, j int) bool {
					a := info.Qualities[i]
					b := info.Qualities[j]
					as := a.Width
					if a.Height < as {
						as = a.Height
					}
					bs := b.Width
					if b.Height < bs {
						bs = b.Height
					}
					return as > bs
				})
			}
		}
	}
	info.ImageURLs = images
	info.HasPostImages = len(images) > 1 || asStr(note["type"]) != "video"
	if info.HasPostImages && len(images) > 0 {
		info.Qualities = nil // 图文只存图片
	}
	if len(info.Qualities) == 0 && len(info.ImageURLs) == 0 {
		return nil, fmt.Errorf("没返回可下载的视频或图片")
	}
	return info, nil
}

func xhsNoWatermark(img obj, rawurl string) string {
	fileID := asStr(img["fileId"])
	if fileID == "" {
		if m := regexp.MustCompile(`xhscdn\.com/\d+/[^/]+/(.+?)!`).FindStringSubmatch(rawurl); m != nil {
			fileID = m[1]
		}
	}
	if fileID != "" {
		return "https://ci.xiaohongshu.com/" + fileID + "?imageView2/2/w/0/format/jpg"
	}
	return toHTTPS(rawurl)
}

func toHTTPS(u string) string {
	if strings.HasPrefix(u, "http://") {
		return "https://" + u[7:]
	}
	return u
}

// ---------- 页面状态 JSON 提取 ----------

func extractStateJSON(html, marker string) obj {
	idx := strings.Index(html, marker)
	if idx < 0 {
		return nil
	}
	start := strings.Index(html[idx:], "{")
	if start < 0 {
		return nil
	}
	raw := html[idx+start:]
	raw = regexp.MustCompile(`([:\[,])undefined([,}\]])`).ReplaceAllString(raw, "${1}null${2}")
	raw = regexp.MustCompile(`new Set\(\[(.*?)\]\)`).ReplaceAllString(raw, "[$1]")
	dec := json.NewDecoder(strings.NewReader(raw))
	var state obj
	if err := dec.Decode(&state); err != nil {
		return nil
	}
	return state
}
