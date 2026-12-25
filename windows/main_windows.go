//go:build windows

package main

import (
	_ "embed"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"time"
	"unsafe"

	webview2 "github.com/jchv/go-webview2"
)

//go:embed ui.html
var uiHTML string

//go:embed icon.ico
var iconICO []byte

var (
	wv          webview2.WebView
	currentInfo *VideoInfo
	lastSaveDir string
	proxyAddr   string
)

type parseResult struct {
	Error         string   `json:"error,omitempty"`
	PlatformLabel string   `json:"platformLabel"`
	Title         string   `json:"title"`
	Author        string   `json:"author"`
	Cover         string   `json:"cover"`
	IsImages      bool     `json:"isImages"`
	Images        []string `json:"images"`
	Qualities     []string `json:"qualities"`
	Preview       string   `json:"preview"`
	PreviewError  string   `json:"previewError"`
}

func main() {
	startPreviewProxy()
	wv = webview2.New(false)
	if wv == nil {
		return
	}
	defer wv.Destroy()
	wv.SetTitle("视频链接下载")
	wv.SetSize(860, 820, webview2.HintNone)
	wv.Bind("goParse", func(input string) (string, error) {
		info, err := Parse(strings.TrimSpace(input))
		if err != nil {
			return toJSON(parseResult{Error: err.Error()}), nil
		}
		currentInfo = info
		res := parseResult{
			PlatformLabel: info.PlatformLabel, Title: info.Title,
			Author: info.Author, Cover: info.CoverURL,
			IsImages: info.HasPostImages && len(info.ImageURLs) > 0,
			Images:   info.ImageURLs,
		}
		for _, q := range info.Qualities {
			res.Qualities = append(res.Qualities, q.Describe())
		}
		if !res.IsImages {
			res.Preview, res.PreviewError = downloadPreview(info)
		}
		return toJSON(res), nil
	})
	wv.Bind("goDownload", func(selected int) (string, error) {
		if currentInfo == nil {
			return toJSON(map[string]string{"error": "先解析链接"}), nil
		}
		info := currentInfo
		var saved string
		var err error
		if info.HasPostImages && len(info.ImageURLs) > 0 {
			saved, err = downloadImages(info)
		} else if selected >= 0 && selected < len(info.Qualities) {
			saved, err = downloadVideo(info, info.Qualities[selected])
		} else {
			err = fmt.Errorf("没有可下载的画质")
		}
		if err != nil {
			return toJSON(map[string]string{"error": err.Error()}), nil
		}
		return toJSON(map[string]string{"path": saved}), nil
	})
	wv.Bind("goGetSaveDir", func() (string, error) {
		return loadSaveBase(), nil
	})
	wv.Bind("goPickSaveDir", func() (string, error) {
		dir := pickFolder()
		if dir != "" {
			saveSaveBase(dir)
			return dir, nil
		}
		return loadSaveBase(), nil
	})
	wv.Bind("goClipboard", func() (string, error) {
		return readClipboard(), nil
	})
	wv.Bind("goOpenFolder", func() error {
		if lastSaveDir != "" {
			exec.Command("explorer", lastSaveDir).Start()
		}
		return nil
	})
	if proxyAddr != "" {
		wv.Navigate("http://" + proxyAddr + "/")
	} else {
		wv.SetHtml(uiHTML)
	}
	setWindowIcon()
	wv.Run()
}

func toJSON(v interface{}) string {
	b, _ := json.Marshal(v)
	return string(b)
}

// 预览优先选能播的 H.264 中低档（H.265 浏览器多半播不了），
// 经本地代理转发（直链常被平台按 Referer/Cookie 拦）
func previewURL(info *VideoInfo) string {
	has := false
	for _, q := range info.Qualities {
		if len(q.URLs) > 0 {
			has = true
		}
	}
	if !has || proxyAddr == "" {
		return ""
	}
	return "http://" + proxyAddr + "/preview"
}

func startPreviewProxy() {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return
	}
	proxyAddr = ln.Addr().String()
	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		io.WriteString(w, uiHTML)
	})
	mux.HandleFunc("/preview-file", func(w http.ResponseWriter, r *http.Request) {
		path := filepath.Join(os.TempDir(), "videodl-preview.mp4")
		f, err := os.Open(path)
		if err != nil {
			http.Error(w, "no preview", 404)
			return
		}
		defer f.Close()
		stat, _ := f.Stat()
		w.Header().Set("Content-Type", "video/mp4")
		http.ServeContent(w, r, "preview.mp4", stat.ModTime(), f)
	})
	mux.HandleFunc("/preview", func(w http.ResponseWriter, r *http.Request) {
		info := currentInfo
		if info == nil {
			http.Error(w, "no video", 404)
			return
		}
		var target string
		for i := len(info.Qualities) - 1; i >= 0 && target == ""; i-- {
			q := info.Qualities[i]
			if len(q.URLs) > 0 && !q.H265 {
				target = q.URLs[0]
			}
		}
		if target == "" {
			for _, q := range info.Qualities {
				if len(q.URLs) > 0 {
					target = q.URLs[0]
					break
				}
			}
		}
		if target == "" {
			http.Error(w, "no stream", 404)
			return
		}
		req, err := http.NewRequest("GET", target, nil)
		if err != nil {
			http.Error(w, err.Error(), 500)
			return
		}
		ua := info.DownloadUA
		if ua == "" {
			ua = uaDesktop
		}
		req.Header.Set("User-Agent", ua)
		if info.DownloadCookie != "" {
			req.Header.Set("Cookie", info.DownloadCookie)
		}
		if info.DownloadReferer != "" {
			req.Header.Set("Referer", info.DownloadReferer)
		}
		if rangeHeader := r.Header.Get("Range"); rangeHeader != "" {
			req.Header.Set("Range", rangeHeader)
		}
		resp, err := (&http.Client{Timeout: 5 * time.Minute}).Do(req)
		if err != nil {
			http.Error(w, err.Error(), 502)
			return
		}
		defer resp.Body.Close()
		for _, h := range []string{"Content-Type", "Content-Length",
			"Content-Range", "Accept-Ranges"} {
			if v := resp.Header.Get(h); v != "" {
				w.Header().Set(h, v)
			}
		}
		if w.Header().Get("Content-Type") == "" {
			w.Header().Set("Content-Type", "video/mp4")
		}
		w.WriteHeader(resp.StatusCode)
		io.Copy(w, resp.Body)
	})
	go http.Serve(ln, mux)
}

func setProgress(percent int, text string) {
	js := fmt.Sprintf("onProgress(%d, %s)", percent, toJSON(text))
	wv.Dispatch(func() { wv.Eval(js) })
}

func saveDir(info *VideoInfo) (string, error) {
	home := loadSaveBase()
	if home == "" {
		var err error
		home, err = os.UserHomeDir()
		if err != nil {
			return "", err
		}
		home = filepath.Join(home, "Downloads")
	}
	folder := map[string]string{
		"douyin": "DouyinDownload", "kuaishou": "KuaishouDownload",
		"tiktok": "TikTokDownload", "xiaohongshu": "XiaohongshuDownload",
	}[info.Platform]
	dir := filepath.Join(home, folder)
	if err := os.MkdirAll(dir, 0755); err != nil {
		return "", err
	}
	lastSaveDir = dir
	return dir, nil
}

var badFileChars = regexp.MustCompile(`[\\/:*?"<>|\r\n]`)

func sanitizeFileName(name string) string {
	name = badFileChars.ReplaceAllString(name, "_")
	name = strings.TrimSpace(name)
	if len([]rune(name)) > 60 {
		name = string([]rune(name)[:60])
	}
	if name == "" {
		name = "video"
	}
	return name
}

func baseName(info *VideoInfo) string {
	author := info.Author
	if author == "" {
		author = info.PlatformLabel
	}
	title := info.Title
	if title == "" {
		title = "作品"
	}
	return sanitizeFileName(author + "_" + title)
}

func downloadVideo(info *VideoInfo, q *Quality) (string, error) {
	dir, err := saveDir(info)
	if err != nil {
		return "", err
	}
	path := filepath.Join(dir, baseName(info)+"_"+q.Label+".mp4")
	var lastErr error
	for _, u := range q.URLs {
		err := downloadFile(info, u, path, func(done, total int64) {
			if total > 0 {
				setProgress(int(done*100/total),
					fmt.Sprintf("下载中 %s / %s", formatSize(done), formatSize(total)))
			}
		})
		if err == nil {
			setProgress(100, "")
			return path, nil
		}
		lastErr = err
		os.Remove(path)
	}
	return "", lastErr
}

func downloadImages(info *VideoInfo) (string, error) {
	dir, err := saveDir(info)
	if err != nil {
		return "", err
	}
	done, failed := 0, 0
	for i, u := range info.ImageURLs {
		ext := ".jpg"
		lower := strings.ToLower(u)
		if strings.Contains(lower, ".png") {
			ext = ".png"
		} else if strings.Contains(lower, ".webp") {
			ext = ".webp"
		}
		path := filepath.Join(dir, fmt.Sprintf("%s_%d%s", baseName(info), i+1, ext))
		setProgress(i*100/len(info.ImageURLs),
			fmt.Sprintf("正在下载第 %d / %d 张…", i+1, len(info.ImageURLs)))
		if err := downloadFile(info, u, path, nil); err != nil {
			failed++
			os.Remove(path)
		} else {
			done++
		}
	}
	if done == 0 {
		return "", fmt.Errorf("图片全部下载失败")
	}
	setProgress(100, "")
	msg := fmt.Sprintf("%s（%d 张图片）", dir, done)
	if failed > 0 {
		msg += fmt.Sprintf("，有 %d 张失败", failed)
	}
	return msg, nil
}

func downloadFile(info *VideoInfo, rawurl, path string, onProgress func(done, total int64)) error {
	req, err := http.NewRequest("GET", rawurl, nil)
	if err != nil {
		return err
	}
	ua := info.DownloadUA
	if ua == "" {
		ua = uaDesktop
	}
	req.Header.Set("User-Agent", ua)
	if info.DownloadCookie != "" {
		req.Header.Set("Cookie", info.DownloadCookie)
	}
	if info.DownloadReferer != "" {
		req.Header.Set("Referer", info.DownloadReferer)
	}
	client := &http.Client{Timeout: 10 * time.Minute}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("服务器返回 %d", resp.StatusCode)
	}
	out, err := os.Create(path)
	if err != nil {
		return err
	}
	defer out.Close()
	total := resp.ContentLength
	var done int64
	buf := make([]byte, 64*1024)
	for {
		n, readErr := resp.Body.Read(buf)
		if n > 0 {
			if _, err := out.Write(buf[:n]); err != nil {
				return err
			}
			done += int64(n)
			if onProgress != nil {
				onProgress(done, total)
			}
		}
		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			return readErr
		}
	}
	if done == 0 {
		return fmt.Errorf("下载到的是空文件")
	}
	return nil
}

// 给窗口左上角和任务栏设置图标（WebView2 窗口默认没图标）
func setWindowIcon() {
	tmp := filepath.Join(os.TempDir(), "videodl-icon.ico")
	if err := os.WriteFile(tmp, iconICO, 0644); err != nil {
		return
	}
	user32 := syscall.NewLazyDLL("user32.dll")
	loadImage := user32.NewProc("LoadImageW")
	sendMessage := user32.NewProc("SendMessageW")
	pathPtr, _ := syscall.UTF16PtrFromString(tmp)
	const (
		imageIcon      = 1
		lrLoadFromFile = 0x10
		wmSetIcon      = 0x80
		iconSmall      = 0
		iconBig        = 1
	)
	hwnd := uintptr(wv.Window())
	for _, spec := range []struct{ which, size uintptr }{
		{iconSmall, 16}, {iconBig, 32},
	} {
		hIcon, _, _ := loadImage.Call(0, uintptr(unsafe.Pointer(pathPtr)),
			imageIcon, spec.size, spec.size, lrLoadFromFile)
		if hIcon != 0 {
			sendMessage.Call(hwnd, wmSetIcon, spec.which, hIcon)
		}
	}
}

// 用 Win32 接口读剪贴板（WebView2 里 navigator.clipboard 常被权限拦）
func readClipboard() string {
	user32 := syscall.NewLazyDLL("user32.dll")
	kernel32 := syscall.NewLazyDLL("kernel32.dll")
	openClipboard := user32.NewProc("OpenClipboard")
	closeClipboard := user32.NewProc("CloseClipboard")
	getClipboardData := user32.NewProc("GetClipboardData")
	globalLock := kernel32.NewProc("GlobalLock")
	globalUnlock := kernel32.NewProc("GlobalUnlock")
	const cfUnicodeText = 13
	if r, _, _ := openClipboard.Call(0); r == 0 {
		return ""
	}
	defer closeClipboard.Call()
	handle, _, _ := getClipboardData.Call(cfUnicodeText)
	if handle == 0 {
		return ""
	}
	ptr, _, _ := globalLock.Call(handle)
	if ptr == 0 {
		return ""
	}
	defer globalUnlock.Call(handle)
	var chars []uint16
	for i := 0; ; i++ {
		c := *(*uint16)(unsafe.Pointer(ptr + uintptr(i*2)))
		if c == 0 {
			break
		}
		chars = append(chars, c)
		if i > 100000 {
			break
		}
	}
	return syscall.UTF16ToString(chars)
}

// 预览：把最低 H.264 档下到临时文件播本地文件（直链/转发都可能被拦）
func downloadPreview(info *VideoInfo) (string, string) {
	var targets []string
	for i := len(info.Qualities) - 1; i >= 0; i-- {
		q := info.Qualities[i]
		if !q.H265 {
			targets = append(targets, q.URLs...)
		}
	}
	for _, q := range info.Qualities {
		targets = append(targets, q.URLs...)
	}
	if len(targets) == 0 {
		return "", "没有可预览的视频地址"
	}
	path := filepath.Join(os.TempDir(), "videodl-preview.mp4")
	var lastErr error
	for _, target := range targets {
		if err := downloadFile(info, target, path, nil); err == nil {
			if proxyAddr == "" {
				return "", "本地预览服务没启动"
			}
			return "http://" + proxyAddr + "/preview-file", ""
		} else {
			lastErr = err
		}
	}
	return "", fmt.Sprintf("预览下载失败：%v", lastErr)
}

// 保存地址设置：存 %AppData%\VideoLinkDownload\config.json
func configPath() string {
	dir, err := os.UserConfigDir()
	if err != nil {
		return ""
	}
	return filepath.Join(dir, "VideoLinkDownload", "config.json")
}

func loadSaveBase() string {
	path := configPath()
	if path == "" {
		return ""
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	var cfg struct {
		SaveBase string `json:"saveBase"`
	}
	if json.Unmarshal(data, &cfg) != nil {
		return ""
	}
	return cfg.SaveBase
}

func saveSaveBase(dir string) {
	path := configPath()
	if path == "" {
		return
	}
	os.MkdirAll(filepath.Dir(path), 0755)
	data, _ := json.Marshal(map[string]string{"saveBase": dir})
	os.WriteFile(path, data, 0644)
}

// Windows 原生文件夹选择对话框（SHBrowseForFolder，秒开）
func pickFolder() string {
	shell32 := syscall.NewLazyDLL("shell32.dll")
	ole32 := syscall.NewLazyDLL("ole32.dll")
	shBrowse := shell32.NewProc("SHBrowseForFolderW")
	shGetPath := shell32.NewProc("SHGetPathFromIDListW")
	coTaskMemFree := ole32.NewProc("CoTaskMemFree")

	title, _ := syscall.UTF16PtrFromString("选择保存文件夹")
	displayName := make([]uint16, 260)
	type browseInfo struct {
		Owner        uintptr
		Root         uintptr
		DisplayName  *uint16
		Title        *uint16
		Flags        uint32
		Callback     uintptr
		Param        uintptr
		Image        int32
	}
	const bifReturnOnlyFSDirs = 0x1
	const bifNewDialogStyle = 0x40
	bi := browseInfo{
		Owner:       uintptr(wv.Window()),
		DisplayName: &displayName[0],
		Title:       title,
		Flags:       bifReturnOnlyFSDirs | bifNewDialogStyle,
	}
	pidl, _, _ := shBrowse.Call(uintptr(unsafe.Pointer(&bi)))
	if pidl == 0 {
		return ""
	}
	defer coTaskMemFree.Call(pidl)
	path := make([]uint16, 1024)
	r, _, _ := shGetPath.Call(pidl, uintptr(unsafe.Pointer(&path[0])))
	if r == 0 {
		return ""
	}
	return syscall.UTF16ToString(path)
}
