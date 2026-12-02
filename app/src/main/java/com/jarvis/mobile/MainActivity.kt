package com.jarvis.mobile

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val requestPermissions = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val status = findViewById<TextView>(R.id.statusText)
        val toggle = findViewById<MaterialSwitch>(R.id.listenToggle)
        findViewById<android.widget.LinearLayout>(R.id.listenRow).setOnClickListener { toggle.performClick() }

        toggle.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                ensurePermissions()
                requestBatteryExemption()
                ContextCompat.startForegroundService(
                    this, Intent(this, ListenerService::class.java)
                )
                status.text = "Listening (foreground service running)"
            } else {
                startService(
                    Intent(this, ListenerService::class.java)
                        .setAction(ListenerService.ACTION_STOP)
                )
                status.text = "Idle"
            }
        }

        findViewById<MaterialButton>(R.id.accessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<MaterialButton>(R.id.notificationAccessButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        findViewById<MaterialButton>(R.id.exactAlarmButton).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
            }
        }

        val verboseToggle = findViewById<MaterialSwitch>(R.id.verboseTtsToggle)
        val verboseStateLabel = findViewById<TextView>(R.id.verboseTtsStateLabel)
        findViewById<android.widget.LinearLayout>(R.id.verboseRow).setOnClickListener { verboseToggle.performClick() }
        verboseToggle.isChecked = AppSettings.isVerboseTtsEnabled(this)
        verboseStateLabel.text = if (verboseToggle.isChecked) "ON" else "OFF"
        verboseToggle.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setVerboseTtsEnabled(this, isChecked)
            verboseStateLabel.text = if (isChecked) "ON" else "OFF"
        }

        val customKeyToggle = findViewById<MaterialSwitch>(R.id.customKeyToggle)
        findViewById<android.widget.LinearLayout>(R.id.customKeyRow).setOnClickListener { customKeyToggle.performClick() }
        val customKeyInputLayout = findViewById<TextInputLayout>(R.id.customKeyInputLayout)
        val customKeyInput = findViewById<TextInputEditText>(R.id.customKeyInput)
        customKeyToggle.setOnCheckedChangeListener { _, isChecked ->
            customKeyInputLayout.visibility = if (isChecked) android.view.View.VISIBLE else android.view.View.GONE
            if (!isChecked) {
                UserApiKey.clear()
                customKeyInput.text?.clear()
            }
        }
        customKeyInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                UserApiKey.set(s?.toString().orEmpty())
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        setUpLaptopPairing()

        val spinner = findViewById<CircularProgressIndicator>(R.id.executionSpinner)
        val executionText = findViewById<TextView>(R.id.executionStatusText)
        lifecycleScope.launch {
            ExecutionStatus.isRunning.collect { running ->
                spinner.visibility = if (running) android.view.View.VISIBLE else android.view.View.GONE
            }
        }
        lifecycleScope.launch {
            ExecutionStatus.statusText.collect { text ->
                executionText.text = text
            }
        }

        val usageText = findViewById<TextView>(R.id.usageText)
        lifecycleScope.launch {
            // Any of the three changing should refresh the line, so collect
            // them into one place rather than three competing writers.
            combine(
                UsageStats.tokensUsed,
                UsageStats.tokensRemaining,
                UsageStats.vlmCalls,
                UsageStats.vlmSeconds,
            ) { used, remaining, vlmCalls, _ ->
                buildString {
                    append(if (used == 0L) "Groq: no calls yet" else "Groq: $used tokens used")
                    // Only known once the API has told us — never guessed.
                    remaining?.let { append(", $it left in limit") }

                    if (vlmCalls > 0) {
                        val spent = UsageStats.estimatedVlmCostUsd()
                        val budget = UsageStats.budgetUsd()
                        append("\nVision: $vlmCalls call${if (vlmCalls == 1) "" else "s"}, ")
                        // Marked as approximate because it is: Replicate
                        // reports run time, not price.
                        append(
                            String.format(
                                "~$%.3f of $%.2f used (est.)",
                                spent,
                                budget,
                            )
                        )
                    }
                }
            }.combine(UsageStats.taskUsage) { total, task ->
                if (task == null) total else "$total\n${task.describe()}"
            }.collect { usageText.text = it }
        }
    }

    /** Find a laptop, ask it for access, type the code it shows.
     *
     * The alternative was copying a URL and a 32-character token by hand
     * into a build file, per laptop — which works once and is unusable for
     * a second machine. Pairing puts the decision where it belongs: on the
     * laptop, in front of whoever owns it. */
    private fun setUpLaptopPairing() {
        findViewById<MaterialButton>(R.id.findLaptopsButton).setOnClickListener { view ->
            val button = view as MaterialButton
            button.isEnabled = false
            button.text = "Looking..."
            lifecycleScope.launch {
                val found = LaptopDiscovery.scan(this@MainActivity)
                button.isEnabled = true
                button.text = "Find laptops on this wifi"
                if (found.isEmpty()) {
                    toast(
                        "No laptops answered. Check the agent is running on one, " +
                            "and that both are on the same wifi."
                    )
                } else {
                    chooseLaptop(found)
                }
            }
        }

        findViewById<MaterialButton>(R.id.removeLaptopButton).setOnClickListener {
            val devices = DeviceStore.all(this)
            if (devices.isEmpty()) return@setOnClickListener
            val names = devices.map { it.name }.toTypedArray()
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Remove which laptop?")
                .setItems(names) { _, which ->
                    DeviceStore.remove(this, names[which])
                    toast("Removed ${names[which]}")
                    refreshDevices()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun chooseLaptop(found: List<FoundLaptop>) {
        val labels = found.map { "${it.name}  (${it.host})" }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Connect to which laptop?")
            .setItems(labels) { _, which -> startPairing(found[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startPairing(laptop: FoundLaptop) {
        lifecycleScope.launch {
            val phoneName = android.os.Build.MODEL ?: "A phone"
            val asked = LaptopDiscovery.requestPairing(laptop, phoneName)
            if (!asked.ok) {
                toast(asked.output)
                return@launch
            }
            askForCode(laptop)
        }
    }

    private fun askForCode(laptop: FoundLaptop) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "6-digit code"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Allow it on ${laptop.name}")
            .setMessage("Click Allow on the laptop, then type the code it shows.")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                lifecycleScope.launch {
                    val result = LaptopDiscovery.confirmPairing(
                        this@MainActivity, laptop, input.text.toString().trim()
                    )
                    toast(result.output)
                    refreshDevices()
                    // A wrong code is worth another go without starting the
                    // whole dance again — the laptop still has the request open.
                    if (!result.ok && result.output.contains("doesn't match")) {
                        askForCode(laptop)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshDevices() {
        val devices = DeviceStore.all(this)
        findViewById<TextView>(R.id.devicesText).text = if (devices.isEmpty()) {
            "None paired yet"
        } else {
            devices.joinToString("\n") { "${it.name} — ${it.host}" }
        }
        findViewById<MaterialButton>(R.id.removeLaptopButton).visibility =
            if (devices.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onResume() {
        super.onResume()
        // Re-checked on every resume because both of these are granted on a
        // different Settings screen; the user comes back to this one and
        // needs to see that it took.
        findViewById<MaterialButton>(R.id.accessibilityButton).text =
            if (isAccessibilityServiceEnabled()) "Accessibility Service: ON"
            else "Enable Accessibility Service"

        findViewById<MaterialButton>(R.id.notificationAccessButton).text =
            if (JarvisNotificationListener.isEnabled(this)) "Notification Access: ON"
            else "Enable Notification Access"

        refreshDevices()

        val alarmButton = findViewById<MaterialButton>(R.id.exactAlarmButton)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // Granted by default below Android 12 — the button would do
            // nothing and only raise a question.
            alarmButton.visibility = android.view.View.GONE
        } else {
            alarmButton.text =
                if (TaskScheduler.canScheduleExact(this)) "Alarms and Reminders: ON"
                else "Allow Alarms and Reminders"
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = "$packageName/${CommandAccessibilityService::class.java.name}"
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun ensurePermissions() {
        val needed = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            // Only ever used for a text the user asked for and then
            // confirmed out loud; declining it just disables that action.
            Manifest.permission.SEND_SMS,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions.launch(missing.toTypedArray())
        }
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }
}
