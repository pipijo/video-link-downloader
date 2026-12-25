package com.mf.douyindl;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 视频链接下载：抖音/快手/TikTok/小红书，粘贴分享文案/链接 -> 解析 -> 选画质 -> 下载。
 * 也支持从抖音「分享到本 App」和点开抖音链接时直接带入解析。
 */
public class MainActivity extends Activity {

    private static final int COLOR_BG = Color.parseColor("#F7F7F8");
    private static final int COLOR_CARD = Color.WHITE;
    private static final int COLOR_TEXT = Color.parseColor("#161823");
    private static final int COLOR_SUB = Color.parseColor("#6B7280");
    private static final int COLOR_PRIMARY = Color.parseColor("#FE2C55");
    private static final int COLOR_BORDER = Color.parseColor("#E5E7EB");
    private static final int COLOR_SOFT = Color.parseColor("#FFF1F4");
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newCachedThreadPool();

    private EditText input;
    private Button parseButton;
    private TextView statusText;
    private LinearLayout resultCard;
    private ImageView coverView;
    private TextView titleText;
    private TextView metaText;
    private TextView qualityLabel;
    private RadioGroup qualityGroup;
    private Button downloadButton;
    private Button imagesButton;
    private LinearLayout progressSection;
    private ProgressBar progressBar;
    private TextView progressText;
    private Button cancelButton;
    private Button playButton;

    private DouyinParser.VideoInfo currentInfo;
    private volatile boolean downloading = false;
    private volatile boolean cancelRequested = false;
    private volatile HttpURLConnection activeConnection;
    private Uri lastDownloadedUri;
    private String lastAutoFilled = "";

    // ---------------------------------------------------------------- 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        handleIntent(getIntent(), true);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent, true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 打开 App 时剪贴板里正好是支持的链接且输入框为空：自动填入并解析
        if (input.getText().toString().trim().isEmpty()) {
            String clip = clipboardText();
            if (clip != null && PlatformParser.isSupported(clip) && !clip.equals(lastAutoFilled)) {
                lastAutoFilled = clip;
                input.setText(clip);
                setStatus("已自动填入剪贴板里的链接，正在解析…");
                startParse();
            }
        }
    }

    private void handleIntent(Intent intent, boolean autoParse) {
        if (intent == null) return;
        String shared = null;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            shared = intent.getStringExtra(Intent.EXTRA_TEXT);
        } else if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            shared = intent.getData().toString();
        }
        if (shared != null && !shared.trim().isEmpty()) {
            input.setText(shared.trim());
            if (autoParse) startParse();
        }
    }

    // ---------------------------------------------------------------- 界面

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private TextView text(String s, int sizeSp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button bigButton(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(17);
        b.setAllCaps(false);
        b.setMinHeight(dp(54));
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        if (primary) {
            b.setTextColor(Color.WHITE);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setBackground(rounded(COLOR_PRIMARY, 0, 14));
        } else {
            b.setTextColor(COLOR_TEXT);
            b.setBackground(rounded(COLOR_CARD, COLOR_BORDER, 14));
        }
        return b;
    }

    private LinearLayout.LayoutParams matchWrap(int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topMarginDp);
        return lp;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(32));
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        root.addView(text("视频链接下载", 28, COLOR_TEXT, true));
        TextView subtitle = text("抖音 · 快手 · TikTok · 小红书", 15, COLOR_SUB, false);
        root.addView(subtitle, matchWrap(6));

        input = new EditText(this);
        input.setHint("把抖音/快手/TikTok/小红书 的分享链接整段粘到这里");
        input.setTextSize(16);
        input.setTextColor(COLOR_TEXT);
        input.setHintTextColor(COLOR_SUB);
        input.setMinLines(3);
        input.setGravity(Gravity.TOP);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setPadding(dp(16), dp(14), dp(16), dp(14));
        input.setBackground(rounded(COLOR_CARD, COLOR_BORDER, 14));
        root.addView(input, matchWrap(20));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button pasteButton = bigButton("粘贴剪贴板", false);
        Button clearButton = bigButton("清空", false);
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams halfRight = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        halfRight.leftMargin = dp(12);
        row.addView(pasteButton, half);
        row.addView(clearButton, halfRight);
        root.addView(row, matchWrap(12));
        pasteButton.setOnClickListener(v -> {
            String clip = clipboardText();
            if (clip == null || clip.trim().isEmpty()) {
                setStatus("剪贴板里没有文字，先去复制分享链接");
            } else {
                input.setText(clip.trim());
                setStatus("已粘贴，点「解析视频」");
            }
        });
        clearButton.setOnClickListener(v -> {
            input.setText("");
            setStatus("");
        });

        parseButton = bigButton("解析视频", true);
        root.addView(parseButton, matchWrap(12));
        parseButton.setOnClickListener(v -> startParse());

        statusText = text("", 15, COLOR_SUB, false);
        root.addView(statusText, matchWrap(12));

        // 结果卡片
        resultCard = new LinearLayout(this);
        resultCard.setOrientation(LinearLayout.VERTICAL);
        resultCard.setPadding(dp(16), dp(16), dp(16), dp(16));
        resultCard.setBackground(rounded(COLOR_CARD, COLOR_BORDER, 16));
        resultCard.setVisibility(View.GONE);
        root.addView(resultCard, matchWrap(8));

        coverView = new ImageView(this);
        coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        coverView.setBackgroundColor(Color.parseColor("#EEEEEE"));
        LinearLayout.LayoutParams coverLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(240));
        resultCard.addView(coverView, coverLp);

        titleText = text("", 18, COLOR_TEXT, true);
        resultCard.addView(titleText, matchWrap(14));
        metaText = text("", 14, COLOR_SUB, false);
        resultCard.addView(metaText, matchWrap(6));

        qualityLabel = text("选择画质", 17, COLOR_TEXT, true);
        resultCard.addView(qualityLabel, matchWrap(18));

        qualityGroup = new RadioGroup(this);
        qualityGroup.setOrientation(RadioGroup.VERTICAL);
        resultCard.addView(qualityGroup, matchWrap(10));
        qualityGroup.setOnCheckedChangeListener((group, checkedId) -> updateDownloadButton());

        downloadButton = bigButton("下载", true);
        downloadButton.setVisibility(View.GONE);
        root.addView(downloadButton, matchWrap(16));
        downloadButton.setOnClickListener(v -> startDownload(false));

        imagesButton = bigButton("下载全部图片", false);
        imagesButton.setVisibility(View.GONE);
        root.addView(imagesButton, matchWrap(12));
        imagesButton.setOnClickListener(v -> startDownload(true));

        progressSection = new LinearLayout(this);
        progressSection.setOrientation(LinearLayout.VERTICAL);
        progressSection.setVisibility(View.GONE);
        root.addView(progressSection, matchWrap(14));
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressSection.addView(progressBar, matchWrap(0));
        progressText = text("", 15, COLOR_SUB, false);
        progressSection.addView(progressText, matchWrap(8));
        cancelButton = bigButton("取消下载", false);
        progressSection.addView(cancelButton, matchWrap(10));
        cancelButton.setOnClickListener(v -> {
            cancelRequested = true;
            HttpURLConnection conn = activeConnection;
            if (conn != null) conn.disconnect();
            progressText.setText("正在取消…");
        });

        playButton = bigButton("播放刚下载的视频", false);
        playButton.setVisibility(View.GONE);
        root.addView(playButton, matchWrap(12));
        playButton.setOnClickListener(v -> {
            if (lastDownloadedUri == null) return;
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(lastDownloadedUri, "video/*");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivity(intent);
            } catch (Exception e) {
                Toast.makeText(this, "没有找到能播放的 App，去相册里看", Toast.LENGTH_SHORT).show();
            }
        });


        TextView note = text("说明：支持抖音、快手、TikTok、小红书的公开作品，图文作品可以下载全部图片，"
                + "私密/好友可见的解析不了；TikTok 需要能访问 TikTok 的网络。"
                + "下载保存在内部存储 Download 下按平台分的文件夹（文件管理→下载里找）。"
                + "请只保存自己有权保存的视频。各平台改版后解析可能暂时失效。", 13, COLOR_SUB, false);
        note.setLineSpacing(0, 1.35f);
        root.addView(note, matchWrap(24));

        setContentView(scroll);
    }

    private void setStatus(String s) {
        statusText.setText(s);
    }

    private String clipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return null;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            CharSequence cs = clip.getItemAt(0).coerceToText(this);
            return cs == null ? null : cs.toString();
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 解析

    private String appVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private void startParse() {
        if (downloading) {
            setStatus("正在下载，先等下载完成或取消");
            return;
        }
        String text = input.getText().toString().trim();
        if (text.isEmpty()) {
            String clip = clipboardText();
            if (clip != null && PlatformParser.isSupported(clip)) {
                text = clip.trim();
                input.setText(text);
            } else {
                setStatus("先粘贴抖音/快手/TikTok/小红书 分享链接");
                return;
            }
        }
        final String inputText = text;
        // 清掉上一次的结果，避免解析失败时还留着旧视频让人误会
        resultCard.setVisibility(View.GONE);
        downloadButton.setVisibility(View.GONE);
        playButton.setVisibility(View.GONE);
        currentInfo = null;
        parseButton.setEnabled(false);
        parseButton.setText("解析中…");
        setStatus("正在解析，请稍等…");
        worker.execute(() -> {
            try {
                DouyinParser.VideoInfo info = PlatformParser.parse(inputText);
                mainHandler.post(() -> showResult(info));
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "解析失败" : e.getMessage();
                mainHandler.post(() -> {
                    setStatus(msg);
                    resetParseButton();
                });
            }
        });
    }

    private void resetParseButton() {
        parseButton.setEnabled(true);
        parseButton.setText("解析视频");
    }

    private void showResult(DouyinParser.VideoInfo info) {
        currentInfo = info;
        resetParseButton();
        resultCard.setVisibility(View.VISIBLE);
        titleText.setText(info.title.isEmpty() ? "（无标题）" : info.title);
        StringBuilder meta = new StringBuilder(info.platformLabel);
        if (!info.author.isEmpty()) meta.append(" · @").append(info.author);
        String dur = DouyinParser.formatDuration(info.durationMs);
        if (!dur.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append("时长 ").append(dur);
        }
        metaText.setText(meta.toString());
        loadCover(info);

        qualityGroup.removeAllViews();
        if (info.hasPostImages && !info.imageUrls.isEmpty()) {
            qualityLabel.setText("图文作品 · 共 " + info.imageUrls.size() + " 张图片");
            setStatus("解析成功，这是图文作品，点下面按钮保存全部图片");
        } else {
            qualityLabel.setText("选择画质（共 " + info.qualities.size() + " 档）");
            for (int i = 0; i < info.qualities.size(); i++) {
                DouyinParser.Quality q = info.qualities.get(i);
                RadioButton rb = new RadioButton(this);
                rb.setId(i);
                rb.setText(q.describe() + (i == 0 ? "（最高画质）" : ""));
                rb.setTextSize(16);
                rb.setTextColor(COLOR_TEXT);
                rb.setPadding(dp(14), dp(14), dp(14), dp(14));
                rb.setBackground(rounded(COLOR_SOFT, COLOR_BORDER, 12));
                rb.setButtonTintList(ColorStateList.valueOf(COLOR_PRIMARY));
                LinearLayout.LayoutParams lp = matchWrap(i == 0 ? 0 : 8);
                qualityGroup.addView(rb, lp);
            }
            qualityGroup.check(0);
            setStatus("解析成功，选好画质点下载");
        }
        boolean imagePost = info.hasPostImages && !info.imageUrls.isEmpty();
        downloadButton.setVisibility(imagePost || info.qualities.isEmpty()
                ? View.GONE : View.VISIBLE);
        imagesButton.setVisibility(imagePost ? View.VISIBLE : View.GONE);
        if (imagePost) {
            imagesButton.setText("下载全部 " + info.imageUrls.size() + " 张图片");
        }
        updateDownloadButton();
    }

    private DouyinParser.Quality selectedQuality() {
        if (currentInfo == null || currentInfo.qualities.isEmpty()) return null;
        int id = qualityGroup.getCheckedRadioButtonId();
        if (id < 0 || id >= currentInfo.qualities.size()) id = 0;
        return currentInfo.qualities.get(id);
    }

    private void updateDownloadButton() {
        if (currentInfo == null) return;
        if (currentInfo.isImagePost()) {
            downloadButton.setText("下载全部 " + currentInfo.imageUrls.size() + " 张图片");
            return;
        }
        DouyinParser.Quality q = selectedQuality();
        if (q != null) {
            downloadButton.setText("下载 " + q.label
                    + (q.sizeBytes > 0 ? "（" + DouyinParser.formatSize(q.sizeBytes) + "）" : ""));
        }
    }

    private void loadCover(DouyinParser.VideoInfo info) {
        String url = info.coverUrl;
        coverView.setImageBitmap(null);
        if (url == null || url.isEmpty()) return;
        worker.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("User-Agent", UA);
                if (!info.downloadReferer.isEmpty()) {
                    conn.setRequestProperty("Referer", info.downloadReferer);
                }
                InputStream in = conn.getInputStream();
                Bitmap bmp = BitmapFactory.decodeStream(in);
                in.close();
                if (bmp != null) mainHandler.post(() -> coverView.setImageBitmap(bmp));
            } catch (Exception ignored) {
                // 封面加载失败不影响下载
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    // ---------------------------------------------------------------- 下载

    private void startDownload(boolean imagesOnly) {
        if (currentInfo == null || downloading) return;
        downloading = true;
        cancelRequested = false;
        downloadButton.setEnabled(false);
        imagesButton.setEnabled(false);
        parseButton.setEnabled(false);
        playButton.setVisibility(View.GONE);
        progressSection.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        progressText.setText("准备下载…");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final DouyinParser.VideoInfo info = currentInfo;
        final DouyinParser.Quality quality = selectedQuality();
        worker.execute(() -> {
            try {
                if (imagesOnly || info.isImagePost()) {
                    downloadImages(info);
                } else {
                    downloadVideo(info, quality);
                }
            } catch (Exception e) {
                String msg = cancelRequested ? "已取消下载"
                        : "下载失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                mainHandler.post(() -> setStatus(msg));
            } finally {
                downloading = false;
                mainHandler.post(() -> {
                    downloadButton.setEnabled(true);
                    imagesButton.setEnabled(true);
                    parseButton.setEnabled(true);
                    progressSection.setVisibility(View.GONE);
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                });
            }
        });
    }

    /** 按平台分文件夹保存：Download/DouyinDownload、Download/KuaishouDownload 等。 */
    private static String folderFor(DouyinParser.VideoInfo info) {
        switch (info.platform) {
            case "kuaishou": return Environment.DIRECTORY_DOWNLOADS + "/KuaishouDownload";
            case "tiktok": return Environment.DIRECTORY_DOWNLOADS + "/TikTokDownload";
            case "xiaohongshu": return Environment.DIRECTORY_DOWNLOADS + "/XiaohongshuDownload";
            default: return Environment.DIRECTORY_DOWNLOADS + "/DouyinDownload";
        }
    }

    private void downloadVideo(DouyinParser.VideoInfo info, DouyinParser.Quality quality)
            throws Exception {
        if (quality == null || quality.urls.isEmpty()) throw new Exception("没有可下载的地址");
        String fileName = sanitizeFileName(
                (info.author.isEmpty() ? info.platformLabel : info.author) + "_"
                        + (info.title.isEmpty() ? info.awemeId : info.title)
                        + "_" + quality.label) + ".mp4";
        Exception lastError = null;
        for (String url : quality.urls) {
            if (cancelRequested) throw new Exception("cancelled");
            Uri uri = null;
            try {
                uri = insertMedia(fileName, "video/mp4", folderFor(info));
                long total = downloadToUri(url, uri, quality.sizeBytes, true, info);
                String savedPath = finishMedia(uri, total);
                lastDownloadedUri = uri;
                String record = info.platformLabel + " " + quality.label + " · "
                        + DouyinParser.formatSize(total) + " · " + fileName;
                mainHandler.post(() -> {
                    setStatus("下载完成（" + DouyinParser.formatSize(total) + "），已保存到：\n内部存储/"
                            + savedPath + "\n在文件管理的「下载」里找");
                    playButton.setVisibility(View.VISIBLE);
                    Toast.makeText(this, "下载完成", Toast.LENGTH_SHORT).show();
                });
                return;
            } catch (Exception e) {
                lastError = e;
                if (uri != null) {
                    try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
                }
                if (cancelRequested) throw e;
                // 换下一个 CDN 地址重试
            }
        }
        throw lastError == null ? new Exception("所有下载地址都失败") : lastError;
    }

    private void downloadImages(DouyinParser.VideoInfo info) throws Exception {
        int done = 0;
        for (int i = 0; i < info.imageUrls.size(); i++) {
            if (cancelRequested) throw new Exception("cancelled");
            String url = info.imageUrls.get(i);
            String lower = url.toLowerCase(Locale.US);
            String ext = lower.contains(".png") ? ".png"
                    : lower.contains(".webp") ? ".webp" : ".jpg";
            String mime = ext.equals(".png") ? "image/png"
                    : ext.equals(".webp") ? "image/webp" : "image/jpeg";
            String fileName = sanitizeFileName(
                    (info.author.isEmpty() ? info.platformLabel : info.author) + "_"
                            + (info.title.isEmpty() ? info.awemeId : info.title))
                    + "_" + (i + 1) + ext;
            final int index = i;
            mainHandler.post(() -> progressText.setText(
                    "正在下载第 " + (index + 1) + " / " + info.imageUrls.size() + " 张…"));
            Uri uri = insertMedia(fileName, mime, folderFor(info));
            try {
                long bytes = downloadToUri(url, uri, 0, false, info);
                finishMedia(uri, bytes);
                done++;
            } catch (Exception e) {
                try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
                if (cancelRequested) throw e;
            }
            final int percent = (int) ((i + 1) * 100L / info.imageUrls.size());
            mainHandler.post(() -> progressBar.setProgress(percent));
        }
        if (done == 0) throw new Exception("图片全部下载失败");
        final int failedCount = info.imageUrls.size() - done;
        String record = info.platformLabel + " 图文 " + done + " 张 · " + info.title;
        final int doneCount = done;
        mainHandler.post(() -> {
            setStatus("下载完成，" + doneCount + " 张图片已保存到内部存储/" + folderFor(info)
                    + (failedCount > 0 ? "（有 " + failedCount + " 张失败）" : ""));
            Toast.makeText(this, "下载完成", Toast.LENGTH_SHORT).show();
        });
    }

    /** 把一个 URL 下载进 MediaStore 条目，返回实际字节数。 */
    private long downloadToUri(String url, Uri uri, long expectedSize, boolean expectMp4,
                               DouyinParser.VideoInfo info) throws Exception {
        OutputStream out = getContentResolver().openOutputStream(uri);
        if (out == null) throw new Exception("无法写入下载文件夹");
        return downloadStream(url, out, expectedSize, expectMp4, info);
    }

    /** 流式下载到输出流：进度/速度/取消，校验 MP4 头与大小，返回实际字节数。 */
    private long downloadStream(String url, OutputStream out, long expectedSize,
                                boolean expectMp4, DouyinParser.VideoInfo info) throws Exception {
        HttpURLConnection conn = DouyinParser.open(url,
                info.downloadUserAgent.isEmpty() ? UA : info.downloadUserAgent);
        if (!info.downloadCookie.isEmpty()) conn.setRequestProperty("Cookie", info.downloadCookie);
        if (!info.downloadReferer.isEmpty()) conn.setRequestProperty("Referer", info.downloadReferer);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("下载失败，服务器返回 " + code);
            long total = conn.getContentLengthLong();
            if (total <= 0) total = expectedSize;
            InputStream in = conn.getInputStream();
            byte[] buffer = new byte[64 * 1024];
            long done = 0;
            long startMs = System.currentTimeMillis();
            long lastUiMs = 0;
            byte[] head = new byte[8];
            int headLen = 0;
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (cancelRequested) throw new Exception("cancelled");
                if (headLen < 8) {
                    int copy = Math.min(8 - headLen, n);
                    System.arraycopy(buffer, 0, head, headLen, copy);
                    headLen += copy;
                }
                out.write(buffer, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (now - lastUiMs > 200) {
                    lastUiMs = now;
                    final long doneNow = done;
                    final long totalNow = total;
                    final double speed = doneNow / Math.max(1, now - startMs) * 1000.0;
                    mainHandler.post(() -> {
                        if (totalNow > 0) {
                            int percent = (int) (doneNow * 100 / totalNow);
                            progressBar.setProgress(Math.min(100, percent));
                            progressText.setText("下载中 " + DouyinParser.formatSize(doneNow)
                                    + " / " + DouyinParser.formatSize(totalNow)
                                    + "（" + DouyinParser.formatSize((long) speed) + "/s）");
                        } else {
                            progressText.setText("下载中 " + DouyinParser.formatSize(doneNow));
                        }
                    });
                }
            }
            out.flush();
            if (done == 0) throw new Exception("下载到的是空文件");
            if (expectMp4 && headLen >= 8
                    && !(head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p')) {
                throw new Exception("下载到的不是视频文件，可能被服务器拦截");
            }
            if (expectedSize > 0 && done < expectedSize / 2) {
                throw new Exception("下载不完整，只拿到 " + DouyinParser.formatSize(done));
            }
            return done;
        } finally {
            try { out.close(); } catch (Exception ignored) {}
            conn.disconnect();
        }
    }

    private Uri insertMedia(String fileName, String mime, String relativePath)
            throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = getContentResolver().insert(collection, values);
        if (uri == null) throw new Exception("无法在下载文件夹里创建文件");
        return uri;
    }

    /**
     * 结束 pending 并回查校验：文件记录存在、实际字节数对得上、pending 已清除。
     * 校验不过就抛错，绝不假报成功。返回相对路径（如 Download/DouyinDownload/xxx.mp4）。
     */
    private String finishMedia(Uri uri, long expectedBytes) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        getContentResolver().update(uri, values, null, null);

        String displayName = null;
        String relativePath = null;
        int pending = -1;
        for (int attempt = 0; attempt < 2; attempt++) {
            android.database.Cursor cursor = getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME,
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            MediaStore.MediaColumns.IS_PENDING},
                    null, null, null);
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        displayName = cursor.getString(0);
                        relativePath = cursor.getString(1);
                        pending = cursor.getInt(2);
                    }
                } finally {
                    cursor.close();
                }
            }
            if (pending == 0) break;
            // pending 没清掉就再清一次（清不掉文件在文件管理里是隐藏的）
            getContentResolver().update(uri, values, null, null);
        }
        if (displayName == null) throw new Exception("保存后找不到文件记录，保存失败");
        if (pending != 0) throw new Exception("文件已写入但系统未完成登记（pending），请重试");

        long actualBytes = -1;
        ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
        if (pfd != null) {
            try {
                actualBytes = Os.fstat(pfd.getFileDescriptor()).st_size;
            } finally {
                pfd.close();
            }
        }
        if (actualBytes != expectedBytes) {
            throw new Exception("保存校验失败：写入 " + DouyinParser.formatSize(expectedBytes)
                    + "，文件实际 " + (actualBytes < 0 ? "未知" : DouyinParser.formatSize(actualBytes)));
        }
        String dir = relativePath == null ? "Download/DouyinDownload/" : relativePath;
        if (!dir.endsWith("/")) dir += "/";
        return dir + displayName;
    }

    static String sanitizeFileName(String name) {
        String cleaned = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", " ")
                .replaceAll("\\s+", " ").trim();
        if (cleaned.length() > 60) cleaned = cleaned.substring(0, 60).trim();
        return cleaned.isEmpty() ? "douyin-video" : cleaned;
    }
}
