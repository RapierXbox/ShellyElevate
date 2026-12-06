package me.rapierxbox.shellyelevatev2;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

// device admin component so ShellyElevate can be made device owner on gen2 displays
// the installer writes /data/system/device_owner_2.xml naming this receiver and chattr +i protects it
// from the stargate.rc boot copy. that takes the owner role away from the stock launcher (#85)
// being owner alone moves neither the HOME role nor lock task. nothing in the app calls the policy api yet
// so res/xml/device_admin.xml asks for no policy. the installer refuses an apk without this class
// renaming or removing it would leave device_owner_2.xml pointing at nothing so keep the name
public class ShellyDeviceAdminReceiver extends DeviceAdminReceiver {
    private static final String TAG = "ShellyDeviceAdmin";

    // the installer writes this component in full form into device_owner_2.xml and device_admins.xml
    // and makes it an active admin with dpm set-active-admin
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
