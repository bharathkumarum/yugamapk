package com.realty.crm;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;

/**
 * Lets you share a call recording from the phone's recorder (Share → Yugam CRM).
 * The CRM finds the right call from the time in the file name, e.g. record-1796612005994.wav.
 */
public class ShareActivity extends Activity {

    TextView msg;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        msg = new TextView(this);
        msg.setPadding(48, 48, 48, 48);
        msg.setTextSize(17);
        msg.setGravity(Gravity.CENTER);
        msg.setText("Sending to the CRM…");
        setContentView(msg);
        setTitle("Yugam CRM");

        if (!CallSync.ready(this)) {
            done("Please open the Yugam CRM app and log in first.");
            return;
        }
        final ArrayList<Uri> uris = new ArrayList<Uri>();
        Intent in = getIntent();
        try {
            if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
                ArrayList<Uri> list = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (list != null) uris.addAll(list);
            } else {
                Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
            }
        } catch (Exception ignored) {
        }
        if (uris.isEmpty()) {
            done("No recording was shared.");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                StringBuilder sb = new StringBuilder();
                for (Uri u : uris) {
                    String name = displayName(u);
                    if (isChat(name)) {
                        importChat(u, name, "", 0);
                        return;
                    }
                    if (!CallSync.isAudioName(name)) name = name + ".wav";
                    JSONObject r = CallSync.uploadForResult(getApplicationContext(), 0, u, name, CallSync.epochInName(name));
                    if (r != null && r.optBoolean("ok", false)) {
                        sb.append("✔ Saved to the call with ").append(r.optString("who")).append("\n");
                    } else if (r != null && r.optString("error").length() > 0) {
                        sb.append("✘ ").append(name).append(": ").append(r.optString("error")).append("\n");
                    } else {
                        sb.append("✘ ").append(name).append(": could not upload – check the internet and try again\n");
                    }
                }
                final String text = sb.toString().trim();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        done(text);
                    }
                });
            }
        }).start();
    }

    String displayName(Uri u) {
        String name = "";
        try {
            Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null) {
                if (c.moveToFirst() && c.getString(0) != null) name = c.getString(0);
                c.close();
            }
        } catch (Exception ignored) {
        }
        if (name.length() == 0) {
            String path = u.getPath();
            name = path == null ? "recording.wav" : path.substring(path.lastIndexOf('/') + 1);
        }
        return name;
    }

    static boolean isChat(String name) {
        String l = name.toLowerCase();
        return l.contains("whatsapp chat") || l.endsWith(".txt") || l.endsWith(".zip");
    }

    /** WhatsApp → Export chat → Yugam CRM: saves the whole conversation on the customer's page. */
    void importChat(final Uri u, final String name, final String theirs, final long contactId) {
        String title = "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)WhatsApp Chat(?: with| -)\\s*(.+?)(?:\\s*\\(\\d+\\))?\\.(txt|zip)$").matcher(name);
        if (m.find()) title = m.group(1).trim();
        String number = "";
        String digits = title.replaceAll("[\\s\\-()+]", "");
        if (digits.matches("\\d{10,15}")) number = digits;
        else if (title.length() > 0) number = WaListener.phoneFromContacts(getApplicationContext(), title);
        final JSONObject r = CallSync.postFile(getApplicationContext(), "wa_import", new String[][]{
                {"title", title}, {"number", number}, {"theirs", theirs}, {"contact_id", contactId > 0 ? String.valueOf(contactId) : ""}}, u, name);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (r != null && r.optBoolean("need_pick", false)) {
                    final org.json.JSONArray names = r.optJSONArray("senders");
                    final String[] items = new String[names == null ? 0 : names.length()];
                    for (int i = 0; i < items.length; i++) items[i] = names.optString(i);
                    final long cid = r.optLong("contact_id");
                    msg.setText("Which name is the customer?");
                    new android.app.AlertDialog.Builder(ShareActivity.this)
                            .setTitle("Which name is the customer?")
                            .setItems(items, new android.content.DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(android.content.DialogInterface d, final int which) {
                                    msg.setText("Saving the chat…");
                                    new Thread(new Runnable() {
                                        @Override
                                        public void run() {
                                            importChat(u, name, items[which], cid);
                                        }
                                    }).start();
                                }
                            })
                            .setNegativeButton("Cancel", new android.content.DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(android.content.DialogInterface d, int which) {
                                    finish();
                                }
                            })
                            .show();
                } else if (r != null && r.optBoolean("ok", false)) {
                    int added = r.optInt("added"), found = r.optInt("found");
                    done("✔ WhatsApp chat saved for " + r.optString("who") + "\n" + added + " new message" + (added == 1 ? "" : "s")
                            + (found > added ? " · " + (found - added) + " were already saved" : ""));
                } else if (r != null && r.optString("error").length() > 0) {
                    done("✘ " + r.optString("error"));
                } else {
                    done("✘ Could not send the chat – check the internet and try again");
                }
            }
        });
    }

    void done(String text) {
        msg.setText(text + "\n\n(This window closes by itself.)");
        msg.postDelayed(new Runnable() {
            @Override
            public void run() {
                finish();
            }
        }, 3500);
    }
}
