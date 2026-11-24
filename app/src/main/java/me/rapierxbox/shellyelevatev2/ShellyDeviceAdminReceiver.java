package me.rapierxbox.shellyelevatev2;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

// device admin component so ShellyElevate can be made device owner on gen2 displays
// the installer writes /data/system/device_owner_2.xml naming this receiver and chattr +i protects it
// from the stargate.rc boot copy. as device owner ShellyElevate holds the HOME role and lock task that
// the stock launcher used to keep so it survives a reboot without being pushed to the background (#85)
public class ShellyDeviceAdminReceiver extends DeviceAdminReceiver {
    private static final String TAG = "ShellyDeviceAdmin";

    // the component name the installer writes into device_owner_2.xml and device_admins.xml
    public static final String COMPONENT = "me.rapierxbox.shellyelevatev2/.ShellyDeviceAdminReceiver";

    @Override
    public void onEnabled(Context context, Intent intent) {
        Log.i(TAG, "Device admin enabled");
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        Log.i(TAG, "Device admin disabled");
    }
}
