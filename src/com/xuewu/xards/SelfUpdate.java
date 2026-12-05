package com.xuewu.xards;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * kmod / RARDS 自更新检查（P0-4 的另一半）。
 *
 * <p>kmod 是内嵌的上游库（CCB-TEAM/KMod-Loader-Android，MIT），所以「有没有新版」
 * 直接读 GitHub 的 latest release 就行。要注意：上游的 release 标题是
 * 「kmod installer v0.2.2（kmod loader 0.4.1）」，第一个版本号是安装器的、
 * 第二个才是 loader 的，所以先用 {@code loader …} 正则捞，捞不到才退而求其次。
 *
 * <p>RARDS 自己还没有发布源（仓库没建），{@link #RARDS_API} 空着就是「没得查」，
 * 界面会老实说查不了，而不是假装「已是最新」。
 */
final class SelfUpdate {

    private static final String KMOD_API =
            "https://api.github.com/repos/CCB-TEAM/KMod-Loader-Android/releases/latest";

    /** RARDS 自己的发布源；出包时由 tools/gen-build-config.py 写进 RardsBuild.RELEASE_API */
    static final String RARDS_API = RardsBuild.RELEASE_API;

    private static final Pattern LOADER_PATTERN =
            Pattern.compile("loader[^0-9]{0,8}([0-9]+(?:\\.[0-9]+){1,3})", Pattern.CASE_INSENSITIVE);
    private static final Pattern VERSION_PATTERN =
            Pattern.compile("([0-9]+\\.[0-9]+\\.[0-9]+)");
    private static final int MAX_NOTES = 600;

    static final class Release {
        boolean ok;
        String tag;
        String title;
        String url;
        String published;
        /** 从标题 / 说明里认出来的 kmod loader 版本，认不出来是 null */
        String loader;
        /** 从标题 / tag 里认出来的 RARDS 版本，认不出来是 null */
        String version;
        String notes;
        String error;
        /** release 附带的资产（APK / payload.json / 小包 …） */
        final java.util.List<Asset> assets = new java.util.ArrayList<Asset>();

        /** 按名字找资产；没有返回 null */
        Asset asset(String name) {
            if (name == null) {
                return null;
            }
            for (Asset a : assets) {
                if (a != null && name.equals(a.name)) {
                    return a;
                }
            }
            return null;
        }
    }

    /** release 里的一个文件（GitHub API 的 assets 元素） */
    static final class Asset {
        String name = "";
        String url = "";
        long size;
    }

    private SelfUpdate() {
    }

    static Release queryKmod(int timeoutMs) {
        return query(KMOD_API, timeoutMs);
    }

    /** RARDS 自己的最新 release（没配发布源时 ok=false，error="没有发布源"） */
    static Release queryRards(int timeoutMs) {
        Release result = query(RARDS_API, timeoutMs);
        if (result.ok) {
            result.version = findVersion(result.title + "\n" + result.tag);
        }
        return result;
    }

    static Release query(String api, int timeoutMs) {
        Release result = new Release();
        if (api == null || api.isEmpty()) {
            result.error = "没有发布源";
            return result;
        }
        try {
            JSONObject json = new JSONObject(fetch(api, timeoutMs));
            result.tag = json.optString("tag_name", "");
            result.title = json.optString("name", result.tag);
            result.url = json.optString("html_url", "");
            result.published = json.optString("published_at", "");
            String body = json.optString("body", "");
            result.notes = body.length() > MAX_NOTES ? body.substring(0, MAX_NOTES) + "…" : body;
            result.loader = findLoader(result.title + "\n" + body);
            org.json.JSONArray assets = json.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject item = assets.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    Asset asset = new Asset();
                    asset.name = item.optString("name", "");
                    asset.url = item.optString("browser_download_url", "");
                    asset.size = item.optLong("size", 0L);
                    if (!asset.name.isEmpty() && !asset.url.isEmpty()) {
                        result.assets.add(asset);
                    }
                }
            }
            result.ok = true;
        } catch (Throwable t) {
            result.error = t.getMessage() == null ? t.toString() : t.getMessage();
        }
        return result;
    }

    private static String findLoader(String text) {
        String source = text == null ? "" : text;
        Matcher m = LOADER_PATTERN.matcher(source);
        if (m.find()) {
            return m.group(1);
        }
        m = VERSION_PATTERN.matcher(source);
        return m.find() ? m.group(1) : null;
    }

    /** tag 常写成 v0.6.1；标题可能是「RARDS 0.6.1」；都认不出来返回 null */
    private static String findVersion(String text) {
        String source = text == null ? "" : text;
        Matcher m = Pattern.compile("v?([0-9]+\\.[0-9]+\\.[0-9]+)").matcher(source);
        return m.find() ? m.group(1) : null;
    }

    /** 取一段文本（release 资产：payload.json 这种几 KB 的小文件） */
    static String fetchText(String url, int timeoutMs) throws Exception {
        if (url == null || url.isEmpty()) {
            throw new IllegalArgumentException("没有地址");
        }
        return fetch(url, timeoutMs);
    }

    private static String fetch(String url, int timeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "RARDS/" + KmodStore.RARDS_VERSION);
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                // 仓库建了但还没发过 release 也是 404
                throw new IllegalStateException("仓库里还没有 release（先发一个 v0.6.1）");
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("GitHub 返回 HTTP " + code);
            }
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                return out.toString("UTF-8");
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
