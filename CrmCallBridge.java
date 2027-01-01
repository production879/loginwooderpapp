package __PKG__;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class CrmCallBridge {
    private static final String BASE_URL = "https://loginwood.m.frappe.cloud";
    private final Activity activity;
    private ScheduledExecutorService scheduler;
    private long lastDialTimestamp = 0;
    private String lastDialedLeadId = "";
    private String lastDialedCustomer = "";
    private String lastDialedPhone = "";

    public CrmCallBridge(Activity activity) {
        this.activity = activity;
    }

    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(this::pollPendingDial, 4, 4, TimeUnit.SECONDS);
    }

    public void stop() {
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdownNow();
        }
    }

    private String getSessionCookie() {
        try {
            return CookieManager.getInstance().getCookie(BASE_URL);
        } catch (Exception e) {
            return "";
        }
    }

    private void pollPendingDial() {
        String cookie = getSessionCookie();
        if (cookie == null || !cookie.contains("sid=")) return;

        try {
            String filters = URLEncoder.encode("[[\"status\",\"=\",\"Pending\"]]", "UTF-8");
            String fields = URLEncoder.encode("[\"name\",\"lead_id\",\"customer_name\",\"phone_number\"]", "UTF-8");
            String apiUrl = BASE_URL + "/api/resource/LW%20Pending%20Dial?filters=" + filters + "&fields=" + fields + "&order_by=creation%20desc&limit_page_length=1";

            HttpURLConnection conn = (HttpURLConnection) new URL(apiUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Cookie", cookie);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            if (conn.getResponseCode() != 200) return;

            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();

            JSONArray data = new JSONObject(sb.toString()).optJSONArray("data");
            if (data == null || data.length() == 0) return;

            JSONObject job = data.getJSONObject(0);
            String dialDocName = job.optString("name");
            String phone = job.optString("phone_number", "").replaceAll("[^0-9+]", "");
            lastDialedLeadId = job.optString("lead_id", "");
            lastDialedCustomer = job.optString("customer_name", "");
            lastDialedPhone = phone;

            markDialStatus(dialDocName, "Dialed", cookie);

            if (!phone.isEmpty()) {
                lastDialTimestamp = System.currentTimeMillis();
                activity.runOnUiThread(() -> {
                    try {
                        Intent intent = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + phone));
                        activity.startActivity(intent);
                    } catch (SecurityException se) {
                        Intent dialIntent = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + phone));
                        activity.startActivity(dialIntent);
                    }
                });

                // Check & upload call recording 45 seconds after dialing
                scheduler.schedule(() -> syncLatestRecording(dialDocName, cookie), 45, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {}
    }

    private void markDialStatus(String docName, String status, String cookie) {
        try {
            String urlStr = BASE_URL + "/api/resource/LW%20Pending%20Dial/" + URLEncoder.encode(docName, "UTF-8");
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("PUT");
            conn.setRequestProperty("Cookie", cookie);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            String body = "{\"status\":\"" + status + "\"}";
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            conn.getResponseCode();
        } catch (Exception ignored) {}
    }

    private void syncLatestRecording(String dialDocName, String cookie) {
        try {
            File latestAudio = findNewestRecording(lastDialTimestamp - 5000);
            String fileUrl = "";
            if (latestAudio != null) {
                fileUrl = uploadAudioToErp(latestAudio, cookie);
            }

            if (!lastDialedLeadId.isEmpty()) {
                String nowStr = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                JSONObject log = new JSONObject();
                log.put("lead_id", lastDialedLeadId);
                log.put("customer_name", lastDialedCustomer);
                log.put("phone_number", lastDialedPhone);
                log.put("call_direction", "Outgoing");
                log.put("call_time", nowStr);
                log.put("call_outcome", fileUrl.isEmpty() ? "Outgoing — Auto Logged" : "Connected — Audio Synced ✓");
                log.put("duration_sec", 0);
                log.put("duration_display", "Auto");
                log.put("recording_url", fileUrl);
                log.put("notes", "Auto-synced from LoginWood Android App.");

                HttpURLConnection conn = (HttpURLConnection) new URL(BASE_URL + "/api/resource/LW%20CRM%20Call%20Log").openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Cookie", cookie);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(log.toString().getBytes(StandardCharsets.UTF_8));
                }
                conn.getResponseCode();
            }
            markDialStatus(dialDocName, "Completed", cookie);
        } catch (Exception ignored) {}
    }

    private File findNewestRecording(long afterMillis) {
        String[] folders = {
            "Recordings/Call", "MIUI/sound_recorder/call_rec", "CallRecordings",
            "Record/Call", "Samsung/Call", "Music/Recordings/Call Recordings"
        };
        File root = Environment.getExternalStorageDirectory();
        File newest = null;
        for (String rel : folders) {
            File dir = new File(root, rel);
            if (!dir.exists() || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f.isFile() && f.lastModified() >= afterMillis) {
                    if (newest == null || f.lastModified() > newest.lastModified()) {
                        newest = f;
                    }
                }
            }
        }
        return newest;
    }

    private String uploadAudioToErp(File file, String cookie) {
        String boundary = "----LWBoundary" + System.currentTimeMillis();
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(BASE_URL + "/api/method/upload_file").openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Cookie", cookie);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setDoOutput(true);

            DataOutputStream dos = new DataOutputStream(conn.getOutputStream());
            dos.writeBytes("--" + boundary + "\r\n");
            dos.writeBytes("Content-Disposition: form-data; name=\"is_private\"\r\n\r\n0\r\n");
            dos.writeBytes("--" + boundary + "\r\n");
            dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"" + file.getName() + "\"\r\n");
            dos.writeBytes("Content-Type: audio/mpeg\r\n\r\n");

            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = fis.read(buf)) != -1) dos.write(buf, 0, n);
            }
            dos.writeBytes("\r\n--" + boundary + "--\r\n");
            dos.flush();
            dos.close();

            if (conn.getResponseCode() == 200) {
                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                return new JSONObject(sb.toString()).getJSONObject("message").optString("file_url", "");
            }
        } catch (Exception ignored) {}
        return "";
    }
}
