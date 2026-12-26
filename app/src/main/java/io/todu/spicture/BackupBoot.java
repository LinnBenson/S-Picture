package io.todu.spicture;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 系统重启后重新登记不能持久化的媒体库变化监听。 */
public final class BackupBoot extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        VaultReadCopy.check(context.getApplicationContext());
        if (Backup.enabled(Backup.prefs(context))) Backup.changed(context);
    }
}
