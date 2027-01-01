package ca.canadianiptv.mobile;

import android.app.Activity;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.audio.AudioCapabilities;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider;
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.hls.SampleQueueMappingException;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.source.BehindLiveWindowException;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.ui.PlayerView;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

@UnstableApi
final class MobilePlayerController {

    interface Host {
        void onLayoutStateChanged(boolean open, boolean fullscreen);
        void onPlayStreamRequested(String title, String url, boolean isVod, long expectedDurMs, long startPosMs);
        void onVodProgressCompleted(String url, long posMs, long durMs, boolean userNext);
        boolean hasNextSeriesEpisode();
        void playNextSeriesEpisode();
        ArrayList<String[]> findOtherChannelVersions(String title, String url);
        void onNavigateToGuide();
        void onPlaybackErrorExit();
    }

    private final Activity activity;
    private final FrameLayout slotContainer;
    private final MobileCatalogEngine engine;
    private final Host host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ExoPlayer activePlayer;
    private PlayerView activePlayerView;
    private FrameLayout playerFrame;
    private LinearLayout overlayView;
    private TextView statsHud;
    private Runnable statsRunnable;
    private Runnable hideOverlayRunnable;
    private Runnable watchdogRunnable;
    private Runnable vodSaveRunnable;
    private Runnable sleepTimerRunnable;

    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private AudioManager.OnAudioFocusChangeListener audioFocusListener;

    private boolean playerOpen = false;
    private boolean fullscreenMode = false;
    private boolean compatSurfaceMode = false;
    private int recoveryStage = 0;
    private String currentTitle = "";
    private String currentUrl = "";
    private boolean currentIsVod = false;
    private long currentExpectedDurMs = 0L;
    private static final int MAX_LIVE_RECONNECTS_PER_SESSION = 24;
    private int liveAutoReconnectAttempts = 0;
    private int liveSessionReconnectTotal = 0;
    private String lastLiveReconnectUrl = "";
    private long livePlaySessionId = 0L;
    private final java.util.Set<String> hlsDisableChunklessUrls =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private boolean safeAudioModeForUrl = false;
    private int audioRecoveryAttemptsForUrl = 0;
    private volatile String lastAudioTrackDiag = "";
    private Runnable liveReconnectRunnable;
    private long sleepTimerEndAtMs = 0L;
    private String sleepTimerLabel = "";
    private boolean seekingTouchActive = false;
    private boolean currentCompleted = false;
    private final float[] lastVideoFps = {0f};
    private final AtomicLong lastCallbackFrameAt = new AtomicLong(0L);
    private final AtomicInteger callbackFrameCount = new AtomicInteger(0);
    private Runnable overlayRebuilder;
    private final ExecutorService subtitleExecutor = Executors.newSingleThreadExecutor();
    private volatile OpenSubtitlesV3Helper.DownloadedSubtitle activeExternalSub;
    private volatile String activeExternalSubUrl = "";
    private volatile boolean pendingSelectExternalSub = false;
    private OpenSubtitlesV3Helper.SearchBundle lastOpenSubBundle;
    private String lastOpenSubBundleUrl = "";
    private OpenSubtitlesV3Helper.VideoContext lastOpenSubQueryOverride;
    private String lastOpenSubQueryOverrideUrl = "";
    private int cutoutLeft = 0;
    private int cutoutTop = 0;
    private int cutoutRight = 0;
    private int cutoutBottom = 0;

    MobilePlayerController(Activity activity, FrameLayout slotContainer, MobileCatalogEngine engine, Host host) {
        this.activity = activity;
        this.slotContainer = slotContainer;
        this.engine = engine;
        this.host = host;
    }

    boolean isOpen() { return playerOpen; }
    boolean isFullscreen() { return fullscreenMode; }
    String getCurrentUrl() { return currentUrl; }
    String getCurrentTitle() { return currentTitle; }

    void clearOpenSubSearchCache() {
        lastOpenSubBundle = null;
        lastOpenSubBundleUrl = "";
    }

    void refreshSubtitleAppearance() {
        if (!playerOpen || activePlayerView == null) return;
        SharedPreferences prefs = MobileCatalogEngine.prefs(activity);
        OpenSubtitlesV3Helper.applySubtitleViewStyle(activePlayerView, prefs, 0, fullscreenMode ? 1.0f : 0.65f);
    }

    void setFullscreen(boolean enable) {
        if (!playerOpen) return;
        fullscreenMode = enable;
        activity.setRequestedOrientation(enable
            ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        applySystemUiAndWindowFlags();
        applyPlayerSafeInsets();
        refreshSubtitleAppearance();
        host.onLayoutStateChanged(true, fullscreenMode);
        if (overlayRebuilder != null) overlayRebuilder.run();
    }

    void toggleFullscreen() {
        setFullscreen(!fullscreenMode);
    }

    void onConfigurationChanged(Configuration newConfig) {
        if (!playerOpen) return;
        boolean landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (landscape != fullscreenMode) {
            fullscreenMode = landscape;
            applySystemUiAndWindowFlags();
            applyPlayerSafeInsets();
            refreshSubtitleAppearance();
            host.onLayoutStateChanged(true, fullscreenMode);
            if (overlayRebuilder != null) overlayRebuilder.run();
        }
    }

    void onPauseLifecycle() {
        cancelLiveReconnect();
        if (activePlayer != null && activePlayer.getPlayWhenReady()) {
            saveCurrentVodProgressIfNeeded(false);
            activePlayer.pause();
        }
    }

    void close() {
        livePlaySessionId++;
        cancelLiveReconnect();
        playerOpen = false;
        fullscreenMode = false;
        releasePlayerInternal();
        slotContainer.removeAllViews();
        slotContainer.setVisibility(View.GONE);
        activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applySystemUiAndWindowFlags();
        host.onLayoutStateChanged(false, false);
    }

    void destroy() {
        close();
        try { subtitleExecutor.shutdownNow(); } catch (Exception ignored) { }
    }

    private void cancelLiveReconnect() {
        if (liveReconnectRunnable != null) {
            mainHandler.removeCallbacks(liveReconnectRunnable);
            liveReconnectRunnable = null;
        }
    }

    private boolean isHlsStreamUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains(".m3u8") || lower.contains("/hls/")) return true;
        try {
            String path = Uri.parse(url).getPath();
            return path != null && path.toLowerCase(Locale.ROOT).endsWith(".m3u8");
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isBehindLiveWindowError(Throwable throwable) {
        Throwable t = throwable;
        for (int depth = 0; t != null && depth < 10; depth++) {
            if (t instanceof BehindLiveWindowException) return true;
            t = t.getCause();
        }
        return false;
    }

    private boolean isSampleQueueMappingError(Throwable throwable) {
        Throwable t = throwable;
        for (int depth = 0; t != null && depth < 10; depth++) {
            if (t instanceof SampleQueueMappingException) return true;
            String m = t.getMessage();
            if (m != null && (m.contains("SampleQueueMappingException") || m.contains("Unable to bind a sample queue"))) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private String summarizePlaybackErrorReason(PlaybackException error) {
        if (error == null) return "Playback error";
        if (isSampleQueueMappingError(error)) return "HLS track map";
        if (isBehindLiveWindowError(error)) return "Live edge";
        Throwable t = error;
        for (int depth = 0; t != null && depth < 6; depth++) {
            if (t instanceof HttpDataSource.InvalidResponseCodeException) {
                return "HTTP " + ((HttpDataSource.InvalidResponseCodeException) t).responseCode;
            }
            if (t instanceof java.net.UnknownHostException) return "DNS failed";
            if (t instanceof java.net.SocketTimeoutException) return "Timeout";
            if (t instanceof java.net.ConnectException) return "Connect failed";
            if (t instanceof javax.net.ssl.SSLException) return "TLS error";
            if (t instanceof java.io.EOFException || t instanceof java.net.SocketException) return "Connection reset";
            t = t.getCause();
        }
        if (isDecoderOrSurfaceFailure(error)) return "Decoder";
        if (isAudioTrackFailure(error)) return "Audio init";
        int code = error.errorCode;
        if (code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) return "Timeout";
        if (code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED) return "Network failed";
        if (code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) return "HTTP error";
        if (code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) return "Not found";
        if (code == PlaybackException.ERROR_CODE_IO_NO_PERMISSION) return "Denied";
        if (code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED) return "IO error";
        if (code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                || code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) return "Stream parse";
        return "Playback error";
    }

    private long computeLiveReconnectBackoffMs(boolean isHls, String reasonTag, int attempt) {
        int n = Math.max(1, attempt);
        boolean socketOrHttpLimit = !isHls
            || (reasonTag != null && (reasonTag.startsWith("HTTP ") || "Connection reset".equals(reasonTag)));
        if (socketOrHttpLimit) {
            return Math.min(6000L, 1800L + 1200L * (n - 1));
        }
        return Math.min(4000L, 900L * n);
    }

    private boolean isAudioTrackFailure(PlaybackException error) {
        if (error == null) return false;
        int code = error.errorCode;
        if (code == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                || code == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
                || code == PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED
                || code == PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED) {
            return true;
        }
        Throwable t = error;
        for (int i = 0; t != null && i < 6; i++) {
            if (t instanceof AudioSink.InitializationException || t instanceof AudioSink.ConfigurationException) {
                return true;
            }
            String m = t.getMessage();
            if (m != null && (m.contains("MediaCodecAudioRenderer") || m.contains("AudioTrack init failed"))) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private String buildPlaybackErrorDetail(PlaybackException error) {
        StringBuilder sb = new StringBuilder();
        boolean hasDiag = isAudioTrackFailure(error) && lastAudioTrackDiag != null && !lastAudioTrackDiag.isEmpty();
        if (hasDiag) {
            sb.append("Diag: ").append(lastAudioTrackDiag);
        }
        String msg = error == null ? null : error.getLocalizedMessage();
        if (msg != null && !msg.trim().isEmpty()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(msg.trim());
        } else if (sb.length() == 0) {
            sb.append("Could not play this stream.");
        }
        Throwable c = error == null ? null : error.getCause();
        int depth = 0;
        while (c != null && depth < 3) {
            String cm = c.getMessage();
            if (!(hasDiag && cm != null && cm.contains("AudioTrack init failed:"))) {
                sb.append("\nCause: ").append(c.getClass().getSimpleName());
                if (cm != null && !cm.trim().isEmpty()) {
                    sb.append(": ").append(cm.trim());
                }
            }
            c = c.getCause();
            depth++;
        }
        return sb.toString();
    }

    private static int resolvePreferredOutputSampleRate() {
        try {
            int r = android.media.AudioTrack.getNativeOutputSampleRate(android.media.AudioManager.STREAM_MUSIC);
            if (r == 48000 || r == 44100 || r == 96000) return r;
        } catch (Throwable ignored) { }
        return 48000;
    }

    private static final class StereoFoldAudioProcessor extends androidx.media3.common.audio.BaseAudioProcessor {
        @Override protected AudioFormat onConfigure(AudioFormat inputAudioFormat) {
            if (inputAudioFormat != null && inputAudioFormat.encoding == C.ENCODING_PCM_16BIT
                    && inputAudioFormat.channelCount > 0 && inputAudioFormat.channelCount != 2) {
                return new AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT);
            }
            return AudioFormat.NOT_SET;
        }

        @Override public void queueInput(java.nio.ByteBuffer inputBuffer) {
            int ch = inputAudioFormat.channelCount;
            int frameBytes = ch * 2;
            int frames = frameBytes > 0 ? inputBuffer.remaining() / frameBytes : 0;
            if (frames <= 0) return;
            java.nio.ByteBuffer out = replaceOutputBuffer(frames * 4);
            int pos = inputBuffer.position();
            for (int i = 0; i < frames; i++) {
                int base = pos + i * frameBytes;
                short left = inputBuffer.getShort(base);
                short right = ch >= 2 ? inputBuffer.getShort(base + 2) : left;
                out.putShort(left);
                out.putShort(right);
            }
            inputBuffer.position(pos + frames * frameBytes);
            out.flip();
        }
    }

    private static final class Normalize48kAudioProcessor implements AudioProcessor {
        private final SonicAudioProcessor sonic = new SonicAudioProcessor();
        private final int targetSampleRateHz;
        private boolean active = false;

        Normalize48kAudioProcessor(int targetSampleRateHz) {
            this.targetSampleRateHz = targetSampleRateHz;
        }

        @Override public AudioFormat configure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
            if (targetSampleRateHz > 0 && inputAudioFormat != null && inputAudioFormat.encoding == C.ENCODING_PCM_16BIT
                    && inputAudioFormat.sampleRate > 0 && inputAudioFormat.sampleRate != targetSampleRateHz) {
                sonic.setOutputSampleRateHz(targetSampleRateHz);
                AudioFormat out = sonic.configure(inputAudioFormat);
                active = sonic.isActive();
                return out;
            }
            sonic.reset();
            active = false;
            return AudioFormat.NOT_SET;
        }

        @Override public boolean isActive() { return active; }
        @Override public void queueInput(java.nio.ByteBuffer inputBuffer) { if (active) sonic.queueInput(inputBuffer); }
        @Override public void queueEndOfStream() { if (active) sonic.queueEndOfStream(); }
        @Override public java.nio.ByteBuffer getOutput() { return active ? sonic.getOutput() : EMPTY_BUFFER; }
        @Override public boolean isEnded() { return !active || sonic.isEnded(); }
        @Override public void flush() { if (active) sonic.flush(); }
        @Override public void reset() { active = false; sonic.reset(); }
        @Override public long getDurationAfterProcessorApplied(long durationUs) {
            return active ? sonic.getDurationAfterProcessorApplied(durationUs) : durationUs;
        }
    }

    private final class ShieldSafeAudioTrackProvider implements DefaultAudioSink.AudioTrackProvider {
        private int alignFrameBytes(int bytes, int frameBytes) {
            int f = Math.max(2, frameBytes);
            int b = Math.max(f, bytes);
            return ((b + f - 1) / f) * f;
        }

        private android.media.AudioTrack validateTrack(android.media.AudioTrack t, String tag, StringBuilder diag) {
            if (t == null) {
                diag.append(tag).append(":null; ");
                return null;
            }
            int st;
            try {
                st = t.getState();
            } catch (Throwable err) {
                diag.append(tag).append(":stErr=").append(err.getClass().getSimpleName()).append("; ");
                try { t.release(); } catch (Throwable ignored) { }
                return null;
            }
            if (st == android.media.AudioTrack.STATE_INITIALIZED) {
                return t;
            }
            diag.append(tag).append(":state=").append(st).append("; ");
            try { t.release(); } catch (Throwable ignored) { }
            return null;
        }

        private android.media.AudioTrack buildPcmBuilderTrack(
                AudioSink.AudioTrackConfig config,
                android.media.AudioAttributes attrs,
                int bufSize,
                String tag,
                StringBuilder diag) {
            try {
                android.media.AudioFormat fmt = androidx.media3.common.util.Util.getAudioFormat(
                    config.sampleRate, config.channelConfig, config.encoding);
                android.media.AudioTrack.Builder b = new android.media.AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufSize);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    b.setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_NONE);
                }
                return validateTrack(b.build(), tag, diag);
            } catch (Throwable t) {
                diag.append(tag).append(":").append(t.getClass().getSimpleName());
                if (t.getMessage() != null) diag.append("(").append(t.getMessage()).append(")");
                diag.append("; ");
                return null;
            }
        }

        @SuppressWarnings("deprecation")
        private android.media.AudioTrack buildLegacyStreamMusicTrack(
                AudioSink.AudioTrackConfig config,
                int bufSize,
                String tag,
                StringBuilder diag) {
            try {
                android.media.AudioTrack t = new android.media.AudioTrack(
                    android.media.AudioManager.STREAM_MUSIC,
                    config.sampleRate,
                    config.channelConfig,
                    config.encoding,
                    bufSize,
                    android.media.AudioTrack.MODE_STREAM);
                return validateTrack(t, tag, diag);
            } catch (Throwable t) {
                diag.append(tag).append(":").append(t.getClass().getSimpleName());
                if (t.getMessage() != null) diag.append("(").append(t.getMessage()).append(")");
                diag.append("; ");
                return null;
            }
        }

        private android.media.AudioTrack tryPcmFallbacks(
                AudioSink.AudioTrackConfig config,
                android.media.AudioAttributes safeAttrs,
                int buf2x,
                int buf1x,
                String prefix,
                StringBuilder diag) {
            android.media.AudioTrack t = buildPcmBuilderTrack(config, safeAttrs, buf2x, prefix + "B2x", diag);
            if (t != null) return t;
            if (buf1x != buf2x) {
                t = buildPcmBuilderTrack(config, safeAttrs, buf1x, prefix + "B1x", diag);
                if (t != null) return t;
            }
            t = buildLegacyStreamMusicTrack(config, buf2x, prefix + "L2x", diag);
            if (t != null) return t;
            if (buf1x != buf2x) {
                t = buildLegacyStreamMusicTrack(config, buf1x, prefix + "L1x", diag);
                if (t != null) return t;
            }
            return null;
        }

        @Override public android.media.AudioTrack getAudioTrack(
                AudioSink.AudioTrackConfig config,
                androidx.media3.common.AudioAttributes audioAttributes,
                int audioSessionId) {
            StringBuilder diag = new StringBuilder();
            diag.append("cfg(").append(config.sampleRate)
                .append(",chCfg=").append(config.channelConfig)
                .append(",enc=").append(config.encoding)
                .append(",buf=").append(config.bufferSize)
                .append(",off=").append(config.offload)
                .append(",sid=").append(audioSessionId).append(") ");

            android.media.AudioTrack primary = null;
            RuntimeException primaryErr = null;
            try {
                primary = DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(
                    config, audioAttributes, audioSessionId);
                primary = validateTrack(primary, "T1", diag);
            } catch (RuntimeException re) {
                primaryErr = re;
                diag.append("T1:").append(re.getClass().getSimpleName());
                if (re.getMessage() != null) diag.append("(").append(re.getMessage()).append(")");
                diag.append("; ");
            }
            if (primary != null) {
                lastAudioTrackDiag = "";
                return primary;
            }

            if (config.offload || !androidx.media3.common.util.Util.isEncodingLinearPcm(config.encoding)) {
                diag.append("devs=").append(describeOutputDevices());
                lastAudioTrackDiag = diag.toString();
                if (primaryErr != null) throw primaryErr;
                throw new UnsupportedOperationException("AudioTrack init failed: " + lastAudioTrackDiag);
            }

            int minBuf = android.media.AudioTrack.getMinBufferSize(
                config.sampleRate, config.channelConfig, config.encoding);
            diag.append("minBuf=").append(minBuf).append(" ");
            int chCount = Math.max(1, Integer.bitCount(config.channelConfig));
            int frameBytes = Math.max(2, androidx.media3.common.util.Util.getPcmFrameSize(config.encoding, chCount));
            int buf1x = minBuf > 0
                ? alignFrameBytes(minBuf, frameBytes)
                : alignFrameBytes(Math.max(16_384, Math.min(config.bufferSize > 0 ? config.bufferSize : 32_768, 65_536)), frameBytes);
            int buf2x = minBuf > 0
                ? Math.min(131_072, alignFrameBytes(minBuf * 2, frameBytes))
                : alignFrameBytes(32_768, frameBytes);
            if (buf2x < buf1x) buf2x = buf1x;

            android.media.AudioAttributes safeAttrs = new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_UNKNOWN)
                .build();

            android.media.AudioTrack recovered = tryPcmFallbacks(config, safeAttrs, buf2x, buf1x, "T2-", diag);
            if (recovered != null) {
                lastAudioTrackDiag = "";
                return recovered;
            }

            try { Thread.sleep(90L); } catch (InterruptedException ignored) { }
            recovered = tryPcmFallbacks(config, safeAttrs, buf2x, buf1x, "T5-", diag);
            if (recovered != null) {
                lastAudioTrackDiag = "";
                return recovered;
            }

            diag.append("devs=").append(describeOutputDevices());
            lastAudioTrackDiag = diag.toString();
            throw new UnsupportedOperationException("AudioTrack init failed: " + lastAudioTrackDiag);
        }

        private String describeOutputDevices() {
            try {
                AudioManager am = (AudioManager) activity.getSystemService(android.content.Context.AUDIO_SERVICE);
                if (am == null) return "none";
                android.media.AudioDeviceInfo[] infos = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (infos == null || infos.length == 0) return "empty";
                StringBuilder out = new StringBuilder("[");
                int added = 0;
                for (android.media.AudioDeviceInfo d : infos) {
                    if (d == null) continue;
                    int tp = d.getType();
                    if (tp == 18 || tp == 7) continue; // skip telephony earpiece/BT SCO
                    if (added > 0) out.append(",");
                    String name = tp == 9 ? "HDMI" : tp == 10 ? "ARC" : tp == 29 ? "eARC"
                        : tp == 8 ? "BT" : tp == 2 ? "SPK" : tp == 11 ? "USB" : ("T" + tp);
                    out.append(name).append("(r=").append(java.util.Arrays.toString(d.getSampleRates()))
                        .append(",e=").append(java.util.Arrays.toString(d.getEncodings())).append(")");
                    added++;
                    if (added >= 3 || out.length() > 160) break;
                }
                return out.append("]").toString();
            } catch (Throwable t) {
                return "err:" + t.getClass().getSimpleName();
            }
        }
    }

    private boolean isDecoderOrSurfaceFailure(PlaybackException error) {
        if (error == null) return false;
        int code = error.errorCode;
        return code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
            || code == PlaybackException.ERROR_CODE_DECODING_FAILED
            || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
            || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
            || code == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
            || code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED
            || code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED;
    }

    private void scheduleLiveReconnect(String title, String url, int nextStage, String toastMsg, long delayMs) {
        cancelLiveReconnect();
        final long session = ++livePlaySessionId;
        releasePlayerInternal();
        if (!playerOpen || activity.isFinishing()) return;
        if (toastMsg != null && !toastMsg.isEmpty()) {
            Toast.makeText(activity, toastMsg, Toast.LENGTH_SHORT).show();
        }
        boolean compat = nextStage >= 2 || (nextStage == 0 && MobileCatalogEngine.prefs(activity).getBoolean("default_compat_decoder", false));
        liveReconnectRunnable = () -> {
            liveReconnectRunnable = null;
            if (activity.isFinishing() || !playerOpen || session != livePlaySessionId) return;
            startPlaybackAttempt(title, url, nextStage, compat, false, 0L, 0L, true);
        };
        mainHandler.postDelayed(liveReconnectRunnable, delayMs);
    }

    void startPlayback(String title, String url, boolean isVod, long expectedDurMs, long startPositionMs) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(activity);
        boolean defaultCompat = prefs.getBoolean("default_compat_decoder", false);
        startPlaybackAttempt(title, url, 0, defaultCompat, isVod, expectedDurMs, startPositionMs, false);
    }

    private void startPlaybackAttempt(String title, String url, int stage, boolean compatMode,
            boolean isVod, long expectedDurMs, long startPositionMs) {
        startPlaybackAttempt(title, url, stage, compatMode, isVod, expectedDurMs, startPositionMs, false);
    }

    private void startPlaybackAttempt(String title, String url, int stage, boolean compatMode,
            boolean isVod, long expectedDurMs, long startPositionMs, boolean isReconnect) {
        cancelLiveReconnect();
        ++livePlaySessionId;
        releasePlayerInternal();
        currentTitle = title == null ? "Channel" : title;
        currentUrl = url == null ? "" : url;
        if (!currentUrl.equals(activeExternalSubUrl)) {
            activeExternalSub = null;
            activeExternalSubUrl = "";
            pendingSelectExternalSub = false;
        }
        if (!isReconnect && (stage == 0 || !currentUrl.equals(lastLiveReconnectUrl))) {
            liveAutoReconnectAttempts = 0;
            liveSessionReconnectTotal = 0;
            safeAudioModeForUrl = false;
            audioRecoveryAttemptsForUrl = 0;
            lastAudioTrackDiag = "";
        }
        lastLiveReconnectUrl = currentUrl;
        recoveryStage = stage;
        compatSurfaceMode = compatMode;
        currentIsVod = isVod;
        currentExpectedDurMs = Math.max(0L, expectedDurMs);
        currentCompleted = false;
        lastVideoFps[0] = 0f;
        lastCallbackFrameAt.set(0L);
        callbackFrameCount.set(0);

        if (currentUrl.isEmpty()) {
            Toast.makeText(activity, "Invalid stream URL", Toast.LENGTH_SHORT).show();
            return;
        }

        if (stage == 0 && !isVod && !isReconnect) {
            engine.recordRecentChannel(activity, currentTitle, currentUrl);
        }

        requestAudioFocus();
        SharedPreferences prefs = MobileCatalogEngine.prefs(activity);
        boolean preferSoftware = stage >= 2;
        final boolean useSafeAudio = safeAudioModeForUrl || preferSoftware;
        final int primaryRateHz = resolvePreferredOutputSampleRate();
        final int targetSampleRateHz = audioRecoveryAttemptsForUrl == 3
            ? 0
            : (audioRecoveryAttemptsForUrl == 2 ? (primaryRateHz == 48000 ? 44100 : 48000) : primaryRateHz);
        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(activity) {
            @Override
            protected androidx.media3.exoplayer.audio.AudioSink buildAudioSink(
                    android.content.Context context,
                    boolean enableFloatOutput,
                    boolean enableAudioTrackPlaybackParams) {
                androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider bufferProvider =
                    new androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider.Builder()
                        .setMinPcmBufferDurationUs(useSafeAudio ? 350_000 : 250_000)
                        .setMaxPcmBufferDurationUs(1_000_000)
                        .build();
                AudioProcessor[] processors = useSafeAudio
                    ? new AudioProcessor[]{ new StereoFoldAudioProcessor(), new Normalize48kAudioProcessor(targetSampleRateHz) }
                    : new AudioProcessor[]{ new Normalize48kAudioProcessor(targetSampleRateHz) };
                DefaultAudioSink.Builder builder = (useSafeAudio
                    ? new DefaultAudioSink.Builder().setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                    : new DefaultAudioSink.Builder(context))
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(!useSafeAudio && enableAudioTrackPlaybackParams)
                    .setAudioProcessors(processors)
                    .setAudioTrackBufferSizeProvider(bufferProvider)
                    .setAudioTrackProvider(new ShieldSafeAudioTrackProvider());
                return builder.build();
            }
        }
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        renderersFactory.setMediaCodecSelector(buildCodecSelector(preferSoftware, useSafeAudio));

        DefaultHttpDataSource.Factory httpDataSourceFactory = new DefaultHttpDataSource.Factory()
            .setUserAgent("CanadianIPTV/0.6 AndroidMobile")
            .setConnectTimeoutMs(isVod ? 20_000 : 12_000)
            .setReadTimeoutMs(isVod ? 20_000 : 12_000)
            .setAllowCrossProtocolRedirects(true)
            .setKeepPostFor302Redirects(true);
        final int tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
            | DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
            | DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS;
        DefaultExtractorsFactory extractorsFactory = new DefaultExtractorsFactory()
            .setTsExtractorMode(TsExtractor.MODE_SINGLE_PMT)
            .setTsExtractorFlags(tsFlags)
            .setTsExtractorTimestampSearchBytes(isVod ? 2 * 1024 * 1024 : TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
        LoadErrorHandlingPolicy liveAwareErrorPolicy = new DefaultLoadErrorHandlingPolicy() {
            @Override public int getMinimumLoadableRetryCount(int dataType) {
                if (!isVod && dataType == C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE) {
                    return 0;
                }
                return super.getMinimumLoadableRetryCount(dataType);
            }

            @Override public long getRetryDelayMsFor(LoadErrorInfo loadErrorInfo) {
                if (!isVod) {
                    if (isBehindLiveWindowError(loadErrorInfo.exception)) {
                        return C.TIME_UNSET;
                    }
                    if (loadErrorInfo.mediaLoadData != null
                            && loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE) {
                        return C.TIME_UNSET;
                    }
                    if (loadErrorInfo.exception instanceof HttpDataSource.InvalidResponseCodeException) {
                        int code = ((HttpDataSource.InvalidResponseCodeException) loadErrorInfo.exception).responseCode;
                        if (code == 404 || code == 410) {
                            return C.TIME_UNSET;
                        }
                    }
                    return loadErrorInfo.errorCount <= 3
                        ? Math.min(1500L, Math.max(300L, (loadErrorInfo.errorCount - 1) * 500L))
                        : C.TIME_UNSET;
                }
                return super.getRetryDelayMsFor(loadErrorInfo);
            }
        };
        DefaultDataSource.Factory mediaDataSourceFactory = new DefaultDataSource.Factory(activity, httpDataSourceFactory);
        DefaultMediaSourceFactory mediaSourceFactory = new DefaultMediaSourceFactory(mediaDataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(liveAwareErrorPolicy);

        DefaultLoadControl loadControl = isVod
            ? new DefaultLoadControl.Builder()
                .setBufferDurationsMs(15_000, 60_000, 2_500, 10_000)
                .build()
            : new DefaultLoadControl.Builder()
                .setBufferDurationsMs(6_000, 20_000, 1_500, 3_500)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();

        ExoPlayer player = new ExoPlayer.Builder(activity, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build();
        if (useSafeAudio) {
            player.setTrackSelectionParameters(
                player.getTrackSelectionParameters().buildUpon()
                    .setMaxAudioChannelCount(2)
                    .build());
        }
        activePlayer = player;
        player.setPlayWhenReady(true);

        PlayerView playerView;
        if (compatMode) {
            playerView = (PlayerView) LayoutInflater.from(activity).inflate(R.layout.player_view_texture, null);
        } else {
            playerView = new PlayerView(activity);
        }
        playerView.setUseController(false);
        playerView.setKeepScreenOn(true);
        playerView.setPlayer(player);
        playerView.setBackgroundColor(Color.BLACK);
        activePlayerView = playerView;
        OpenSubtitlesV3Helper.applySubtitleViewStyle(playerView, prefs, 0, fullscreenMode ? 1.0f : 0.65f);

        FrameLayout frame = new FrameLayout(activity);
        frame.setBackgroundColor(Color.BLACK);
        frame.addView(playerView, new FrameLayout.LayoutParams(-1, -1));
        playerFrame = frame;

        // Stats HUD top-left
        statsHud = new TextView(activity);
        statsHud.setTextSize(10);
        statsHud.setTextColor(ThemeDialogs.WHITE);
        statsHud.setTypeface(Typeface.MONOSPACE);
        statsHud.setPadding(dp(8), dp(5), dp(8), dp(5));
        GradientDrawable hudBg = ThemeDialogs.round(activity, Color.argb(185, 10, 12, 16), 6);
        hudBg.setStroke(dp(1), Color.argb(90, 220, 48, 58));
        statsHud.setBackground(hudBg);
        boolean statsVisible = prefs.getBoolean("show_stats_hud", false);
        statsHud.setVisibility(statsVisible ? View.VISIBLE : View.GONE);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        hudLp.setMargins(dp(10), dp(10), dp(10), dp(10));
        frame.addView(statsHud, hudLp);

        buildTouchOverlay(frame, player, title, url, isVod, expectedDurMs, prefs);

        ViewCompat.setOnApplyWindowInsetsListener(frame, (v, insets) -> {
            Insets cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout());
            cutoutLeft = cutout.left;
            cutoutTop = cutout.top;
            cutoutRight = cutout.right;
            cutoutBottom = cutout.bottom;
            applyPlayerSafeInsets();
            return insets;
        });

        slotContainer.removeAllViews();
        slotContainer.addView(frame, new FrameLayout.LayoutParams(-1, -1));
        slotContainer.setVisibility(View.VISIBLE);

        playerOpen = true;
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applySystemUiAndWindowFlags();
        applyPlayerSafeInsets();
        ViewCompat.requestApplyInsets(frame);
        host.onLayoutStateChanged(true, fullscreenMode);

        // Prepare media
        OpenSubtitlesV3Helper.DownloadedSubtitle keepExternalSub =
            (activeExternalSub != null && currentUrl.equals(activeExternalSubUrl)) ? activeExternalSub : null;
        if (keepExternalSub != null) pendingSelectExternalSub = true;

        MediaItem.Builder mib = new MediaItem.Builder().setUri(Uri.parse(currentUrl));
        boolean useHls = isHlsStreamUrl(currentUrl);
        boolean disableChunkless = hlsDisableChunklessUrls.contains(currentUrl);
        if (useHls || disableChunkless) {
            mib.setMimeType(MimeTypes.APPLICATION_M3U8);
        }
        if (keepExternalSub != null) {
            mib.setSubtitleConfigurations(Collections.singletonList(keepExternalSub.toSubtitleConfiguration()));
        }
        MediaItem mediaItem = mib.build();
        if ((useHls || disableChunkless) && keepExternalSub == null) {
            HlsMediaSource.Factory hlsFactory = new HlsMediaSource.Factory(httpDataSourceFactory)
                .setLoadErrorHandlingPolicy(liveAwareErrorPolicy)
                .setTimestampAdjusterInitializationTimeoutMs(15_000L);
            if (disableChunkless) {
                hlsFactory.setAllowChunklessPreparation(false)
                    .setExtractorFactory(new DefaultHlsExtractorFactory());
            } else {
                hlsFactory.setExtractorFactory(new DefaultHlsExtractorFactory(tsFlags, true));
            }
            MediaSource hlsSource = hlsFactory.createMediaSource(mediaItem);
            if (startPositionMs > 1500L) {
                player.setMediaSource(hlsSource, startPositionMs);
            } else {
                player.setMediaSource(hlsSource);
            }
        } else {
            player.setMediaItem(mediaItem);
            if (startPositionMs > 1500L) {
                player.seekTo(startPositionMs);
            }
        }
        player.prepare();

        // Stats ticker
        statsRunnable = new Runnable() {
            @Override public void run() {
                if (activePlayer != player || !playerOpen) return;
                if (statsHud != null && statsHud.getVisibility() == View.VISIBLE) {
                    statsHud.setText(formatStatsText(player));
                }
                mainHandler.postDelayed(this, 1000L);
            }
        };
        if (statsVisible) mainHandler.post(statsRunnable);

        // VOD periodic progress saver
        if (isVod) {
            vodSaveRunnable = new Runnable() {
                @Override public void run() {
                    if (activePlayer != player || !playerOpen) return;
                    if (player.isPlaying()) saveCurrentVodProgressIfNeeded(false);
                    mainHandler.postDelayed(this, 15_000L);
                }
            };
            mainHandler.postDelayed(vodSaveRunnable, 15_000L);
        }

        // Frame callback + watchdog
        player.setVideoFrameMetadataListener((presentationTimeUs, releaseTimeNs, format, mediaFormat) -> {
            lastCallbackFrameAt.set(SystemClock.elapsedRealtime());
            callbackFrameCount.incrementAndGet();
            if (format != null && format.frameRate > 0f) lastVideoFps[0] = format.frameRate;
        });

        final long startClock = SystemClock.elapsedRealtime();
        final long[] lastPos = {0L};
        final long[] bufferingSince = {0L};
        final long[] readySince = {0L};
        final int[] backwardLoops = {0};
        final long[] firstLoopAt = {0L};
        final int[] liveEdgeJumps = {0};
        final long[] firstEdgeJumpAt = {0L};
        watchdogRunnable = new Runnable() {
            @Override public void run() {
                if (activePlayer != player || !playerOpen) return;
                long now = SystemClock.elapsedRealtime();
                long elapsed = now - startClock;
                int st = player.getPlaybackState();
                boolean playing = player.isPlaying();
                long pos = player.getCurrentPosition();

                if (st == Player.STATE_READY && playing) {
                    bufferingSince[0] = 0L;
                    if (readySince[0] == 0L) {
                        readySince[0] = now;
                    } else if (!isVod) {
                        long healthyMs = now - readySince[0];
                        if (healthyMs >= 45_000L && liveAutoReconnectAttempts > 0) {
                            liveAutoReconnectAttempts = 0;
                            backwardLoops[0] = 0;
                        }
                        if (healthyMs >= 300_000L && liveSessionReconnectTotal > 0) {
                            liveSessionReconnectTotal = 0;
                        }
                    }
                    if (!isVod && !player.isCurrentMediaItemSeekable() && pos >= 0L && pos < lastPos[0] - 1500L) {
                        if (firstLoopAt[0] == 0L || now - firstLoopAt[0] > 60_000L) {
                            firstLoopAt[0] = now;
                            backwardLoops[0] = 1;
                        } else {
                            backwardLoops[0]++;
                        }
                        lastPos[0] = pos;
                        if (backwardLoops[0] >= 2 && liveAutoReconnectAttempts < 4
                                && liveSessionReconnectTotal < MAX_LIVE_RECONNECTS_PER_SESSION) {
                            liveAutoReconnectAttempts++;
                            liveSessionReconnectTotal++;
                            scheduleLiveReconnect(currentTitle, currentUrl, recoveryStage,
                                "Stream looping — reconnecting to live edge…", 500L);
                            return;
                        }
                    } else if (pos > lastPos[0]) {
                        lastPos[0] = pos;
                    }
                } else {
                    readySince[0] = 0L;
                    if (st == Player.STATE_BUFFERING) {
                        if (bufferingSince[0] == 0L) bufferingSince[0] = now;
                        if (!isVod && now - bufferingSince[0] >= 20_000L && liveAutoReconnectAttempts < 4
                                && liveSessionReconnectTotal < MAX_LIVE_RECONNECTS_PER_SESSION) {
                            liveAutoReconnectAttempts++;
                            liveSessionReconnectTotal++;
                            boolean noVideoYet = player.getVideoFormat() == null && pos <= 0L;
                            String hlsAlt = (!isHlsStreamUrl(currentUrl) && liveAutoReconnectAttempts >= 2 && noVideoYet)
                                ? PlaylistStore.rewriteLiveOutputFormat(currentUrl, "m3u8") : currentUrl;
                            if (hlsAlt != null && !hlsAlt.equals(currentUrl)) {
                                scheduleLiveReconnect(currentTitle, hlsAlt, recoveryStage,
                                    "No tracks on .ts — switching stream to HLS (.m3u8)…", 700L);
                            } else {
                                scheduleLiveReconnect(currentTitle, currentUrl, recoveryStage,
                                    "Stream stalled buffering — reconnecting (" + liveAutoReconnectAttempts + "/4)…", 700L);
                            }
                            return;
                        }
                    } else {
                        bufferingSince[0] = 0L;
                    }
                }

                if (!compatMode && stage < 2 && elapsed > 8500L
                        && st == Player.STATE_READY
                        && callbackFrameCount.get() == 0 && player.getVideoFormat() != null) {
                    // Black video fallback -> switch to Compat TextureView + SW
                    startPlaybackAttempt(currentTitle, currentUrl, Math.max(1, stage + 1), true,
                        isVod, expectedDurMs, pos, true);
                    return;
                }
                if (overlayView != null && overlayView.getVisibility() == View.VISIBLE && overlayRebuilder != null && !seekingTouchActive) {
                    overlayRebuilder.run();
                }
                mainHandler.postDelayed(this, 1000L);
            }
        };
        mainHandler.postDelayed(watchdogRunnable, 1000L);

        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (activePlayer != player || !playerOpen) return;
                if (state == Player.STATE_ENDED) {
                    if (!isVod && liveAutoReconnectAttempts < 6
                            && liveSessionReconnectTotal < MAX_LIVE_RECONNECTS_PER_SESSION) {
                        liveAutoReconnectAttempts++;
                        liveSessionReconnectTotal++;
                        scheduleLiveReconnect(currentTitle, currentUrl, recoveryStage,
                            "Stream transition — reconnecting…", 650L);
                        return;
                    }
                    long pos = Math.max(0L, player.getCurrentPosition());
                    long dur = Math.max(player.getDuration() != C.TIME_UNSET ? player.getDuration() : 0L, currentExpectedDurMs);
                    currentCompleted = true;
                    saveCurrentVodProgressIfNeeded(true);
                    host.onVodProgressCompleted(currentUrl, pos, dur, false);
                }
                if (overlayRebuilder != null) overlayRebuilder.run();
            }

            @Override public void onIsPlayingChanged(boolean isPlaying) {
                if (overlayRebuilder != null) overlayRebuilder.run();
            }

            @Override public void onTracksChanged(Tracks tracks) {
                if (activePlayer != player || !playerOpen) return;
                if (pendingSelectExternalSub && activeExternalSub != null
                        && currentUrl.equals(activeExternalSubUrl)) {
                    for (Tracks.Group grp : tracks.getGroups()) {
                        if (grp.getType() != C.TRACK_TYPE_TEXT) continue;
                        TrackGroup tg = grp.getMediaTrackGroup();
                        for (int ti = 0; ti < grp.length; ti++) {
                            if (!grp.isTrackSupported(ti)) continue;
                            Format fmt = tg.getFormat(ti);
                            String lbl = fmt.label == null ? "" : fmt.label;
                            if (lbl.contains("[OSv3]")) {
                                pendingSelectExternalSub = false;
                                player.setTrackSelectionParameters(
                                    player.getTrackSelectionParameters().buildUpon()
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                        .setOverrideForType(new TrackSelectionOverride(tg, Collections.singletonList(ti)))
                                        .build()
                                );
                                if (overlayRebuilder != null) overlayRebuilder.run();
                                return;
                            }
                        }
                    }
                }
                if (overlayRebuilder != null) overlayRebuilder.run();
            }

            @Override public void onPlayerError(PlaybackException error) {
                if (activePlayer != player || !playerOpen) return;
                if (!isVod && (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                        || isBehindLiveWindowError(error) || isBehindLiveWindowError(error.getCause()))) {
                    long now = SystemClock.elapsedRealtime();
                    if (firstEdgeJumpAt[0] == 0L || now - firstEdgeJumpAt[0] > 60_000L) {
                        firstEdgeJumpAt[0] = now;
                        liveEdgeJumps[0] = 1;
                    } else {
                        liveEdgeJumps[0]++;
                    }
                    if (liveEdgeJumps[0] <= 3) {
                        player.seekToDefaultPosition();
                        player.prepare();
                        player.play();
                        return;
                    }
                }
                if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                        && (currentTitle.contains("Ⓨ") || currentUrl.toLowerCase(Locale.ROOT).contains("youtube.com/")
                        || currentUrl.toLowerCase(Locale.ROOT).contains("youtu.be/"))) {
                    final String webUrl = currentUrl;
                    close();
                    host.onPlaybackErrorExit();
                    ThemeDialogs.showMessage(activity, "▶", "YouTube / Web Stream",
                        currentTitle + " links to a YouTube webpage rather than a direct IPTV stream.\n\nOpen it in YouTube instead?",
                        "OPEN IN YOUTUBE", () -> {
                            try {
                                activity.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(webUrl)));
                            } catch (Throwable ignored) {
                                Toast.makeText(activity, "No app available to open link", Toast.LENGTH_SHORT).show();
                            }
                        },
                        null, null,
                        "CLOSE", null);
                    return;
                }
                if (isSampleQueueMappingError(error) && hlsDisableChunklessUrls.add(currentUrl)) {
                    if (!isVod) {
                        scheduleLiveReconnect(currentTitle, currentUrl, recoveryStage,
                            "Switching HLS stream to safe track mode…", 350L);
                    } else {
                        long errPos = Math.max(0L, player.getCurrentPosition());
                        activePlayer = null;
                        player.stop();
                        player.release();
                        final String recoveryUrl = currentUrl;
                        android.widget.Toast.makeText(activity,
                            "Switching HLS stream to safe track mode…", android.widget.Toast.LENGTH_SHORT).show();
                        mainHandler.postDelayed(() -> {
                            if (playerOpen && activePlayer == null && recoveryUrl.equals(currentUrl)) {
                                startPlaybackAttempt(currentTitle, currentUrl, stage, compatMode, true, expectedDurMs, errPos, true);
                            }
                        }, 350L);
                    }
                    return;
                }
                boolean audioFailure = isAudioTrackFailure(error);
                if (audioFailure && audioRecoveryAttemptsForUrl < (isVod ? 3 : 4)) {
                    audioRecoveryAttemptsForUrl++;
                    safeAudioModeForUrl = true;
                    long backoffMs = audioRecoveryAttemptsForUrl == 1 ? 1800L : 2200L;
                    if (!isVod) {
                        liveAutoReconnectAttempts++;
                        liveSessionReconnectTotal++;
                        int nextStage = audioRecoveryAttemptsForUrl <= 2 ? stage : Math.min(2, stage + 1);
                        scheduleLiveReconnect(currentTitle, currentUrl, nextStage,
                            audioRecoveryAttemptsForUrl == 1
                                ? "Switching to compatible stereo audio…"
                                : "Retrying safe audio mode (" + audioRecoveryAttemptsForUrl + "/4)…",
                            backoffMs);
                    } else {
                        long errPos = Math.max(0L, player.getCurrentPosition());
                        activePlayer = null;
                        player.stop();
                        player.release();
                        final String recoveryUrl = currentUrl;
                        android.widget.Toast.makeText(activity,
                            audioRecoveryAttemptsForUrl == 1
                                ? "Switching to compatible stereo audio…"
                                : "Retrying safe audio mode…",
                            android.widget.Toast.LENGTH_SHORT).show();
                        mainHandler.postDelayed(() -> {
                            if (playerOpen && activePlayer == null && recoveryUrl.equals(currentUrl)) {
                                startPlaybackAttempt(currentTitle, currentUrl, stage, compatMode, true, expectedDurMs, errPos, true);
                            }
                        }, backoffMs);
                    }
                    return;
                }
                String reasonTag = summarizePlaybackErrorReason(error);
                if (!isVod && liveAutoReconnectAttempts < 4
                        && liveSessionReconnectTotal < MAX_LIVE_RECONNECTS_PER_SESSION) {
                    liveAutoReconnectAttempts++;
                    liveSessionReconnectTotal++;
                    int nextStage = isDecoderOrSurfaceFailure(error) ? Math.min(2, stage + 1) : stage;
                    boolean currentlyHls = isHlsStreamUrl(currentUrl) || hlsDisableChunklessUrls.contains(currentUrl);
                    long backoffMs = computeLiveReconnectBackoffMs(currentlyHls, reasonTag, liveAutoReconnectAttempts);
                    scheduleLiveReconnect(currentTitle, currentUrl, nextStage,
                        "Stream interrupted (" + reasonTag + ") — reconnecting (" + liveAutoReconnectAttempts + "/4)…",
                        backoffMs);
                    return;
                }
                if (stage == 0) {
                    startPlaybackAttempt(currentTitle, currentUrl, 1, true, isVod, expectedDurMs, player.getCurrentPosition(), true);
                } else if (stage == 1) {
                    startPlaybackAttempt(currentTitle, currentUrl, 2, true, isVod, expectedDurMs, player.getCurrentPosition(), true);
                } else {
                    String msg = buildPlaybackErrorDetail(error);
                    ThemeDialogs.showMessage(activity, "!", "Playback Error",
                        currentTitle + " (" + reasonTag + ")\n\n" + msg,
                        "RETRY", () -> startPlaybackAttempt(currentTitle, currentUrl, 0, false, isVod, expectedDurMs, 0L, false),
                        null, null,
                        "CLOSE PLAYER", () -> {
                            close();
                            host.onPlaybackErrorExit();
                        });
                }
            }
        });

        frame.setOnClickListener(v -> toggleOverlay());
        showOverlay();
    }

    private void buildTouchOverlay(FrameLayout frame, ExoPlayer player, String title, String url,
            boolean isVod, long expectedDurMs, SharedPreferences prefs) {
        LinearLayout overlay = new LinearLayout(activity);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setBackgroundColor(Color.argb(196, 12, 15, 22));
        overlayView = overlay;

        // Top mini-header inside player overlay: Title + Fullscreen + Close
        LinearLayout topStrip = new LinearLayout(activity);
        topStrip.setOrientation(LinearLayout.HORIZONTAL);
        topStrip.setGravity(Gravity.CENTER_VERTICAL);
        topStrip.setPadding(dp(12), dp(8), dp(12), dp(6));
        overlay.addView(topStrip, new LinearLayout.LayoutParams(-1, -2));

        TextView titleLabel = ThemeDialogs.text(activity, "▶  " + title, 13, ThemeDialogs.WHITE, true);
        titleLabel.setSingleLine(true);
        titleLabel.setEllipsize(TextUtils.TruncateAt.END);
        topStrip.addView(titleLabel, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView fsBtn = miniPill("⛶ Full", Color.argb(200, 28, 34, 44), Color.argb(95, 255, 255, 255));
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(-2, dp(30));
        fsLp.rightMargin = dp(8);
        topStrip.addView(fsBtn, fsLp);
        fsBtn.setOnClickListener(v -> {
            toggleFullscreen();
            scheduleOverlayHide();
        });

        TextView closeBtn = miniPill("✕", Color.argb(210, 72, 22, 28), ThemeDialogs.RED);
        topStrip.addView(closeBtn, new LinearLayout.LayoutParams(dp(34), dp(30)));
        closeBtn.setOnClickListener(v -> close());

        // SeekBar row (visible when seekable)
        LinearLayout seekRow = new LinearLayout(activity);
        seekRow.setOrientation(LinearLayout.HORIZONTAL);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);
        seekRow.setPadding(dp(12), dp(2), dp(12), dp(4));
        overlay.addView(seekRow, new LinearLayout.LayoutParams(-1, -2));

        TextView posTxt = ThemeDialogs.text(activity, "0:00", 11, ThemeDialogs.WHITE, true);
        seekRow.addView(posTxt);

        SeekBar seekBar = new SeekBar(activity);
        seekBar.setMax(1000);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(0, -2, 1f);
        sbLp.leftMargin = dp(6);
        sbLp.rightMargin = dp(6);
        seekRow.addView(seekBar, sbLp);

        TextView durTxt = ThemeDialogs.text(activity, "0:00", 11, ThemeDialogs.MUTED, false);
        seekRow.addView(durTxt);

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && activePlayer == player) {
                    long dur = Math.max(player.getDuration() != C.TIME_UNSET ? player.getDuration() : 0L, expectedDurMs);
                    if (dur > 0L) {
                        long target = (dur * progress) / 1000L;
                        posTxt.setText(PlaylistStore.formatDurationMs(target));
                    }
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                seekingTouchActive = true;
                stopOverlayHide();
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                seekingTouchActive = false;
                if (activePlayer == player) {
                    long dur = Math.max(player.getDuration() != C.TIME_UNSET ? player.getDuration() : 0L, expectedDurMs);
                    if (dur > 0L) {
                        player.seekTo((dur * sb.getProgress()) / 1000L);
                    }
                }
                scheduleOverlayHide();
            }
        });

        // Control pills scroll row
        HorizontalScrollView scroll = new HorizontalScrollView(activity);
        scroll.setHorizontalScrollBarEnabled(false);
        overlay.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout ctrlRow = new LinearLayout(activity);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER_VERTICAL);
        ctrlRow.setPadding(dp(12), dp(4), dp(12), dp(8));
        scroll.addView(ctrlRow, new LinearLayout.LayoutParams(-2, -2));

        int navRest = Color.argb(195, 28, 34, 44);
        int navStroke = Color.argb(80, 255, 255, 255);
        int activeRest = Color.argb(210, 72, 22, 28);
        int activeStroke = ThemeDialogs.RED;
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, dp(34));
        cp.rightMargin = dp(8);

        TextView playBtn = miniPill("⏸ Pause", activeRest, activeStroke);
        TextView rewBtn = miniPill("⏪ -15s", navRest, navStroke);
        TextView fwdBtn = miniPill("+15s ⏩", navRest, navStroke);
        TextView nextBtn = miniPill("⏭ Next Ep", activeRest, activeStroke);
        TextView verBtn = miniPill("⇄ Versions", navRest, navStroke);
        TextView audioBtn = miniPill("♫ Audio", navRest, navStroke);
        TextView subsBtn = miniPill("CC Subs", navRest, navStroke);
        TextView speedBtn = miniPill("⚡ 1.0x", navRest, navStroke);
        TextView statsBtn = miniPill("📊 Stats", navRest, navStroke);
        TextView sleepBtn = miniPill("⏰ Sleep", navRest, navStroke);
        TextView fmtBtn = miniPill("⚙ Decoder", navRest, navStroke);
        TextView guideBtn = miniPill("▦ Guide", navRest, navStroke);

        ctrlRow.addView(playBtn, cp);
        ctrlRow.addView(rewBtn, cp);
        ctrlRow.addView(fwdBtn, cp);
        ctrlRow.addView(nextBtn, cp);
        ctrlRow.addView(verBtn, cp);
        ctrlRow.addView(audioBtn, cp);
        ctrlRow.addView(subsBtn, cp);
        ctrlRow.addView(speedBtn, cp);
        ctrlRow.addView(statsBtn, cp);
        ctrlRow.addView(sleepBtn, cp);
        ctrlRow.addView(fmtBtn, cp);
        ctrlRow.addView(guideBtn, new LinearLayout.LayoutParams(-2, dp(34)));

        // Recent channels strip
        HorizontalScrollView recScroll = new HorizontalScrollView(activity);
        recScroll.setHorizontalScrollBarEnabled(false);
        overlay.addView(recScroll, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout recRow = new LinearLayout(activity);
        recRow.setOrientation(LinearLayout.HORIZONTAL);
        recRow.setGravity(Gravity.CENTER_VERTICAL);
        recRow.setPadding(dp(12), dp(2), dp(12), dp(10));
        recScroll.addView(recRow, new LinearLayout.LayoutParams(-2, -2));

        final float[] speedValues = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f};
        final String[] speedLabels = {"0.5x", "0.75x", "1.0x (Normal)", "1.25x", "1.5x", "2.0x"};

        overlayRebuilder = () -> {
            if (activePlayer != player || !playerOpen) return;
            fsBtn.setText(fullscreenMode ? "⊡ Dock" : "⛶ Full");
            playBtn.setText(player.getPlayWhenReady() ? "⏸ Pause" : "▶ Play");

            long dur = Math.max(player.getDuration() != C.TIME_UNSET ? Math.max(0L, player.getDuration()) : 0L,
                isVod ? expectedDurMs : 0L);
            boolean seekable = player.isCurrentMediaItemSeekable() && dur > 0L;
            seekRow.setVisibility(seekable ? View.VISIBLE : View.GONE);
            rewBtn.setVisibility(seekable ? View.VISIBLE : View.GONE);
            fwdBtn.setVisibility(seekable ? View.VISIBLE : View.GONE);
            speedBtn.setVisibility(seekable ? View.VISIBLE : View.GONE);
            if (seekable && !seekingTouchActive) {
                long pos = Math.max(0L, player.getCurrentPosition());
                posTxt.setText(PlaylistStore.formatDurationMs(pos));
                durTxt.setText(PlaylistStore.formatDurationMs(dur));
                seekBar.setProgress((int) Math.min(1000L, (pos * 1000L) / dur));
            }

            if (seekable) {
                float sp = player.getPlaybackParameters().speed;
                speedBtn.setText("⚡ " + String.format(Locale.US, "%.2fx", sp).replace(".00x", ".0x"));
            }

            nextBtn.setVisibility(host.hasNextSeriesEpisode() ? View.VISIBLE : View.GONE);
            ArrayList<String[]> versions = isVod ? new ArrayList<>() : host.findOtherChannelVersions(title, url);
            if (versions.size() > 1) {
                verBtn.setVisibility(View.VISIBLE);
                verBtn.setText("⇄ (" + versions.size() + ")");
            } else {
                verBtn.setVisibility(View.GONE);
            }

            boolean statsOn = statsHud != null && statsHud.getVisibility() == View.VISIBLE;
            statsBtn.setText(statsOn ? "📊 On" : "📊 Stats");
            boolean sleepOn = sleepTimerEndAtMs > System.currentTimeMillis() && !sleepTimerLabel.isEmpty();
            sleepBtn.setText(sleepOn ? "⏰ " + sleepTimerLabel : "⏰ Sleep");

            boolean hasActiveSub = false;
            String activeSubLang = "";
            if (!player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
                for (Tracks.Group grp : player.getCurrentTracks().getGroups()) {
                    if (grp.getType() != C.TRACK_TYPE_TEXT) continue;
                    TrackGroup tg = grp.getMediaTrackGroup();
                    for (int ti = 0; ti < grp.length; ti++) {
                        if (grp.isTrackSelected(ti)) {
                            hasActiveSub = true;
                            Format fmt = tg.getFormat(ti);
                            if (fmt.language != null && !fmt.language.isEmpty() && !"und".equalsIgnoreCase(fmt.language)) {
                                activeSubLang = fmt.language.toUpperCase(Locale.ROOT);
                            } else if (fmt.label != null && fmt.label.contains("[OSv3]")) {
                                activeSubLang = "OSv3";
                            }
                            break;
                        }
                    }
                    if (hasActiveSub) break;
                }
            }
            if (hasActiveSub) {
                subsBtn.setText(activeSubLang.isEmpty() ? "CC On" : ("CC [" + activeSubLang + "]"));
                GradientDrawable sb = ThemeDialogs.round(activity, activeRest, 7);
                sb.setStroke(dp(1), activeStroke);
                subsBtn.setBackground(sb);
            } else {
                subsBtn.setText("CC Subs");
                GradientDrawable sb = ThemeDialogs.round(activity, navRest, 7);
                sb.setStroke(dp(1), navStroke);
                subsBtn.setBackground(sb);
            }

            // Recent row
            recRow.removeAllViews();
            if (!engine.recentChannels.isEmpty() && !isVod) {
                recScroll.setVisibility(View.VISIBLE);
                TextView lbl = ThemeDialogs.text(activity, "RECENT:", 10, ThemeDialogs.MUTED, true);
                LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(-2, -2);
                lLp.rightMargin = dp(8);
                recRow.addView(lbl, lLp);
                int limit = Math.min(5, engine.recentChannels.size());
                for (int i = 0; i < limit; i++) {
                    String[] rc = engine.recentChannels.get(i);
                    boolean cur = rc[1].equals(currentUrl);
                    TextView chip = miniPill((cur ? "▶ " : "") + rc[0],
                        cur ? activeRest : navRest, cur ? activeStroke : navStroke);
                    chip.setMaxWidth(dp(150));
                    chip.setSingleLine(true);
                    chip.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams rcp = new LinearLayout.LayoutParams(-2, dp(30));
                    rcp.rightMargin = dp(6);
                    recRow.addView(chip, rcp);
                    chip.setOnClickListener(cv -> {
                        if (!cur) host.onPlayStreamRequested(rc[0], rc[1], false, 0L, 0L);
                        else hideOverlay();
                    });
                }
                TextView clr = miniPill("Clear", activeRest, activeStroke);
                recRow.addView(clr, new LinearLayout.LayoutParams(-2, dp(30)));
                clr.setOnClickListener(cv -> {
                    engine.clearRecentChannels(activity);
                    if (overlayRebuilder != null) overlayRebuilder.run();
                });
            } else {
                recScroll.setVisibility(View.GONE);
            }
        };

        playBtn.setOnClickListener(v -> {
            if (player.getPlayWhenReady()) player.pause();
            else player.play();
            overlayRebuilder.run();
            scheduleOverlayHide();
        });
        rewBtn.setOnClickListener(v -> {
            player.seekTo(Math.max(0L, player.getCurrentPosition() - 15_000L));
            overlayRebuilder.run();
            scheduleOverlayHide();
        });
        fwdBtn.setOnClickListener(v -> {
            long dur = player.getDuration();
            long t = player.getCurrentPosition() + 15_000L;
            if (dur > 0L && dur != C.TIME_UNSET) t = Math.min(dur, t);
            player.seekTo(t);
            overlayRebuilder.run();
            scheduleOverlayHide();
        });
        nextBtn.setOnClickListener(v -> {
            saveCurrentVodProgressIfNeeded(true);
            host.playNextSeriesEpisode();
        });
        verBtn.setOnClickListener(v -> {
            stopOverlayHide();
            ArrayList<String[]> vers = host.findOtherChannelVersions(title, url);
            String[] labels = new String[vers.size()];
            int checked = -1;
            for (int i = 0; i < vers.size(); i++) {
                String[] ch = vers.get(i);
                labels[i] = ch[0] + " (" + ch[7] + ")";
                if (ch[2].equals(url)) checked = i;
            }
            ThemeDialogs.showMenu(activity, "⇄", "Channel Versions", labels, checked, idx -> {
                String[] picked = vers.get(idx);
                host.onPlayStreamRequested(picked[0], picked[2], false, 0L, 0L);
            }, "CANCEL");
        });
        audioBtn.setOnClickListener(v -> showTrackPicker(player, C.TRACK_TYPE_AUDIO, overlayRebuilder));
        subsBtn.setOnClickListener(v -> showTrackPicker(player, C.TRACK_TYPE_TEXT, overlayRebuilder));
        speedBtn.setOnClickListener(v -> {
            stopOverlayHide();
            float curSpeed = player.getPlaybackParameters().speed;
            int idxCur = 2;
            for (int i = 0; i < speedValues.length; i++) {
                if (Math.abs(speedValues[i] - curSpeed) < 0.05f) { idxCur = i; break; }
            }
            ThemeDialogs.showMenu(activity, "⚡", "Playback Speed", speedLabels, idxCur, idx -> {
                player.setPlaybackParameters(new PlaybackParameters(speedValues[idx]));
                overlayRebuilder.run();
                scheduleOverlayHide();
            }, "CANCEL");
        });
        statsBtn.setOnClickListener(v -> {
            boolean next = statsHud != null && statsHud.getVisibility() != View.VISIBLE;
            prefs.edit().putBoolean("show_stats_hud", next).apply();
            if (statsHud != null) statsHud.setVisibility(next ? View.VISIBLE : View.GONE);
            if (next && statsRunnable != null) {
                mainHandler.removeCallbacks(statsRunnable);
                mainHandler.post(statsRunnable);
            }
            overlayRebuilder.run();
            scheduleOverlayHide();
        });
        sleepBtn.setOnClickListener(v -> showSleepDialog(overlayRebuilder));
        fmtBtn.setOnClickListener(v -> showDecoderPicker(player));
        guideBtn.setOnClickListener(v -> {
            if (fullscreenMode) setFullscreen(false);
            hideOverlay();
            host.onNavigateToGuide();
        });

        overlay.setOnClickListener(v -> scheduleOverlayHide());
        frame.addView(overlay, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        overlayRebuilder.run();
    }

    private void showOverlay() {
        if (overlayView == null) return;
        overlayView.setVisibility(View.VISIBLE);
        if (overlayRebuilder != null) overlayRebuilder.run();
        scheduleOverlayHide();
    }

    private void hideOverlay() {
        stopOverlayHide();
        if (overlayView != null) overlayView.setVisibility(View.GONE);
    }

    private void toggleOverlay() {
        if (overlayView == null) return;
        if (overlayView.getVisibility() == View.VISIBLE) hideOverlay();
        else showOverlay();
    }

    private void stopOverlayHide() {
        if (hideOverlayRunnable != null) {
            mainHandler.removeCallbacks(hideOverlayRunnable);
            hideOverlayRunnable = null;
        }
    }

    private void scheduleOverlayHide() {
        stopOverlayHide();
        hideOverlayRunnable = this::hideOverlay;
        mainHandler.postDelayed(hideOverlayRunnable, 4500L);
    }

    private void showTrackPicker(ExoPlayer player, int trackType, Runnable onDone) {
        stopOverlayHide();
        Tracks tracks = player.getCurrentTracks();
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<TrackSelectionOverride> overrides = new ArrayList<>();
        if (trackType == C.TRACK_TYPE_TEXT) {
            labels.add("Off (Disabled)");
            overrides.add(null);
        }
        int checked = trackType == C.TRACK_TYPE_TEXT ? 0 : -1;
        for (Tracks.Group grp : tracks.getGroups()) {
            if (grp.getType() != trackType) continue;
            TrackGroup tg = grp.getMediaTrackGroup();
            for (int i = 0; i < grp.length; i++) {
                if (!grp.isTrackSupported(i)) continue;
                Format fmt = tg.getFormat(i);
                String lang = fmt.language != null && !fmt.language.isEmpty() ? fmt.language.toUpperCase(Locale.ROOT) : "Track";
                String name = fmt.label != null && !fmt.label.isEmpty() ? fmt.label : (fmt.codecs != null ? fmt.codecs : "");
                String txt = name.isEmpty() ? lang : (lang + " • " + name);
                if (fmt.channelCount > 0 && trackType == C.TRACK_TYPE_AUDIO) {
                    txt += " (" + fmt.channelCount + "ch)";
                }
                if (grp.isTrackSelected(i)) checked = labels.size();
                labels.add(txt);
                overrides.add(new TrackSelectionOverride(tg, Collections.singletonList(i)));
            }
        }

        if (trackType == C.TRACK_TYPE_TEXT) {
            final String curUrl = currentUrl == null ? "" : currentUrl;
            final String curTitle = currentTitle == null ? "" : currentTitle;
            final boolean hasExternalActive = activeExternalSub != null && curUrl.equals(activeExternalSubUrl);
            int embeddedCount = labels.size() - 1;

            if (embeddedCount <= 0 && !hasExternalActive) {
                if (currentIsVod) {
                    openOpenSubtitlesDialog(player, curTitle, curUrl, onDone);
                    return;
                }
                Dialog d = ThemeDialogs.showMessagePrimaryFocus(activity, "CC", "Subtitles",
                    "This stream has no embedded subtitles.\n\nSearch OpenSubtitles v3 manually by movie or TV show title?",
                    "🔍  OPENSUBTITLES V3",
                    () -> openOpenSubtitlesDialog(player, curTitle, curUrl, onDone),
                    "Aa  STYLE",
                    () -> showSubtitleAppearanceMenu(onDone),
                    "CANCEL", null);
                d.setOnDismissListener(dlg -> scheduleOverlayHide());
                return;
            }

            final int trackOptionCount = labels.size();
            final int openSubSearchRow = labels.size();
            labels.add("🌐  Search OpenSubtitles v3…");
            final int syncRow = hasExternalActive ? labels.size() : -1;
            if (hasExternalActive) {
                String offTxt = activeExternalSub.offsetMs == 0
                    ? "0.0s"
                    : String.format(Locale.US, "%+.1fs", activeExternalSub.offsetMs / 1000.0);
                labels.add("⏱  Subtitle Timing Sync (" + offTxt + ")…");
            }
            final int appearanceRow = labels.size();
            labels.add("Aa  Subtitle Size, Style & Language…");

            Dialog d = ThemeDialogs.showMenu(activity, "CC",
                "Subtitles (" + Math.max(0, embeddedCount) + ")",
                labels.toArray(new String[0]), checked, idx -> {
                    if (idx == 0) {
                        pendingSelectExternalSub = false;
                        player.setTrackSelectionParameters(
                            player.getTrackSelectionParameters().buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                .build()
                        );
                        if (onDone != null) onDone.run();
                    } else if (idx > 0 && idx < trackOptionCount) {
                        pendingSelectExternalSub = false;
                        player.setTrackSelectionParameters(
                            player.getTrackSelectionParameters().buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(overrides.get(idx))
                                .build()
                        );
                        if (onDone != null) onDone.run();
                    } else if (idx == openSubSearchRow) {
                        openOpenSubtitlesDialog(player, curTitle, curUrl, onDone);
                    } else if (syncRow >= 0 && idx == syncRow) {
                        showSubtitleSyncDialog(player, curUrl, onDone);
                    } else if (idx == appearanceRow) {
                        showSubtitleAppearanceMenu(onDone);
                    }
                }, "CANCEL");
            d.setOnDismissListener(dlg -> scheduleOverlayHide());
            return;
        }

        if (labels.isEmpty()) {
            Toast.makeText(activity, "No alternate audio tracks available", Toast.LENGTH_SHORT).show();
            scheduleOverlayHide();
            return;
        }
        Dialog d = ThemeDialogs.showMenu(activity, "♫", "Audio Track",
            labels.toArray(new String[0]), checked, idx -> {
                TrackSelectionOverride ov = overrides.get(idx);
                androidx.media3.common.TrackSelectionParameters.Builder pb = player.getTrackSelectionParameters().buildUpon();
                if (ov == null) {
                    pb.setTrackTypeDisabled(trackType, true);
                } else {
                    pb.setTrackTypeDisabled(trackType, false).setOverrideForType(ov);
                }
                player.setTrackSelectionParameters(pb.build());
                if (onDone != null) onDone.run();
                scheduleOverlayHide();
            }, "CANCEL");
        d.setOnDismissListener(dlg -> scheduleOverlayHide());
    }

    private void showSubtitleAppearanceMenu(Runnable onDone) {
        stopOverlayHide();
        SharedPreferences prefs = MobileCatalogEngine.prefs(activity);
        String prefLang = OpenSubtitlesV3Helper.getLanguageLabel(
            prefs.getString(OpenSubtitlesV3Helper.PREF_SUB_LANG, "eng"));
        int textSp = prefs.getInt(OpenSubtitlesV3Helper.PREF_SUB_TEXT_SP, 24);
        int styleIdx = Math.max(0, Math.min(OpenSubtitlesV3Helper.STYLE_LABELS.length - 1,
            prefs.getInt(OpenSubtitlesV3Helper.PREF_SUB_STYLE, 0)));
        String[] opts = {
            "🌐  Preferred Language: " + prefLang,
            "Aa  Text Size: " + textSp + " sp",
            "🎨  Style: " + OpenSubtitlesV3Helper.STYLE_LABELS[styleIdx]
        };
        Dialog d = ThemeDialogs.showMenu(activity, "Aa", "Subtitle Settings", opts, -1, idx -> {
            if (idx == 0) showSubtitleLanguagePicker(onDone);
            else if (idx == 1) showSubtitleSizePicker(onDone);
            else if (idx == 2) showSubtitleStylePicker(onDone);
        }, "CLOSE");
        d.setOnDismissListener(dlg -> scheduleOverlayHide());
    }

    private void showSubtitleLanguagePicker(Runnable onDone) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(activity);
        String cur = prefs.getString(OpenSubtitlesV3Helper.PREF_SUB_LANG, "eng");
        int curIdx = 0;
        for (int i = 0; i < OpenSubtitlesV3Helper.LANG_CODES.length; i++) {
            if (OpenSubtitlesV3Helper.LANG_CODES[i].equalsIgnoreCase(cur)) { curIdx = i; break; }
        }
        Dialog d = ThemeDialogs.showMenu(activity, "🌐", "Preferred Subtitle Language",
            OpenSubtitlesV3Helper.LANG_LABELS, curIdx, idx -> {
                prefs.edit().putString(OpenSubtitlesV3Helper.PREF_SUB_LANG, OpenSubtitlesV3Helper.LANG_CODES[idx]).apply();
                clearOpenSubSearchCache();
                if (onDone != null) onDone.run();
            }, "CANCEL");
        d.setOnDismissListener(dlg -> scheduleOverlayHide());
    }

    private void showSubtitleSizePicker(Runnable onDone) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(activity);
        int curSp = prefs.getInt(OpenSubtitlesV3Helper.PREF_SUB_TEXT_SP, 24);
        int curIdx = 1;
        for (int i = 0; i < OpenSubtitlesV3Helper.TEXT_SP_VALUES.length; i++) {
            if (OpenSubtitlesV3Helper.TEXT_SP_VALUES[i] == curSp) { curIdx = i; break; }
        }
        Dialog d = ThemeDialogs.showMenu(activity, "Aa", "Subtitle Text Size",
            OpenSubtitlesV3Helper.TEXT_SP_LABELS, curIdx, idx -> {
                prefs.edit().putInt(OpenSubtitlesV3Helper.PREF_SUB_TEXT_SP, OpenSubtitlesV3Helper.TEXT_SP_VALUES[idx]).apply();
                refreshSubtitleAppearance();
                if (onDone != null) onDone.run();
            }, "CANCEL");
        d.setOnDismissListener(dlg -> scheduleOverlayHide());
    }

    private void showSubtitleStylePicker(Runnable onDone) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(activity);
        int curStyle = Math.max(0, Math.min(OpenSubtitlesV3Helper.STYLE_LABELS.length - 1,
            prefs.getInt(OpenSubtitlesV3Helper.PREF_SUB_STYLE, 0)));
        Dialog d = ThemeDialogs.showMenu(activity, "🎨", "Subtitle Appearance Style",
            OpenSubtitlesV3Helper.STYLE_LABELS, curStyle, idx -> {
                prefs.edit().putInt(OpenSubtitlesV3Helper.PREF_SUB_STYLE, idx).apply();
                refreshSubtitleAppearance();
                if (onDone != null) onDone.run();
            }, "CANCEL");
        d.setOnDismissListener(dlg -> scheduleOverlayHide());
    }

    private void showSubtitleSyncDialog(ExoPlayer player, String url, Runnable onDone) {
        if (activePlayer != player || !playerOpen || activeExternalSub == null || !url.equals(activeExternalSubUrl)) {
            return;
        }
        stopOverlayHide();
        final OpenSubtitlesV3Helper.DownloadedSubtitle curSub = activeExternalSub;
        String offStr = curSub.offsetMs == 0
            ? "0.0s (Default)"
            : String.format(Locale.US, "%+.1fs", curSub.offsetMs / 1000.0);
        String[] opts = {
            "⏪  Earlier  -2.0s",
            "⏪  Earlier  -0.5s",
            "↺   Reset Sync  (0.0s)",
            "⏩  Later    +0.5s",
            "⏩  Later    +2.0s"
        };
        final int[] deltas = {-2000, -500, 0, 500, 2000};
        final boolean[] reopenLoop = {false};
        Dialog d = ThemeDialogs.showMenu(activity, "⏱", "Subtitle Sync  •  " + offStr, opts, 2, idx -> {
            int nextOffset = idx == 2 ? 0 : (curSub.offsetMs + deltas[idx]);
            reopenLoop[0] = true;
            applyExternalSubtitleOffset(player, url, curSub, nextOffset, () -> {
                if (onDone != null) onDone.run();
                if (playerOpen && activePlayer == player) {
                    showSubtitleSyncDialog(player, url, onDone);
                }
            });
        }, "DONE");
        d.setOnDismissListener(dlg -> {
            if (!reopenLoop[0]) scheduleOverlayHide();
        });
    }

    private void applyExternalSubtitleOffset(ExoPlayer player, String url,
            OpenSubtitlesV3Helper.DownloadedSubtitle sourceSub, int newOffsetMs, Runnable onDone) {
        subtitleExecutor.execute(() -> {
            try {
                File cacheDir = new File(activity.getCacheDir(), "subtitles_v3");
                File shiftedFile = OpenSubtitlesV3Helper.writeShiftedSubtitleFile(
                    cacheDir,
                    sourceSub.entry.id + "_" + Math.abs(sourceSub.entry.url.hashCode()),
                    sourceSub.rawContent,
                    sourceSub.formatExt,
                    newOffsetMs);
                OpenSubtitlesV3Helper.DownloadedSubtitle shiftedSub =
                    new OpenSubtitlesV3Helper.DownloadedSubtitle(
                        sourceSub.entry, sourceSub.rawContent, sourceSub.formatExt,
                        sourceSub.mimeType, shiftedFile, newOffsetMs);
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || !playerOpen || activePlayer != player
                            || !url.equals(currentUrl)) {
                        return;
                    }
                    attachExternalSubtitleInPlace(player, url, shiftedSub);
                    Toast.makeText(activity,
                        "Subtitle sync: " + String.format(Locale.US, "%+.1fs", newOffsetMs / 1000.0),
                        Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing()) {
                        Toast.makeText(activity, "Sync update failed: " + MobileCatalogEngine.safeError(e), Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private void attachExternalSubtitleInPlace(ExoPlayer player, String url,
            OpenSubtitlesV3Helper.DownloadedSubtitle downloaded) {
        if (player == null || !playerOpen || activePlayer != player) return;
        boolean seekable = player.isCurrentMediaItemSeekable();
        long curPos = seekable ? Math.max(0L, player.getCurrentPosition()) : 0L;
        boolean wasPlaying = player.getPlayWhenReady();

        activeExternalSub = downloaded;
        activeExternalSubUrl = url;
        pendingSelectExternalSub = downloaded != null;

        MediaItem.Builder mib = new MediaItem.Builder().setUri(Uri.parse(url));
        if (isHlsStreamUrl(url)) mib.setMimeType(MimeTypes.APPLICATION_M3U8);
        if (downloaded != null) {
            mib.setSubtitleConfigurations(Collections.singletonList(downloaded.toSubtitleConfiguration()));
        }
        MediaItem updated = mib.build();

        player.setTrackSelectionParameters(
            player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, downloaded == null)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .build()
        );
        if (seekable && curPos > 0L) {
            player.setMediaItem(updated, curPos);
        } else {
            player.setMediaItem(updated);
        }
        player.prepare();
        player.setPlayWhenReady(wasPlaying);
        refreshSubtitleAppearance();
    }

    private void openOpenSubtitlesDialog(ExoPlayer player, String streamTitle, String url, Runnable onDone) {
        stopOverlayHide();
        SharedPreferences prefs = MobileCatalogEngine.prefs(activity);
        final String prefLang = prefs.getString(OpenSubtitlesV3Helper.PREF_SUB_LANG, "eng");

        OpenSubtitlesV3Helper.VideoContext initialCtx;
        if (lastOpenSubQueryOverride != null && url.equals(lastOpenSubQueryOverrideUrl)) {
            initialCtx = lastOpenSubQueryOverride;
        } else {
            String yearHint = engine.vodYearHintByUrl.get(url);
            String imdbHint = engine.vodImdbHintByUrl.get(url);
            boolean seriesHint = Boolean.TRUE.equals(engine.vodSeriesHintByUrl.get(url));
            initialCtx = OpenSubtitlesV3Helper.parseContext(streamTitle, url, yearHint, imdbHint, seriesHint);
        }

        String[] xt = engine.findXtreamForUrl(activity, url);
        final String xtSrv = xt != null ? xt[0] : "";
        final String xtUsr = xt != null ? xt[1] : "";
        final String xtPwd = xt != null ? xt[2] : "";

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);

        TextView matchSummary = ThemeDialogs.text(activity, "Searching for " + initialCtx.displaySummary() + "…",
            12, ThemeDialogs.MUTED, false);
        matchSummary.setSingleLine(true);
        matchSummary.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(matchSummary, new LinearLayout.LayoutParams(-1, -2));

        HorizontalScrollView actionScroll = new HorizontalScrollView(activity);
        actionScroll.setHorizontalScrollBarEnabled(false);
        actionScroll.setFocusable(false);
        LinearLayout.LayoutParams arp = new LinearLayout.LayoutParams(-1, -2);
        arp.topMargin = dp(10);
        content.addView(actionScroll, arp);

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        actionScroll.addView(actionRow, new LinearLayout.LayoutParams(-2, -2));

        TextView editSearchBtn = ThemeDialogs.pill(activity, "🔍 Edit Search", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        editSearchBtn.setPadding(dp(10), dp(7), dp(10), dp(7));
        editSearchBtn.setTextSize(12);
        LinearLayout.LayoutParams abp1 = new LinearLayout.LayoutParams(-2, -2);
        abp1.rightMargin = dp(6);
        actionRow.addView(editSearchBtn, abp1);

        TextView switchTitleBtn = ThemeDialogs.pill(activity, "⇄ Switch Match", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        switchTitleBtn.setPadding(dp(10), dp(7), dp(10), dp(7));
        switchTitleBtn.setTextSize(12);
        switchTitleBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams abp2 = new LinearLayout.LayoutParams(-2, -2);
        abp2.rightMargin = dp(6);
        actionRow.addView(switchTitleBtn, abp2);

        TextView filterBtn = ThemeDialogs.pill(activity,
            "all".equals(prefLang) ? "🌐 All Langs" : "🌐 " + OpenSubtitlesV3Helper.getLanguageLabel(prefLang),
            ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        filterBtn.setPadding(dp(10), dp(7), dp(10), dp(7));
        filterBtn.setTextSize(12);
        filterBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams abp3 = new LinearLayout.LayoutParams(-2, -2);
        abp3.rightMargin = dp(6);
        actionRow.addView(filterBtn, abp3);

        TextView styleBtn = ThemeDialogs.pill(activity, "Aa Style", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        styleBtn.setPadding(dp(10), dp(7), dp(10), dp(7));
        styleBtn.setTextSize(12);
        actionRow.addView(styleBtn, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout statusBox = new LinearLayout(activity);
        statusBox.setOrientation(LinearLayout.HORIZONTAL);
        statusBox.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(-1, -2);
        sbp.topMargin = dp(14);
        content.addView(statusBox, sbp);

        ProgressBar spinner = new ProgressBar(activity);
        spinner.setIndeterminate(true);
        spinner.getIndeterminateDrawable().setColorFilter(ThemeDialogs.RED, PorterDuff.Mode.SRC_IN);
        LinearLayout.LayoutParams spp = new LinearLayout.LayoutParams(dp(26), dp(26));
        spp.rightMargin = dp(12);
        statusBox.addView(spinner, spp);

        TextView statusMsg = ThemeDialogs.text(activity, "Matching IMDb & querying OpenSubtitles v3…", 13, ThemeDialogs.WHITE, false);
        statusBox.addView(statusMsg, new LinearLayout.LayoutParams(0, -2, 1f));

        ListView resultList = new ListView(activity);
        resultList.setDivider(new ColorDrawable(ThemeDialogs.DIVIDER));
        resultList.setDividerHeight(1);
        resultList.setSelector(new ColorDrawable(ThemeDialogs.RED_DARK));
        resultList.setDrawSelectorOnTop(false);
        resultList.setVisibility(View.GONE);
        int maxListPx = Math.max(dp(150), Math.min(dp(260), (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.36f)));
        LinearLayout.LayoutParams lpList = new LinearLayout.LayoutParams(-1, maxListPx);
        lpList.topMargin = dp(10);
        content.addView(resultList, lpList);

        final OpenSubtitlesV3Helper.SearchBundle[] bundleRef = {null};
        final boolean[] prefOnlyFilter = {!"all".equals(prefLang)};
        final boolean[] destroyed = {false};
        final ArrayList<OpenSubtitlesV3Helper.SubtitleEntry> visibleSubs = new ArrayList<>();

        final BaseAdapter subAdapter = new BaseAdapter() {
            @Override public int getCount() { return visibleSubs.size(); }
            @Override public Object getItem(int position) { return visibleSubs.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                TextView row;
                if (convertView instanceof TextView) {
                    row = (TextView) convertView;
                } else {
                    row = ThemeDialogs.text(activity, "", 13, ThemeDialogs.WHITE, false);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(12), dp(9), dp(12), dp(9));
                    row.setSingleLine(true);
                    row.setEllipsize(TextUtils.TruncateAt.END);
                    row.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, dp(44)));
                }
                OpenSubtitlesV3Helper.SubtitleEntry sub = visibleSubs.get(position);
                boolean isCur = activeExternalSub != null && url.equals(activeExternalSubUrl)
                    && sub.url.equals(activeExternalSub.entry.url);
                String line = (isCur ? "✓  " : "")
                    + sub.langName
                    + (sub.detailLabel != null && !sub.detailLabel.isEmpty()
                        ? "  •  " + sub.detailLabel
                        : "  •  Track #" + (position + 1));
                row.setText(line);
                row.setTextColor(ThemeDialogs.WHITE);
                row.setTypeface(Typeface.DEFAULT, isCur ? Typeface.BOLD : Typeface.NORMAL);
                row.setBackgroundColor(isCur ? ThemeDialogs.RED_DARK : Color.TRANSPARENT);
                return row;
            }
        };
        resultList.setAdapter(subAdapter);

        final Runnable applyFilterAndRender = () -> {
            OpenSubtitlesV3Helper.SearchBundle b = bundleRef[0];
            if (b == null || destroyed[0]) return;
            spinner.setVisibility(View.GONE);

            if (b.activeMatch != null) {
                String srcNote = b.sourceUsed.isEmpty() ? "" : "  •  " + b.sourceUsed;
                String epNote = (b.queryContext != null && b.queryContext.isSeries && b.queryContext.episode > 0)
                    ? String.format(Locale.US, "  •  S%02dE%02d", b.queryContext.season, b.queryContext.episode) : "";
                matchSummary.setText("Match: " + b.activeMatch.label() + epNote + srcNote);
                matchSummary.setTextColor(ThemeDialogs.GREEN);
            } else {
                matchSummary.setText("Title: " + (b.queryContext != null ? b.queryContext.displaySummary() : streamTitle));
                matchSummary.setTextColor(ThemeDialogs.MUTED);
            }

            if (b.titleMatches.size() > 1) {
                switchTitleBtn.setVisibility(View.VISIBLE);
                switchTitleBtn.setText("⇄ Match (" + b.titleMatches.size() + ")");
            } else {
                switchTitleBtn.setVisibility(View.GONE);
            }

            String curPrefLang = prefs.getString(OpenSubtitlesV3Helper.PREF_SUB_LANG, "eng");
            ArrayList<OpenSubtitlesV3Helper.SubtitleEntry> prefMatched = new ArrayList<>();
            ArrayList<OpenSubtitlesV3Helper.SubtitleEntry> otherLangs = new ArrayList<>();
            for (OpenSubtitlesV3Helper.SubtitleEntry s : b.subtitles) {
                if (!"all".equals(curPrefLang) && OpenSubtitlesV3Helper.matchesPreferredLanguage(s.langCode, curPrefLang)) {
                    prefMatched.add(s);
                } else {
                    otherLangs.add(s);
                }
            }
            if (prefOnlyFilter[0] && prefMatched.isEmpty() && !b.subtitles.isEmpty()) {
                prefOnlyFilter[0] = false;
            }
            visibleSubs.clear();
            if ("all".equals(curPrefLang)) {
                visibleSubs.addAll(b.subtitles);
            } else if (prefOnlyFilter[0]) {
                visibleSubs.addAll(prefMatched);
            } else {
                visibleSubs.addAll(prefMatched);
                visibleSubs.addAll(otherLangs);
            }
            subAdapter.notifyDataSetChanged();

            if (!"all".equals(curPrefLang) && !b.subtitles.isEmpty()) {
                filterBtn.setVisibility(View.VISIBLE);
                filterBtn.setText(prefOnlyFilter[0]
                    ? "🌐 " + OpenSubtitlesV3Helper.getLanguageLabel(curPrefLang) + " (" + prefMatched.size() + ")"
                    : "🌐 All (" + b.subtitles.size() + ")");
            } else {
                filterBtn.setVisibility(View.GONE);
            }

            if (visibleSubs.isEmpty()) {
                resultList.setVisibility(View.GONE);
                statusBox.setVisibility(View.VISIBLE);
                statusMsg.setText(b.errorMessage != null && !b.errorMessage.isEmpty()
                    ? b.errorMessage
                    : "No OpenSubtitles v3 entries found for this title.");
                editSearchBtn.requestFocus();
            } else {
                statusBox.setVisibility(View.GONE);
                resultList.setVisibility(View.VISIBLE);
                resultList.requestFocus();
            }
        };

        final Dialog dialog = ThemeDialogs.showCustom(activity, "🌐", "OpenSubtitles v3",
            "ZERO-LOGIN", content, "CLOSE", dlg -> {
                destroyed[0] = true;
                scheduleOverlayHide();
            }, editSearchBtn);

        final BiConsumer<OpenSubtitlesV3Helper.VideoContext, String> runSearch = (queryCtx, explicitImdb) -> {
            spinner.setVisibility(View.VISIBLE);
            statusBox.setVisibility(View.VISIBLE);
            resultList.setVisibility(View.GONE);
            matchSummary.setText("Searching OpenSubtitles v3 for " + queryCtx.displaySummary() + "…");
            matchSummary.setTextColor(ThemeDialogs.MUTED);
            statusMsg.setText("Matching IMDb & fetching available tracks…");
            final String searchPrefLang = prefs.getString(OpenSubtitlesV3Helper.PREF_SUB_LANG, "eng");

            subtitleExecutor.execute(() -> {
                OpenSubtitlesV3Helper.SearchBundle bundle = OpenSubtitlesV3Helper.searchOpenSubtitles(
                    queryCtx, searchPrefLang, xtSrv, xtUsr, xtPwd, explicitImdb);
                activity.runOnUiThread(() -> {
                    if (destroyed[0] || activity.isFinishing() || !playerOpen || activePlayer != player
                            || !url.equals(currentUrl)) {
                        return;
                    }
                    bundleRef[0] = bundle;
                    if (bundle.errorMessage == null && !bundle.subtitles.isEmpty()) {
                        lastOpenSubBundle = bundle;
                        lastOpenSubBundleUrl = url;
                    }
                    applyFilterAndRender.run();
                });
            });
        };

        filterBtn.setOnClickListener(v -> {
            if (bundleRef[0] == null || bundleRef[0].subtitles.isEmpty()) return;
            prefOnlyFilter[0] = !prefOnlyFilter[0];
            applyFilterAndRender.run();
        });

        styleBtn.setOnClickListener(v -> showSubtitleAppearanceMenu(() -> {
            if (!destroyed[0]) {
                prefOnlyFilter[0] = !"all".equals(prefs.getString(OpenSubtitlesV3Helper.PREF_SUB_LANG, "eng"));
                applyFilterAndRender.run();
            }
            if (onDone != null) onDone.run();
        }));

        editSearchBtn.setOnClickListener(v -> {
            OpenSubtitlesV3Helper.VideoContext baseCtx =
                bundleRef[0] != null && bundleRef[0].queryContext != null ? bundleRef[0].queryContext : initialCtx;
            dialog.dismiss();
            openOpenSubtitlesEditSearchDialog(player, streamTitle, url, baseCtx, onDone);
        });

        switchTitleBtn.setOnClickListener(v -> {
            OpenSubtitlesV3Helper.SearchBundle curB = bundleRef[0];
            if (curB == null || curB.titleMatches.size() < 2) return;
            String[] mLabels = new String[curB.titleMatches.size()];
            int curMIdx = 0;
            for (int i = 0; i < curB.titleMatches.size(); i++) {
                OpenSubtitlesV3Helper.TitleMatch tm = curB.titleMatches.get(i);
                mLabels[i] = tm.label();
                if (curB.activeMatch != null && tm.imdbId.equalsIgnoreCase(curB.activeMatch.imdbId)) {
                    curMIdx = i;
                }
            }
            ThemeDialogs.showMenu(activity, "🎞", "Select Matching Title", mLabels, curMIdx, mIdx -> {
                OpenSubtitlesV3Helper.TitleMatch picked = curB.titleMatches.get(mIdx);
                OpenSubtitlesV3Helper.VideoContext baseCtx =
                    curB.queryContext != null ? curB.queryContext : initialCtx;
                lastOpenSubQueryOverride = baseCtx.withQuery(picked.name, picked.year,
                    "series".equalsIgnoreCase(picked.type), baseCtx.season, baseCtx.episode, picked.imdbId);
                lastOpenSubQueryOverrideUrl = url;
                lastOpenSubBundle = null;
                lastOpenSubBundleUrl = "";
                runSearch.accept(lastOpenSubQueryOverride, picked.imdbId);
            }, "CANCEL");
        });

        resultList.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < 0 || pos >= visibleSubs.size()) return;
            OpenSubtitlesV3Helper.SubtitleEntry chosen = visibleSubs.get(pos);
            resultList.setVisibility(View.GONE);
            statusBox.setVisibility(View.VISIBLE);
            spinner.setVisibility(View.VISIBLE);
            statusMsg.setText("Downloading " + chosen.langName + " subtitle…");

            subtitleExecutor.execute(() -> {
                try {
                    OpenSubtitlesV3Helper.DownloadedSubtitle downloaded =
                        OpenSubtitlesV3Helper.downloadSubtitleToCache(activity, chosen, 0);
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || !playerOpen || activePlayer != player
                                || !url.equals(currentUrl)) {
                            return;
                        }
                        if (dialog.isShowing()) dialog.dismiss();
                        attachExternalSubtitleInPlace(player, url, downloaded);
                        Toast.makeText(activity,
                            "Subtitle loaded: " + chosen.langName, Toast.LENGTH_SHORT).show();
                        if (onDone != null) onDone.run();
                    });
                } catch (Exception e) {
                    activity.runOnUiThread(() -> {
                        if (destroyed[0] || activity.isFinishing()) return;
                        spinner.setVisibility(View.GONE);
                        resultList.setVisibility(View.VISIBLE);
                        statusBox.setVisibility(View.GONE);
                        Toast.makeText(activity,
                            "Download failed: " + MobileCatalogEngine.safeError(e), Toast.LENGTH_LONG).show();
                    });
                }
            });
        });

        if (lastOpenSubBundle != null && url.equals(lastOpenSubBundleUrl) && lastOpenSubBundle.errorMessage == null) {
            bundleRef[0] = lastOpenSubBundle;
            applyFilterAndRender.run();
        } else {
            runSearch.accept(initialCtx, initialCtx.imdbId);
        }
    }

    private EditText subDialogInput(String hint) {
        EditText et = new EditText(activity);
        et.setHint(hint);
        et.setHintTextColor(ThemeDialogs.MUTED);
        et.setTextColor(ThemeDialogs.WHITE);
        et.setTextSize(13);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable bg = ThemeDialogs.round(activity, ThemeDialogs.PANEL, 8);
        bg.setStroke(dp(1), ThemeDialogs.DIVIDER);
        et.setBackground(bg);
        return et;
    }

    private void openOpenSubtitlesEditSearchDialog(ExoPlayer player, String streamTitle, String url,
            OpenSubtitlesV3Helper.VideoContext curCtx, Runnable onDone) {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);

        form.addView(ThemeDialogs.text(activity, "Movie or TV Show Title", 12, ThemeDialogs.MUTED, true),
            new LinearLayout.LayoutParams(-1, -2));
        EditText titleInput = subDialogInput("e.g. Inception");
        titleInput.setText(curCtx.cleanTitle.isEmpty() ? streamTitle : curCtx.cleanTitle);
        LinearLayout.LayoutParams tip = new LinearLayout.LayoutParams(-1, dp(44));
        tip.topMargin = dp(4);
        form.addView(titleInput, tip);

        LinearLayout numRow = new LinearLayout(activity);
        numRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams nrp = new LinearLayout.LayoutParams(-1, -2);
        nrp.topMargin = dp(10);
        form.addView(numRow, nrp);

        LinearLayout yearCol = new LinearLayout(activity);
        yearCol.setOrientation(LinearLayout.VERTICAL);
        yearCol.addView(ThemeDialogs.text(activity, "Year (opt)", 11, ThemeDialogs.MUTED, true),
            new LinearLayout.LayoutParams(-1, -2));
        EditText yearInput = subDialogInput("2010");
        yearInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (curCtx.year > 0) yearInput.setText(String.valueOf(curCtx.year));
        LinearLayout.LayoutParams yip = new LinearLayout.LayoutParams(-1, dp(44));
        yip.topMargin = dp(4);
        yearCol.addView(yearInput, yip);
        LinearLayout.LayoutParams c1p = new LinearLayout.LayoutParams(0, -2, 1f);
        c1p.rightMargin = dp(8);
        numRow.addView(yearCol, c1p);

        LinearLayout seasonCol = new LinearLayout(activity);
        seasonCol.setOrientation(LinearLayout.VERTICAL);
        seasonCol.addView(ThemeDialogs.text(activity, "Season (TV)", 11, ThemeDialogs.MUTED, true),
            new LinearLayout.LayoutParams(-1, -2));
        EditText seasonInput = subDialogInput("1");
        seasonInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (curCtx.isSeries) seasonInput.setText(String.valueOf(Math.max(1, curCtx.season)));
        LinearLayout.LayoutParams sip = new LinearLayout.LayoutParams(-1, dp(44));
        sip.topMargin = dp(4);
        seasonCol.addView(seasonInput, sip);
        LinearLayout.LayoutParams c2p = new LinearLayout.LayoutParams(0, -2, 1f);
        c2p.rightMargin = dp(8);
        numRow.addView(seasonCol, c2p);

        LinearLayout epCol = new LinearLayout(activity);
        epCol.setOrientation(LinearLayout.VERTICAL);
        epCol.addView(ThemeDialogs.text(activity, "Episode (TV)", 11, ThemeDialogs.MUTED, true),
            new LinearLayout.LayoutParams(-1, -2));
        EditText epInput = subDialogInput("1");
        epInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (curCtx.isSeries && curCtx.episode > 0) epInput.setText(String.valueOf(curCtx.episode));
        LinearLayout.LayoutParams eip = new LinearLayout.LayoutParams(-1, dp(44));
        eip.topMargin = dp(4);
        epCol.addView(epInput, eip);
        numRow.addView(epCol, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView searchBtn = ThemeDialogs.pill(activity, "🔍  SEARCH OPENSUBTITLES", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(-1, dp(44));
        sbp.topMargin = dp(14);
        form.addView(searchBtn, sbp);

        final boolean[] launchedSearch = {false};
        Dialog editDlg = ThemeDialogs.showCustom(activity, "🔍", "Edit OpenSubtitles Search",
            "MOVIE OR TV EPISODE", form, "CANCEL", dlg -> {
                if (!launchedSearch[0]) scheduleOverlayHide();
            }, titleInput);

        searchBtn.setOnClickListener(v -> {
            String newTitle = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
            if (newTitle.isEmpty()) {
                Toast.makeText(activity, "Enter a title to search", Toast.LENGTH_SHORT).show();
                return;
            }
            int newYear = 0;
            try {
                String ys = yearInput.getText() == null ? "" : yearInput.getText().toString().trim();
                if (!ys.isEmpty()) newYear = Integer.parseInt(ys);
            } catch (Exception ignored) { }
            int newSeason = 0;
            int newEp = 0;
            try {
                String ss = seasonInput.getText() == null ? "" : seasonInput.getText().toString().trim();
                String es = epInput.getText() == null ? "" : epInput.getText().toString().trim();
                if (!es.isEmpty()) {
                    newEp = Math.max(1, Integer.parseInt(es));
                    newSeason = ss.isEmpty() ? 1 : Math.max(0, Integer.parseInt(ss));
                }
            } catch (Exception ignored) { }
            boolean isTv = newEp > 0;
            launchedSearch[0] = true;
            lastOpenSubQueryOverride = curCtx.withQuery(newTitle, newYear, isTv, newSeason, newEp, "");
            lastOpenSubQueryOverrideUrl = url;
            lastOpenSubBundle = null;
            lastOpenSubBundleUrl = "";
            editDlg.dismiss();
            openOpenSubtitlesDialog(player, streamTitle, url, onDone);
        });
    }

    private void showDecoderPicker(ExoPlayer player) {
        stopOverlayHide();
        String[] opts = {
            "Hardware Surface (Default)",
            "TextureView Compatibility Mode",
            "Safe Software Decoder + TextureView"
        };
        int cur = recoveryStage >= 2 ? 2 : (compatSurfaceMode ? 1 : 0);
        ThemeDialogs.showMenu(activity, "⚙", "Decoder / Surface", opts, cur, idx -> {
            long pos = Math.max(0L, player.getCurrentPosition());
            if (idx == 0) startPlaybackAttempt(currentTitle, currentUrl, 0, false, currentIsVod, currentExpectedDurMs, pos);
            else if (idx == 1) startPlaybackAttempt(currentTitle, currentUrl, 1, true, currentIsVod, currentExpectedDurMs, pos);
            else startPlaybackAttempt(currentTitle, currentUrl, 2, true, currentIsVod, currentExpectedDurMs, pos);
        }, "CANCEL");
    }

    private void showSleepDialog(Runnable onDone) {
        stopOverlayHide();
        String[] opts = {"Off", "15 Minutes", "30 Minutes", "45 Minutes", "60 Minutes", "90 Minutes"};
        int[] mins = {0, 15, 30, 45, 60, 90};
        ThemeDialogs.showMenu(activity, "⏰", "Sleep Timer", opts, -1, idx -> {
            if (sleepTimerRunnable != null) {
                mainHandler.removeCallbacks(sleepTimerRunnable);
                sleepTimerRunnable = null;
            }
            if (mins[idx] == 0) {
                sleepTimerEndAtMs = 0L;
                sleepTimerLabel = "";
                Toast.makeText(activity, "Sleep timer cancelled", Toast.LENGTH_SHORT).show();
            } else {
                long ms = mins[idx] * 60_000L;
                sleepTimerEndAtMs = System.currentTimeMillis() + ms;
                sleepTimerLabel = mins[idx] + "m";
                sleepTimerRunnable = () -> {
                    sleepTimerEndAtMs = 0L;
                    sleepTimerLabel = "";
                    close();
                    Toast.makeText(activity, "Sleep timer finished — playback stopped", Toast.LENGTH_LONG).show();
                };
                mainHandler.postDelayed(sleepTimerRunnable, ms);
            }
            if (onDone != null) onDone.run();
            scheduleOverlayHide();
        }, "CANCEL");
    }

    private String formatStatsText(ExoPlayer player) {
        Format vf = player.getVideoFormat();
        Format af = player.getAudioFormat();
        StringBuilder sb = new StringBuilder();
        sb.append(compatSurfaceMode ? "TV" : "SV").append(recoveryStage >= 2 ? " SW" : " HW");
        if (vf != null) {
            if (vf.width > 0 && vf.height > 0) sb.append(" • ").append(vf.width).append("x").append(vf.height);
            if (lastVideoFps[0] > 0f) sb.append(String.format(Locale.US, " @ %.1ffps", lastVideoFps[0]));
            if (vf.sampleMimeType != null) sb.append(" • ").append(vf.sampleMimeType.replace("video/", ""));
        }
        if (af != null && af.sampleMimeType != null) {
            sb.append(" • ").append(af.sampleMimeType.replace("audio/", ""));
        }
        sb.append(" • buf ").append(player.getTotalBufferedDuration() / 1000L).append("s");
        return sb.toString();
    }

    private static MediaCodecSelector buildCodecSelector(boolean preferSoftware) {
        return buildCodecSelector(preferSoftware, false);
    }

    private static MediaCodecSelector buildCodecSelector(boolean preferSoftwareVideo, boolean preferSoftwareAudio) {
        return (mimeType, requiresSecureDecoder, requiresTunnelingDecoder) -> {
            List<MediaCodecInfo> list = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
            boolean preferSw = (preferSoftwareVideo && androidx.media3.common.MimeTypes.isVideo(mimeType))
                || (preferSoftwareAudio && androidx.media3.common.MimeTypes.isAudio(mimeType));
            if (!preferSw || list.size() <= 1) return list;
            ArrayList<MediaCodecInfo> sw = new ArrayList<>();
            ArrayList<MediaCodecInfo> hw = new ArrayList<>();
            for (MediaCodecInfo info : list) {
                String n = info.name.toLowerCase(Locale.ROOT);
                if (n.contains("google") || n.contains("sw") || n.contains("android") || info.softwareOnly) sw.add(info);
                else hw.add(info);
            }
            ArrayList<MediaCodecInfo> ordered = new ArrayList<>(sw.size() + hw.size());
            ordered.addAll(sw);
            ordered.addAll(hw);
            return ordered;
        };
    }

    private void applyPlayerSafeInsets() {
        int left = fullscreenMode ? cutoutLeft : 0;
        int top = fullscreenMode ? cutoutTop : 0;
        int right = fullscreenMode ? cutoutRight : 0;
        int bottom = fullscreenMode ? cutoutBottom : 0;
        if (statsHud != null && statsHud.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) statsHud.getLayoutParams();
            int ml = dp(10) + left;
            int mt = dp(10) + top;
            int mr = dp(10) + right;
            int mb = dp(10);
            if (lp.leftMargin != ml || lp.topMargin != mt || lp.rightMargin != mr || lp.bottomMargin != mb) {
                lp.setMargins(ml, mt, mr, mb);
                statsHud.setLayoutParams(lp);
            }
        }
        if (overlayView != null) {
            if (overlayView.getPaddingLeft() != left || overlayView.getPaddingTop() != 0
                    || overlayView.getPaddingRight() != right || overlayView.getPaddingBottom() != bottom) {
                overlayView.setPadding(left, 0, right, bottom);
            }
        }
    }

    private void applySystemUiAndWindowFlags() {
        Window window = activity.getWindow();
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller == null) return;
        controller.setAppearanceLightStatusBars(false);
        controller.setAppearanceLightNavigationBars(false);
        if (fullscreenMode) {
            controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsetsCompat.Type.systemBars());
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars());
        }
    }

    private void saveCurrentVodProgressIfNeeded(boolean completed) {
        if (activePlayer == null || !currentIsVod || currentUrl.isEmpty() || currentCompleted) return;
        try {
            long rawDur = activePlayer.getDuration();
            long pos = Math.max(0L, activePlayer.getCurrentPosition());
            long dur = Math.max(rawDur != C.TIME_UNSET && rawDur > 0L ? rawDur : 0L, currentExpectedDurMs);
            if (dur > 60_000L && activePlayer.isCurrentMediaItemSeekable()) {
                PlaylistStore.saveVodProgress(MobileCatalogEngine.prefs(activity), currentUrl, pos, dur,
                    completed || pos >= (long) (dur * 0.92));
            }
        } catch (Exception ignored) { }
    }

    private void releasePlayerInternal() {
        cancelLiveReconnect();
        stopOverlayHide();
        if (statsRunnable != null) { mainHandler.removeCallbacks(statsRunnable); statsRunnable = null; }
        if (watchdogRunnable != null) { mainHandler.removeCallbacks(watchdogRunnable); watchdogRunnable = null; }
        if (vodSaveRunnable != null) { mainHandler.removeCallbacks(vodSaveRunnable); vodSaveRunnable = null; }
        if (sleepTimerRunnable != null) { mainHandler.removeCallbacks(sleepTimerRunnable); sleepTimerRunnable = null; }
        overlayRebuilder = null;
        overlayView = null;
        statsHud = null;
        playerFrame = null;
        abandonAudioFocus();
        if (activePlayerView != null) {
            activePlayerView.setKeepScreenOn(false);
            activePlayerView.setPlayer(null);
            activePlayerView = null;
        }
        if (activePlayer != null) {
            saveCurrentVodProgressIfNeeded(false);
            ExoPlayer toRelease = activePlayer;
            activePlayer = null;
            try {
                toRelease.pause();
                toRelease.stop();
                toRelease.clearMediaItems();
                toRelease.release();
            } catch (Exception ignored) { }
        }
    }

    private void requestAudioFocus() {
        if (audioManager == null) audioManager = (AudioManager) activity.getSystemService(Activity.AUDIO_SERVICE);
        if (audioManager == null) return;
        audioFocusListener = focusChange -> {
            if ((focusChange == AudioManager.AUDIOFOCUS_LOSS || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                    && activePlayer != null && activePlayer.isPlaying()) {
                activePlayer.pause();
            }
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build())
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build();
            audioManager.requestAudioFocus(audioFocusRequest);
        } else {
            audioManager.requestAudioFocus(audioFocusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null || audioFocusListener == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
        } else {
            audioManager.abandonAudioFocus(audioFocusListener);
        }
    }

    private TextView miniPill(String label, int restColor, int strokeColor) {
        TextView tv = ThemeDialogs.text(activity, label, 11, ThemeDialogs.WHITE, true);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable d = ThemeDialogs.round(activity, restColor, 7);
        d.setStroke(dp(1), strokeColor);
        tv.setBackground(d);
        tv.setClickable(true);
        return tv;
    }

    private int dp(int v) { return ThemeDialogs.dp(activity, v); }
}
