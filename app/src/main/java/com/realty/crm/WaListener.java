package com.realty.crm;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.Build;
import android.os.Bundle;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * (Automatic WhatsApp reading is switched off – Google Play Protect blocks apps that read notifications.
 * Only the helpers below are still used, e.g. finding a saved contact's number for chat import.)
 * Watches WhatsApp / WhatsApp Business notifications. When someone sends a message,
 * their number is saved in the CRM (once a day per number) and a "Who is this?" label
 * notification is shown for new people. Group chats are ignored.
 */
public class WaListener {

    static final String WA = "com.whatsapp";
    static final String WA_BIZ = "com.whatsapp.w4b";
    static final Pattern JID = Pattern.compile("(\\d{8,15})@s\\.whatsapp\\.net");

    /** True when the person has allowed "Notification access" for this app. */
    static boolean allowed(Context c) {
        String list = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return list != null && list.contains(new ComponentName(c, WaListener.class).flattenToString());
    }

    static void handle(final Context c, StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        SharedPreferences p = CallSync.prefs(c);
        if (!CallSync.ready(c)) return;
        if (WA_BIZ.equals(pkg)) {
            if (!p.getBoolean("waBusiness", true)) return;
        } else if (WA.equals(pkg)) {
            if (!p.getBoolean("waPersonal", false)) return;
        } else return;

        Notification n = sbn.getNotification();
        if (n == null || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        Bundle ex = n.extras;
        if (ex == null) return;
        if (ex.getBoolean("android.isGroupConversation", false)) return;

        String title = clean(ex.getCharSequence(Notification.EXTRA_TITLE));
        String text = clean(ex.getCharSequence(Notification.EXTRA_TEXT));
        String conv = clean(ex.getCharSequence("android.conversationTitle"));
        if (title.isEmpty()) return;
        if (!conv.isEmpty() && !conv.equals(title)) return;          // a group chat
        if (title.contains(" @ ") || title.startsWith("WhatsApp")) return;
        if (text.matches("(?i).*\\d+ new messages.*") || text.matches("(?i).*checking for new messages.*")) return;

        // the chat id carries the number: 919876543210@s.whatsapp.net (groups end in @g.us)
        String number = "";
        String[] ids = {Build.VERSION.SDK_INT >= 26 ? n.getShortcutId() : null, sbn.getTag()};
        for (String id : ids) {
            if (id == null) continue;
            if (id.endsWith("@g.us") || id.contains("@broadcast") || id.contains("newsletter")) return;
            Matcher m = JID.matcher(id);
            if (m.find()) { number = m.group(1); break; }
        }
        String name = title.replaceAll("\\s*\\(\\d+ messages?\\)$", "").trim();
        String digits = name.replaceAll("[\\s\\-()+]", "");
        if (number.isEmpty() && digits.matches("\\d{10,15}")) number = digits;
        if (number.isEmpty()) number = phoneFromContacts(c, name);
        if (number.isEmpty()) return;
        if (digits.matches("\\d{10,15}")) name = "";                    // unsaved number: no name yet

        // every message in the notification (WhatsApp lists the unread ones), each with its own time
        java.util.List<String[]> msgs = new java.util.ArrayList<String[]>();
        try {
            android.os.Parcelable[] arr = ex.getParcelableArray("android.messages");
            if (arr != null) {
                for (android.os.Parcelable o : arr) {
                    if (!(o instanceof Bundle)) continue;
                    Bundle m = (Bundle) o;
                    String mt = clean(m.getCharSequence("text"));
                    String ms = clean(m.getCharSequence("sender"));
                    long when = m.getLong("time", 0);
                    if (mt.isEmpty() || ms.isEmpty()) continue;    // no sender = your own reply
                    msgs.add(new String[]{mt, String.valueOf(when > 0 ? when : sbn.getPostTime())});
                }
            }
        } catch (Exception ignored) {
        }
        if (msgs.isEmpty() && !text.isEmpty()) msgs.add(new String[]{text, String.valueOf(sbn.getPostTime())});
        if (msgs.isEmpty()) return;

        boolean any = false;
        for (String[] m : msgs) {
            String key = last10(number) + "|" + (Long.parseLong(m[1]) / 60000) + "|" + m[0].hashCode();
            if (seen(p, key)) continue;
            queue(c, number, name, m[0], Long.parseLong(m[1]));
            any = true;
        }
        if (!any) return;
        final Context app = c;
        new Thread(new Runnable() {
            @Override
            public void run() {
                flush(app);
            }
        }).start();
    }

    /** Remembers the last 400 messages sent, so a notification shown again is not saved twice. */
    static synchronized boolean seen(SharedPreferences p, String key) {
        try {
            JSONArray a = new JSONArray(p.getString("waSeen", "[]"));
            for (int i = 0; i < a.length(); i++) if (key.equals(a.optString(i))) return true;
            JSONArray b = new JSONArray();
            int start = Math.max(0, a.length() - 399);
            for (int i = start; i < a.length(); i++) b.put(a.optString(i));
            b.put(key);
            p.edit().putString("waSeen", b.toString()).apply();
        } catch (Exception ignored) {
        }
        return false;
    }

    static String clean(CharSequence s) {
        if (s == null) return "";
        return s.toString().replaceAll("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "").trim();
    }

    static String last10(String n) {
        String d = n.replaceAll("\\D", "");
        return d.length() > 10 ? d.substring(d.length() - 10) : d;
    }

    /** Finds the mobile number of a contact saved in the phone (needs the Contacts permission). */
    static String phoneFromContacts(Context c, String name) {
        if (name.isEmpty() || c.checkSelfPermission("android.permission.READ_CONTACTS") != 0) return "";
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER},
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + "=?", new String[]{name}, null);
            if (cur != null && cur.moveToFirst()) {
                String num = cur.getString(0);
                return num == null ? "" : num;
            }
        } catch (Exception ignored) {
        } finally {
            if (cur != null) cur.close();
        }
        return "";
    }

    /* Waiting list, so chats noticed without internet are sent later */
    static synchronized void queue(Context c, String number, String name, String text, long at) {
        try {
            SharedPreferences p = CallSync.prefs(c);
            JSONArray a = new JSONArray(p.getString("waQueue", "[]"));
            JSONObject o = new JSONObject();
            o.put("number", number);
            o.put("name", name);
            o.put("text", text.length() > 3000 ? text.substring(0, 3000) : text);
            o.put("at", System.currentTimeMillis());
            o.put("when", at);
            a.put(o);
            p.edit().putString("waQueue", a.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    static synchronized void flush(Context c) {
        if (!CallSync.ready(c)) return;
        SharedPreferences p = CallSync.prefs(c);
        JSONArray left = new JSONArray();
        try {
            JSONArray a = new JSONArray(p.getString("waQueue", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                // give up on very old ones (3 days)
                if (System.currentTimeMillis() - o.optLong("at", 0) > 3L * 24 * 3600 * 1000) continue;
                JSONObject r = null;
                try {
                    r = CallSync.request(c, "wa_msg", "number=" + CallSync.enc(o.optString("number"))
                            + "&name=" + CallSync.enc(o.optString("name")) + "&text=" + CallSync.enc(o.optString("text"))
                            + "&at=" + (o.optLong("when", o.optLong("at")) / 1000));
                } catch (Exception e) {
                    r = null;
                }
                if (r == null) {
                    left.put(o);       // no internet: try again later
                    continue;
                }
                if (r.optBoolean("ok", false)) {
                    if (r.optBoolean("new", false)) p.edit().putInt("waCount", p.getInt("waCount", 0) + 1).apply();
                    if (r.optBoolean("needs_label", false)) {
                        Notify.askLabelWhatsApp(c, r.optLong("call_id"), o.optString("number"), o.optString("name"), o.optString("text"));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        p.edit().putString("waQueue", left.toString()).apply();
    }
}
