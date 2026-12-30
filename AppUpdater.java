package __PKG__;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.Executors;

public class AppUpdater {
    private static final String RELEASE_API = "https://api.github.com/repos/production879/loginwooderpapp/releases/latest";

    public static void checkForUpdate(Activity activity) {
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(RELEASE_API).openConnection();
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                if (conn.getResponseCode() != 200) return;

                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();

                JSONObject release = new JSONObject(sb.toString());
                String tagName = release.optString("tag_name", ""); // e.g., v1.0.12
                int latestCode = parseVersionCode(tagName);

                PackageInfo pInfo = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
                long currentCode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                        ? pInfo.getLongVersionCode()
                        : pInfo.versionCode;

                if (latestCode <= currentCode) return;

                String apkUrl = "";
                JSONArray assets = release.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject asset = assets.getJSONObject(i);
                        if (asset.optString("name", "").endsWith(".apk")) {
                            apkUrl = asset.optString("browser_download_url", "");
                            break;
                        }
                    }
                }
                if (apkUrl.isEmpty()) return;

                final String finalUrl = apkUrl;
                final String versionLabel = tagName;

                new Handler(Looper.getMainLooper()).post(() -> {
                    if (activity.isFinishing()) return;
                    new AlertDialog.Builder(activity)
                            .setTitle("New Update Available (" + versionLabel + ")")
                            .setMessage("LoginWood app ka naya version aa gaya hai. Update karne ke liye 'Update Now' par click karein.")
                            .setCancelable(false)
                            .setPositiveButton("Update Now", (d, w) -> downloadAndInstall(activity, finalUrl))
                            .setNegativeButton("Later", null)
                            .show();
                });
            } catch (Exception ignored) {}
        });
    }

    private static int parseVersionCode(String tag) {
        try {
            String[] parts = tag.replace("v", "").split("\\.");
            return Integer.parseInt(parts[parts.length - 1].replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private static void downloadAndInstall(Activity activity, String apkUrl) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()) {
            Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(permIntent);
            return;
        }

        ProgressDialog pd = new ProgressDialog(activity);
        pd.setTitle("Downloading Update...");
        pd.setMessage("Please wait...");
        pd.setIndeterminate(false);
        pd.setMax(100);
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setCancelable(false);
        pd.show();

        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(apkUrl).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.connect();

                int totalSize = conn.getContentLength();
                File apkFile = new File(activity.getCacheDir(), "loginwood-update.apk");
                if (apkFile.exists()) apkFile.delete();

                InputStream is = conn.getInputStream();
                FileOutputStream fos = new FileOutputStream(apkFile);
                byte[] buf = new byte[8192];
                int len;
                long downloaded = 0;

                while ((len = is.read(buf)) != -1) {
                    fos.write(buf, 0, len);
                    downloaded += len;
                    if (totalSize > 0) {
                        int progress = (int) ((downloaded * 100) / totalSize);
                        new Handler(Looper.getMainLooper()).post(() -> pd.setProgress(progress));
                    }
                }
                fos.flush();
                fos.close();
                is.close();

                new Handler(Looper.getMainLooper()).post(() -> {
                    pd.dismiss();
                    Uri apkUri = FileProvider.getUriForFile(
                            activity,
                            activity.getPackageName() + ".fileprovider",
                            apkFile
                    );
                    Intent installIntent = new Intent(Intent.ACTION_VIEW);
                    installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive");
                    installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    activity.startActivity(installIntent);
                });
            } catch (Exception e) {
                new Handler(Looper.getMainLooper()).post(pd::dismiss);
            }
        });
    }
}
