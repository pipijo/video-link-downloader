# 抖音链接下载（安卓 App）

粘贴抖音分享文案/链接 → 解析 → 选画质 → 下载到相册。

## 功能
- 输入整段分享文案、短链（v.douyin.com）、长链（douyin.com/video/…）、纯作品 ID 都行
- 打开 App 时剪贴板里有抖音链接会自动填入并解析；也支持从其他 App 分享进来
- 解析出封面、标题、作者、时长
- 画质选择：按分辨率分组（1080P/720P/576P/540P…，以作品实际档位为准），
  每档标真实分辨率、文件大小、码率、编码（同分辨率优先 H.264 兼容版）
- 下载到内部存储 Download/DouyinDownload，带进度/速度/取消，失败自动换 CDN 地址重试
- 图文作品可一键下载全部图片到 Download/DouyinDownload
- 下载记录（最近 20 条）

## 解析原理
1. 短链逐跳跟随 302，从 Location 抠 aweme_id
2. 主路线：`www.douyin.com/aweme/v1/web/aweme/detail/`（open.douyin.com 上下文，
   无需登录/Cookie），取 `video.bit_rate` 分档直链
3. 备用路线：iesdouyin 分享页 SSR（匿名 ttwid + `window._ROUTER_DATA`），
   无 bit_rate 时按 ratio 阶梯探测 `aweme/v1/play` 端点并按大小去重

只支持公开作品；私密/好友可见/已删除/直播不支持。
解析依赖抖音公开页面结构，抖音改版后可能失效，需要更新解析代码。

## 构建
手工构建（无 Gradle）：`./build.sh`，产物
`~/workspace/your_files/douyin-downloader/视频链接下载v2.8.apk`。
minSdk 29（Android 10+，用 MediaStore 存相册，无需存储权限）。

## 测试
- `tests/com/mf/douyindl/FixtureTest.java`：用真实抓回的详情 JSON 离线验证解析/画质分组
- `tests/ParserTest.java`：直连抖音的端到端实测（需能直连外网的环境）
- 2026-12-14 实测：两个真实作品详情接口 200、画质分组正确、1080P 直链 Range 探测 206
- 2026-12-14 备用路线补测（v1.1 修复）：真实分享页 _ROUTER_DATA 可解析，但 bit_rate 为 null、
  play_addr 只有一条 playwm 带水印默认地址；原代码会拿它当唯一画质、不触发阶梯探测，已改为
  无分档时必探测 play 端点。阶梯实测 1080/720/540 三档可下（206），360 不存在时回退到
  1080 文件，去重规则已按此修正（连续同文件取小标签、隔档重复丢弃）并加单元测试
- 未做真机实测，待用户在 REDMI 上安装反馈

- 2026-12-14 v1.2 修复真机反馈「显示下载成功但文件管理找不到」：保存位置从 Movies 相册集合改为
  Download/DouyinDownload 下载集合；下载后回查校验（文件记录存在、实际字节数与写入一致、
  IS_PENDING 已清除）并校验 MP4 文件头，校验不过报错不假报成功；成功提示给出准确路径和大小

- 2026-12-14 v2.0 四平台：App 改名「视频链接下载」，自动识别平台。
  快手走 H5 分享页 INIT_STATE manifest 分档（备用 GraphQL），TikTok 走作品页
  universal data bitrateInfo 分档且下载带页面 Cookie，YouTube 走 InnerTube
  ANDROID_VR 直链分档（H.264+AAC，最高 1080P，高清音视频分离自动合并音轨）。
  保存按平台分文件夹 Download/{Douyin,Kuaishou,TikTok,YouTube}Download。
  四平台真实数据 fixture 测试全过；快手/TikTok/YouTube 直链 Range 探测 206。
  TikTok/YouTube 需能访问对应平台的网络；YouTube 触发登录验证时会明确报错。
- 2026-12-14 v2.1 修复 YouTube 解析 LOGIN_REQUIRED：请求前先从 sw.js_data 拿
  visitorData 带上（实测用户截图视频 AKX2-JfiG7A 带上后 OK、27 条直链），
  ANDROID/IOS 客户端作备用依次尝试；解析开始时清掉旧结果卡片。
  APK 文件名改为「视频链接下载.apk」（显示名带 .apk 后缀）。
- 2026-12-14 v2.2: 用户 VPN 节点被 YouTube 严查，visitorData 仍 LOGIN_REQUIRED；
  加「登录 YouTube」WebView 登录，Cookie+SAPISIDHASH 带登录状态解析。
- 2026-12-14 v2.3 界面副标题显示版本号，APK 文件名带版本号。
- 2026-12-14 v2.4 按用户要求去掉全部 YouTube 相关（解析/登录/合并音轨），
  只保留抖音/快手/TikTok。
- 2026-12-14 v2.5 加哔哩哔哩：buvid Cookie + view/playurl fnval=1 单文件直链，
  未登录最高 720P；实测 TV 接口 -400、WBI 签名仍封顶，绕不过登录拿 1080P。
  支持 BV/av/b23.tv/多P，番剧不支持，存 Download/BilibiliDownload。
- 2026-12-14 v2.6 番剧支持：bili2233.cn/ep、bangumi/play/ep|ss、b23.tv/ep；
  pgc 接口，会员集未登录只有 3 分钟试看（画质档标注），免费集完整版低画质。
- 2026-12-14 v2.7 B站登录入口（WebView，SESSDATA）+ DASH 高清档（1080P/4K，
  音视频分离下载后 MediaMuxer 合并）。不绕付费墙：高清/会员完整版以用户
  自己账号权益为准。登录后真机效果待用户验证（合并音轨未真机测）。
- 2026-12-14 补测发现 v2.6 普通 B站视频画质可能重复：未登录时
  accept_quality 含 80(1080P) 但实际只返回 64(720P) 的视频（如 BV1xx411c7mD
  实测 accept=[80,64,16]、qn=80 返回 quality=64），旧代码按请求 qn 入表，
  画质列表会出现两个相同的 720P（下载本身不受影响）。修复已写进源码
  （按实际 quality 入表 + infoFromJson 同档去重，FixtureTest 加「B站画质去重」
  回归，ALL_PASS）。
- 2026-12-14 v2.8 按用户要求回退全部 v2.7 登录/DASH：删「登录哔哩哔哩」
  按钮、WebView 登录、CookieManager 读取与登录 Cookie 合并（保留 buvid
  Cookie），删 DASH 高清档与音轨合并下载（addDashQualities、audioUrl、
  MediaMuxer），回到 v2.6 行为（抖音/快手/TikTok/B站普通+番剧，无
  YouTube、无任何登录入口，B站最高 720P、番剧会员集试看标注保留）；
  保留上面重复 720P 去重修复。versionCode 11→12（装过 v2.7 也能覆盖
  安装），versionName 2.8，APK「视频链接下载v2.8.apk」。fixture 测试
  ALL_PASS（含「B站画质去重」），apksigner verify 通过，包内无
  passport.bilibili.com/SESSDATA/登录哔哩哔哩 等登录字符串。未真机实测。
  附带修复 build.sh：加 UTF-8 locale，否则 POSIX locale 下 apksigner
  会把中文 APK 文件名写成问号。
- 2026-12-14 v2.9 加小红书 + 换用户给的下载箭头图标：xhslink 短链/
  explore 长链/rednote 链接，桌面版笔记页 SSR __INITIAL_STATE__ 解析
  （清洗 undefined/new Set），视频 stream 分档同分辨率优先 H.264、
  图文下全部图片，存 Download/XiaohongshuDownload。实测真实视频笔记
  解析 720P 带 3 个 CDN 地址、直链 Range 206、Java 端到端 live 解析通；
  图文未用真实笔记验证。图标用用户图裁白边生成五档 mipmap。
  versionCode 13，APK「视频链接下载v2.9.apk」，签名校验通过，未真机实测。
- 2026-12-14 v3.0：①按用户要求去掉哔哩哔哩全部字样与功能（删
  BilibiliParser、平台识别、Manifest 域名，包内 strings 无「哔哩哔哩」）。
  ②小红书真机拿不到：App 分享短链还有 xhslink.cn 域名此前没认，
  已补识别+Manifest；解析保留跳转完整参数（含 xsec_token），直连拿不到
  时先访问发现页建立会话带 Cookie 重试，explore/discovery 两路径都试。
  VM 网络当晚对小红书超时，未能复测 live。③图文作品：抖音/快手/TikTok/
  小红书解析出多张图片时显示「下载全部 N 张图片」按钮（与视频画质并存，
  点哪个下哪个），图片按顺序存平台文件夹，webp 正确后缀，失败张数会报。
  快手改始终提取图集、多图清掉封面假画质。versionCode 14，
  APK「视频链接下载v3.0.apk」，签名校验通过，未真机实测。
- 2026-12-14 v3.1 小红书改移动端页面优先：桌面页跳登录墙拿不到数据，
  移动 UA 的 discovery/item 页 noteData.data.noteData 有完整数据
  （user.nickName、imageList[].url、video.media.stream 同桌面结构）。
  用户给的图文短链实测解析 9 张图、图片直链 200；视频笔记实测 720P。
  抖音图文单图也显示图片按钮（hasPostImages 区分作品图与封面）。
  versionCode 15，APK「视频链接下载v3.1.apk」，签名校验通过，未真机实测。
- 2026-12-14 v3.2：小红书图片改无水印原图（fileId 拼
  ci.xiaohongshu.com 原图地址，实测无水印）；图文作品只保存图片、
  视频作品只保存视频（不再并存两个入口）；快手图集补
  ext_params.atlas/single、coverUrls、photoType 图片作品识别，
  TikTok 图文原本即只存图片。versionCode 16，
  APK「视频链接下载v3.2.apk」，签名校验通过，未真机实测；
  快手图集未用真实链接验证（VM 网络超时）。
- 2026-12-14 v3.3 修快手视频误判图文：VIDEO 作品 coverUrls 是封面
  多 CDN 地址，此前被当图集。改为图集只认 photoType
  （PICTURE/ATLAS），VIDEO 不提取图片。用户给的快手视频实测
  解析为 720P 视频。versionCode 17，APK「视频链接下载v3.3.apk」，
  签名校验通过，未真机实测。
- 2026-12-14 v3.4 快手图片按文件名/clientCacheKey 去重（同一张图
  多 CDN 不再算多张）。用户给的单图作品实为 VIDEO 类型，
  v3.3 起已解析为视频。versionCode 18，
  APK「视频链接下载v3.4.apk」，签名校验通过，未真机实测。
- 2026-12-14 v3.5 快手图集正确提取：ext_params.atlas.list 相对路径
  配 atlas.cdn 主机拼完整地址。用户给的壁纸图集实测 31 张、
  直链 206；视频样本仍解析为视频。versionCode 19，
  APK「视频链接下载v3.5.apk」，签名校验通过，未真机实测。
- 2026-12-14 v3.6 快手一张图配乐识别为图片：photoType=VIDEO 但
  视频码率 <300kbps（只有音频量级）按单图处理，存封面原图 1 张。
  三条样本实测：单图配乐=1 张图、真视频=720P、图集=31 张。
  versionCode 20，APK「视频链接下载v3.6.apk」，签名校验通过，
  未真机实测。
- 2026-12-14 v3.9 去掉下载记录（界面与保存逻辑全删），版本号显示保留。
  versionCode 23，APK「视频链接下载v3.9.apk」，签名校验通过，未真机实测。
- 2026-12-14 v4.0 界面版本号显示也去掉（文件名仍带版本号）。
  versionCode 24，APK「视频链接下载v4.0.apk」，签名校验通过，未真机实测。
