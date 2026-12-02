package space.lizercool.vpn;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

public final class UpdateAudit {
    private static final String REPO = "https://github.com/termux461/lizercool/releases/download/";
    private static final String CDN = "https://release-assets.githubusercontent.com/fixture.apk";
    private static final String API = "https://api.github.com/repos/termux461/lizercool/releases/latest";
    private static final byte[] BODY = "synthetic APK bytes".getBytes(StandardCharsets.UTF_8);
    private record Response(int status, byte[] body, String redirect) {}
    private static final Map<String, Response> responses = new HashMap<>();

    public static void main(String[] args) throws Exception {
        URL.setURLStreamHandlerFactory(protocol -> "https".equals(protocol) ? new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) throws IOException {
                Response response = responses.get(url.toExternalForm());
                if (response == null) throw new AssertionError("Unexpected network request");
                return new HttpURLConnection(url) {
                    @Override public int getResponseCode() { return response.status(); }
                    @Override public InputStream getInputStream() { return new ByteArrayInputStream(response.body()); }
                    @Override public String getHeaderField(String name) {
                        return "Location".equals(name) ? response.redirect() : null;
                    }
                    @Override public void connect() {}
                    @Override public void disconnect() {}
                    @Override public boolean usingProxy() { return false; }
                };
            }
        } : null);

        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(BODY));
        JSONObject arm64 = asset("arm64-v8a", digest);
        JSONObject universal = asset("universal", digest);
        JSONObject release = new JSONObject().put("tag_name", "v0.1.15").put("draft", false)
            .put("prerelease", false).put("assets", new JSONArray().put(arm64).put(universal));
        GitHubUpdates.Release selected = GitHubUpdates.select(release, "0.1.9", true);
        require(selected != null && selected.url().endsWith("-arm64-v8a.apk"), "ARM64 select");
        checkCachedRelease(selected, GitHubUpdates.select(release, "0.1.9", false));
        require(GitHubUpdates.select(release, "0.1.9", false).url().endsWith("-universal.apk"), "universal select");
        require(GitHubUpdates.select(release, "0.1.15", true) == null, "same version");
        require(GitHubUpdates.select(release, "0.1.16", true) == null, "downgrade");
        require(GitHubUpdates.select(release, "0.1.015", true) == null, "invalid version");
        release.put("prerelease", true);
        require(GitHubUpdates.select(release, "0.1.9", true) == null, "prerelease");
        release.put("prerelease", false).put("draft", true);
        require(GitHubUpdates.select(release, "0.1.9", true) == null, "draft");
        release.put("draft", false);
        arm64.put("browser_download_url", "https://untrusted.example/fixture.apk");
        require(GitHubUpdates.select(release, "0.1.9", true).url().endsWith("-universal.apk"), "foreign asset fallback");
        universal.remove("digest");
        require(GitHubUpdates.select(release, "0.1.9", false) == null, "required digest");
        universal.put("digest", "sha256:" + digest).put("name", "lizercool-0.1.15-universal-unsigned.apk");
        require(GitHubUpdates.select(release, "0.1.9", false) == null, "unsigned artifact excluded");

        responses.put(API, new Response(404, new byte[0], null));
        require(GitHubUpdates.latest("0.1.9", true) == null, "no published release");
        release.put("assets", new JSONArray().put(asset("arm64-v8a", digest)));
        responses.put(API, new Response(200, release.toString().getBytes(StandardCharsets.UTF_8), null));
        require(selected.equals(GitHubUpdates.latest("0.1.9", true)), "public release metadata");
        checkSchedule();

        responses.put(selected.url(), new Response(302, new byte[0], CDN));
        responses.put(CDN, new Response(200, BODY, null));
        ByteArrayOutputStream downloaded = new ByteArrayOutputStream();
        var progress = new java.util.ArrayList<Long>();
        GitHubUpdates.download(selected, downloaded, progress::add);
        require(Arrays.equals(BODY, downloaded.toByteArray()), "verified download");
        require(progress.equals(java.util.List.of((long) BODY.length)), "progress reports transferred bytes");
        byte[] larger = new byte[100_000];
        String largerDigest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(larger));
        var big = new GitHubUpdates.Release(selected.version(), selected.url(), largerDigest, larger.length);
        progress.clear();
        GitHubUpdates.verifyDownload(new java.io.ByteArrayInputStream(larger),
            java.io.OutputStream.nullOutputStream(), big, progress::add);
        require(progress.size() > 1 && progress.get(progress.size() - 1) == larger.length
            && progress.get(0) < progress.get(1), "progress arrives incrementally before verification");
        responses.put(CDN, new Response(200, Arrays.copyOf(BODY, BODY.length + 1), null));
        rejected(selected);
        responses.put(CDN, new Response(200, Arrays.copyOf(BODY, BODY.length - 1), null));
        rejected(selected);
        responses.put(CDN, new Response(200, new byte[BODY.length], null));
        rejected(selected);
        responses.put(selected.url(), new Response(302, new byte[0], CDN.replace("https:", "http:")));
        rejected(selected);
        responses.put(selected.url(), new Response(302, new byte[0], "https://release-assets.githubusercontent.com.example/fixture.apk"));
        rejected(selected);
        System.out.println("GitHub update audit passed for versioning, ABI, trusted downloads and SHA-256.");
    }

    private static void checkSchedule() throws Exception {
        var schedule = new UpdateSchedule();
        long now = 1_000_000;
        long elapsed = 100_000;
        require(schedule.canCheck(false, -1, now, elapsed), "initial check");
        responses.put(API, new Response(503, new byte[0], null));
        try {
            GitHubUpdates.latest("0.1.9", true);
            throw new AssertionError("Network failure must not be counted as a successful check");
        } catch (IOException expected) {
            schedule.failed(elapsed);
        }
        require(!schedule.canCheck(false, -1, now, elapsed + 29_999), "failed request backs off");
        require(schedule.canCheck(false, -1, now, elapsed + 30_000), "retry well before 24 hours");
        require(schedule.canCheck(true, -1, now, elapsed), "manual bypasses backoff");
        schedule.failed(elapsed + 30_000);
        require(schedule.retryDelay(elapsed + 30_000) == 60_000, "backoff increases");
        responses.put(API, new Response(404, new byte[0], null));
        require(GitHubUpdates.latest("0.1.9", true) == null, "successful check with no update");
        long savedCheck = schedule.succeeded(now, false);
        require(savedCheck == now && !new UpdateSchedule().canCheck(false, savedCheck, now + 60_000, elapsed + 60_000),
            "success without an offer sets a persistent cooldown");
        require(schedule.canCheck(true, now, now + 60_000, elapsed + 60_000), "manual bypasses cooldown");
        require(schedule.canCheck(false, now, now + 86_400_000, elapsed + 86_400_000), "cooldown expires");
        long savedOffer = schedule.succeeded(now, true);
        require(!schedule.canCheck(false, savedOffer, now + 60_000, elapsed + 60_000), "in-memory offer coalesces checks");
        require(new UpdateSchedule().canCheck(false, savedOffer, now + 60_000, elapsed + 60_000),
            "discover the offer again after process death");
    }

    private static void checkCachedRelease(GitHubUpdates.Release arm64, GitHubUpdates.Release universal) throws Exception {
        var saved = new JSONObject(arm64.metadata().toString());
        require(arm64.equals(GitHubUpdates.fromCache(saved, "0.1.9", true)), "recover completed ARM64 update after restart");
        require(universal.equals(GitHubUpdates.fromCache(universal.metadata(), "0.1.9", false)), "recover completed universal update");
        require(GitHubUpdates.fromCache(saved, "0.1.9", false) == null, "do not reuse an incompatible APK");
        require(GitHubUpdates.fromCache(saved, arm64.version(), true) == null, "do not offer the installed update again");
        saved.put("url", "https://example.invalid/update.apk");
        require(GitHubUpdates.fromCache(saved, "0.1.9", true) == null, "reject cached metadata for a foreign asset");
        saved.put("url", arm64.url()).put("digest", "invalid");
        require(GitHubUpdates.fromCache(saved, "0.1.9", true) == null, "require a valid cached digest");
        GitHubUpdates.verifyCached(new ByteArrayInputStream(BODY), arm64);
        for (byte[] invalid : new byte[][]{new byte[BODY.length], Arrays.copyOf(BODY, BODY.length - 1)}) {
            try {
                GitHubUpdates.verifyCached(new ByteArrayInputStream(invalid), arm64);
                throw new AssertionError("An altered or incomplete cached file cannot resume at install");
            } catch (IOException expected) { }
        }
    }

    private static JSONObject asset(String abi, String digest) {
        String name = "lizercool-0.1.15-" + abi + ".apk";
        return new JSONObject().put("name", name).put("digest", "sha256:" + digest).put("state", "uploaded")
            .put("size", BODY.length).put("browser_download_url", REPO + "v0.1.15/" + name);
    }

    private static void rejected(GitHubUpdates.Release release) throws IOException {
        try {
            GitHubUpdates.download(release, new ByteArrayOutputStream(), null);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Accepted a corrupted or untrusted APK");
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
