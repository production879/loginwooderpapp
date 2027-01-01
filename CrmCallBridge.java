package __PKG__;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.CallLog;
import android.provider.MediaStore;
import android.webkit.CookieManager;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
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
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CrmCallBridge {
    private static final String BASE_URL = "https://loginwood.m.frappe.cloud";
    private static final String PREFS_NAME = "lw_crm_bridge_prefs";
    private static final String KEY_LAST_CALL_TS = "last_synced_call_ts";

    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private boolean running = false;
    private int tickCount = 0;

    public CrmCallBridge(Activity activity) {
        this.activity = activity;
    }

    public void start() {
        if (running) return;
        running = true;

        // First launch: set baseline to 5 minutes ago so old call history doesn't flood ERPNext
        SharedPreferences prefs = activity.getSharedPreferences(PREFS_NAME, Activity.MODE_PRIVATE);
        if (!prefs.contains(KEY_LAST_CALL_TS)) {
            prefs.edit().putLong(KEY_LAST_CALL_TS, System.currentTimeMillis() - 300_000L).apply();
        }

        handler.postDelayed(pollRunnable, 3000);
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(pollRunnable);
    }

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            tickCount++;
            executor.execute(() -> {
                try {
                    String cookie = CookieManager.getInstance().getCookie(BASE_URL);
                    if (cookie == null || !cookie.contains("sid=") || cookie.contains("user_id=Guest")) {
                        return;
                    }
                    String userEmail = extractUserFromCookie(cookie);

                    // 1. Every 5 sec: Check PC -> Mobile Pending Dial Queue
                    pollPendingDial(cookie, userEmail);

                    // 2. Every 10 sec: Sync Outgoing, Incoming & Missed Calls + Duration + .m4a Recording
                    if (tickCount % 2 == 0) {
                        syncRecentCalls(cookie, userEmail);
                    }
                } catch (Exception ignored) {
                }
            });
            handler.postDelayed(this, 5000);
        }
    };

    private void pollPendingDial(String cookie, String userEmail) throws Exception {
        String filters = URLEncoder.encode(
            "[[\"assigned_user\",\"=\",\"" + userEmail + "\"],[\"status\",\"=\",\"Pending\"]]", "UTF-8"
        );
        String url = BASE_URL + "/api/resource/LW%20Pending%20Dial?fields=[\"name\",\"phone_number\"]&filters="
            + filters + "&order_by=creation%20desc&limit_page_length=1";

        JSONObject res = httpJson("GET", url, cookie, null);
        if (res == null) return;
        JSONArray data = res.optJSONArray("data");
        if (data == null || data.length() == 0) return;

        JSONObject row = data.getJSONObject(0);
        String dialId = row.optString("name");
        String phone = row.optString("phone_number").replaceAll("[^0-9+]", "");
        if (phone.isEmpty()) return;

        // Mark as Dialed immediately so it doesn't redial
        JSONObject upd = new JSONObject();
        upd.put("status", "Dialed");
        upd.put("dialed_at", formatErpDateTime(System.currentTimeMillis()));
        httpJson("PUT", BASE_URL + "/api/resource/LW%20Pending%20Dial/" + URLEncoder.encode(dialId, "UTF-8"), cookie, upd);

        // Trigger Android Dialer
        handler.post(() -> {
            try {
                boolean hasCallPerm = ContextCompat.checkSelfPermission(activity, Manifest.permission.CALL_PHONE)
                    == PackageManager.PERMISSION_GRANTED;
                Intent intent = new Intent(hasCallPerm ? Intent.ACTION_CALL : Intent.ACTION_DIAL);
                intent.setData(Uri.parse("tel:" + phone));
                activity.startActivity(intent);
            } catch (Exception ignored) {
            }
        });
    }

    private void syncRecentCalls(String cookie, String userEmail) throws Exception {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        SharedPreferences prefs = activity.getSharedPreferences(PREFS_NAME, Activity.MODE_PRIVATE);
        long lastTs = prefs.getLong(KEY_LAST_CALL_TS, System.currentTimeMillis() - 300_000L);

        ContentResolver cr = activity.getContentResolver();
        String selection = CallLog.Calls.DATE + " > ?";
        String[] selArgs = new String[]{ String.valueOf(lastTs) };
        Cursor cursor = cr.query(
            CallLog.Calls.CONTENT_URI,
            new String[]{
                CallLog.Calls.NUMBER,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION
            },
            selection,
            selArgs,
            CallLog.Calls.DATE + " ASC"
        );

        if (cursor == null) return;

        JSONArray leadsCache = null;
        long maxSeenTs = lastTs;

        try {
            while (cursor.moveToNext()) {
                String rawNumber = cursor.getString(0);
                int callType = cursor.getInt(1);
                long callStartMs = cursor.getLong(2);
                int durationSec = cursor.getInt(3);

                // Wait at least 5 seconds after call ended so phone finishes saving the .m4a file
                long callEndMs = callStartMs + (durationSec * 1000L);
                if (System.currentTimeMillis() - callEndMs < 5000L) {
                    continue;
                }

                if (callStartMs > maxSeenTs) {
                    maxSeenTs = callStartMs;
                }

                String last10 = last10Digits(rawNumber);
                if (last10.length() < 10) continue;

                // Fetch Marketing Leads once per batch
                if (leadsCache == null) {
                    leadsCache = fetchMarketingLeads(cookie);
                }

                // Personal Call Guard: only log if number matches an LW Marketing Lead
                JSONObject matchedLead = findMatchingLead(leadsCache, last10);
                if (matchedLead == null) continue;

                String leadId = matchedLead.optString("name");
                String contactName = matchedLead.optString("contact_name");
                String companyName = matchedLead.optString("company_name");
                String custLabel = (contactName + " (" + companyName + ")").trim();

                String direction;
                if (callType == CallLog.Calls.INCOMING_TYPE) direction = "Incoming";
                else if (callType == CallLog.Calls.MISSED_TYPE || callType == CallLog.Calls.REJECTED_TYPE) direction = "Missed";
                else direction = "Outgoing";

                String callUid = "CL_" + callStartMs + "_" + last10;
                if (callLogExists(cookie, callUid)) continue;

                // Find & Upload .m4a Recording (only if call actually connected)
                String recordingUrl = "";
                if (durationSec > 2) {
                    File recFile = findCallRecordingFile(callStartMs, callEndMs, last10);
                    if (recFile != null && recFile.exists() && recFile.length() > 1000) {
                        recordingUrl = uploadRecordingFile(cookie, recFile);
                    }
                }

                String durDisp = String.format(Locale.US, "%02d:%02d", durationSec / 60, durationSec % 60);
                String outcome;
                if ("Missed".equals(direction)) outcome = "Missed Call (Customer Called)";
                else if (durationSec > 5) outcome = "Connected — " + direction + " (Auto-Logged)";
                else outcome = "No Answer / Short — " + direction;

                JSONObject logPayload = new JSONObject();
                logPayload.put("lead_id", leadId);
                logPayload.put("customer_name", custLabel);
                logPayload.put("phone_number", last10);
                logPayload.put("call_direction", direction);
                logPayload.put("call_log_uid", callUid);
                logPayload.put("logged_by", userEmail);
                logPayload.put("call_time", formatErpDateTime(callStartMs));
                logPayload.put("call_outcome", outcome);
                logPayload.put("duration_sec", durationSec);
                logPayload.put("duration_display", durDisp);
                logPayload.put("recording_url", recordingUrl);
                logPayload.put("notes", direction + " call auto-synced (" + durDisp + ")"
                    + (recordingUrl.isEmpty() ? " — No Audio Found" : " — Audio Uploaded ✓"));

                httpJson("POST", BASE_URL + "/api/resource/LW%20CRM%20Call%20Log", cookie, logPayload);

                // Mark Lead as touched (is_untouched = 0)
                JSONObject leadUpd = new JSONObject();
                leadUpd.put("is_untouched", 0);
                httpJson("PUT", BASE_URL + "/api/resource/LW%20Marketing%20Lead/" + URLEncoder.encode(leadId, "UTF-8"), cookie, leadUpd);
            }
        } finally {
            cursor.close();
        }

        if (maxSeenTs > lastTs) {
            prefs.edit().putLong(KEY_LAST_CALL_TS, maxSeenTs).apply();
        }
    }

    private File findCallRecordingFile(long callStartMs, long callEndMs, String last10) {
        File extRoot = Environment.getExternalStorageDirectory();
        String[] candidateFolders = new String[]{
            "Recordings/Record/Call",
            "recordings/record/call",
            "Recordings/Call",
            "Record/Call",
            "MIUI/sound_recorder/call_rec",
            "Music/Recordings/Call Recordings",
            "Call"
        };

        File bestFile = null;
        long bestDiff = Long.MAX_VALUE;

        // 1. Direct folder scan (targets phone storage/Recordings/Record/Call/*.m4a)
        for (String rel : candidateFolders) {
            File dir = new File(extRoot, rel);
            if (!dir.exists() || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;

            for (File f : files) {
                if (!f.isFile()) continue;
                String nameLower = f.getName().toLowerCase(Locale.US);
                if (!(nameLower.endsWith(".m4a") || nameLower.endsWith(".mp3") || nameLower.endsWith(".amr")
                    || nameLower.endsWith(".aac") || nameLower.endsWith(".wav") || nameLower.endsWith(".3gp"))) {
                    continue;
                }
                long mod = f.lastModified();
                long diff = Math.abs(mod - callEndMs);
                boolean nearCall = (mod >= callStartMs - 15_000L && mod <= callEndMs + 120_000L);
                if (nearCall && diff < bestDiff) {
                    bestDiff = diff;
                    bestFile = f;
                }
            }
            if (bestFile != null) return bestFile;
        }

        // 2. MediaStore.Audio fallback (for Android 13/14/15 scoped storage)
        try {
            Cursor c = activity.getContentResolver().query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                new String[]{ MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.DATE_MODIFIED },
                MediaStore.Audio.Media.DATE_MODIFIED + " >= ?",
                new String[]{ String.valueOf((callStartMs / 1000L) - 15L) },
                MediaStore.Audio.Media.DATE_MODIFIED + " DESC"
            );
            if (c != null) {
                try {
                    while (c.moveToNext()) {
                        String path = c.getString(0);
                        long modMs = c.getLong(1) * 1000L;
                        if (path == null) continue;
                        String pLower = path.toLowerCase(Locale.US);
                        if ((pLower.contains("record") || pLower.contains("call"))
                            && modMs <= callEndMs + 120_000L) {
                            File f = new File(path);
                            if (f.exists() && f.length() > 1000) return f;
                        }
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Exception ignored) {
        }

        return bestFile;
    }

    private String uploadRecordingFile(String cookie, File file) {
        String boundary = "----LWBoundary" + System.currentTimeMillis();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(BASE_URL + "/api/method/upload_file");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("Cookie", cookie);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            try (DataOutputStream dos = new DataOutputStream(conn.getOutputStream());
                 FileInputStream fis = new FileInputStream(file)) {
                // is_private = 0
                dos.writeBytes("--" + boundary + "\r\n");
                dos.writeBytes("Content-Disposition: form-data; name=\"is_private\"\r\n\r\n0\r\n");

                // file part
                dos.writeBytes("--" + boundary + "\r\n");
                dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"" + file.getName() + "\"\r\n");
                dos.writeBytes("Content-Type: audio/mp4\r\n\r\n");

                byte[] buf = new byte[8192];
                int len;
                while ((len = fis.read(buf)) != -1) {
                    dos.write(buf, 0, len);
                }
                dos.writeBytes("\r\n--" + boundary + "--\r\n");
                dos.flush();
            }

            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                String resp = readStream(conn.getInputStream());
                JSONObject json = new JSONObject(resp);
                JSONObject msg = json.optJSONObject("message");
                if (msg != null) return msg.optString("file_url", "");
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return "";
    }

    private JSONArray fetchMarketingLeads(String cookie) throws Exception {
        String url = BASE_URL + "/api/resource/LW%20Marketing%20Lead?fields=[\"name\",\"contact_name\",\"company_name\",\"phone\"]&limit_page_length=500";
        JSONObject res = httpJson("GET", url, cookie, null);
        return res != null ? res.optJSONArray("data") : null;
    }

    private JSONObject findMatchingLead(JSONArray leads, String last10) {
        if (leads == null) return null;
        for (int i = 0; i < leads.length(); i++) {
            JSONObject l = leads.optJSONObject(i);
            if (l == null) continue;
            if (last10.equals(last10Digits(l.optString("phone")))) {
                return l;
            }
        }
        return null;
    }

    private boolean callLogExists(String cookie, String callUid) throws Exception {
        String filters = URLEncoder.encode("[[\"call_log_uid\",\"=\",\"" + callUid + "\"]]", "UTF-8");
        String url = BASE_URL + "/api/resource/LW%20CRM%20Call%20Log?fields=[\"name\"]&filters=" + filters + "&limit_page_length=1";
        JSONObject res = httpJson("GET", url, cookie, null);
        JSONArray data = res != null ? res.optJSONArray("data") : null;
        return data != null && data.length() > 0;
    }

    private JSONObject httpJson(String method, String urlStr, String cookie, JSONObject body) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Cookie", cookie);
            conn.setRequestProperty("Accept", "application/json");
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes("UTF-8"));
                }
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String resp = is != null ? readStream(is) : "";
            return resp.startsWith("{") ? new JSONObject(resp) : null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String readStream(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    private String last10Digits(String phone) {
        if (phone == null) return "";
        String d = phone.replaceAll("[^0-9]", "");
        return d.length() >= 10 ? d.substring(d.length() - 10) : d;
    }

    private String extractUserFromCookie(String cookie) {
        try {
            for (String part : cookie.split(";")) {
                String p = part.trim();
                if (p.startsWith("user_id=")) {
                    return java.net.URLDecoder.decode(p.substring(8), "UTF-8");
                }
            }
        } catch (Exception ignored) {
        }
        return "sales@loginwood.com";
    }

    private String formatErpDateTime(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ms));
    }
}
