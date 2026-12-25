# 视频链接下载 Windows 版

Go + lxn/walk 原生窗口，交叉编译单文件 exe（约 9MB），
功能与安卓版一致：抖音/快手/TikTok/小红书，选画质下载，
图文保存全部图片（一张图配乐的快手作品按图片），
保存到「下载」文件夹下按平台分的文件夹。

- 构建：`GOOS=windows GOARCH=amd64 go build -ldflags="-H windowsgui -s -w"`
- 图标/清单：rsrc 生成 rsrc.syso（icon.ico + app.manifest）
- 解析器 parsers.go 与安卓版同路线；parsers_test.go 为真实链接 live 测试
- 2026-12-14 v3.6 首版：五条真实链接解析实测通过（小红书图文 9 张、
  快手图集 31 张、快手视频 720P、快手单图配乐 1 张、抖音图文），
  exe 为 PE32+ GUI x86-64。未在真实 Windows 上运行验证。
- 2026-12-15 v4.1 Windows 界面重做：WebView2 网页式深色界面
  （大按钮、卡片、画质列表点选、进度条），解析完直接在窗口内
  播放预览（优先 H.264 中低档，H.265 浏览器多半播不了），
  图文显示图片墙点开放大，下载完可打开文件夹。
  抖音预览直链实测 206 video/mp4；未在真实 Windows 上运行验证
  （需系统带 WebView2 运行时，Win10/11 一般自带）。
- 2026-12-15 v4.1–v5.0 快速迭代（用户真机/Windows 逐项反馈）：
  v4.1 WebView2 深色界面+窗口内预览；v4.2 窗口/任务栏图标补上、
  桌面图标去白边；v4.3 预览改本地转发（直链被平台拦）；
  v4.4「粘贴剪贴板」改 Win32 读系统剪贴板；
  v4.5 预览改先下最低 H.264 档到临时文件本地播；
  v4.6 界面与预览同走本地服务器（同源）；
  v4.7 预览逐个试备用地址并在界面显示失败原因；
  v4.8 加可修改默认保存地址（存 %AppData%\VideoLinkDownload\config.json，
  仍按平台分文件夹）；v4.9 解析不等预览的优化被用户要求回退
  （用户说的是文件夹选择弹窗慢，不是解析慢）；
  v5.0 解析/预览恢复 v4.8 样子，文件夹选择换 Windows 原生
  SHBrowseForFolder 对话框。现行 exe 为 v5.0
  （~/workspace/your_files/video-downloader-windows/视频链接下载v5.0.exe）。
  注意：预览在 v4.1–v4.7 多次被用户反馈不能播/播放器不见，
  v4.7 之后用户未再反馈预览是否恢复，v5.0 预览状态未确认，
  不要说已修好；等用户试 v5.0 后以界面失败原因为准定位。
  下次改预览时留意：/preview-file 地址每次相同，WebView2 可能缓存
  旧预览/旧失败响应，应加时间戳参数并在设 src 后调用 player.load()；
  downloadPreview 的 targets 有重复地址，失败时会重复重试拖慢解析，
  应去重。以上为代码审查发现，未实测、未交付新版。

注：仓库未含 icon.ico / rsrc.syso（二进制），克隆构建前需自备 icon.ico
放在本目录，并用 rsrc 生成 rsrc.syso（见上）。
