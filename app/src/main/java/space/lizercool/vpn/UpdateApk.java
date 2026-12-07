package space.lizercool.vpn;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.function.LongConsumer;

import org.json.JSONException;
import org.json.JSONObject;

/** Exposes one verified APK by a temporary read grant to the Android installer. */
public final class UpdateApk extends ContentProvider {
    private static final String APK = "lizercool-update.apk";
    private static final String MIME = "application/vnd.android.package-archive";
    private static final String READY = "ready_update";

    private static Uri uri(Context context) {
        return Uri.parse("content://" + context.getPackageName() + ".update/" + APK);
    }

    static boolean isDownloaded(Context context, GitHubUpdates.Release release) {
        File file = new File(context.getCacheDir(), APK);
        return file.length() == release.size() && file.isFile();
    }

    static boolean hasCachedUpdate(SharedPreferences preferences) { return preferences.contains(READY); }

    static void forget(SharedPreferences preferences) { preferences.edit().remove(READY).apply(); }

    static GitHubUpdates.Release restore(Context context, SharedPreferences preferences, String installed, boolean arm64) {
        String metadata = preferences.getString(READY, "");
        if (metadata.isEmpty()) return null;
        try {
            var release = GitHubUpdates.fromCache(new JSONObject(metadata), installed, arm64);
            if (release != null && reuse(context, release)) return release;
        } catch (JSONException invalid) {
            // Invalid metadata is discarded. Release discovery can still proceed.
        }
        forget(preferences);
        return null;
    }

    static boolean reuse(Context context, GitHubUpdates.Release release) {
        if (!isDownloaded(context, release)) return false;
        File apk = new File(context.getCacheDir(), APK);
        try (var input = Files.newInputStream(apk.toPath())) {
            GitHubUpdates.verifyCached(input, release);
            verify(context, release, apk);
            return true;
        } catch (IOException | RuntimeException unavailable) {
            // Corrupt APK metadata or a platform package-parser exception is a
            // cache miss, not a permanent failure of update discovery.
            return false;
        }
    }

    static void remember(SharedPreferences preferences, GitHubUpdates.Release release) {
        try {
            preferences.edit().putString(READY, release.metadata().toString()).apply();
        } catch (JSONException invalid) {
            throw new IllegalStateException("Unable to serialize APK metadata", invalid);
        }
    }

    static Intent installer(Context context) {
        Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri(context), MIME)
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        var installers = context.getPackageManager().queryIntentActivities(intent,
            PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY);
        if (installers.isEmpty()) throw new ActivityNotFoundException();
        var target = installers.get(0).activityInfo;
        return intent.setComponent(new ComponentName(target.packageName, target.name));
    }

    static void download(Context context, GitHubUpdates.Release release, LongConsumer progress) throws IOException {
        File cache = context.getCacheDir();
        File partial = new File(cache, "lizercool-update-part.apk");
        try {
            try (var output = Files.newOutputStream(partial.toPath())) {
                GitHubUpdates.download(release, output, progress);
            }
            verify(context, release, partial);
            Files.move(partial.toPath(), new File(cache, APK).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(partial.toPath());
        }
    }

    private static void verify(Context context, GitHubUpdates.Release release, File apk) throws IOException {
        PackageManager packages = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        try {
            PackageInfo installed = packages.getPackageInfo(context.getPackageName(), flags);
            PackageInfo downloaded = packages.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (downloaded != null && installed.packageName.equals(downloaded.packageName)
                    && release.version().equals(downloaded.versionName) && code(downloaded) > code(installed)
                    && downloaded.applicationInfo != null
                    && (downloaded.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0
                    && sameSigningCertificates(installed, downloaded)) return;
        } catch (PackageManager.NameNotFoundException e) {
            throw new IOException("Cannot read installed package", e);
        }
        throw new IOException("APK version, package or signing certificate does not match");
    }

    private static long code(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    private static boolean sameSigningCertificates(PackageInfo installed, PackageInfo downloaded) {
        Signature[] current = signers(installed);
        Signature[] update = signers(downloaded);
        return current != null && current.length > 0 && update != null
            && new HashSet<>(Arrays.asList(current)).equals(new HashSet<>(Arrays.asList(update)));
    }

    private static Signature[] signers(PackageInfo info) {
        if (Build.VERSION.SDK_INT < 28) return info.signatures;
        return info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) {
        return uri(getContext()).equals(uri) ? MIME : null;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode) || !uri(getContext()).equals(uri)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(new File(getContext().getCacheDir(), APK),
            ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        if (!uri(getContext()).equals(uri)) return null;
        File file = new File(getContext().getCacheDir(), APK);
        if (!file.isFile()) return null;
        String[] columns = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        MatrixCursor result = new MatrixCursor(columns, 1);
        Object[] values = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) values[i] = APK;
            if (OpenableColumns.SIZE.equals(columns[i])) values[i] = file.length();
        }
        result.addRow(values);
        return result;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
