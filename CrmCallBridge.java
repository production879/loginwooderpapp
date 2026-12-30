package __PKG__;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.CallLog;
import android.telephony.TelephonyManager;
import android.webkit.CookieManager;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CrmCallBridge {
    private static final String BASE_URL = "https://loginwood.m.frappe.cloud";
    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private boolean running = false;
    private boolean wasInCall = false;
    private long lastSyncedCallTime = 0L;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (isMarketingUser()) {
                executor.execute(() -> checkPendingDial());
            }
            handler.postDelayed(this, 5000);
        }
    };

    private final BroadcastReceiver phoneReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())) return;
            String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
            if (TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state) || TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
                wasInCall = true;
            } else if (TelephonyManager.EXTRA_STATE_IDLE.equals(state) && wasInCall) {
                wasInCall = false;
                if (isMarketingUser()) {
                    handler.postDelayed(() -> executor.execute(() -> syncLatestCall()), 4500);
                }
            }
        }
    };

    public CrmCallBridge(Context context) {
        this.ctx = context.getApplicationContext();
    }

    public void start() {
        if (running) return;
        running = true;
        IntentFilter filter = new IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED);
        try {
            ctx.registerReceiver(phoneReceiver, filter);
        } catch (Exception ignored) {}
        handler.postDelayed(pollTask, 3000);
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(pollTask);
        try {
            ctx.unregisterReceiver(phoneReceiver);
        } catch (Exception ignored) {}
    }

    private String getCookie() {
        try {
            String c = CookieManager.getInstance().getCookie(BASE_URL);
            return c != null ? c : "";
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isMarketingUser() {
        String c = getCookie().toLowerCase();
        return c.contains("sales%40loginwood.com") || c.contains("sales@loginwood.com");
    }

    private void checkPendingDial() {
        try {
            String resp = httpGet(BASE_URL + "/api/method/lw_crm_apk_poll_dial");
            if (resp == null) return;
            JSONObject root = new JSONObject(resp);
            JSONObject msg = root.optJSONObject("message");
            if (msg == null || !msg.optBoolean("has_dial", false)) return;
            String phone = msg.optString("phone", "").trim();
            if (phone.isEmpty()) return;

            handler.post(() -> {
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
                    Intent callIntent = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + phone));
                    callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(callIntent);
                }
            });
        } catch (Exception ignored) {}
    }

    private void syncLatestCall() {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return;
        Cursor cursor = null;
        try {
            cursor = ctx.getContentResolver().query(
                    CallLog.Calls.CONTENT_URI,
                    new String[]{CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DURATION, CallLog.Calls.DATE},
                    null, null, CallLog.Calls.DATE + " DESC"
            );
            if (cursor == null || !cursor.moveToFirst()) return;

            String rawNum = cursor.getString(0);
            int type = cursor.getInt(1);
            int duration = cursor.getInt(2);
            long callStartMs = cursor.getLong(3);

            if (callStartMs <= lastSyncedCallTime) return;
            lastSyncedCallTime = callStartMs;

            String digits = rawNum != null ? rawNum.replaceAll("[^0-9]", "") : "";
            if (digits.length() > 10) digits = digits.substring(digits.length() - 10);
            if (digits.length() < 10) return;

            String direction = (type == CallLog.Calls.INCOMING_TYPE) ? "Incoming" : "Outgoing";

            String checkResp = httpGet(BASE_URL + "/api/method/lw_crm_check_phone?phone=" + URLEncoder.encode(digits, "UTF-8"));
            if (checkResp == null) return;
            JSONObject checkJson = new JSONObject(checkResp).optJSONObject("message");
            if (checkJson == null || !checkJson.optBoolean("matched", false)) return;

            String leadName = checkJson.optString("lead_name", "");
            File recFile = findMatchingRecording(digits, callStartMs, duration);
            String recUrl = (recFile != null) ? uploadRecording(recFile) : "";

            JSONObject payload = new JSONObject();
            payload.put("lead_name", leadName);
            payload.put("phone", digits);
            payload.put("direction", direction);
            payload.put("duration_sec", duration);
            payload.put("recording_url", recUrl);
            httpPostJson(BASE_URL + "/api/method/lw_crm_apk_save_call_result", payload.toString());
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private File findMatchingRecording(String last10, long callStartMs, int durationSec) {
        File ext = Environment.getExternalStorageDirectory();
        String[] dirs = {
                "Recordings/Call", "MIUI/sound_recorder/call_rec", "Call",
                "Recordings", "Music/Recordings/Call Recordings", "AudioRecorder"
        };
        long windowStart = callStartMs - 15000L;
        long windowEnd = callStartMs + (durationSec * 1000L) + 60000L;
        File best = null;
        long bestTime = 0L;

        for (String rel : dirs) {
            File folder = new File(ext, rel);
            if (!folder.exists() || !folder.isDirectory()) continue;
            File[] files = folder.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.isFile()) continue;
                String nameDigits = f.getName().replaceAll("[^0-9]", "");
                long mod = f.lastModified();
                if (nameDigits.contains(last10) && mod >= windowStart && mod <= windowEnd && mod > bestTime) {
                    best = f;
                    bestTime = mod;
                }
            }
        }
        return best;
    }

    private String uploadRecording(File file) {
        String boundary = "----LWBoundary" + System.currentTimeMillis();
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(BASE_URL + "/api/method/upload_file").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Cookie", getCookie());
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            DataOutputStream out = new DataOutputStream(conn.getOutputStream());
            out.writeBytes("--" + boundary + "\r\n");
            out.writeBytes("Content-Disposition: form-data; name=\"is_private\"\r\n\r\n0\r\n");
            out.writeBytes("--" + boundary + "\r\n");
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"" + file.getName() + "\"\r\n");
            out.writeBytes("Content-Type: audio/mpeg\r\n\r\n");

            FileInputStream fis = new FileInputStream(file);
            byte[] buf = new byte[4096];
            int len;
            while ((len = fis.read(buf)) != -1) out.write(buf, 0, len);
            fis.close();

            out.writeBytes("\r\n--" + boundary + "--\r\n");
            out.flush();
            out.close();

            String resp = readStream(conn.getInputStream());
            JSONObject msg = new JSONObject(resp).optJSONObject("message");
            return msg != null ? msg.optString("file_url", "") : "";
        } catch (Exception e) {
            return "";
        }
    }

    private String httpGet(String urlStr) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Cookie", getCookie());
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            return readStream(conn.getInputStream());
        } catch (Exception e) {
            return null;
        }
    }

    private void httpPostJson(String urlStr, String jsonBody) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Cookie", getCookie());
            conn.setRequestProperty("Content-Type", "application/json");
            OutputStream os = conn.getOutputStream();
            os.write(jsonBody.getBytes("UTF-8"));
            os.flush();
            os.close();
            conn.getResponseCode();
        } catch (Exception ignored) {}
    }

    private String readStream(InputStream is) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(is));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        return sb.toString();
    }
}
