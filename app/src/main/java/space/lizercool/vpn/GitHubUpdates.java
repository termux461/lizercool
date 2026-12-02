package space.lizercool.vpn;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

final class GitHubUpdates {
    private static final String REPO = "termux461/lizercool";
    private static final String LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final Pattern VERSION = Pattern.compile("(0|[1-9][0-9]{0,8})([.](0|[1-9][0-9]{0,8})){2}");
    private static final Pattern SHA256 = Pattern.compile("sha256:[0-9a-f]{64}");
    private static final int MAX_METADATA_BYTES = 1024 * 1024;
    private static final long MAX_APK_BYTES = 256L * 1024 * 1024;

    record Release(String version, String url, String digest, long size) {
        JSONObject metadata() throws JSONException {
            return new JSONObject().put("version", version).put("url", url).put("digest", digest).put("size", size);
        }
    }

    private GitHubUpdates() {}

    static Release latest(String installed, boolean preferArm64) throws IOException, JSONException {
        HttpURLConnection connection = connect(new URL(LATEST), "application/vnd.github+json");
        try {
            int status = connection.getResponseCode();
            if (status == 404) return null;
            if (status != 200) throw new IOException("GitHub release request failed");
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                copy(input, data, MAX_METADATA_BYTES, null);
                return select(new JSONObject(new String(data.toByteArray(), StandardCharsets.UTF_8)),
                    installed, preferArm64);
            }
        } finally {
            connection.disconnect();
        }
    }

    static Release select(JSONObject release, String installed, boolean preferArm64) throws JSONException {
        String tag = release.optString("tag_name");
        if (release.optBoolean("draft", true) || release.optBoolean("prerelease", true)
                || !tag.startsWith("v") || !newer(tag.substring(1), installed)) return null;
        String version = tag.substring(1);
        JSONArray assets = release.getJSONArray("assets");
        if (preferArm64) {
            Release arm64 = asset(assets, tag, version, "arm64-v8a");
            if (arm64 != null) return arm64;
        }
        return asset(assets, tag, version, "universal");
    }

    static Release fromCache(JSONObject data, String installed, boolean preferArm64) throws JSONException {
        String version = data.getString("version");
        String url = data.getString("url");
        String digest = data.getString("digest");
        long size = data.getLong("size");
        if (!newer(version, installed) || !validAsset("sha256:" + digest, size)) return null;
        String tag = "v" + version;
        if (!url.equals(assetUrl(tag, version, "universal"))
                && !(preferArm64 && url.equals(assetUrl(tag, version, "arm64-v8a")))) return null;
        return new Release(version, url, digest, size);
    }

    private static boolean newer(String version, String installed) {
        if (!VERSION.matcher(version).matches() || !VERSION.matcher(installed).matches()) return false;
        String[] next = version.split("[.]");
        String[] current = installed.split("[.]");
        for (int i = 0; i < next.length; i++) {
            int order = Integer.compare(Integer.parseInt(next[i]), Integer.parseInt(current[i]));
            if (order != 0) return order > 0;
        }
        return false;
    }

    private static Release asset(JSONArray assets, String tag, String version, String abi) {
        String name = "lizercool-" + version + "-" + abi + ".apk";
        String url = assetUrl(tag, version, abi);
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !name.equals(asset.optString("name"))) continue;
            String digest = asset.optString("digest");
            long size = asset.optLong("size");
            if ("uploaded".equals(asset.optString("state")) && url.equals(asset.optString("browser_download_url"))
                    && validAsset(digest, size)) {
                return new Release(version, url, digest.substring(7), size);
            }
        }
        return null;
    }

    private static boolean validAsset(String digest, long size) {
        return SHA256.matcher(digest).matches() && size > 0 && size <= MAX_APK_BYTES;
    }

    private static String assetUrl(String tag, String version, String abi) {
        return "https://github.com/" + REPO + "/releases/download/" + tag + "/lizercool-" + version + "-" + abi + ".apk";
    }

    static void download(Release release, OutputStream output, LongConsumer progress) throws IOException {
        URL url = new URL(release.url());
        for (int redirects = 0; redirects <= 3; redirects++) {
            HttpURLConnection connection = connect(url, "application/octet-stream");
            try {
                int status = connection.getResponseCode();
                if (status == 200) {
                    try (InputStream body = connection.getInputStream()) {
                        verifyDownload(body, output, release, progress);
                    }
                    return;
                }
                if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
                    throw new IOException("GitHub APK request failed");
                }
                String location = connection.getHeaderField("Location");
                if (location == null) throw new IOException("Missing download redirect");
                url = new URL(url, location);
                if (!trustedAssetRedirect(url)) throw new IOException("Invalid download redirect");
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many APK download redirects");
    }

    static void verifyDownload(InputStream input, OutputStream output, Release release, LongConsumer progress)
            throws IOException {
        MessageDigest digest = sha256();
        long size = copy(new DigestInputStream(input, digest), output, release.size(), progress);
        if (size != release.size() || !release.digest().equals(hex(digest.digest()))) {
            throw new IOException("APK size or digest does not match the release");
        }
    }

    static void verifyCached(InputStream input, Release release) throws IOException {
        verifyDownload(input, null, release, null);
    }

    static boolean trustedAssetRedirect(URL url) {
        return "https".equals(url.getProtocol()) && url.getUserInfo() == null
            && (url.getPort() == -1 || url.getPort() == 443)
            && ("release-assets.githubusercontent.com".equalsIgnoreCase(url.getHost())
                || "objects.githubusercontent.com".equalsIgnoreCase(url.getHost()));
    }

    private static HttpURLConnection connect(URL url, String accept) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(20_000);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", accept);
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setRequestProperty("User-Agent", "Lizercool-Updates");
        return connection;
    }

    private static long copy(InputStream input, OutputStream output, long limit, LongConsumer progress) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        long size = 0;
        long start = System.nanoTime();
        for (int count; (count = input.read(buffer)) != -1;) {
            size += count;
            if (size > limit || System.nanoTime() - start > 180_000_000_000L) {
                throw new IOException("Response exceeded size or time limit");
            }
            if (output != null) output.write(buffer, 0, count);
            if (progress != null) progress.accept(size);
        }
        return size;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static String hex(byte[] bytes) {
        char[] result = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            result[i * 2] = Character.forDigit((bytes[i] & 0xff) >>> 4, 16);
            result[i * 2 + 1] = Character.forDigit(bytes[i] & 15, 16);
        }
        return new String(result);
    }
}
