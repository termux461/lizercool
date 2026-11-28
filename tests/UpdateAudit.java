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

        responses.put(selected.url(), new Response(302, new byte[0], CDN));
        responses.put(CDN, new Response(200, BODY, null));
        ByteArrayOutputStream downloaded = new ByteArrayOutputStream();
        GitHubUpdates.download(selected, downloaded);
        require(Arrays.equals(BODY, downloaded.toByteArray()), "verified download");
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

    private static JSONObject asset(String abi, String digest) {
        String name = "lizercool-0.1.15-" + abi + ".apk";
        return new JSONObject().put("name", name).put("digest", "sha256:" + digest).put("state", "uploaded")
            .put("size", BODY.length).put("browser_download_url", REPO + "v0.1.15/" + name);
    }

    private static void rejected(GitHubUpdates.Release release) throws IOException {
        try {
            GitHubUpdates.download(release, new ByteArrayOutputStream());
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Accepted a corrupted or untrusted APK");
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
