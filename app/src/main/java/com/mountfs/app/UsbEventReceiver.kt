package com.mountfs.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager

/**
 * Listens for USB attach/detach so the provider's root list (and the system
 * Files app) refreshes when a drive is plugged in or pulled out.
 */
class UsbEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED,
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                MountProvider.notifyRootsChanged(context)
            }
        }
    }
}
