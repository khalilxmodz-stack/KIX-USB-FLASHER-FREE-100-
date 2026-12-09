package com.kix.usbflasher

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private lateinit var deviceSpinner: Spinner
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private lateinit var fileLabel: TextView
    private lateinit var statusLabel: TextView
    private lateinit var progressLabel: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var flashButton: Button

    private val worker = Executors.newSingleThreadExecutor()
    private var deviceItems: List<UsbDevice> = emptyList()
    private var selectedDevice: UsbDevice? = null
    private var pendingDevice: UsbDevice? = null
    private var selectedIsoUri: Uri? = null
    private var selectedIsoName = ""
    private var selectedIsoSize = 0L
    private var receiverRegistered = false
    @Volatile private var flashing = false
    @Volatile private var flashingDeviceName: String? = null
    @Volatile private var activeDeviceDetached = false

    private fun usbDeviceFromIntent(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val event = intent ?: return
            when (event.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val detached = usbDeviceFromIntent(event)
                    if (detached != null && detached.deviceName == flashingDeviceName) {
                        activeDeviceDetached = true
                        showStatus("USB disconnected during flashing. The operation has been stopped; do not boot from this incomplete drive.")
                    }
                    if (!flashing) refreshDevices()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (!flashing) refreshDevices()
                }
                ACTION_USB_PERMISSION -> {
                    val device = usbDeviceFromIntent(event)
                    val granted = event.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null && device == pendingDevice) {
                        startFlash(device)
                    } else {
                        pendingDevice = null
                        showStatus("USB permission was not granted.")
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(USB_SERVICE) as UsbManager
        window.statusBarColor = Color.rgb(11, 23, 48)
        window.navigationBarColor = Color.rgb(11, 23, 48)
        buildInterface()
        registerUsbPermissionReceiver()
        refreshDevices()
    }

    private fun buildInterface() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            setBackgroundColor(Color.rgb(9, 19, 39))
        }

        val brand = TextView(this).apply {
            text = "KIX"
            textSize = 38f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(96, 165, 250))
            gravity = Gravity.CENTER
        }
        root.addView(brand, matchWrap())

        val heading = TextView(this).apply {
            text = "USB FLASHER"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        root.addView(heading, matchWrap())

        val subtitle = TextView(this).apply {
            text = "KIX OS BOOTABLE USB CREATOR"
            textSize = 11f
            letterSpacing = 0.12f
            setTextColor(Color.rgb(145, 169, 205))
            gravity = Gravity.CENTER
        }
        root.addView(subtitle, matchWrap())
        addSpace(root, 26)

        root.addView(sectionTitle("1. KIX OS IMAGE"), matchWrap())
        val fileCard = panel()
        fileLabel = TextView(this).apply {
            text = "No ISO image selected"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(13), dp(14), dp(13))
        }
        fileCard.addView(fileLabel, matchWrap())
        root.addView(fileCard, matchWidth())
        addSpace(root, 10)

        val pickButton = makeButton("SELECT KIX OS ISO", false)
        pickButton.setOnClickListener { chooseIso() }
        root.addView(pickButton, matchWidth())
        addSpace(root, 24)

        root.addView(sectionTitle("2. USB DEVICE (OTG)"), matchWrap())
        val deviceCard = panel()
        deviceSpinner = Spinner(this).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        deviceAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, mutableListOf("Searching for USB drives…"))
        deviceAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        deviceSpinner.adapter = deviceAdapter
        deviceSpinner.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {
                selectedDevice = null
            }

            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedDevice = deviceItems.getOrNull(position)
            }
        })
        deviceCard.addView(deviceSpinner, matchWidth())
        root.addView(deviceCard, matchWidth())

        val refreshButton = makeButton("REFRESH USB DEVICES", false)
        refreshButton.setOnClickListener { refreshDevices() }
        root.addView(refreshButton, matchWidth())
        addSpace(root, 24)

        root.addView(sectionTitle("3. FLASH AND VERIFY"), matchWrap())
        val warning = TextView(this).apply {
            text = "WARNING: Flashing erases the selected USB drive. Do not disconnect it or close the app during writing."
            textSize = 12f
            setTextColor(Color.rgb(255, 196, 112))
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = rounded(Color.rgb(54, 39, 27), 14)
        }
        root.addView(warning, matchWidth())
        addSpace(root, 14)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        root.addView(progressBar, matchWidth())

        progressLabel = TextView(this).apply {
            text = "0%"
            textSize = 12f
            setTextColor(Color.rgb(170, 191, 222))
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, dp(7))
        }
        root.addView(progressLabel, matchWidth())

        statusLabel = TextView(this).apply {
            text = "Connect a USB drive using OTG, then select your KIX OS ISO."
            textSize = 13f
            setTextColor(Color.rgb(185, 202, 229))
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        root.addView(statusLabel, matchWidth())

        flashButton = makeButton("FLASH USB", true)
        flashButton.setOnClickListener { confirmFlash() }
        root.addView(flashButton, matchWidth())
        addSpace(root, 22)

        val footer = TextView(this).apply {
            text = "MADE BY KHALIL XMODZ™"
            textSize = 10f
            letterSpacing = 0.1f
            setTextColor(Color.rgb(105, 131, 170))
            gravity = Gravity.CENTER
        }
        root.addView(footer, matchWrap())

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun registerUsbPermissionReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(permissionReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun chooseIso() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(Intent.createChooser(intent, "Select KIX OS ISO"), PICK_ISO)
    }

    @Deprecated("Uses the platform file picker result API for compatibility with Android 6+.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_ISO || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val name = queryDisplayName(uri) ?: "KIX-OS.iso"
        if (!name.lowercase().endsWith(".iso")) {
            Toast.makeText(this, "Please select a .iso image.", Toast.LENGTH_LONG).show()
            return
        }

        val size = queryFileSize(uri)
        if (size <= 0L) {
            Toast.makeText(this, "Could not read the ISO file size.", Toast.LENGTH_LONG).show()
            return
        }

        try {
            val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            contentResolver.takePersistableUriPermission(uri, flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
            // Some providers grant temporary access only; the selected URI still works in this session.
        }

        selectedIsoUri = uri
        selectedIsoName = name
        selectedIsoSize = size
        fileLabel.text = name + "\n" + formatBytes(size)
        showStatus("ISO selected. Check the USB drive before flashing.")
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
        return null
    }

    private fun queryFileSize(uri: Uri): Long {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && !cursor.isNull(index)) return cursor.getLong(index)
            }
        }
        return try {
            contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun refreshDevices() {
        if (flashing) return
        val devices = usbManager.deviceList.values
            .filter { UsbMassStorage.hasSupportedInterface(it) }
            .sortedBy { it.deviceName }
        deviceItems = devices
        deviceAdapter.clear()
        if (devices.isEmpty()) {
            deviceAdapter.add("No compatible USB Mass Storage drive found")
            selectedDevice = null
        } else {
            devices.forEach { device ->
                val product = device.productName?.takeIf { it.isNotBlank() } ?: "USB Mass Storage"
                deviceAdapter.add(product + "  •  VID " + device.vendorId + " / PID " + device.productId)
            }
            selectedDevice = devices.first()
        }
        deviceAdapter.notifyDataSetChanged()
        showStatus(if (devices.isEmpty()) {
            "No compatible drive detected. Connect a USB flash drive with an OTG adapter."
        } else {
            devices.size.toString() + " compatible USB drive(s) detected."
        })
    }

    private fun confirmFlash() {
        val uri = selectedIsoUri
        val device = selectedDevice
        if (uri == null || selectedIsoSize <= 0L) {
            showStatus("Select a valid KIX OS ISO first.")
            return
        }
        if (device == null) {
            showStatus("Connect and select a compatible USB Mass Storage drive.")
            return
        }

        val product = device.productName?.takeIf { it.isNotBlank() } ?: "USB Mass Storage"
        AlertDialog.Builder(this)
            .setTitle("Erase and flash USB?")
            .setMessage(
                "Image: " + selectedIsoName + "\nSize: " + formatBytes(selectedIsoSize) +
                    "\n\nTarget: " + product +
                    "\nVID: " + device.vendorId + "  PID: " + device.productId +
                    "\n\nEVERYTHING ON THIS USB DRIVE CAN BE ERASED. Continue only if this is the correct USB device."
            )
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("ERASE AND FLASH") { _, _ -> requestUsbPermissionOrFlash(device) }
            .show()
    }

    private fun requestUsbPermissionOrFlash(device: UsbDevice) {
        pendingDevice = device
        if (usbManager.hasPermission(device)) {
            startFlash(device)
            return
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val permissionIntent = PendingIntent.getBroadcast(this, 0, intent, flags)
        usbManager.requestPermission(device, permissionIntent)
        showStatus("Waiting for Android USB permission…")
    }

    private fun startFlash(device: UsbDevice) {
        val uri = selectedIsoUri ?: return
        val size = selectedIsoSize
        if (flashing) return
        if (usbManager.deviceList[device.deviceName] == null) {
            pendingDevice = null
            showStatus("The selected USB device is no longer connected. Reconnect it and refresh the device list.")
            refreshDevices()
            return
        }
        flashing = true
        flashingDeviceName = device.deviceName
        activeDeviceDetached = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        flashButton.isEnabled = false
        progressBar.progress = 0
        progressLabel.text = "0%"
        showStatus("Opening USB drive…")

        worker.execute {
            try {
                val input = contentResolver.openInputStream(uri)
                    ?: throw IOException("Android could not open the selected ISO.")
                input.use { stream ->
                    UsbMassStorage.open(usbManager, device).use { storage ->
                        val capacity = storage.readCapacity()
                        val capacityBytes = capacity.blockCount * capacity.blockSize.toLong()
                        if (size > capacityBytes) {
                            throw IOException("The selected USB drive is too small. Capacity: " + formatBytes(capacityBytes))
                        }
                        runOnUiThread {
                            statusLabel.text = "USB capacity: " + formatBytes(capacityBytes) + ". Starting flash…"
                        }
                        var lastShownPercent = -1
                        storage.flash(stream, size) { completed, total ->
                            val percent = FlashPlanner.progressPercent(completed, total)
                            // Limit UI work to at most one update per percentage point.
                            // This prevents hundreds of thousands of queued UI callbacks on large images.
                            if (percent != lastShownPercent || completed >= total) {
                                lastShownPercent = percent
                                postUi {
                                    progressBar.progress = percent
                                    progressLabel.text = percent.toString() + "%  •  " +
                                        formatBytes(completed) + " / " + formatBytes(total)
                                    statusLabel.text = "Writing and verifying USB data…"
                                }
                            }
                        }
                    }
                }
                postUi {
                    progressBar.progress = 100
                    progressLabel.text = "100%  •  Verification complete"
                    showStatus("KIX OS image written and read-back verification passed. Safely eject the USB drive.")
                    Toast.makeText(this, "USB flash completed.", Toast.LENGTH_LONG).show()
                }
            } catch (error: Exception) {
                val disconnected = activeDeviceDetached ||
                    usbManager.deviceList[device.deviceName] == null
                postUi {
                    showStatus(
                        if (disconnected) {
                            "USB disconnected. Flashing stopped and the target may be incomplete. Reconnect it and restart from the beginning."
                        } else {
                            "Flash failed: " + (error.message ?: error.javaClass.simpleName)
                        }
                    )
                }
            } finally {
                postUi {
                    flashing = false
                    flashingDeviceName = null
                    activeDeviceDetached = false
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    flashButton.isEnabled = true
                }
            }
        }
    }

    private fun postUi(action: () -> Unit) {
        if (isFinishing || isDestroyed) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) action()
        }
    }

    private fun showStatus(message: String) {
        if (::statusLabel.isInitialized) statusLabel.text = message
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        setTextColor(Color.rgb(115, 164, 235))
        setPadding(dp(2), 0, dp(2), dp(8))
    }

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Color.rgb(20, 36, 64), 16)
        setPadding(dp(6), dp(4), dp(6), dp(4))
    }

    private fun makeButton(label: String, primary: Boolean) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        background = rounded(
            if (primary) Color.rgb(37, 99, 235) else Color.rgb(31, 53, 88),
            16
        )
        stateListAnimator = null
        minHeight = dp(if (primary) 56 else 48)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun addSpace(parent: LinearLayout, height: Int) {
        parent.addView(View(this), LinearLayout.LayoutParams(1, dp(height)))
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatBytes(value: Long): String {
        val mb = value / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format("%.2f GB", mb / 1024.0)
        else String.format("%.1f MB", mb)
    }

    override fun onResume() {
        super.onResume()
        if (::deviceSpinner.isInitialized && !flashing) refreshDevices()
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(permissionReceiver)
            } catch (_: Exception) {
            }
        }
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val PICK_ISO = 4101
        private const val ACTION_USB_PERMISSION = "com.kix.usbflasher.USB_PERMISSION"
    }
}
