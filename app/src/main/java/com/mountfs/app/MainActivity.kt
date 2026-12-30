package com.mountfs.app

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.mountfs.app.storage.ShareStore
import com.mountfs.app.storage.SmbShare
import me.jahnen.libaums.core.UsbMassStorageDevice

/**
 * Setup UI: add SMB network folders, grant USB access, and open the system
 * Files app where everything appears. The actual mounting is done by
 * [MountProvider]; this activity only configures it.
 *
 * Framework-only UI (no AppCompat/Material) so the app can be built with
 * plain aapt2/kotlinc/d8 as well as with Gradle.
 */
class MainActivity : Activity() {

    private lateinit var shareStore: ShareStore
    private lateinit var usbManager: UsbManager
    private lateinit var sharesContainer: LinearLayout
    private lateinit var usbContainer: LinearLayout

    private val usbPermissionAction = "com.mountfs.app.USB_PERMISSION"

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != usbPermissionAction) return
            val device: UsbDevice? =
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted && device != null) {
                Toast.makeText(context, "USB access granted", Toast.LENGTH_SHORT).show()
                MountProvider.notifyRootsChanged(context)
            } else {
                Toast.makeText(context, "USB permission denied", Toast.LENGTH_SHORT).show()
            }
            refreshUsbList()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        shareStore = ShareStore(this)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        val root = ScrollView(this).apply {
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col)

        col.addView(text(
            "Add a USB drive or a network folder (SMB) and it shows up in the " +
                "system Files app — and in any app's file picker — as if it were " +
                "local storage. Open this app once to set things up; Files does the rest.",
            14f))

        col.addView(section("Network folders (SMB)"))
        sharesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(sharesContainer)
        col.addView(button("Add network folder") { showAddShareDialog() })

        col.addView(section("USB storage"))
        usbContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(usbContainer)
        col.addView(button("Rescan USB") { refreshUsbList() })

        col.addView(button("Open Files app") { openFilesApp() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(32) }
        })

        col.addView(text(
            "Limits in v1: USB drives must be FAT32 (exFAT/NTFS aren't supported yet). " +
                "Network shares use SMB2/SMB3. Files stream on demand — nothing is " +
                "copied to the phone unless an app saves a copy itself.", 12f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
        })

        setContentView(root)
        refreshSharesList()
        refreshUsbList()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(usbPermissionAction)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(permissionReceiver, filter)
        }
        refreshUsbList()
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(permissionReceiver)
    }

    // -- view helpers ----------------------------------------------------------

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

    private fun text(s: String, sizeSp: Float): TextView = TextView(this).apply {
        text = s
        textSize = sizeSp
    }

    private fun section(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 16f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(24) }
    }

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
    }

    // -- SMB shares ------------------------------------------------------------

    private fun refreshSharesList() {
        sharesContainer.removeAllViews()
        val shares = shareStore.all()
        if (shares.isEmpty()) {
            sharesContainer.addView(text(
                "No network folders yet. Add your Pi, NAS, or Windows share below.", 14f))
        }
        for (share in shares) sharesContainer.addView(shareRow(share))
    }

    private fun shareRow(share: SmbShare): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        val info = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        info.addView(text(share.name, 15f).apply {
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        info.addView(text(
            "smb://${share.host}/${share.shareName}" +
                (if (share.username.isNotBlank()) " · ${share.username}" else " · guest"),
            12f))
        addView(info)
        addView(button("Remove") {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Remove \"${share.name}\"?")
                .setMessage("It will disappear from Files. Nothing on the share itself is deleted.")
                .setPositiveButton("Remove") { _, _ ->
                    shareStore.remove(share.id)
                    MountProvider.notifyRootsChanged(this@MainActivity)
                    refreshSharesList()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun showAddShareDialog() {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(16)
            setPadding(p, dp(8), p, dp(8))
        }
        val inName = field(form, "Display name (optional)", InputType.TYPE_CLASS_TEXT)
        val inHost = field(form, "Host — IP or name (e.g. 192.168.1.62)",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val inShare = field(form, "Share name (e.g. media)", InputType.TYPE_CLASS_TEXT)
        val inDomain = field(form, "Domain / workgroup (optional)", InputType.TYPE_CLASS_TEXT)
        val inUser = field(form, "Username (blank = guest)", InputType.TYPE_CLASS_TEXT)
        val inPass = field(form, "Password",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)

        AlertDialog.Builder(this)
            .setTitle("Add network folder")
            .setView(form)
            .setPositiveButton("Add") { _, _ ->
                val hostText = inHost.text.toString().trim()
                val shareText = inShare.text.toString().trim().trim('/')
                if (hostText.isEmpty() || shareText.isEmpty()) {
                    Toast.makeText(this, "Host and share name are required",
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                shareStore.add(SmbShare(
                    name = inName.text.toString().trim().ifEmpty { "$hostText/$shareText" },
                    host = hostText,
                    shareName = shareText,
                    domain = inDomain.text.toString().trim(),
                    username = inUser.text.toString().trim(),
                    password = inPass.text.toString(),
                ))
                MountProvider.notifyRootsChanged(this)
                refreshSharesList()
                Toast.makeText(this, "Added — look for it in Files", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun field(parent: LinearLayout, hint: String, inputType: Int): EditText =
        EditText(this).apply {
            this.hint = hint
            this.inputType = inputType
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
            parent.addView(this)
        }

    // -- USB ---------------------------------------------------------------------

    private fun refreshUsbList() {
        usbContainer.removeAllViews()
        val devices = try {
            UsbMassStorageDevice.getMassStorageDevices(this).toList()
        } catch (e: Exception) {
            usbContainer.addView(text("Could not scan USB: ${e.message}", 14f))
            return
        }
        if (devices.isEmpty()) {
            usbContainer.addView(text(
                "No USB storage detected. Plug in a flash drive or SSD via OTG.", 14f))
            return
        }
        for (dev in devices) usbContainer.addView(usbRow(dev.usbDevice))
    }

    private fun usbRow(device: UsbDevice): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        val info = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        info.addView(text(device.productName ?: "USB storage device", 15f).apply {
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        info.addView(text(
            "VID ${device.vendorId} · PID ${device.productId} · FAT32 only in v1", 12f))
        addView(info)
        val btn = button(if (usbManager.hasPermission(device)) "Access granted ✓" else "Grant access") {
            requestUsbPermission(device)
        }
        btn.isEnabled = !usbManager.hasPermission(device)
        addView(btn)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun requestUsbPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, device.deviceId,
            Intent(usbPermissionAction), flags)
        usbManager.requestPermission(device, pi)
    }

    // -- misc ----------------------------------------------------------------------

    private fun openFilesApp() {
        val files = packageManager.getLaunchIntentForPackage("com.google.android.documentsui")
        if (files != null) {
            startActivity(files)
        } else {
            startActivity(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            })
        }
    }
}
