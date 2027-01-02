package ca.canadianiptv.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class MobileCatalogEngine {
    static final String PREFS = "canadian_iptv";
    static final String FAV_CAT = "__FAV__";
    static final String FREE_FAST_MODE_ALL = "ALL_OPEN";
    static final String FREE_FAST_MODE_FTA = "FTA_ONLY";

    static final String BBB = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4";
    static final String LIVE_TEST = "https://demo.unified-streaming.com/k8s/live/stable/scte35.isml/.m3u8";

    static final String[] VOD_SORT_KEYS = {
        "latest", "added", "popular", "rating", "az", "za", "provider"
    };
    static final String[] VOD_SORT_LABELS = {
        "Latest Releases (Year)",
        "Recently Added",
        "Most Popular",
        "Top Rated",
        "Title (A–Z)",
        "Title (Z–A)",
        "Provider Order"
    };

    static final long[] REFRESH_INTERVALS = {
        60L * 60L * 1000L, 3L * 60L * 60L * 1000L, 6L * 60L * 60L * 1000L,
        12L * 60L * 60L * 1000L, 24L * 60L * 60L * 1000L, Long.MAX_VALUE
    };
    static final String[] REFRESH_LABELS = {
        "Every 1 hour", "Every 3 hours", "Every 6 hours", "Every 12 hours",
        "Every 24 hours", "Manual refresh only"
    };

    private static final String KEY_ALIAS = "ca.canadianiptv.key";
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern LEADING_NON_ALNUM = Pattern.compile("^[^a-z0-9]+");
    private static final Pattern VERSION_QUALIFIER_TAIL = Pattern.compile(
        "(?:[\\s\\(\\[_-]+(?:4k|uhd|fhd|hd|sd|h\\.?265|hevc|x265|60fps|50fps|30fps|low|backup|alt|raw))+\\s*$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\b(19\\d{2}|20[0-3]\\d)\\b");
    private static final Pattern NON_ALNUM_SPACE = Pattern.compile("[^a-z0-9 ]+");
    private static final Pattern FREE_TV_MD_ROW = Pattern.compile(
        "\\|\\s*([^|\\r\\n]+?)\\s*\\|\\s*\\[(?:>_|▶|Play)?\\]\\((https?://[^)\\s]+)\\)[^|\\r\\n]*\\|\\s*(?:!\\[[^\\]]*\\]\\((https?://[^)\\s]+)\\))?",
        Pattern.CASE_INSENSITIVE);

    final ExecutorService catalogExecutor = Executors.newSingleThreadExecutor();
    final ExecutorService epgExecutor = Executors.newFixedThreadPool(3);
    final ExecutorService imageExecutor = Executors.newFixedThreadPool(4);
    final ExecutorService healthExecutor = Executors.newFixedThreadPool(4);

    final LruCache<String, Bitmap> imageCache;
    final LruCache<String, String[]> epgCache = new LruCache<>(1500);
    final ConcurrentHashMap<String, Boolean> channelArchiveSupport = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Boolean> freeHealthMap = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, String> vodYearHintByUrl = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, String> vodImdbHintByUrl = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Boolean> vodSeriesHintByUrl = new ConcurrentHashMap<>();
    final ArrayList<String[]> recentChannels = new ArrayList<>();

    volatile ProviderChannelData providerChannelCache;
    volatile VodCatalogResult moviesCatalogCache;
    volatile long moviesCachedAt;
    volatile VodCatalogResult seriesCatalogCache;
    volatile long seriesCachedAt;
    volatile FreeTvCatalogData freeTvCatalogCache;

    MobileCatalogEngine() {
        int maxKb = Math.min(20 * 1024, (int) (Runtime.getRuntime().maxMemory() / 1024L / 8L));
        imageCache = new LruCache<String, Bitmap>(Math.max(4 * 1024, maxKb)) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getByteCount() / 1024);
            }
        };
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    void shutdown() {
        try { catalogExecutor.shutdownNow(); } catch (Exception ignored) { }
        try { epgExecutor.shutdownNow(); } catch (Exception ignored) { }
        try { imageExecutor.shutdownNow(); } catch (Exception ignored) { }
        try { healthExecutor.shutdownNow(); } catch (Exception ignored) { }
    }

    // ---- Crypto (Android Keystore AES/GCM) ----
    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
            return gen.generateKey();
        }
        return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
    }

    static String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] iv = cipher.getIV();
            byte[] enc = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + enc.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(enc, 0, combined, iv.length, enc.length);
            return "enc:v1:" + Base64.encodeToString(combined, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    static String decrypt(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        if (!stored.startsWith("enc:v1:")) return stored;
        try {
            byte[] combined = Base64.decode(stored.substring(7), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, combined, 0, 12));
            return new String(cipher.doFinal(combined, 12, combined.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    // ---- Preferences / Recent / Favourites ----
    void loadRecentChannels(Context ctx) {
        recentChannels.clear();
        String raw = prefs(ctx).getString("recent_channels_json", "");
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && recentChannels.size() < 8; i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String title = obj.optString("title", "");
                String url = obj.optString("url", "");
                if (!title.isEmpty() && !url.isEmpty()) {
                    recentChannels.add(new String[]{title, url});
                }
            }
        } catch (Exception ignored) { }
    }

    void recordRecentChannel(Context ctx, String title, String url) {
        if (title == null || title.trim().isEmpty() || url == null || url.trim().isEmpty()) return;
        for (int i = recentChannels.size() - 1; i >= 0; i--) {
            if (url.equals(recentChannels.get(i)[1])) recentChannels.remove(i);
        }
        recentChannels.add(0, new String[]{title, url});
        while (recentChannels.size() > 8) recentChannels.remove(recentChannels.size() - 1);
        try {
            JSONArray arr = new JSONArray();
            for (String[] ch : recentChannels) {
                JSONObject obj = new JSONObject();
                obj.put("title", ch[0]);
                obj.put("url", ch[1]);
                arr.put(obj);
            }
            prefs(ctx).edit().putString("recent_channels_json", arr.toString()).apply();
        } catch (Exception ignored) { }
    }

    void clearRecentChannels(Context ctx) {
        recentChannels.clear();
        prefs(ctx).edit().remove("recent_channels_json").apply();
    }

    static Set<String> loadFavourites(Context ctx) {
        return new LinkedHashSet<>(prefs(ctx).getStringSet("favourites", new LinkedHashSet<>()));
    }

    static boolean isFavourite(Context ctx, String name) {
        return name != null && loadFavourites(ctx).contains(name);
    }

    static void setChannelFavourite(Context ctx, String name, String url, String logoUrl, String streamId, String sourceLabel, boolean add) {
        if (name == null || name.isEmpty()) return;
        SharedPreferences p = prefs(ctx);
        Set<String> favs = loadFavourites(ctx);
        SharedPreferences.Editor ed = p.edit();
        if (add && url != null && !url.isEmpty()) {
            favs.add(name);
            ed.putString("url_" + name, url);
            if (logoUrl != null && !logoUrl.isEmpty()) ed.putString("fav_logo_" + name, logoUrl);
            if (streamId != null && !streamId.isEmpty()) ed.putString("fav_id_" + name, streamId);
            if (sourceLabel != null && !sourceLabel.isEmpty()) ed.putString("fav_src_" + name, sourceLabel);
        } else {
            favs.remove(name);
            ed.remove("url_" + name)
                .remove("fav_logo_" + name)
                .remove("fav_id_" + name)
                .remove("fav_src_" + name);
        }
        ed.putStringSet("favourites", favs).apply();
    }

    boolean hasAnyEnabledPlaylist(Context ctx) {
        SharedPreferences p = prefs(ctx);
        for (PlaylistStore.PlaylistSource s : PlaylistStore.loadPlaylists(p, MobileCatalogEngine::decrypt)) {
            if (s.enabled) return true;
        }
        String srv = decrypt(p.getString("provider_server", ""));
        String usr = decrypt(p.getString("provider_user", ""));
        return !srv.isEmpty() && !usr.isEmpty();
    }

    String[] getPrimaryXtream(Context ctx) {
        SharedPreferences p = prefs(ctx);
        for (PlaylistStore.PlaylistSource s : PlaylistStore.loadPlaylists(p, MobileCatalogEngine::decrypt)) {
            if (s.enabled && s.isXtream() && !s.server.isEmpty() && !s.user.isEmpty()) {
                return new String[]{s.server, s.user, s.pass, s.name};
            }
        }
        String srv = decrypt(p.getString("provider_server", ""));
        String usr = decrypt(p.getString("provider_user", ""));
        String pwd = decrypt(p.getString("provider_pass", ""));
        if (!srv.isEmpty() && !usr.isEmpty() && !pwd.isEmpty()) {
            return new String[]{srv, usr, pwd, "Primary Provider"};
        }
        return null;
    }

    String[] findXtreamForUrl(Context ctx, String streamUrl) {
        if (streamUrl != null && !streamUrl.isEmpty()) {
            SharedPreferences p = prefs(ctx);
            for (PlaylistStore.PlaylistSource s : PlaylistStore.loadPlaylists(p, MobileCatalogEngine::decrypt)) {
                if (s.enabled && s.isXtream() && !s.server.isEmpty() && !s.user.isEmpty()
                        && streamUrl.startsWith(s.server)) {
                    return new String[]{s.server, s.user, s.pass, s.name};
                }
            }
        }
        return getPrimaryXtream(ctx);
    }

    static String normalizeImdbId(String raw) {
        if (raw == null) return "";
        String t = raw.trim().toLowerCase(Locale.ROOT);
        if (t.matches("^tt\\d{5,10}$")) return t;
        if (t.matches("^\\d{5,10}$")) return "tt" + t;
        return "";
    }

    void invalidateAllProviderCaches(Context ctx) {
        providerChannelCache = null;
        moviesCatalogCache = null;
        seriesCatalogCache = null;
        moviesCachedAt = 0L;
        seriesCachedAt = 0L;
        epgCache.evictAll();
        vodYearHintByUrl.clear();
        vodImdbHintByUrl.clear();
        vodSeriesHintByUrl.clear();
        ArchiveVodEngine.clearMemoryCaches();
        try {
            File[] files = ctx.getCacheDir().listFiles();
            if (files != null) {
                for (File f : files) {
                    String n = f.getName();
                    if (n.startsWith("live_channels_") || n.startsWith("vod_")
                            || n.startsWith("free_tv_") || n.startsWith("m3u_")
                            || n.startsWith("archive_vod_")) {
                        f.delete();
                    }
                }
            }
        } catch (Exception ignored) { }
    }

    // ---- HTTP Helpers ----
    static String httpGet(String address) throws Exception {
        HttpURLConnection conn = null;
        try {
            String cur = address;
            for (int hop = 0; hop < 5; hop++) {
                conn = (HttpURLConnection) new URL(cur).openConnection();
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(25000);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "CanadianIPTV/0.6 AndroidMobile");
                conn.setRequestProperty("Accept", "*/*");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String next = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (next == null || next.isEmpty()) throw new java.io.IOException("Empty redirect");
                    cur = new URL(new URL(cur), next).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new java.io.IOException("HTTP " + code);
                }
                try (InputStream is = new BufferedInputStream(conn.getInputStream());
                     ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[16384];
                    int r;
                    while ((r = is.read(buf)) != -1) {
                        bos.write(buf, 0, r);
                    }
                    return bos.toString("UTF-8");
                }
            }
            throw new java.io.IOException("Too many redirects");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean probeStreamHealth(String streamUrl) {
        if (streamUrl == null || streamUrl.trim().isEmpty()) return false;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(streamUrl).openConnection();
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(4500);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "CanadianIPTV/0.6 AndroidMobile");
            int code = conn.getResponseCode();
            if (code >= 200 && code < 400) return true;
            if (code == 403 || code == 405 || code == 501) {
                conn.disconnect();
                conn = (HttpURLConnection) new URL(streamUrl).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(4500);
                conn.setReadTimeout(4500);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "CanadianIPTV/0.6 AndroidMobile");
                int gc = conn.getResponseCode();
                if (gc >= 200 && gc < 400) {
                    try (InputStream is = conn.getInputStream()) {
                        return is.read() != -1;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static String enc(String v) {
        try {
            return URLEncoder.encode(v == null ? "" : v, "UTF-8");
        } catch (Exception e) {
            return v == null ? "" : v;
        }
    }

    static String pathPart(String v) {
        return enc(v).replace("+", "%20");
    }

    static String safeError(Throwable t) {
        if (t == null) return "Unknown error";
        String m = t.getMessage();
        return (m == null || m.trim().isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    static boolean isPrivateOrLocalUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://localhost") || lower.startsWith("http://127.") || lower.startsWith("http://10.")) return true;
        if (lower.startsWith("http://192.168.")) return true;
        return lower.matches("^https?://172\\.(1[6-9]|2\\d|3[0-1])\\..*");
    }

    // ---- Natural Sorting & Matching ----
    static String channelSortKey(String value) {
        String name = value == null ? "" : value.trim();
        boolean ascii = true;
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) >= 128) { ascii = false; break; }
        }
        if (!ascii) {
            name = Normalizer.normalize(name, Normalizer.Form.NFKD);
            name = COMBINING_MARKS.matcher(name).replaceAll("");
        }
        name = name.toLowerCase(Locale.ROOT);
        name = LEADING_NON_ALNUM.matcher(name).replaceFirst("");
        return name;
    }

    static int compareNormalizedKeys(String ka, String kb, String rawA, String rawB) {
        int ia = 0, ib = 0;
        int la = ka.length(), lb = kb.length();
        while (ia < la && ib < lb) {
            char ca = ka.charAt(ia), cb = kb.charAt(ib);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                while (ia < la && ka.charAt(ia) == '0') ia++;
                while (ib < lb && kb.charAt(ib) == '0') ib++;
                int naStart = ia, nbStart = ib;
                while (ia < la && Character.isDigit(ka.charAt(ia))) ia++;
                while (ib < lb && Character.isDigit(kb.charAt(ib))) ib++;
                int lenDiff = (ia - naStart) - (ib - nbStart);
                if (lenDiff != 0) return lenDiff;
                for (int k = 0; k < (ia - naStart); k++) {
                    char da = ka.charAt(naStart + k);
                    char db = kb.charAt(nbStart + k);
                    if (da != db) return da - db;
                }
            } else {
                if (ca != cb) return ca - cb;
                ia++;
                ib++;
            }
        }
        if (ia != la || ib != lb) return ia == la ? -1 : 1;
        return (rawA == null ? "" : rawA).compareToIgnoreCase(rawB == null ? "" : rawB);
    }

    static int naturalChannelCompare(String a, String b) {
        return compareNormalizedKeys(channelSortKey(a), channelSortKey(b), a, b);
    }

    static String normalizeChannelMatchKey(String raw) {
        if (raw == null) return "";
        String s = Normalizer.normalize(raw, Normalizer.Form.NFKD);
        s = COMBINING_MARKS.matcher(s).replaceAll("");
        s = s.replace('|', ' ').replace(':', ' ').trim();
        // Strip leading regional prefix like "CA:", "US |", "UK-"
        s = s.replaceFirst("^(?i)(?:CA|US|UK|USA|CAN|FR|DE|ES|AU|IN|EN|VIP|HD|SD|FHD|4K|UHD)[\\s|\\-:/]+", "");
        s = VERSION_QUALIFIER_TAIL.matcher(s).replaceAll("");
        s = NON_ALNUM_SPACE.matcher(s.toLowerCase(Locale.ROOT)).replaceAll(" ").replaceAll("\\s+", " ").trim();
        return s;
    }

    ArrayList<String[]> findOtherChannelVersions(String title, String currentUrl) {
        ArrayList<String[]> out = new ArrayList<>();
        ProviderChannelData cache = providerChannelCache;
        if (cache == null || cache.channels == null || title == null) return out;
        String targetKey = normalizeChannelMatchKey(title);
        if (targetKey.isEmpty()) return out;
        for (String[] ch : cache.channels) {
            if (normalizeChannelMatchKey(ch[0]).equals(targetKey)) {
                out.add(ch);
            }
        }
        if (out.isEmpty()) {
            for (String[] ch : cache.channels) {
                if (ch[2].equals(currentUrl)) {
                    out.add(ch);
                    break;
                }
            }
        }
        return out;
    }

    // ---- Live TV Channels Loader ----
    static final class ProviderChannelData {
        final List<String[]> channels; // [name, sub, url, logo, streamId, catId, groupTitle, sourceName]
        final Map<String, String> categories;
        final String error;

        ProviderChannelData(List<String[]> channels, Map<String, String> categories, String error) {
            this.channels = channels;
            this.categories = categories;
            this.error = error;
        }
    }

    ProviderChannelData loadProviderChannelData(Context ctx, boolean forceRefresh) {
        SharedPreferences p = prefs(ctx);
        if (!forceRefresh && providerChannelCache != null && providerChannelCache.error == null) {
            return providerChannelCache;
        }
        List<PlaylistStore.PlaylistSource> sources = PlaylistStore.loadPlaylists(p, MobileCatalogEngine::decrypt);
        ArrayList<PlaylistStore.PlaylistSource> active = new ArrayList<>();
        for (PlaylistStore.PlaylistSource s : sources) {
            if (s.enabled) active.add(s);
        }
        if (active.isEmpty()) {
            String srv = decrypt(p.getString("provider_server", ""));
            String usr = decrypt(p.getString("provider_user", ""));
            String pwd = decrypt(p.getString("provider_pass", ""));
            if (!srv.isEmpty() && !usr.isEmpty() && !pwd.isEmpty()) {
                PlaylistStore.PlaylistSource legacy = new PlaylistStore.PlaylistSource();
                legacy.id = "legacy_xtream_1";
                legacy.name = "Primary Provider";
                legacy.type = "xtream";
                legacy.enabled = true;
                legacy.server = PlaylistStore.normalizeServerUrl(srv);
                legacy.user = usr;
                legacy.pass = pwd;
                legacy.outputFormat = p.getString("live_output_format", "ts");
                active.add(legacy);
            }
        }
        if (active.isEmpty()) {
            return new ProviderChannelData(new ArrayList<>(), new LinkedHashMap<>(),
                "No playlist added yet. Open Sources to add an Xtream Codes provider or M3U playlist.");
        }

        StringBuilder fp = new StringBuilder();
        String liveFmt = p.getString("live_output_format", "ts");
        for (PlaylistStore.PlaylistSource s : active) {
            fp.append(s.id).append('|').append(s.type).append('|').append(s.server).append('|')
                .append(s.user).append('|').append(s.m3uUrl).append('|').append(liveFmt).append(';');
        }
        File diskCache = new File(ctx.getCacheDir(), "live_channels_v2_" + Math.abs(fp.toString().hashCode()) + ".json");
        int refreshIdx = Math.max(0, Math.min(5, p.getInt("catalog_refresh_choice", 2)));
        long maxAge = REFRESH_INTERVALS[refreshIdx];
        if (!forceRefresh && diskCache.exists() && diskCache.length() > 10) {
            long age = System.currentTimeMillis() - diskCache.lastModified();
            if (maxAge == Long.MAX_VALUE || age <= maxAge) {
                ProviderChannelData cached = readLiveCache(diskCache);
                if (cached != null && !cached.channels.isEmpty()) {
                    providerChannelCache = cached;
                    return cached;
                }
            }
        }

        ArrayList<String[]> allChannels = new ArrayList<>();
        LinkedHashMap<String, String> allCats = new LinkedHashMap<>();
        StringBuilder errs = new StringBuilder();

        for (PlaylistStore.PlaylistSource src : active) {
            if (src.isXtream()) {
                try {
                    String creds = "?username=" + enc(src.user) + "&password=" + enc(src.pass);
                    String catRaw = httpGet(src.server + "/player_api.php" + creds + "&action=get_live_categories");
                    JSONArray catArr = new JSONArray(catRaw);
                    Map<String, String> localCats = new LinkedHashMap<>();
                    for (int i = 0; i < catArr.length(); i++) {
                        JSONObject c = catArr.optJSONObject(i);
                        if (c == null) continue;
                        String cid = src.id + ":" + c.optString("category_id", "");
                        String cname = c.optString("category_name", "General");
                        localCats.put(c.optString("category_id", ""), cid);
                        allCats.put(cid, cname);
                    }
                    String chRaw = httpGet(src.server + "/player_api.php" + creds + "&action=get_live_streams");
                    JSONArray chArr = new JSONArray(chRaw);
                    String ext = "m3u8".equalsIgnoreCase(liveFmt) ? "m3u8" : "ts";
                    String uPart = pathPart(src.user);
                    String pPart = pathPart(src.pass);
                    for (int i = 0; i < chArr.length(); i++) {
                        JSONObject o = chArr.optJSONObject(i);
                        if (o == null) continue;
                        String sid = o.optString("stream_id", "");
                        String name = o.optString("name", "").trim();
                        if (sid.isEmpty() || name.isEmpty()) continue;
                        String rawCid = o.optString("category_id", "");
                        String globalCid = localCats.getOrDefault(rawCid, src.id + ":" + rawCid);
                        String grpTitle = allCats.getOrDefault(globalCid, "General");
                        if (!allCats.containsKey(globalCid)) allCats.put(globalCid, grpTitle);
                        String logo = o.optString("stream_icon", "");
                        if (o.optInt("tv_archive", 0) == 1) channelArchiveSupport.put(sid, Boolean.TRUE);
                        String streamUrl = src.server + "/live/" + uPart + "/" + pPart + "/" + sid + "." + ext;
                        allChannels.add(new String[]{
                            name, grpTitle, streamUrl, logo, sid, globalCid, grpTitle, src.name
                        });
                    }
                } catch (Exception e) {
                    if (errs.length() > 0) errs.append("; ");
                    errs.append(src.name).append(": ").append(safeError(e));
                }
            } else {
                try {
                    ArrayList<String[]> m3uRows = PlaylistStore.loadM3uSource(ctx, src, maxAge, forceRefresh);
                    for (String[] ch : m3uRows) {
                        if (PlaylistStore.classifyM3uEpisode(ch[0], ch[1], ch[2]) != null) continue;
                        if (PlaylistStore.isM3uMovieEntry(ch[1], ch[2])) continue;
                        String rawGrp = ch.length > 1 && !ch[1].isEmpty() ? ch[1] : "M3U Live";
                        String globalCid = src.id + ":m3u:" + rawGrp;
                        allCats.put(globalCid, rawGrp);
                        String logo = ch.length > 3 ? ch[3] : "";
                        String tvgId = ch.length > 5 ? ch[5] : "";
                        allChannels.add(new String[]{
                            ch[0], rawGrp, ch[2], logo, tvgId, globalCid, rawGrp, src.name
                        });
                    }
                } catch (Exception e) {
                    if (errs.length() > 0) errs.append("; ");
                    errs.append(src.name).append(": ").append(safeError(e));
                }
            }
        }

        if (allChannels.isEmpty() && errs.length() > 0) {
            return new ProviderChannelData(allChannels, allCats, errs.toString());
        }
        ProviderChannelData result = new ProviderChannelData(allChannels, allCats, null);
        providerChannelCache = result;
        writeLiveCache(diskCache, result);
        return result;
    }

    private ProviderChannelData readLiveCache(File file) {
        try (InputStream is = new BufferedInputStream(new FileInputStream(file));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            JSONObject root = new JSONObject(bos.toString("UTF-8"));
            LinkedHashMap<String, String> cats = new LinkedHashMap<>();
            JSONObject catObj = root.optJSONObject("cats");
            if (catObj != null) {
                JSONArray names = catObj.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        String k = names.optString(i);
                        cats.put(k, catObj.optString(k));
                    }
                }
            }
            JSONArray arr = root.optJSONArray("ch");
            ArrayList<String[]> list = new ArrayList<>(arr == null ? 0 : arr.length());
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray a = arr.optJSONArray(i);
                    if (a == null || a.length() < 8) continue;
                    String[] row = new String[8];
                    for (int k = 0; k < 8; k++) row[k] = a.optString(k, "");
                    if (a.length() > 8 && a.optBoolean(8, false) && !row[4].isEmpty()) {
                        channelArchiveSupport.put(row[4], Boolean.TRUE);
                    }
                    list.add(row);
                }
            }
            return new ProviderChannelData(list, cats, null);
        } catch (Exception e) {
            return null;
        }
    }

    private void writeLiveCache(File file, ProviderChannelData data) {
        try {
            JSONObject root = new JSONObject();
            JSONObject cats = new JSONObject();
            for (Map.Entry<String, String> e : data.categories.entrySet()) {
                cats.put(e.getKey(), e.getValue());
            }
            root.put("cats", cats);
            JSONArray arr = new JSONArray();
            for (String[] ch : data.channels) {
                JSONArray row = new JSONArray();
                for (int i = 0; i < 8; i++) row.put(i < ch.length && ch[i] != null ? ch[i] : "");
                row.put(ch.length > 4 && Boolean.TRUE.equals(channelArchiveSupport.get(ch[4])));
                arr.put(row);
            }
            root.put("ch", arr);
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    // ---- EPG & Catch-up ----
    static boolean hasMeaningfulProgram(String title) {
        if (title == null) return false;
        String t = title.trim();
        return !t.isEmpty()
            && !"No information".equalsIgnoreCase(t)
            && !"No programme data".equalsIgnoreCase(t)
            && !"Programme information unavailable".equalsIgnoreCase(t)
            && !"Loading…".equals(t);
    }

    static String decodeEpgText(String value) {
        if (value == null || value.isEmpty() || "null".equalsIgnoreCase(value)) return "";
        String candidate = value.trim();
        if (!candidate.matches("[A-Za-z0-9+/=_-]+") || candidate.length() < 8) return value;
        try {
            byte[] decoded = Base64.decode(candidate, Base64.DEFAULT);
            String text = new String(decoded, StandardCharsets.UTF_8);
            if (text.isEmpty()) return value;
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (Character.isISOControl(ch) && ch != 10 && ch != 13 && ch != 9) return value;
            }
            return text;
        } catch (Exception ignored) {
            return value;
        }
    }

    static String epgTime(JSONObject programme, String textField, String timestampField) {
        String value = programme.optString(textField, "");
        if (!value.isEmpty() && !"null".equalsIgnoreCase(value)) return value;
        long timestamp = programme.optLong(timestampField, 0L);
        if (timestamp <= 0L) return "";
        if (timestamp < 100000000000L) timestamp *= 1000L;
        return new SimpleDateFormat("EEE, MMM d • h:mm a", Locale.getDefault()).format(new Date(timestamp));
    }

    static String[] parseXtreamLiveCredentialsFromUrl(String url) {
        if (url == null || url.isEmpty()) return null;
        int liveIdx = url.indexOf("/live/");
        if (liveIdx <= 0) return null;
        String srv = url.substring(0, liveIdx);
        String tail = url.substring(liveIdx + 6);
        String[] parts = tail.split("/");
        if (parts.length < 3) return null;
        String rawId = parts[2];
        int q = rawId.indexOf('?');
        if (q >= 0) rawId = rawId.substring(0, q);
        int dot = rawId.lastIndexOf('.');
        if (dot > 0) rawId = rawId.substring(0, dot);
        if (rawId.isEmpty()) return null;
        for (int i = 0; i < rawId.length(); i++) {
            if (!Character.isDigit(rawId.charAt(i))) return null;
        }
        try {
            return new String[]{srv, URLDecoder.decode(parts[0], "UTF-8"), URLDecoder.decode(parts[1], "UTF-8"), rawId};
        } catch (Exception e) {
            return new String[]{srv, parts[0], parts[1], rawId};
        }
    }

    String[] resolveXtreamForChannel(Context ctx, String url, String streamId) {
        String[] parsed = parseXtreamLiveCredentialsFromUrl(url);
        if (parsed != null) return parsed;
        if (streamId != null && !streamId.isEmpty()) {
            String[] p = getPrimaryXtream(ctx);
            if (p != null) return new String[]{p[0], p[1], p[2], streamId};
        }
        return null;
    }

    String[] fetchShortEpgPair(String server, String user, String pass, String streamId) {
        if (server == null || server.isEmpty() || user == null || user.isEmpty()
                || pass == null || pass.isEmpty() || streamId == null || streamId.isEmpty()) {
            return null;
        }
        try {
            String creds = "?username=" + enc(user) + "&password=" + enc(pass);
            String address = server + "/player_api.php" + creds + "&action=get_short_epg&stream_id=" + enc(streamId) + "&limit=2";
            JSONObject response = new JSONObject(httpGet(address));
            JSONArray programmes = response.optJSONArray("epg_list");
            if (programmes == null) programmes = response.optJSONArray("epg");
            if (programmes == null) programmes = response.optJSONArray("epg_listings");
            String nowTitle = "No information";
            String nextTitle = "";
            String nowTime = "";
            if (programmes != null && programmes.length() > 0) {
                JSONObject current = programmes.optJSONObject(0);
                JSONObject next = programmes.length() > 1 ? programmes.optJSONObject(1) : null;
                if (current != null) {
                    nowTitle = decodeEpgText(current.optString("title", "No information"));
                    String s = epgTime(current, "start", "start_timestamp");
                    String e = epgTime(current, "end", "stop_timestamp");
                    if (!s.isEmpty() || !e.isEmpty()) nowTime = s + (s.isEmpty() || e.isEmpty() ? "" : " - ") + e;
                }
                if (next != null) nextTitle = decodeEpgText(next.optString("title", ""));
            }
            return new String[]{nowTitle, nextTitle, nowTime};
        } catch (Exception ignored) {
            return null;
        }
    }

    void bindCompactEpg(Activity activity, Context ctx, TextView nowView, TextView nextView,
            String url, String streamId, String fallbackText) {
        String[] xt = resolveXtreamForChannel(ctx, url, streamId);
        if (xt == null) {
            nowView.setText(fallbackText != null ? fallbackText : "No programme data");
            if (nextView != null) nextView.setText("");
            return;
        }
        String cacheKey = xt[0] + "|" + xt[3];
        nowView.setTag(cacheKey);
        if (nextView != null) nextView.setTag(cacheKey);
        String[] cached = epgCache.get(cacheKey);
        if (cached != null) {
            nowView.setText(hasMeaningfulProgram(cached[0]) ? cached[0] : (fallbackText != null ? fallbackText : cached[0]));
            if (nextView != null) nextView.setText(cached[1].isEmpty() ? "" : "Next: " + cached[1]);
            return;
        }
        nowView.setText(fallbackText != null ? fallbackText : "Loading…");
        if (nextView != null) nextView.setText("");
        epgExecutor.execute(() -> {
            if (!cacheKey.equals(nowView.getTag())) return;
            String[] pair = fetchShortEpgPair(xt[0], xt[1], xt[2], xt[3]);
            if (pair == null) pair = new String[]{"No information", "", ""};
            epgCache.put(cacheKey, pair);
            final String nowRes = hasMeaningfulProgram(pair[0]) ? pair[0] : (fallbackText != null ? fallbackText : pair[0]);
            final String nextRes = pair[1].isEmpty() ? "" : "Next: " + pair[1];
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || !cacheKey.equals(nowView.getTag())) return;
                nowView.setText(nowRes);
                if (nextView != null) nextView.setText(nextRes);
            });
        });
    }

    static final class EpgDetailsResult {
        final String detailsText;
        final ArrayList<String[]> catchupEntries; // [label, url, progTitle]
        final String problem;
        EpgDetailsResult(String detailsText, ArrayList<String[]> catchupEntries, String problem) {
            this.detailsText = detailsText;
            this.catchupEntries = catchupEntries;
            this.problem = problem;
        }
    }

    EpgDetailsResult fetchFullEpgDetails(Context ctx, String url, String streamId) {
        String[] xt = resolveXtreamForChannel(ctx, url, streamId);
        ArrayList<String[]> catchupEntries = new ArrayList<>();
        if (xt == null) {
            return new EpgDetailsResult("", catchupEntries,
                "No programme guide credentials matched this channel (M3U or external URL).");
        }
        try {
            String srv = xt[0], usr = xt[1], pwd = xt[2], sid = xt[3];
            String creds = "?username=" + enc(usr) + "&password=" + enc(pwd);
            boolean tryArchive = Boolean.TRUE.equals(channelArchiveSupport.get(sid));
            JSONArray programmes = null;
            if (tryArchive) {
                try {
                    JSONObject archResp = new JSONObject(httpGet(srv + "/player_api.php" + creds
                        + "&action=get_simple_data_table&stream_id=" + enc(sid)));
                    programmes = archResp.optJSONArray("epg_listings");
                } catch (Exception ignored) { }
            }
            if (programmes == null || programmes.length() == 0) {
                JSONObject response = new JSONObject(httpGet(srv + "/player_api.php" + creds
                    + "&action=get_short_epg&stream_id=" + enc(sid) + "&limit=10"));
                programmes = response.optJSONArray("epg_list");
                if (programmes == null) programmes = response.optJSONArray("epg");
                if (programmes == null) programmes = response.optJSONArray("epg_listings");
            }
            if (programmes == null || programmes.length() == 0) {
                return new EpgDetailsResult("", catchupEntries,
                    "Your provider returned no EPG listings for this channel right now.");
            }
            StringBuilder details = new StringBuilder();
            long nowSec = System.currentTimeMillis() / 1000L;
            SimpleDateFormat tsFmt = new SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.ROOT);
            for (int i = 0; i < programmes.length(); i++) {
                JSONObject programme = programmes.optJSONObject(i);
                if (programme == null) continue;
                String progTitle = decodeEpgText(programme.optString("title", "Untitled programme"));
                String desc = decodeEpgText(programme.optString("description", ""));
                if (desc.isEmpty() || "null".equalsIgnoreCase(desc)) {
                    desc = decodeEpgText(programme.optString("desc", "No description supplied."));
                }
                String start = epgTime(programme, "start", "start_timestamp");
                String end = epgTime(programme, "end", "stop_timestamp");
                long startTs = programme.optLong("start_timestamp", 0L);
                long stopTs = programme.optLong("stop_timestamp", 0L);
                if (startTs > 100000000000L) startTs /= 1000L;
                if (stopTs > 100000000000L) stopTs /= 1000L;
                boolean hasArchive = programme.optInt("has_archive", 0) == 1
                    || (tryArchive && startTs > 0 && stopTs > startTs && stopTs < nowSec);
                if (hasArchive && startTs > 0 && stopTs > startTs && startTs < nowSec && catchupEntries.size() < 25) {
                    long durMin = Math.max(5L, (stopTs - startTs + 59L) / 60L);
                    String startDateArg = tsFmt.format(new Date(startTs * 1000L));
                    String tsUrl = srv + "/timeshift/" + pathPart(usr) + "/" + pathPart(pwd)
                        + "/" + durMin + "/" + startDateArg + "/" + sid + ".ts";
                    catchupEntries.add(new String[]{start + " • " + progTitle, tsUrl, progTitle});
                }
                if (i >= programmes.length() - 10 || catchupEntries.isEmpty()) {
                    if (details.length() > 0) details.append("\n\n");
                    details.append(progTitle).append(hasArchive ? " [Catch-up]" : "");
                    if (!start.isEmpty() || !end.isEmpty()) {
                        details.append("\n").append(start);
                        if (!start.isEmpty() && !end.isEmpty()) details.append(" – ");
                        details.append(end);
                    }
                    if (!desc.isEmpty()) details.append("\n").append(desc);
                }
            }
            if (details.length() == 0) {
                return new EpgDetailsResult("", catchupEntries, "EPG data was in an unreadable format.");
            }
            return new EpgDetailsResult(details.toString(), catchupEntries, null);
        } catch (Exception e) {
            return new EpgDetailsResult("", catchupEntries, "Could not load EPG: " + safeError(e));
        }
    }

    // ---- Free TV + FAST + Country -> Language + Health Monitor ----
    static final class FreeChannel {
        final String name;
        final String countryCode;
        final String countryLabel;
        final String language;
        final String fastProvider; // "" for Public/FTA or "Pluto TV", "Tubi TV", "Plex", "Samsung TV Plus", etc.
        final String group;
        final String url;
        final String logo;

        FreeChannel(String name, String countryCode, String countryLabel, String language,
                String fastProvider, String group, String url, String logo) {
            this.name = name;
            this.countryCode = countryCode;
            this.countryLabel = countryLabel;
            this.language = language;
            this.fastProvider = fastProvider;
            this.group = group;
            this.url = url;
            this.logo = logo;
        }
    }

    static final class FreeTvCatalogData {
        final List<FreeChannel> channels;
        final String summaryNote;
        FreeTvCatalogData(List<FreeChannel> channels, String summaryNote) {
            this.channels = channels;
            this.summaryNote = summaryNote;
        }
    }

    FreeTvCatalogData loadFreeTvCatalog(Context ctx, boolean forceRefresh) {
        if (!forceRefresh && freeTvCatalogCache != null && !freeTvCatalogCache.channels.isEmpty()) {
            return freeTvCatalogCache;
        }
        File cacheFile = new File(ctx.getCacheDir(), "free_tv_catalog_v4.json");
        if (!forceRefresh && cacheFile.exists() && cacheFile.length() > 100
                && System.currentTimeMillis() - cacheFile.lastModified() < 6L * 60L * 60L * 1000L) {
            FreeTvCatalogData cached = readFreeTvCache(cacheFile);
            if (cached != null && !cached.channels.isEmpty()) {
                freeTvCatalogCache = cached;
                return cached;
            }
        }

        LinkedHashMap<String, FreeChannel> byUrl = new LinkedHashMap<>();

        // 1. Free-TV curated Canada list (Markdown, fallback M3U8)
        try {
            String md = httpGet("https://raw.githubusercontent.com/Free-TV/IPTV/master/lists/canada.md");
            parseFreeTvMarkdown(md, "CA", "Canada", "English / French", byUrl);
        } catch (Exception ignored) { }

        // 2. iptv-org Canada & United States public channels
        String[][] northAmericaCountries = {
            {"CA", "Canada", "https://iptv-org.github.io/iptv/countries/ca.m3u"},
            {"US", "United States", "https://iptv-org.github.io/iptv/countries/us.m3u"}
        };
        for (String[] mc : northAmericaCountries) {
            try {
                String body = httpGet(mc[2]);
                parseFreeM3u(body, mc[0], mc[1], "", byUrl);
            } catch (Exception ignored) { }
        }

        // 3. Dedicated Canada & US FAST playlists (Pluto TV, Samsung TV Plus, Plex, Roku, Xumo; DRM Tubi excluded)
        String[][] usCaFastSources = {
            {"CA", "Canada", "Pluto TV", "https://iptv-org.github.io/iptv/sources/ca_pluto.m3u"},
            {"US", "United States", "Pluto TV", "https://iptv-org.github.io/iptv/sources/us_pluto.m3u"},
            {"CA", "Canada", "Samsung TV Plus", "https://iptv-org.github.io/iptv/sources/ca_samsung.m3u"},
            {"US", "United States", "Samsung TV Plus", "https://iptv-org.github.io/iptv/sources/us_samsung.m3u"},
            {"US", "United States", "Plex", "https://iptv-org.github.io/iptv/sources/us_plex.m3u"},
            {"US", "United States", "Roku Channel", "https://iptv-org.github.io/iptv/sources/us_roku.m3u"},
            {"US", "United States", "Xumo Play", "https://iptv-org.github.io/iptv/sources/us_xumo.m3u"}
        };
        for (String[] fs : usCaFastSources) {
            try {
                String body = httpGet(fs[3]);
                parseFreeM3u(body, fs[0], fs[1], fs[2], byUrl);
            } catch (Exception ignored) { }
        }

        // 4. Enrich language metadata strictly for existing CA/US feeds (never import extra global channels)
        try {
            String langM3u = httpGet("https://iptv-org.github.io/iptv/index.language.m3u");
            parseFreeM3uLanguageEnrich(langM3u, byUrl);
        } catch (Exception ignored) { }

        // 5. Fallback sample test channels if completely offline
        if (byUrl.isEmpty()) {
            byUrl.put(BBB, new FreeChannel("Big Buck Bunny (Demo)", "CA", "Canada", "English", "", "Demo", BBB, ""));
            byUrl.put(LIVE_TEST, new FreeChannel("Unified Live Test", "CA", "Canada", "English", "", "Demo", LIVE_TEST, ""));
        }

        ArrayList<FreeChannel> list = new ArrayList<>(byUrl.values());
        FreeTvCatalogData result = new FreeTvCatalogData(list, list.size() + " US & Canada open & FAST channels");
        freeTvCatalogCache = result;
        writeFreeTvCache(cacheFile, result);
        return result;
    }

    private static boolean isWebPageStreamUrl(String name, String url) {
        if (name != null && name.contains("Ⓨ")) return true;
        if (url == null) return false;
        String low = url.toLowerCase(Locale.ROOT);
        return low.contains("youtube.com/") || low.contains("youtu.be/")
            || low.contains("twitch.tv/") || low.contains("dailymotion.com/");
    }

    private void parseFreeTvMarkdown(String md, String code, String countryLabel, String defaultLang,
            LinkedHashMap<String, FreeChannel> byUrl) {
        if (md == null || md.isEmpty()) return;
        Matcher m = FREE_TV_MD_ROW.matcher(md);
        while (m.find()) {
            String name = m.group(1) == null ? "" : m.group(1).replaceAll("<[^>]+>", "").trim();
            String url = m.group(2) == null ? "" : m.group(2).trim();
            String logo = m.group(3) == null ? "" : m.group(3).trim();
            if (name.isEmpty() || url.isEmpty() || byUrl.containsKey(url) || isWebPageStreamUrl(name, url)) continue;
            String lower = name.toLowerCase(Locale.ROOT);
            String lang = (lower.contains("tva") || lower.contains("ici") || lower.contains("radio-canada")
                || lower.contains("tele-quebec") || lower.contains("lcn") || lower.contains("noovo")
                || lower.contains("(fr)") || lower.contains("french")) ? "French" : "English";
            byUrl.put(url, new FreeChannel(name, code, countryLabel, lang, "", "Public & FTA", url, logo));
        }
    }

    private void parseFreeM3u(String m3u, String defaultCode, String defaultCountry, String forcedFastProvider,
            LinkedHashMap<String, FreeChannel> byUrl) {
        if (m3u == null || m3u.isEmpty()) return;
        String[] lines = m3u.split("\\r?\\n");
        String curName = "";
        String curLogo = "";
        String curGroup = "General";
        String curLang = "";
        String curCountry = defaultCode;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXTINF")) {
                int comma = line.lastIndexOf(',');
                curName = comma >= 0 ? line.substring(comma + 1).trim() : "Channel";
                curLogo = m3uAttr(line, "tvg-logo");
                String grp = m3uAttr(line, "group-title");
                if (!grp.isEmpty()) curGroup = grp;
                curLang = m3uAttr(line, "tvg-language");
                String cc = m3uAttr(line, "tvg-country");
                if (!cc.isEmpty()) curCountry = cc.toUpperCase(Locale.ROOT);
            } else if (!line.startsWith("#")) {
                if (!curName.isEmpty() && line.startsWith("http") && !isWebPageStreamUrl(curName, line)) {
                    String detectedFast = classifyFastProvider(curName, curGroup, line);
                    String fast = forcedFastProvider != null && !forcedFastProvider.isEmpty() ? forcedFastProvider : detectedFast;
                    if (!"Tubi TV".equals(detectedFast) && !"Tubi TV".equals(fast)) {
                        String cCode = ("CA".equals(curCountry) || "US".equals(curCountry)) ? curCountry : defaultCode;
                        if ("CA".equals(cCode) || "US".equals(cCode)) {
                            String lang = normalizeFreeLanguage(curLang, curName, cCode);
                            String cLabel = countryDisplayName(cCode, defaultCountry);
                            FreeChannel existing = byUrl.get(line);
                            if (existing == null) {
                                byUrl.put(line, new FreeChannel(curName, cCode, cLabel, lang, fast, curGroup, line, curLogo));
                            } else if ((existing.language.isEmpty() || "Other".equals(existing.language)) && !lang.isEmpty()) {
                                byUrl.put(line, new FreeChannel(existing.name, existing.countryCode, existing.countryLabel,
                                    lang, fast.isEmpty() ? existing.fastProvider : fast, existing.group, line,
                                    existing.logo.isEmpty() ? curLogo : existing.logo));
                            }
                        }
                    }
                }
                curName = "";
                curLogo = "";
                curGroup = "General";
                curLang = "";
                curCountry = defaultCode;
            }
        }
    }

    private void parseFreeM3uLanguageEnrich(String m3u, LinkedHashMap<String, FreeChannel> byUrl) {
        if (m3u == null || m3u.isEmpty()) return;
        String[] lines = m3u.split("\\r?\\n");
        String curName = "", curLogo = "", curGroup = "General", curCountry = "", curLang = "";
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXTINF")) {
                int comma = line.lastIndexOf(',');
                curName = comma >= 0 ? line.substring(comma + 1).trim() : "";
                curLogo = m3uAttr(line, "tvg-logo");
                String grp = m3uAttr(line, "group-title");
                if (!grp.isEmpty()) curGroup = grp;
                curCountry = m3uAttr(line, "tvg-country").toUpperCase(Locale.ROOT);
                curLang = m3uAttr(line, "tvg-language");
            } else if (!line.startsWith("#")) {
                if (!curName.isEmpty() && line.startsWith("http")) {
                    FreeChannel existing = byUrl.get(line);
                    if (existing != null) {
                        String fast = classifyFastProvider(curName, curGroup, line);
                        if (!"Tubi TV".equals(fast)) {
                            String lang = normalizeFreeLanguage(curLang, curName, existing.countryCode);
                            byUrl.put(line, new FreeChannel(
                                existing.name, existing.countryCode, existing.countryLabel,
                                lang.isEmpty() ? existing.language : lang,
                                fast.isEmpty() ? existing.fastProvider : fast,
                                existing.group, line, existing.logo.isEmpty() ? curLogo : existing.logo));
                        }
                    }
                }
                curName = ""; curLogo = ""; curGroup = "General"; curCountry = ""; curLang = "";
            }
        }
    }

    static String classifyFastProvider(String name, String group, String url) {
        String s = ((name == null ? "" : name) + " " + (group == null ? "" : group) + " " + (url == null ? "" : url))
            .toLowerCase(Locale.ROOT);
        if (s.contains("pluto.tv") || s.contains("pluto tv")) return "Pluto TV";
        if (s.contains("tubi") || s.contains("tubitv")) return "Tubi TV";
        if (s.contains("plex.tv") || s.contains("mediaplex") || s.contains("plex ")) return "Plex";
        if (s.contains("samsungtv") || s.contains("samsung")) return "Samsung TV Plus";
        if (s.contains("distro")) return "DistroTV";
        if (s.contains("roku")) return "Roku Channel";
        if (s.contains("xumo")) return "Xumo Play";
        if (s.contains("stirr")) return "STIRR";
        return "";
    }

    static boolean isClassicTvOrGameShowFreeChannel(FreeChannel fc) {
        if (fc == null) return false;
        String hay = ((fc.name == null ? "" : fc.name) + " "
            + (fc.group == null ? "" : fc.group) + " "
            + (fc.fastProvider == null ? "" : fc.fastProvider)).toLowerCase(Locale.ROOT);
        if (hay.contains("stingray") || hay.contains("vevo") || hay.contains("mtv classic")
                || hay.contains("classic rock") || hay.contains("classical") || hay.contains("classica (")) {
            return false;
        }
        if (fc.group != null && fc.group.toLowerCase(Locale.ROOT).contains("music")) {
            return false;
        }
        return hay.contains("game show") || hay.contains("price is right") || hay.contains("barker era")
            || hay.contains("jeopardy") || hay.contains("wheel of fortune") || hay.contains("family feud")
            || hay.contains("sitcom") || hay.contains("tv land") || hay.contains("cheers")
            || hay.contains("frasier") || hay.contains("married with children") || hay.contains("family ties")
            || hay.contains("three's company") || hay.contains("happy days") || hay.contains("90210")
            || hay.contains("degrassi") || hay.contains("i love lucy") || hay.contains("beverly hillbillies")
            || hay.contains("andy griffith") || hay.contains("hogan's heroes") || hay.contains("love boat")
            || hay.contains("matlock") || hay.contains("perry mason") || hay.contains("twilight zone")
            || hay.contains("doctor who classic") || hay.contains("midsomer murders") || hay.contains("johnny carson")
            || hay.contains("carol burnett") || hay.contains("pbs retro")
            || hay.contains("classic tv") || hay.contains("retro action") || hay.contains("retro crime")
            || hay.contains("retro kid") || hay.contains("90s kids") || hay.contains("90's kids")
            || hay.contains("90s throwback") || hay.contains("80s rewind") || hay.contains("70s cinema")
            || hay.contains("bet classics") || hay.contains("bet throwbacks") || hay.contains("cinevault 80s")
            || hay.contains("cinevault westerns") || hay.contains("classic movie") || hay.contains("classic cinema");
    }

    static String normalizeFreeLanguage(String rawLang, String name, String countryCode) {
        if (rawLang != null && !rawLang.trim().isEmpty()) {
            String first = rawLang.split("[;,]")[0].trim();
            if (!first.isEmpty()) return first;
        }
        String lower = (name == null ? "" : name).toLowerCase(Locale.ROOT);
        if (lower.contains("(fr)") || lower.contains("french") || lower.contains("français")
                || lower.contains("tva") || lower.contains("ici ") || lower.contains("radio-canada")) return "French";
        if (lower.contains("(es)") || lower.contains("español") || lower.contains("spanish")) return "Spanish";
        if ("FR".equalsIgnoreCase(countryCode)) return "French";
        if ("ES".equalsIgnoreCase(countryCode) || "MX".equalsIgnoreCase(countryCode)) return "Spanish";
        if ("DE".equalsIgnoreCase(countryCode)) return "German";
        if ("IT".equalsIgnoreCase(countryCode)) return "Italian";
        if ("CA".equalsIgnoreCase(countryCode) || "US".equalsIgnoreCase(countryCode)
                || "UK".equalsIgnoreCase(countryCode) || "GB".equalsIgnoreCase(countryCode)
                || "AU".equalsIgnoreCase(countryCode)) return "English";
        return "English";
    }

    static String countryDisplayName(String code, String fallback) {
        if (code == null || code.isEmpty()) return fallback;
        switch (code.toUpperCase(Locale.ROOT)) {
            case "CA": return "Canada";
            case "US": return "United States";
            case "UK": case "GB": return "United Kingdom";
            case "FR": return "France";
            case "AU": return "Australia";
            case "DE": return "Germany";
            case "ES": return "Spain";
            case "IT": return "Italy";
            case "IN": return "India";
            case "MX": return "Mexico";
            case "BR": return "Brazil";
            case "JP": return "Japan";
            case "KR": return "South Korea";
            case "INTL": return "International";
            default:
                try {
                    String display = new Locale("", code).getDisplayCountry(Locale.ENGLISH);
                    return display.isEmpty() ? code : display;
                } catch (Exception e) {
                    return fallback != null && !fallback.isEmpty() ? fallback : code;
                }
        }
    }

    private FreeTvCatalogData readFreeTvCache(File f) {
        try (InputStream is = new BufferedInputStream(new FileInputStream(f));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            JSONArray arr = new JSONArray(bos.toString("UTF-8"));
            ArrayList<FreeChannel> list = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                JSONArray a = arr.optJSONArray(i);
                if (a == null || a.length() < 8) continue;
                list.add(new FreeChannel(a.optString(0), a.optString(1), a.optString(2),
                    a.optString(3), a.optString(4), a.optString(5), a.optString(6), a.optString(7)));
            }
            return new FreeTvCatalogData(list, list.size() + " open & FAST channels");
        } catch (Exception e) {
            return null;
        }
    }

    private void writeFreeTvCache(File f, FreeTvCatalogData data) {
        try {
            JSONArray arr = new JSONArray();
            for (FreeChannel fc : data.channels) {
                JSONArray a = new JSONArray();
                a.put(fc.name).put(fc.countryCode).put(fc.countryLabel)
                    .put(fc.language).put(fc.fastProvider).put(fc.group).put(fc.url).put(fc.logo);
                arr.put(a);
            }
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    private static String m3uAttr(String line, String key) {
        String marker = key + "=\"";
        int start = line.indexOf(marker);
        if (start < 0) return "";
        start += marker.length();
        int end = line.indexOf('"', start);
        return end < 0 ? "" : line.substring(start, end).trim();
    }

    // ---- VOD Movies & TV Shows + Sorting + Series Detail ----
    static final class VodItem {
        final String title;
        final String catId;
        final String urlOrSeriesId; // playback URL for movies, series_id for Xtream series or "m3u_series:..."
        final String posterUrl;
        final int year;
        final double ratingNum;
        final String ratingLabel;
        final long addedEpoch;
        final int providerOrder;
        final String sourceName;
        final boolean isSeries;
        final long expectedDurationMs;
        final String ext;

        VodItem(String title, String catId, String urlOrSeriesId, String posterUrl, int year,
                double ratingNum, String ratingLabel, long addedEpoch, int providerOrder,
                String sourceName, boolean isSeries, long expectedDurationMs, String ext) {
            this.title = title;
            this.catId = catId;
            this.urlOrSeriesId = urlOrSeriesId;
            this.posterUrl = posterUrl;
            this.year = year;
            this.ratingNum = ratingNum;
            this.ratingLabel = ratingLabel;
            this.addedEpoch = addedEpoch;
            this.providerOrder = providerOrder;
            this.sourceName = sourceName;
            this.isSeries = isSeries;
            this.expectedDurationMs = expectedDurationMs;
            this.ext = ext;
        }
    }

    static final class VodCatalogResult {
        final ArrayList<VodItem> items;
        final LinkedHashMap<String, String> rawCatNames;
        final String problem;
        VodCatalogResult(ArrayList<VodItem> items, LinkedHashMap<String, String> rawCatNames, String problem) {
            this.items = items;
            this.rawCatNames = rawCatNames;
            this.problem = problem;
        }
    }

    static int extractVodYear(String title, JSONObject obj) {
        if (obj != null) {
            String y = obj.optString("year", "");
            if (y.length() >= 4) {
                try { return Integer.parseInt(y.substring(0, 4)); } catch (Exception ignored) { }
            }
            String rel = obj.optString("releaseDate", obj.optString("release_date", ""));
            Matcher m = YEAR_PATTERN.matcher(rel);
            if (m.find()) {
                try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) { }
            }
        }
        if (title != null) {
            Matcher m = YEAR_PATTERN.matcher(title);
            int last = 0;
            while (m.find()) {
                try { last = Integer.parseInt(m.group(1)); } catch (Exception ignored) { }
            }
            return last;
        }
        return 0;
    }

    static double parseDoubleSafe(String s) {
        if (s == null || s.trim().isEmpty()) return 0.0;
        try { return Double.parseDouble(s.trim().replace(',', '.')); } catch (Exception e) { return 0.0; }
    }

    static long parseLongSafe(String s) {
        if (s == null || s.trim().isEmpty()) return 0L;
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0L; }
    }

    static long parseDurationMs(String raw) {
        if (raw == null || raw.trim().isEmpty()) return 0L;
        String t = raw.trim();
        String[] parts = t.split(":");
        try {
            if (parts.length == 3) {
                return (Long.parseLong(parts[0]) * 3600L + Long.parseLong(parts[1]) * 60L + Long.parseLong(parts[2])) * 1000L;
            }
            if (parts.length == 2) {
                return (Long.parseLong(parts[0]) * 60L + Long.parseLong(parts[1])) * 1000L;
            }
            long val = Long.parseLong(t);
            return val > 0L ? val * 60_000L : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    static String loadVodSortMode(Context ctx, boolean series) {
        return prefs(ctx).getString(series ? "series_sort_mode" : "movies_sort_mode", "latest");
    }

    static void saveVodSortMode(Context ctx, boolean series, String mode) {
        prefs(ctx).edit().putString(series ? "series_sort_mode" : "movies_sort_mode", mode).apply();
    }

    static void sortVodItems(List<VodItem> list, String mode) {
        if (list == null || list.size() <= 1) return;
        Collections.sort(list, (a, b) -> {
            switch (mode) {
                case "latest": {
                    int yc = Integer.compare(b.year, a.year);
                    if (yc != 0) return yc;
                    int ac = Long.compare(b.addedEpoch, a.addedEpoch);
                    if (ac != 0) return ac;
                    return naturalChannelCompare(a.title, b.title);
                }
                case "added": {
                    int ac = Long.compare(b.addedEpoch, a.addedEpoch);
                    if (ac != 0) return ac;
                    return Integer.compare(b.providerOrder, a.providerOrder);
                }
                case "popular": {
                    double scoreA = a.ratingNum * 10.0 + (a.year >= 2020 ? 15.0 : 0.0);
                    double scoreB = b.ratingNum * 10.0 + (b.year >= 2020 ? 15.0 : 0.0);
                    int sc = Double.compare(scoreB, scoreA);
                    if (sc != 0) return sc;
                    return Long.compare(b.addedEpoch, a.addedEpoch);
                }
                case "rating": {
                    int rc = Double.compare(b.ratingNum, a.ratingNum);
                    if (rc != 0) return rc;
                    return Integer.compare(b.year, a.year);
                }
                case "az":
                    return naturalChannelCompare(a.title, b.title);
                case "za":
                    return naturalChannelCompare(b.title, a.title);
                case "provider":
                default:
                    return Integer.compare(a.providerOrder, b.providerOrder);
            }
        });
    }

    VodCatalogResult fetchVodCatalog(Context ctx, boolean series, boolean forceRefresh) {
        SharedPreferences p = prefs(ctx);
        int refreshIdx = Math.max(0, Math.min(5, p.getInt("catalog_refresh_choice", 2)));
        long maxAge = REFRESH_INTERVALS[refreshIdx];
        if (!forceRefresh) {
            VodCatalogResult mem = series ? seriesCatalogCache : moviesCatalogCache;
            long cachedAt = series ? seriesCachedAt : moviesCachedAt;
            if (mem != null && mem.problem == null && (maxAge == Long.MAX_VALUE || System.currentTimeMillis() - cachedAt <= maxAge)) {
                return mem;
            }
        }

        List<PlaylistStore.PlaylistSource> sources = PlaylistStore.loadPlaylists(p, MobileCatalogEngine::decrypt);
        ArrayList<PlaylistStore.PlaylistSource> active = new ArrayList<>();
        for (PlaylistStore.PlaylistSource s : sources) if (s.enabled) active.add(s);
        if (active.isEmpty()) {
            String srv = decrypt(p.getString("provider_server", ""));
            String usr = decrypt(p.getString("provider_user", ""));
            String pwd = decrypt(p.getString("provider_pass", ""));
            if (!srv.isEmpty() && !usr.isEmpty() && !pwd.isEmpty()) {
                PlaylistStore.PlaylistSource legacy = new PlaylistStore.PlaylistSource();
                legacy.id = "legacy_xtream_1";
                legacy.name = "Primary Provider";
                legacy.type = "xtream";
                legacy.enabled = true;
                legacy.server = PlaylistStore.normalizeServerUrl(srv);
                legacy.user = usr;
                legacy.pass = pwd;
                legacy.outputFormat = p.getString("live_output_format", "ts");
                active.add(legacy);
            }
        }
        if (active.isEmpty()) {
            return new VodCatalogResult(new ArrayList<>(), new LinkedHashMap<>(),
                "No enabled playlist. Open Sources to configure your provider.");
        }

        StringBuilder fp = new StringBuilder();
        for (PlaylistStore.PlaylistSource s : active) {
            fp.append(s.id).append('|').append(s.type).append('|').append(s.server).append('|')
                .append(s.user).append('|').append(s.m3uUrl).append(';');
        }
        File diskCache = new File(ctx.getCacheDir(),
            "vod_" + (series ? "series" : "movies") + "_v2_" + Math.abs(fp.toString().hashCode()) + ".json");
        if (!forceRefresh && diskCache.exists() && diskCache.length() > 10) {
            long age = System.currentTimeMillis() - diskCache.lastModified();
            if (maxAge == Long.MAX_VALUE || age <= maxAge) {
                VodCatalogResult disk = readVodDiskCache(diskCache, series);
                if (disk != null && !disk.items.isEmpty()) {
                    if (series) { seriesCatalogCache = disk; seriesCachedAt = System.currentTimeMillis(); }
                    else { moviesCatalogCache = disk; moviesCachedAt = System.currentTimeMillis(); }
                    return disk;
                }
            }
        }

        ArrayList<VodItem> out = new ArrayList<>();
        LinkedHashMap<String, String> catNames = new LinkedHashMap<>();
        StringBuilder errs = new StringBuilder();
        int order = 0;

        for (PlaylistStore.PlaylistSource src : active) {
            if (src.isXtream()) {
                try {
                    String creds = "?username=" + enc(src.user) + "&password=" + enc(src.pass);
                    String catAction = series ? "get_series_categories" : "get_vod_categories";
                    String listAction = series ? "get_series" : "get_vod_streams";
                    JSONArray catArr = new JSONArray(httpGet(src.server + "/player_api.php" + creds + "&action=" + catAction));
                    Map<String, String> localCats = new LinkedHashMap<>();
                    for (int i = 0; i < catArr.length(); i++) {
                        JSONObject c = catArr.optJSONObject(i);
                        if (c == null) continue;
                        String rawId = c.optString("category_id", "");
                        String globalCid = src.id + ":" + rawId;
                        localCats.put(rawId, globalCid);
                        catNames.put(globalCid, c.optString("category_name", "General"));
                    }
                    JSONArray arr = new JSONArray(httpGet(src.server + "/player_api.php" + creds + "&action=" + listAction));
                    String uPart = pathPart(src.user);
                    String pPart = pathPart(src.pass);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String title = o.optString("name", "").trim();
                        if (title.isEmpty()) continue;
                        String rawCid = o.optString("category_id", "");
                        String globalCid = localCats.getOrDefault(rawCid, src.id + ":" + rawCid);
                        if (!catNames.containsKey(globalCid)) catNames.put(globalCid, "General");
                        int year = extractVodYear(title, o);
                        double rNum = parseDoubleSafe(o.optString("rating_5based", o.optString("rating", "")));
                        if (rNum > 5.0 && rNum <= 10.0) rNum /= 2.0;
                        String rLabel = o.optString("rating", "");
                        long added = parseLongSafe(o.optString("last_modified", o.optString("added", "")));
                        if (series) {
                            String seriesId = src.id + "|" + src.server + "|" + src.user + "|" + src.pass + "|" + o.optString("series_id", "");
                            String cover = o.optString("cover", "");
                            if (!o.optString("series_id", "").isEmpty()) {
                                out.add(new VodItem(title, globalCid, seriesId, cover, year, rNum, rLabel,
                                    added, order++, src.name, true, 0L, ""));
                            }
                        } else {
                            String sid = o.optString("stream_id", "");
                            if (sid.isEmpty()) continue;
                            String ext = o.optString("container_extension", "mp4");
                            if (ext.isEmpty()) ext = "mp4";
                            String url = src.server + "/movie/" + uPart + "/" + pPart + "/" + sid + "." + ext;
                            String poster = o.optString("stream_icon", "");
                            long durMs = parseDurationMs(o.optString("duration", ""));
                            if (year > 0) vodYearHintByUrl.put(url, String.valueOf(year));
                            String imdbId = normalizeImdbId(o.optString("imdb_id", o.optString("imdb", o.optString("tmdb", ""))));
                            if (imdbId.startsWith("tt")) vodImdbHintByUrl.put(url, imdbId);
                            out.add(new VodItem(title, globalCid, url, poster, year, rNum, rLabel,
                                added, order++, src.name, false, durMs, ext));
                        }
                    }
                } catch (Exception e) {
                    if (errs.length() > 0) errs.append("; ");
                    errs.append(src.name).append(": ").append(safeError(e));
                }
            } else {
                try {
                    ArrayList<String[]> rows = PlaylistStore.loadM3uSource(ctx, src, maxAge, forceRefresh);
                    if (series) {
                        LinkedHashMap<String, String[]> seenShows = new LinkedHashMap<>();
                        for (String[] row : rows) {
                            PlaylistStore.M3uEpisodeMatch ep = PlaylistStore.classifyM3uEpisode(row[0], row[1], row[2]);
                            if (ep == null) continue;
                            if (!seenShows.containsKey(ep.seriesName)) {
                                seenShows.put(ep.seriesName, new String[]{
                                    row[1].isEmpty() ? "M3U Shows" : row[1],
                                    row.length > 3 ? row[3] : ""
                                });
                            }
                        }
                        for (Map.Entry<String, String[]> se : seenShows.entrySet()) {
                            String showName = se.getKey();
                            String rawGrp = se.getValue()[0];
                            String gCid = src.id + ":m3u:" + rawGrp;
                            catNames.put(gCid, rawGrp);
                            out.add(new VodItem(showName, gCid, "m3u_series:" + src.id + ":" + showName,
                                se.getValue()[1], extractVodYear(showName, null), 0.0, "", 0L, order++, src.name, true, 0L, ""));
                        }
                    } else {
                        for (String[] row : rows) {
                            if (PlaylistStore.classifyM3uEpisode(row[0], row[1], row[2]) != null) continue;
                            if (!PlaylistStore.isM3uMovieEntry(row[1], row[2])) continue;
                            String title = row[0];
                            String rawGrp = row[1].isEmpty() ? "M3U Movies" : row[1];
                            String gCid = src.id + ":m3u:" + rawGrp;
                            catNames.put(gCid, rawGrp);
                            int yr = extractVodYear(title, null);
                            if (yr > 0 && row[2] != null && !row[2].isEmpty()) {
                                vodYearHintByUrl.put(row[2], String.valueOf(yr));
                            }
                            out.add(new VodItem(title, gCid, row[2], row.length > 3 ? row[3] : "",
                                yr, 0.0, "", 0L, order++, src.name, false, 0L, "mp4"));
                        }
                    }
                } catch (Exception e) {
                    if (errs.length() > 0) errs.append("; ");
                    errs.append(src.name).append(": ").append(safeError(e));
                }
            }
        }

        if (out.isEmpty() && errs.length() > 0) {
            return new VodCatalogResult(out, catNames, errs.toString());
        }
        VodCatalogResult res = new VodCatalogResult(out, catNames, null);
        if (series) { seriesCatalogCache = res; seriesCachedAt = System.currentTimeMillis(); }
        else { moviesCatalogCache = res; moviesCachedAt = System.currentTimeMillis(); }
        writeVodDiskCache(diskCache, res);
        return res;
    }

    private VodCatalogResult readVodDiskCache(File f, boolean series) {
        try (InputStream is = new BufferedInputStream(new FileInputStream(f));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            JSONObject root = new JSONObject(bos.toString("UTF-8"));
            LinkedHashMap<String, String> cats = new LinkedHashMap<>();
            JSONObject catObj = root.optJSONObject("cats");
            if (catObj != null) {
                JSONArray names = catObj.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        String k = names.optString(i);
                        cats.put(k, catObj.optString(k));
                    }
                }
            }
            JSONArray arr = root.optJSONArray("items");
            ArrayList<VodItem> items = new ArrayList<>(arr == null ? 0 : arr.length());
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray a = arr.optJSONArray(i);
                    if (a == null || a.length() < 12) continue;
                    String uOrId = a.optString(2);
                    int yr = a.optInt(4);
                    if (!series && yr > 0 && uOrId != null && !uOrId.isEmpty()) {
                        vodYearHintByUrl.put(uOrId, String.valueOf(yr));
                    }
                    items.add(new VodItem(a.optString(0), a.optString(1), uOrId, a.optString(3),
                        yr, a.optDouble(5), a.optString(6), a.optLong(7), a.optInt(8),
                        a.optString(9), series, a.optLong(10), a.optString(11)));
                }
            }
            return new VodCatalogResult(items, cats, null);
        } catch (Exception e) {
            return null;
        }
    }

    private void writeVodDiskCache(File f, VodCatalogResult data) {
        try {
            JSONObject root = new JSONObject();
            JSONObject cats = new JSONObject();
            for (Map.Entry<String, String> e : data.rawCatNames.entrySet()) cats.put(e.getKey(), e.getValue());
            root.put("cats", cats);
            JSONArray arr = new JSONArray();
            for (VodItem it : data.items) {
                JSONArray a = new JSONArray();
                a.put(it.title).put(it.catId).put(it.urlOrSeriesId).put(it.posterUrl)
                    .put(it.year).put(it.ratingNum).put(it.ratingLabel).put(it.addedEpoch)
                    .put(it.providerOrder).put(it.sourceName).put(it.expectedDurationMs).put(it.ext);
                arr.put(a);
            }
            root.put("items", arr);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    static final class SeriesEpisode {
        final String label;
        final String url;
        final String season;
        final int episodeNum;
        final long durationMs;
        SeriesEpisode(String label, String url, String season, int episodeNum, long durationMs) {
            this.label = label;
            this.url = url;
            this.season = season;
            this.episodeNum = episodeNum;
            this.durationMs = durationMs;
        }
    }

    static final class SeriesDetail {
        final String title;
        final String coverUrl;
        final String plot;
        final String meta;
        final LinkedHashMap<String, ArrayList<SeriesEpisode>> bySeason;
        final String error;

        SeriesDetail(String title, String coverUrl, String plot, String meta,
                LinkedHashMap<String, ArrayList<SeriesEpisode>> bySeason, String error) {
            this.title = title;
            this.coverUrl = coverUrl;
            this.plot = plot;
            this.meta = meta;
            this.bySeason = bySeason;
            this.error = error;
        }
    }

    SeriesDetail loadSeriesDetail(Context ctx, String showName, String urlOrSeriesId, String fallbackCover) {
        LinkedHashMap<String, ArrayList<SeriesEpisode>> seasons = new LinkedHashMap<>();
        if (urlOrSeriesId != null && urlOrSeriesId.startsWith("m3u_series:")) {
            // m3u_series:<sourceId>:<showName>
            String rest = urlOrSeriesId.substring("m3u_series:".length());
            int col = rest.indexOf(':');
            String srcId = col > 0 ? rest.substring(0, col) : "";
            String targetShow = col > 0 ? rest.substring(col + 1) : showName;
            for (PlaylistStore.PlaylistSource s : PlaylistStore.loadPlaylists(prefs(ctx), MobileCatalogEngine::decrypt)) {
                if (s.enabled && !s.isXtream() && (srcId.isEmpty() || srcId.equals(s.id))) {
                    try {
                        ArrayList<String[]> rows = PlaylistStore.loadM3uSource(ctx, s, 6L * 60L * 60L * 1000L, false);
                        for (String[] row : rows) {
                            PlaylistStore.M3uEpisodeMatch ep = PlaylistStore.classifyM3uEpisode(row[0], row[1], row[2]);
                            if (ep == null || !targetShow.equalsIgnoreCase(ep.seriesName)) continue;
                            String sn = "Season " + ep.seasonNum;
                            if (row[2] != null && !row[2].isEmpty()) {
                                vodSeriesHintByUrl.put(row[2], Boolean.TRUE);
                                int yr = extractVodYear(targetShow, null);
                                if (yr > 0) vodYearHintByUrl.put(row[2], String.valueOf(yr));
                            }
                            seasons.computeIfAbsent(sn, k -> new ArrayList<>())
                                .add(new SeriesEpisode("E" + ep.episodeNum + "  " + ep.episodeTitle, row[2], sn, ep.episodeNum, 0L));
                        }
                        if (!seasons.isEmpty()) {
                            for (ArrayList<SeriesEpisode> list : seasons.values()) {
                                Collections.sort(list, (a, b) -> Integer.compare(a.episodeNum, b.episodeNum));
                            }
                            return new SeriesDetail(targetShow, fallbackCover, "", "M3U Series", seasons, null);
                        }
                    } catch (Exception ignored) { }
                }
            }
            return new SeriesDetail(showName, fallbackCover, "", "", seasons, "Could not locate M3U episodes for this series.");
        }

        // Xtream encoded ID: "<srcId>|<server>|<user>|<pass>|<seriesId>" OR plain numeric seriesId
        String srv = "", usr = "", pwd = "", sid = urlOrSeriesId == null ? "" : urlOrSeriesId;
        if (sid.contains("|")) {
            String[] p = sid.split("\\|", 5);
            if (p.length == 5) {
                srv = p[1]; usr = p[2]; pwd = p[3]; sid = p[4];
            }
        }
        if (srv.isEmpty()) {
            String[] xt = getPrimaryXtream(ctx);
            if (xt != null) { srv = xt[0]; usr = xt[1]; pwd = xt[2]; }
        }
        if (srv.isEmpty() || sid.isEmpty()) {
            return new SeriesDetail(showName, fallbackCover, "", "", seasons, "No Xtream credentials found for series.");
        }

        try {
            String creds = "?username=" + enc(usr) + "&password=" + enc(pwd);
            JSONObject resp = new JSONObject(httpGet(srv + "/player_api.php" + creds + "&action=get_series_info&series_id=" + enc(sid)));
            JSONObject info = resp.optJSONObject("info");
            String cover = info != null && !info.optString("cover", "").isEmpty() ? info.optString("cover") : fallbackCover;
            String plot = info != null ? info.optString("plot", "") : "";
            String genre = info != null ? info.optString("genre", "") : "";
            String release = info != null ? info.optString("releaseDate", "") : "";
            String rating = info != null ? info.optString("rating", "") : "";
            String imdbHint = info != null ? normalizeImdbId(info.optString("imdb_id", info.optString("imdb", ""))) : "";
            int showYear = extractVodYear(showName + " " + release, info);
            String yearHint = showYear > 0 ? String.valueOf(showYear) : "";
            StringBuilder meta = new StringBuilder();
            if (!release.isEmpty()) meta.append(release);
            if (!genre.isEmpty()) { if (meta.length() > 0) meta.append(" • "); meta.append(genre); }
            if (!rating.isEmpty() && !"0".equals(rating)) { if (meta.length() > 0) meta.append(" • ★ "); meta.append(rating); }

            JSONObject epsObj = resp.optJSONObject("episodes");
            if (epsObj != null) {
                JSONArray sKeys = epsObj.names();
                ArrayList<String> sortedSeasonKeys = new ArrayList<>();
                if (sKeys != null) {
                    for (int i = 0; i < sKeys.length(); i++) sortedSeasonKeys.add(sKeys.optString(i));
                }
                Collections.sort(sortedSeasonKeys, (a, b) -> Integer.compare(parseIntSafe(a, 0), parseIntSafe(b, 0)));
                String uPart = pathPart(usr), pPart = pathPart(pwd);
                for (String sKey : sortedSeasonKeys) {
                    JSONArray epArr = epsObj.optJSONArray(sKey);
                    if (epArr == null) continue;
                    String sLabel = "Season " + sKey;
                    ArrayList<SeriesEpisode> list = new ArrayList<>();
                    for (int j = 0; j < epArr.length(); j++) {
                        JSONObject ep = epArr.optJSONObject(j);
                        if (ep == null) continue;
                        String id = ep.optString("id", "");
                        if (id.isEmpty()) continue;
                        int epNum = parseIntSafe(ep.optString("episode_num", ""), j + 1);
                        String title = ep.optString("title", "Episode " + epNum).trim();
                        String ext = ep.optString("container_extension", "mp4");
                        if (ext.isEmpty()) ext = "mp4";
                        String epUrl = srv + "/series/" + uPart + "/" + pPart + "/" + id + "." + ext;
                        long durMs = 0L;
                        JSONObject epInfo = ep.optJSONObject("info");
                        if (epInfo != null) durMs = parseDurationMs(epInfo.optString("duration", ""));
                        vodSeriesHintByUrl.put(epUrl, Boolean.TRUE);
                        if (!yearHint.isEmpty()) vodYearHintByUrl.put(epUrl, yearHint);
                        if (imdbHint.startsWith("tt")) vodImdbHintByUrl.put(epUrl, imdbHint);
                        String label = "E" + epNum + "  " + title;
                        list.add(new SeriesEpisode(label, epUrl, sLabel, epNum, durMs));
                    }
                    Collections.sort(list, (a, b) -> Integer.compare(a.episodeNum, b.episodeNum));
                    if (!list.isEmpty()) seasons.put(sLabel, list);
                }
            }
            return new SeriesDetail(showName, cover, plot, meta.toString(), seasons, null);
        } catch (Exception e) {
            return new SeriesDetail(showName, fallbackCover, "", "", seasons, safeError(e));
        }
    }

    private static int parseIntSafe(String s, int fallback) {
        try { return Integer.parseInt(s.replaceAll("[^0-9-]", "")); } catch (Exception e) { return fallback; }
    }

    // ---- Bitmap Loading (Logos & Posters) ----
    static String channelInitials(String name) {
        if (name == null) return "TV";
        String clean = name.replaceAll("[^A-Za-z0-9 ]", " ").trim();
        String[] words = clean.split("\\s+");
        if (words.length == 0 || words[0].isEmpty()) return "TV";
        if (words.length == 1) return words[0].substring(0, Math.min(2, words[0].length())).toUpperCase(Locale.ROOT);
        return (words[0].substring(0, 1) + words[1].substring(0, 1)).toUpperCase(Locale.ROOT);
    }

    void loadLogoInto(Activity activity, TextView logoView, String name, String logoUrl, int sizeDp) {
        String clean = logoUrl == null ? "" : logoUrl.trim();
        logoView.setTag(clean);
        logoView.setText(channelInitials(name));
        logoView.setBackground(ThemeDialogs.round(activity, ThemeDialogs.PANEL_LIGHT, sizeDp < 48 ? 7 : 8));
        if (clean.isEmpty()) return;

        Bitmap cached = imageCache.get(clean);
        if (cached != null && !cached.isRecycled()) {
            logoView.setText("");
            logoView.setBackground(new BitmapDrawable(activity.getResources(), cached));
            return;
        }
        int targetPx = Math.max(48, ThemeDialogs.dp(activity, sizeDp));
        imageExecutor.execute(() -> {
            if (!clean.equals(logoView.getTag())) return;
            Bitmap bmp = fetchScaledBitmap(clean, targetPx, targetPx);
            if (bmp == null) return;
            imageCache.put(clean, bmp);
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing() && clean.equals(logoView.getTag())) {
                    logoView.setText("");
                    logoView.setBackground(new BitmapDrawable(activity.getResources(), bmp));
                }
            });
        });
    }

    void loadPosterInto(Activity activity, ImageView imageView, TextView fallbackView, String title, String url, int wPx, int hPx) {
        String clean = url == null ? "" : url.trim();
        imageView.setTag(clean);
        imageView.setImageDrawable(null);
        fallbackView.setVisibility(View.VISIBLE);
        fallbackView.setText(channelInitials(title));
        if (clean.isEmpty()) return;

        Bitmap cached = imageCache.get(clean);
        if (cached != null && !cached.isRecycled()) {
            imageView.setImageBitmap(cached);
            fallbackView.setVisibility(View.GONE);
            return;
        }
        imageExecutor.execute(() -> {
            if (!clean.equals(imageView.getTag())) return;
            Bitmap bmp = fetchScaledBitmap(clean, Math.max(180, wPx), Math.max(260, hPx));
            if (bmp == null) return;
            imageCache.put(clean, bmp);
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing() && clean.equals(imageView.getTag())) {
                    imageView.setImageBitmap(bmp);
                    fallbackView.setVisibility(View.GONE);
                }
            });
        });
    }

    private static Bitmap fetchScaledBitmap(String imageUrl, int targetW, int targetH) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(imageUrl).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(9000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 CanadianIPTVMobile/0.1");
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            byte[] bytes;
            try (InputStream is = conn.getInputStream(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int r, total = 0;
                while ((r = is.read(buf)) != -1) {
                    total += r;
                    if (total > 2 * 1024 * 1024) return null;
                    bos.write(buf, 0, r);
                }
                bytes = bos.toByteArray();
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while ((bounds.outWidth / sample) > targetW * 2 || (bounds.outHeight / sample) > targetH * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
