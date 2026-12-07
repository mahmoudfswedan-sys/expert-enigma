package ly.extender.wifi

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var nameEdit: EditText
    private lateinit var passEdit: EditText
    private lateinit var toggle: Button
    private lateinit var statusText: TextView
    private lateinit var infoText: TextView
    private lateinit var statsText: TextView

    private val refresher = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        nameEdit = findViewById(R.id.name)
        passEdit = findViewById(R.id.password)
        toggle = findViewById(R.id.toggle)
        statusText = findViewById(R.id.status)
        infoText = findViewById(R.id.info)
        statsText = findViewById(R.id.stats)

        val prefs = getPreferences(MODE_PRIVATE)
        nameEdit.setText(prefs.getString("name", "Extender"))
        passEdit.setText(prefs.getString("pass", "12345678"))

        toggle.setOnClickListener {
            if (ExtenderState.running) stopService() else tryStart()
        }
        infoText.setOnLongClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("extender", infoText.text))
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            true
        }
    }

    override fun onResume() { super.onResume(); handler.post(refresher) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresher) }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun tryStart() {
        val pass = passEdit.text.toString()
        if (pass.length !in 8..63) {
            passEdit.error = getString(R.string.err_pass); return
        }
        val wifi = getSystemService(WifiManager::class.java)
        if (!wifi.isWifiEnabled) {
            Toast.makeText(this, R.string.err_wifi_off, Toast.LENGTH_LONG).show(); return
        }
        // Android 10–12 refuses Wi-Fi Direct while location is off.
        if (Build.VERSION.SDK_INT < 33) {
            val lm = getSystemService(LocationManager::class.java)
            if (!lm.isLocationEnabled) {
                Toast.makeText(this, R.string.err_location_off, Toast.LENGTH_LONG).show(); return
            }
        }
        val missing = requiredPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), 1); return }
        startService()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        // Notifications are optional; the Wi-Fi permission is not.
        val critical = perms.indices.filter { perms[it] != Manifest.permission.POST_NOTIFICATIONS }
        if (critical.all { results[it] == PackageManager.PERMISSION_GRANTED }) startService()
        else Toast.makeText(this, R.string.err_permission, Toast.LENGTH_LONG).show()
    }

    private fun startService() {
        val name = nameEdit.text.toString()
        val pass = passEdit.text.toString()
        getPreferences(MODE_PRIVATE).edit().putString("name", name).putString("pass", pass).apply()
        startForegroundService(
            Intent(this, ExtenderService::class.java)
                .setAction(ExtenderService.ACTION_START)
                .putExtra(ExtenderService.EXTRA_NAME, name)
                .putExtra(ExtenderService.EXTRA_PASS, pass)
        )
        ExtenderState.status = getString(R.string.status_starting)
        render()
    }

    private fun stopService() {
        startService(Intent(this, ExtenderService::class.java).setAction(ExtenderService.ACTION_STOP))
    }

    private fun render() {
        val s = ExtenderState
        toggle.setText(if (s.running) R.string.stop else R.string.start)
        nameEdit.isEnabled = !s.running
        passEdit.isEnabled = !s.running
        statusText.text = s.status.ifEmpty { getString(R.string.status_idle) }

        val ip = s.ownerIp ?: "192.168.49.1"
        val port = ExtenderService.PROXY_PORT
        infoText.text = if (s.running && s.ssid != null) getString(
            R.string.info_template, s.ssid, s.passphrase ?: "-", ip, port, ip, port
        ) else getString(R.string.info_idle)

        val p = s.proxy
        statsText.text = if (s.running && p != null) getString(
            R.string.stats_template, s.clients, p.activeConnections.get(),
            human(p.bytesDown.get()), human(p.bytesUp.get())
        ) else ""
    }

    private fun human(b: Long): String = when {
        b >= 1L shl 30 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
        b >= 1L shl 20 -> "%.1f MB".format(b / (1024.0 * 1024))
        b >= 1L shl 10 -> "%.0f KB".format(b / 1024.0)
        else -> "$b B"
    }
}
