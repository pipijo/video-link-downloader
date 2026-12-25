import com.mf.douyindl.DouyinParser;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** JVM 实测：真实请求抖音，验证解析/画质分组/备用路线/直链可下载。 */
public class ParserTest {
static int failures = 0;

static void check(String name, boolean ok, String detail) {
System.out.println((ok? "PASS ": "FAIL ") + name + " | " + detail);
if (!ok) failures++;
}

public static void main(String[] args) throws Exception {
// 1) 整段分享文案（广告类作品，分享页 play_addr 是死链的那种）
String shareText = "2.30 复制打开抖音，看看全新涂鸦海洋风格模拟经营，今日上线！ https://v.douyin.com/a_uxfajWG1U/ 复制此链接，打开Dou音搜索，直接观看视频！";
DouyinParser.VideoInfo info = DouyinParser.parse(shareText);
check("分享文案解析", info.awemeId.equals("7717138960216034570"), info.awemeId);
check("标题/作者",!info.title.isEmpty() && info.author.equals("疯狂水世界"),
info.title + " / " + info.author);
check("时长毫秒", info.durationMs > 100000, info.durationMs + "ms = "
+ DouyinParser.formatDuration(info.durationMs));
check("画质档位>=3", info.qualities.size() >= 3, info.qualities.size() + " 档");
for (DouyinParser.Quality q: info.qualities) System.out.println(" 画质: " + q.describe());
check("最高档1080P", info.qualities.get(0).label.equals("1080P"),
info.qualities.get(0).describe());
check("封面", info.coverUrl.startsWith("http"), info.coverUrl.substring(0, 60));

// 2) 直链 Range 探测：能下、是 mp4
String url = info.qualities.get(0).urls.get(0);
HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
conn.setRequestProperty("Referer", "https://www.douyin.com/");
conn.setRequestProperty("Range", "bytes=0-1023");
int code = conn.getResponseCode();
InputStream in = conn.getInputStream();
byte[] head = in.readAllBytes();
in.close();
String ftyp = head.length > 8? new String(head, 4, 4): "";
check("直链可下载(mp4)", (code == 200 || code == 206) && ftyp.equals("ftyp"),
"HTTP " + code + " box=" + ftyp + " total=" + conn.getHeaderField("Content-Range"));

// 3) 竖屏普通作品长链
DouyinParser.VideoInfo info2 = DouyinParser.parse("https://www.douyin.com/video/7652965784625268883");
check("竖屏作品", info2.qualities.size() >= 3 && info2.qualities.get(0).width == 1080
&& info2.qualities.get(0).height == 1920,
info2.title + " | " + info2.qualities.get(0).describe());
for (DouyinParser.Quality q: info2.qualities) System.out.println(" 画质: " + q.describe());

// 4) 备用路线：分享页 SSR 单独跑
try {
DouyinParser.VideoInfo fb = DouyinParser.fetchSharePage("7652965784625268883");
check("备用路线(分享页)",!fb.qualities.isEmpty(),
fb.title + " | " + fb.qualities.size() + " 档 | "
+ (fb.qualities.isEmpty()? "-": fb.qualities.get(0).describe()));
for (DouyinParser.Quality q: fb.qualities) System.out.println(" 备用画质: " + q.describe());
} catch (Exception e) {
check("备用路线(分享页)", false, e.getMessage());
}

// 5) 错误输入
try {
DouyinParser.parse("这不是链接");
check("错误输入报错", false, "没抛异常");
} catch (DouyinParser.ParseException e) {
check("错误输入报错", true, e.getMessage());
}

System.out.println(failures == 0? "ALL_PASS": "FAILURES=" + failures);
System.exit(failures == 0? 0: 1);
}
}
