package com.realty.crm;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.telephony.TelephonyManager;

/** When a call ends (phone goes back to IDLE): send the call to the CRM and ask for a label. */
public class CallReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        if (!TelephonyManager.EXTRA_STATE_IDLE.equals(state)) return;

        final Context app = context.getApplicationContext();
        final PendingResult pending = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(2500); // give the phone time to write the call log
                    CallSync.syncNow(app);
                } catch (Exception ignored) {
                } finally {
                    SyncJobService.scheduleSoon(app); // look again for the recording in a minute
                    pending.finish();
                }
            }
        }).start();
    }
}
