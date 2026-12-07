package com.realty.crm;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.CallLog;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

/**
 * Talks to the CRM on Hostinger:
 *  - sends every new call from the phone's call log
 *  - finds the phone's own call recording and uploads it
 *  - asks for a label after the call
 *  - checks for new property matches
 */
public class CallSync {

    static final String PREFS = "crm2";
    static final long RECORDING_WAIT_MS = 3L * 24 * 60 * 60 * 1000; // keep trying to upload a recording for 3 days (e.g. no internet)

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** CRM address, always ending with "/" */
    static String baseUrl(Context c) {
        String u = prefs(c).getString("crm_url", "");
        if (u == null || u.trim().isEmpty()) u = c.getString(R.string.app_url);
        return cleanUrl(u);
    }

    static String cleanUrl(String u) {
        u = u == null ? "" : u.trim();
        if (u.isEmpty()) return "";
        if (!u.startsWith("http")) u = "https://" + u;
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        int qm = u.indexOf('?');
        if (qm >= 0) u = u.substring(0, qm);
        if (u.endsWith("index.php")) u = u.substring(0, u.length() - "index.php".length());
        if (!u.endsWith("/")) u = u + "/";
        return u;
    }

    static String token(Context c) {
        String t = prefs(c).getString("token", "");
        return t == null ? "" : t.trim();
    }

    static boolean ready(Context c) {
        return !baseUrl(c).isEmpty() && !token(c).isEmpty();
    }

    static boolean hasPermission(Context c) {
        return c.checkSelfPermission("android.permission.READ_CALL_LOG") == PackageManager.PERMISSION_GRANTED;
    }

    static String audioPermission() {
        return Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_AUDIO" : "android.permission.READ_EXTERNAL_STORAGE";
    }

    static boolean hasAudioPermission(Context c) {
        return c.checkSelfPermission(audioPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    /** Only calls made AFTER this moment are sent (old call history is not uploaded). */
    static void startFromNowIfNeeded(Context c) {
        if (prefs(c).getLong("lastCallTime", 0L) == 0L) {
            prefs(c).edit().putLong("lastCallTime", System.currentTimeMillis()).apply();
        }
    }

    /* ------------------------------------------------------------------ */
    /*  Calls                                                              */
    /* ------------------------------------------------------------------ */

    /** Sends all new calls. Returns how many were sent. Safe to call often. */
    static synchronized int syncNow(Context c) {
        if (!ready(c) || !hasPermission(c)) return 0;
        SharedPreferences p = prefs(c);
        long last = p.getLong("lastCallTime", 0L);
        if (last == 0L) {
            startFromNowIfNeeded(c);
            return 0;
        }
        boolean workHoursOnly = p.getBoolean("workHoursOnly", false);
        String simMode = p.getString("simMode", "both"); // set by the Super admin in the CRM
        Map<String, Integer> slots = simSlots(c);
        int sent = 0;
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(
                    CallLog.Calls.CONTENT_URI,
                    new String[]{CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE,
                            CallLog.Calls.DURATION, CallLog.Calls.DATE, CallLog.Calls.PHONE_ACCOUNT_ID},
                    CallLog.Calls.DATE + " > ?",
                    new String[]{String.valueOf(last)},
                    CallLog.Calls.DATE + " ASC");
            if (cur == null) return 0;
            while (cur.moveToNext()) {
                String number = cur.getString(0);
                String name = cur.getString(1);
                int type = cur.getInt(2);
                long duration = cur.getLong(3);
                long date = cur.getLong(4);
                String account = cur.getString(5);
                int sim = 0; // 0 = not known
                if (account != null && slots.containsKey(account)) sim = slots.get(account);
                else if (slots.size() == 1) sim = slots.values().iterator().next();

                String direction = null;
                if (type == CallLog.Calls.OUTGOING_TYPE) direction = "outgoing";
                else if (type == CallLog.Calls.INCOMING_TYPE) direction = "incoming";
                else if (type == CallLog.Calls.MISSED_TYPE || type == CallLog.Calls.REJECTED_TYPE) direction = "missed";

                boolean shouldSend = direction != null && number != null && number.trim().length() > 0
                        && (!workHoursOnly || inWorkHours(date))
                        && (simMode.equals("both") || sim == 0 || String.valueOf(sim).equals(simMode));
                if (shouldSend) {
                    JSONObject r = sendCall(c, number, name, direction, duration, date, sim);
                    if (r == null) break; // no internet or server problem: try again later from this call
                    String mode = r.optString("sim_mode", "");
                    if (mode.length() > 0 && !mode.equals(simMode)) { simMode = mode; p.edit().putString("simMode", mode).apply(); }
                    if (r.optBoolean("skipped", false)) { last = date; p.edit().putLong("lastCallTime", last).apply(); continue; }
                    sent++;
                    long callId = r.optLong("call_id", 0);
                    boolean fresh = System.currentTimeMillis() - (date + duration * 1000L) < 30L * 60 * 1000;
                    if (callId > 0 && duration > 0 && p.getBoolean("uploadRecordings", true)) {
                        addPendingRecording(c, callId, date, duration, number, name);
                    }
                    if (callId > 0 && r.optBoolean("needs_label", false) && fresh) {
                        JSONObject ct = r.optJSONObject("contact");
                        String shown = name;
                        if ((shown == null || shown.isEmpty()) && ct != null) shown = ct.optString("name", "");
                        Notify.askLabel(c, callId, number, shown);
                    }
                }
                last = date;
                p.edit().putLong("lastCallTime", last).apply();
            }
        } catch (Exception e) {
            // ignore, will retry on the next call or in 15 minutes
        } finally {
            if (cur != null) cur.close();
        }
        if (sent > 0) {
            p.edit()
             .putLong("lastSyncAt", System.currentTimeMillis())
             .putInt("syncedCount", p.getInt("syncedCount", 0) + sent)
             .apply();
        }
        return sent;
    }

    /** Which SIM slot (1 or 2) each call-log "phone account" belongs to. Empty if the phone does not say. */
    static Map<String, Integer> simSlots(Context c) {
        Map<String, Integer> map = new HashMap<String, Integer>();
        try {
            if (c.checkSelfPermission("android.permission.READ_PHONE_STATE") != PackageManager.PERMISSION_GRANTED) return map;
            SubscriptionManager sm = (SubscriptionManager) c.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            List<SubscriptionInfo> subs = sm == null ? null : sm.getActiveSubscriptionInfoList();
            TelecomManager tm = (TelecomManager) c.getSystemService(Context.TELECOM_SERVICE);
            List<PhoneAccountHandle> handles = tm == null ? null : tm.getCallCapablePhoneAccounts();
            if (handles == null) return map;
            TelephonyManager tel = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
            for (PhoneAccountHandle h : handles) {
                String id = h.getId();
                if (id == null) continue;
                int slot = -1;
                if (Build.VERSION.SDK_INT >= 30 && tel != null && subs != null) {
                    int subId = tel.getSubscriptionId(h);
                    for (SubscriptionInfo si : subs) if (si.getSubscriptionId() == subId) slot = si.getSimSlotIndex();
                }
                if (slot < 0 && subs != null) {
                    for (SubscriptionInfo si : subs) {
                        String icc = si.getIccId();
                        if (id.equals(String.valueOf(si.getSubscriptionId())) || (icc != null && icc.length() > 0 && id.startsWith(icc))) {
                            slot = si.getSimSlotIndex();
                        }
                    }
                }
                if (slot >= 0) map.put(id, slot + 1);
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    /** Monday to Saturday, 8 AM to 9 PM */
    static boolean inWorkHours(long time) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(time);
        int day = cal.get(Calendar.DAY_OF_WEEK);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        return day != Calendar.SUNDAY && hour >= 8 && hour < 21;
    }

    static JSONObject sendCall(Context c, String number, String name, String direction, long duration, long when, int sim) {
        try {
            String body = "number=" + enc(number) + "&name=" + enc(name) + "&type=" + direction
                    + "&duration=" + duration + "&when=" + when + "&sim=" + sim;
            JSONObject r = request(c, "call_log", body);
            if (r != null && r.optBoolean("ok", false)) {
                setError(c, "");
                return r;
            }
        } catch (Exception e) {
            setError(c, "No internet / CRM not reachable");
        }
        return null;
    }

    /* ------------------------------------------------------------------ */
    /*  Call recordings (made by the phone's own recorder)                 */
    /* ------------------------------------------------------------------ */

    static synchronized void addPendingRecording(Context c, long callId, long start, long duration, String number, String name) {
        try {
            JSONArray arr = new JSONArray(prefs(c).getString("pendingRec", "[]"));
            JSONObject o = new JSONObject();
            o.put("id", callId);
            o.put("start", start);
            o.put("end", start + duration * 1000L);
            o.put("number", number == null ? "" : number);
            o.put("name", name == null ? "" : name);
            arr.put(o);
            prefs(c).edit().putString("pendingRec", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    static int pendingRecordings(Context c) {
        try {
            return new JSONArray(prefs(c).getString("pendingRec", "[]")).length();
        } catch (Exception e) {
            return 0;
        }
    }

    /** Looks for the recording of each recent call and uploads it. */
    static synchronized void processRecordings(Context c) {
        if (!ready(c)) return;
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("uploadRecordings", true) || !canReadRecordings(c)) return;
        try {
            JSONArray arr = new JSONArray(p.getString("pendingRec", "[]"));
            JSONArray keep = new JSONArray();
            long now = System.currentTimeMillis();
            Set<String> used = new HashSet<String>(p.getStringSet("usedRec", new HashSet<String>()));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (now - o.getLong("end") > RECORDING_WAIT_MS) continue; // give up on this one
                Found found = findRecording(c, o.getLong("start"), o.getLong("end"), o.optString("number"), o.optString("name"), used);
                if (found == null) {
                    keep.put(o);
                    continue;
                }
                if (upload(c, o.getLong("id"), found.uri, found.name)) {
                    used.add(found.key);
                    p.edit().putInt("recCount", p.getInt("recCount", 0) + 1).putString("lastRecFile", found.name).apply();
                } else {
                    keep.put(o);
                }
            }
            // remember only the newest 300 uploaded files
            if (used.size() > 300) used = new HashSet<String>();
            p.edit().putString("pendingRec", keep.toString()).putStringSet("usedRec", used).apply();
        } catch (Exception ignored) {
        }
    }

    /** Returns {mediaId} of the best matching audio file, or null. */
    /** A recording file found on the phone. */
    static class Found {
        String key, name;
        Uri uri;
        int score;
        long gap;
    }

    static final String[] AUDIO_EXT = {".wav", ".m4a", ".mp3", ".amr", ".aac", ".3gp", ".3ga", ".ogg", ".opus", ".awb", ".mp4", ".webm"};

    static boolean isAudioName(String n) {
        String l = n.toLowerCase();
        for (String e : AUDIO_EXT) if (l.endsWith(e)) return true;
        return false;
    }

    /** "All files access" (Android 11+) – lets the app find recordings in hidden folders too. */
    static boolean hasAllFiles(Context c) {
        try {
            return Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager();
        } catch (Exception e) {
            return false;
        }
    }

    static boolean canReadRecordings(Context c) {
        return hasAudioPermission(c) || hasAllFiles(c);
    }

    /** Date/time stamps a recorder may put in the file name, e.g. 20261207_0827 → digits 202612070827. */
    static String[] timeStamps(long start) {
        String[] fm = {"yyyyMMddHHmm", "yyMMddHHmm", "ddMMyyyyHHmm", "ddMMyyHHmm"};
        String[] out = new String[fm.length * 3];
        int k = 0;
        for (long shift : new long[]{0, -60000, 60000}) {
            for (String f : fm) out[k++] = new java.text.SimpleDateFormat(f, java.util.Locale.US).format(new java.util.Date(start + shift));
        }
        return out;
    }

    static int score(String path, String file, String last6, String lname, String[] stamps, long start, long end) {
        String all = (path + "/" + file).toLowerCase();
        String digits = file.replaceAll("\\D", "");
        int score = 0;
        // e.g. record-1796612005994.wav – the time of the call written as a long number
        long t = epochInName(file);
        if (t > 0 && t >= start / 1000 - 180 && t <= end / 1000 + 300) score += 6;
        if (last6.length() == 6 && digits.contains(last6)) score += 5;
        if (lname.length() > 2 && all.contains(lname)) score += 3;
        for (String st : stamps) if (digits.contains(st)) { score += 4; break; }
        if (all.contains("call")) score += 3;
        if (all.contains("record") || all.contains("rec_") || all.contains("/rec")) score += 1;
        if (all.contains("whatsapp") || all.contains("voice note") || all.contains("ptt-")) score = 0;
        return score;
    }

    /** A time stamp in a file name, in seconds: 13 digits = milliseconds, 10 digits = seconds (2020–2040). */
    static long epochInName(String file) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?<!\\d)(\\d{13}|\\d{10})(?!\\d)").matcher(file);
        while (m.find()) {
            long v = Long.parseLong(m.group(1));
            if (m.group(1).length() == 13) v = v / 1000;
            if (v > 1577836800L && v < 2208988800L) return v;
        }
        return 0;
    }

    static Found findRecording(Context c, long start, long end, String number, String name, Set<String> used) {
        String digits = number == null ? "" : number.replaceAll("\\D", "");
        String last6 = digits.length() >= 6 ? digits.substring(digits.length() - 6) : "";
        String lname = name == null ? "" : name.trim().toLowerCase();
        String[] stamps = timeStamps(start);
        long from = start / 1000 - 90;
        long to = end / 1000 + 20 * 60;
        Found best = null;

        // 1) the phone's media library (works for most phones)
        if (hasAudioPermission(c) || hasAllFiles(c)) {
            ContentResolver cr = c.getContentResolver();
            boolean q = Build.VERSION.SDK_INT >= 29;
            String pathCol = q ? "relative_path" : "_data";
            String[] proj = new String[]{MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.SIZE, pathCol, "date_modified"};
            Cursor cur = null;
            try {
                cur = cr.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj,
                        "(" + MediaStore.Audio.Media.DATE_ADDED + ">=? AND " + MediaStore.Audio.Media.DATE_ADDED + "<=?) OR (date_modified>=? AND date_modified<=?)",
                        new String[]{String.valueOf(from), String.valueOf(to), String.valueOf(from), String.valueOf(to)}, null);
                while (cur != null && cur.moveToNext()) {
                    long id = cur.getLong(0);
                    if (used.contains(String.valueOf(id))) continue;
                    String file = cur.getString(1) == null ? "" : cur.getString(1);
                    long size = cur.getLong(3);
                    String path = cur.getString(4) == null ? "" : cur.getString(4);
                    if (size <= 0) continue;
                    int sc = score(path, file, last6, lname, stamps, start, end);
                    if (sc < 3) continue; // not a call recording (e.g. a WhatsApp voice note)
                    long added = Math.max(cur.getLong(2), cur.getLong(5));
                    Found f = new Found();
                    f.key = String.valueOf(id);
                    f.name = file;
                    f.uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                    f.score = sc;
                    f.gap = Math.abs(added - end / 1000);
                    if (better(f, best)) best = f;
                }
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
        }
        if (best != null) return best;

        // 2) folders the media library does not show (hidden folders, some .wav recorders)
        if (hasAllFiles(c) || (Build.VERSION.SDK_INT < 29 && hasAudioPermission(c))) {
            for (java.io.File dir : recordingFolders()) {
                best = scanFolder(dir, 0, start, end, last6, lname, stamps, used, best);
            }
        }
        return best;
    }

    static boolean better(Found f, Found best) {
        return best == null || f.score > best.score || (f.score == best.score && f.gap < best.gap);
    }

    /** Usual places where phones keep call recordings. */
    static java.util.List<java.io.File> recordingFolders() {
        java.util.List<java.io.File> list = new java.util.ArrayList<java.io.File>();
        java.io.File root = android.os.Environment.getExternalStorageDirectory();
        String[] known = {"Recordings", "Record", "Recorder", "Call", "CallRecordings", "Call Recordings", "CallRecord", "PhoneRecord",
                "Sounds", "Music", "MIUI/sound_recorder", "Documents", "Download", "Android/media"};
        for (String k : known) {
            java.io.File f = new java.io.File(root, k);
            if (f.isDirectory()) list.add(f);
        }
        java.io.File[] top = root.listFiles();
        if (top != null) {
            for (java.io.File f : top) {
                String n = f.getName().toLowerCase();
                if (f.isDirectory() && (n.contains("record") || n.contains("call")) && !list.contains(f)) list.add(f);
            }
        }
        return list;
    }

    static Found scanFolder(java.io.File dir, int depth, long start, long end, String last6, String lname, String[] stamps,
                            Set<String> used, Found best) {
        if (depth > 4) return best;
        java.io.File[] files = dir.listFiles();
        if (files == null) return best;
        for (java.io.File f : files) {
            if (f.isDirectory()) {
                String n = f.getName().toLowerCase();
                if (n.equals("whatsapp") || n.startsWith("com.whatsapp") || n.equals("thumbnails")) continue;
                best = scanFolder(f, depth + 1, start, end, last6, lname, stamps, used, best);
                continue;
            }
            if (!isAudioName(f.getName()) || f.length() <= 0) continue;
            long mod = f.lastModified();
            if (mod < start - 90000L || mod > end + 20L * 60 * 1000) continue;
            String key = "file:" + f.getAbsolutePath();
            if (used.contains(key)) continue;
            int sc = score(f.getParent() == null ? "" : f.getParent(), f.getName(), last6, lname, stamps, start, end);
            if (sc < 3) continue;
            Found x = new Found();
            x.key = key;
            x.name = f.getName();
            x.uri = Uri.fromFile(f);
            x.score = sc;
            x.gap = Math.abs(mod - end) / 1000;
            if (better(x, best)) best = x;
        }
        return best;
    }

    /** For the "Check recordings" button: the newest audio files the app can see on this phone. */
    static String recordingReport(Context c) {
        StringBuilder sb = new StringBuilder();
        java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("dd MMM, h:mm a", java.util.Locale.US);
        sb.append("Music & audio permission: ").append(hasAudioPermission(c) ? "yes" : "NO").append("\n");
        sb.append("All files access: ").append(hasAllFiles(c) ? "yes" : "no").append("\n");
        sb.append("Recordings waiting: ").append(pendingRecordings(c)).append(" · uploaded so far: ").append(prefs(c).getInt("recCount", 0)).append("\n\n");
        sb.append("Newest audio files the app can see:\n");
        int n = 0;
        if (hasAudioPermission(c) || hasAllFiles(c)) {
            Cursor cur = null;
            try {
                boolean q = Build.VERSION.SDK_INT >= 29;
                cur = c.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.SIZE, q ? "relative_path" : "_data"},
                        null, null, MediaStore.Audio.Media.DATE_ADDED + " DESC");
                while (cur != null && cur.moveToNext() && n < 8) {
                    n++;
                    sb.append("• ").append(cur.getString(0)).append("\n   ").append(cur.getString(3)).append(" · ")
                            .append(df.format(new java.util.Date(cur.getLong(1) * 1000))).append(" · ")
                            .append(cur.getLong(2) / 1024).append(" KB\n");
                }
            } catch (Exception e) {
                sb.append("(could not read: ").append(e.getMessage()).append(")\n");
            } finally {
                if (cur != null) cur.close();
            }
        }
        if (n == 0) sb.append("None found. Allow 'Music and audio' or 'All files access', and check the phone's call recording is on.\n");
        return sb.toString();
    }

    static boolean upload(Context c, long callId, Uri uri) {
        return upload(c, callId, uri, null);
    }

    static boolean upload(Context c, long callId, Uri uri, String knownName) {
        JSONObject r = uploadForResult(c, callId, uri, knownName, 0);
        return r != null && (r.optBoolean("ok", false) || r.optBoolean("tooBig", false));
    }

    /** callId 0 = let the CRM find the call by the time "at" (used when a recording is shared to the app). */
    static JSONObject uploadForResult(Context c, long callId, Uri uri, String knownName, long at) {
        return postFile(c, "upload_recording", new String[][]{{"call_id", String.valueOf(callId)}, {"at", String.valueOf(at)}}, uri, knownName);
    }

    /** Sends a file (recording, or an exported WhatsApp chat) to the CRM with a few extra fields. */
    static JSONObject postFile(Context c, String action, String[][] fields, Uri uri, String knownName) {
        HttpURLConnection con = null;
        InputStream in = null;
        try {
            ContentResolver cr = c.getContentResolver();
            String fileName = knownName != null && knownName.length() > 0 ? knownName : "recording.m4a";
            if (knownName == null || knownName.length() == 0) {
                try {
                    Cursor n = cr.query(uri, new String[]{MediaStore.Audio.Media.DISPLAY_NAME}, null, null, null);
                    if (n != null) {
                        if (n.moveToFirst() && n.getString(0) != null) fileName = n.getString(0);
                        n.close();
                    }
                } catch (Exception ignored) {
                }
            }
            fileName = fileName.replaceAll("[\"\\r\\n]", "_");
            long length = -1;
            byte[] whole = null;
            if ("file".equals(uri.getScheme())) {
                length = new java.io.File(uri.getPath()).length();
            } else {
                try {
                    AssetFileDescriptor afd = cr.openAssetFileDescriptor(uri, "r");
                    if (afd != null) {
                        length = afd.getLength();
                        afd.close();
                    }
                } catch (Exception ignored) {
                }
            }
            if (length < 0) {
                // size unknown (some apps share this way): read it into memory, up to 30 MB
                InputStream all = cr.openInputStream(uri);
                if (all == null) return null;
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] bf = new byte[64 * 1024];
                int n;
                while ((n = all.read(bf)) != -1) {
                    bo.write(bf, 0, n);
                    if (bo.size() > 30 * 1024 * 1024) break;
                }
                all.close();
                whole = bo.toByteArray();
                length = whole.length;
            }
            // .wav recordings are big (about 1–10 MB a minute); the CRM accepts up to 120 MB
            if (length <= 0) return null;
            if (length > 120L * 1024 * 1024) { JSONObject big = new JSONObject(); big.put("tooBig", true); big.put("error", "File is over 120 MB"); return big; }

            String b = "----YugamCRM" + System.currentTimeMillis();
            StringBuilder hs = new StringBuilder();
            for (String[] f : fields) {
                hs.append("--").append(b).append("\r\nContent-Disposition: form-data; name=\"").append(f[0]).append("\"\r\n\r\n")
                        .append(f[1] == null ? "" : f[1]).append("\r\n");
            }
            byte[] head = (hs.toString()
                    + "--" + b + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n").getBytes("UTF-8");
            byte[] tail = ("\r\n--" + b + "--\r\n").getBytes("UTF-8");

            con = open(c, action);
            con.setDoOutput(true);
            con.setRequestMethod("POST");
            con.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + b);
            con.setFixedLengthStreamingMode(head.length + length + tail.length);
            con.setReadTimeout(300000);
            OutputStream os = con.getOutputStream();
            os.write(head);
            in = whole != null ? new java.io.ByteArrayInputStream(whole)
                    : "file".equals(uri.getScheme()) ? new java.io.FileInputStream(uri.getPath()) : cr.openInputStream(uri);
            if (in == null) return null;
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) os.write(buf, 0, r);
            os.write(tail);
            os.flush();
            os.close();
            int code = con.getResponseCode();
            if (code == 200 || code == 404 || code == 400) {
                InputStream is = code == 200 ? con.getInputStream() : con.getErrorStream();
                try { return new JSONObject(is == null ? "{}" : readAll(is)); } catch (Exception e) { return null; }
            }
            return readJson(c, con);
        } catch (Exception e) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) { }
            if (con != null) con.disconnect();
        }
    }

    /* ------------------------------------------------------------------ */
    /*  Property match alerts                                              */
    /* ------------------------------------------------------------------ */

    /** Battery set to "Restricted" for this app (Android 9+). Then Android stops it in the background. */
    static boolean batteryRestricted(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                android.app.ActivityManager am = (android.app.ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
                return am != null && am.isBackgroundRestricted();
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** True when the phone may still slow the app down ("Optimised" battery). */
    static boolean batteryOptimised(Context c) {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm != null && !pm.isIgnoringBatteryOptimizations(c.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    /** Tells the CRM this phone's battery setting and how many recordings are waiting, so the Super admin can see it. */
    static void reportStatus(Context c, boolean force) {
        if (!ready(c)) return;
        SharedPreferences p = prefs(c);
        String sig = (batteryRestricted(c) ? "1" : "0") + "|" + pendingRecordings(c) + "|" + (canReadRecordings(c) ? 1 : 0)
                + "|" + (p.getBoolean("uploadRecordings", true) ? 1 : 0);
        long now = System.currentTimeMillis();
        if (!force && sig.equals(p.getString("statusSig", "")) && now - p.getLong("statusAt", 0) < 30L * 60 * 1000) return;
        try {
            String body = "restricted=" + (batteryRestricted(c) ? 1 : 0) + "&pending=" + pendingRecordings(c)
                    + "&rec_perm=" + (canReadRecordings(c) ? 1 : 0) + "&rec_on=" + (p.getBoolean("uploadRecordings", true) ? 1 : 0)
                    + "&app=" + enc(BuildConfigName()) + "&model=" + enc(Build.MANUFACTURER + " " + Build.MODEL);
            JSONObject r = request(c, "phone_status", body);
            if (r != null && r.optBoolean("ok", false)) p.edit().putString("statusSig", sig).putLong("statusAt", now).apply();
        } catch (Exception ignored) {
        }
    }

    static String BuildConfigName() {
        return "v9";
    }

    static void checkAlerts(Context c) {
        if (!ready(c)) return;
        SharedPreferences p = prefs(c);
        long after = p.getLong("alertId", -1);
        try {
            HttpURLConnection con = open(c, "alerts&after_id=" + Math.max(after, 0));
            JSONObject r = readJson(c, con);
            con.disconnect();
            if (r == null) return;
            long lastId = r.optLong("last_id", 0);
            if (after < 0) { // first time: don't flood with old matches
                p.edit().putLong("alertId", lastId).apply();
                return;
            }
            JSONArray a = r.optJSONArray("alerts");
            long max = after;
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    Notify.match(c, o.optLong("id"), o.optString("title"), o.optString("text"));
                    max = Math.max(max, o.optLong("id"));
                }
            }
            p.edit().putLong("alertId", max).apply();
        } catch (Exception ignored) {
        }
    }

    /* ------------------------------------------------------------------ */
    /*  HTTP helpers                                                       */
    /* ------------------------------------------------------------------ */

    static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    static HttpURLConnection open(Context c, String action) throws Exception {
        URL url = new URL(baseUrl(c) + "api.php?action=" + action + "&token=" + enc(token(c)));
        HttpURLConnection con = (HttpURLConnection) url.openConnection();
        con.setConnectTimeout(20000);
        con.setReadTimeout(40000);
        con.setRequestProperty("X-Token", token(c));
        con.setRequestProperty("User-Agent", "RealtyCRMApp/2.0");
        return con;
    }

    static JSONObject request(Context c, String action, String formBody) throws Exception {
        HttpURLConnection con = open(c, action);
        try {
            con.setDoOutput(true);
            con.setRequestMethod("POST");
            con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            byte[] data = formBody.getBytes("UTF-8");
            con.setFixedLengthStreamingMode(data.length);
            OutputStream os = con.getOutputStream();
            os.write(data);
            os.close();
            return readJson(c, con);
        } finally {
            con.disconnect();
        }
    }

    static JSONObject readJson(Context c, HttpURLConnection con) throws Exception {
        int code = con.getResponseCode();
        InputStream is = code < 400 ? con.getInputStream() : con.getErrorStream();
        String text = is == null ? "" : readAll(is);
        if (code == 401) {
            setError(c, "Logged out — open the app and log in again");
            return null;
        }
        if (code != 200) {
            setError(c, "CRM problem (" + code + ")");
            return null;
        }
        return new JSONObject(text);
    }

    static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = is.read(buf)) != -1) bo.write(buf, 0, r);
        is.close();
        return bo.toString("UTF-8");
    }

    static void setError(Context c, String e) {
        prefs(c).edit().putString("lastError", e).apply();
    }

    /** Logs in with mobile + password. Returns null on success, or an error message. */
    static String login(Context c, String url, String phone, String password) {
        HttpURLConnection con = null;
        try {
            String base = cleanUrl(url);
            con = (HttpURLConnection) new URL(base + "api.php?action=login").openConnection();
            con.setConnectTimeout(20000);
            con.setReadTimeout(30000);
            con.setDoOutput(true);
            con.setRequestMethod("POST");
            con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            con.setRequestProperty("User-Agent", "RealtyCRMApp/2.0");
            byte[] data = ("phone=" + enc(phone) + "&password=" + enc(password)).getBytes("UTF-8");
            con.setFixedLengthStreamingMode(data.length);
            OutputStream os = con.getOutputStream();
            os.write(data);
            os.close();
            int code = con.getResponseCode();
            InputStream is = code < 400 ? con.getInputStream() : con.getErrorStream();
            String text = is == null ? "" : readAll(is);
            JSONObject r;
            try {
                r = new JSONObject(text);
            } catch (Exception e) {
                return "This address is not your CRM. Check the CRM address.";
            }
            if (code != 200 || r.has("error")) return r.optString("error", "Login failed");
            JSONObject u = r.getJSONObject("user");
            prefs(c).edit()
                    .putString("crm_url", base)
                    .putString("token", r.getString("token"))
                    .putString("userName", u.optString("name"))
                    .putString("company", r.optString("company"))
                    .putString("lastError", "")
                    .apply();
            return null;
        } catch (java.net.UnknownHostException e) {
            return "CRM address not found. Check the address and your internet.";
        } catch (Exception e) {
            return "Could not connect: " + e.getMessage();
        } finally {
            if (con != null) con.disconnect();
        }
    }
}
