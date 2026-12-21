package com.example.ndicamera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

class TelemetryHelper(private val context: Context) {

    @Volatile var batteryLevel: Int = 100
        private set

    @Volatile var batteryTempCelsius: Float = 0.0f
        private set

    @Volatile var currentThermalStatusText: String = "Frio"
        private set

    // 0 = Frio, 1 = Morno, 2 = Quente, 3 = Severo, 4 = Critico+
    @Volatile var thermalSeverity: Int = 0
        private set

    private var onThermalChangedListener: ((Float, Int) -> Unit)? = null
    private var thermalStatusListener: Any? = null
    private var isReceiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent == null) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                batteryLevel = (level * 100) / scale
            }
            val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            val newTemp = temp / 10.0f
            val changed = kotlin.math.abs(newTemp - batteryTempCelsius) >= 0.5f
            batteryTempCelsius = newTemp
            if (changed) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    thermalSeverity = when {
                        newTemp >= 45.0f -> 4
                        newTemp >= 43.0f -> 3
                        newTemp >= 41.0f -> 2
                        newTemp >= 38.0f -> 1
                        else -> 0
                    }
                    currentThermalStatusText = when (thermalSeverity) {
                        0 -> "Frio"
                        1 -> "Morno"
                        2 -> "Quente"
                        3 -> "SEVERO"
                        else -> "CRITICO"
                    }
                }
                onThermalChangedListener?.invoke(batteryTempCelsius, thermalSeverity)
            }
        }
    }

    fun startMonitoring(onThermalChanged: (tempCelsius: Float, severity: Int) -> Unit) {
        this.onThermalChangedListener = onThermalChanged
        if (!isReceiverRegistered) {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            context.registerReceiver(batteryReceiver, filter)
            isReceiverRegistered = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                when (status) {
                    PowerManager.THERMAL_STATUS_NONE -> {
                        thermalSeverity = 0
                        currentThermalStatusText = "Frio"
                    }
                    PowerManager.THERMAL_STATUS_LIGHT -> {
                        thermalSeverity = 1
                        currentThermalStatusText = "Morno"
                    }
                    PowerManager.THERMAL_STATUS_MODERATE -> {
                        thermalSeverity = 2
                        currentThermalStatusText = "Quente"
                    }
                    PowerManager.THERMAL_STATUS_SEVERE -> {
                        thermalSeverity = 3
                        currentThermalStatusText = "SEVERO"
                    }
                    PowerManager.THERMAL_STATUS_CRITICAL -> {
                        thermalSeverity = 4
                        currentThermalStatusText = "CRITICO"
                    }
                    PowerManager.THERMAL_STATUS_EMERGENCY -> {
                        thermalSeverity = 4
                        currentThermalStatusText = "EMERGENCIA"
                    }
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> {
                        thermalSeverity = 4
                        currentThermalStatusText = "DESLIGANDO"
                    }
                    else -> {
                        thermalSeverity = 0
                        currentThermalStatusText = "N/A"
                    }
                }
                onThermalChangedListener?.invoke(batteryTempCelsius, thermalSeverity)
            }
            thermalStatusListener = listener
            pm.addThermalStatusListener(listener)
        }
    }

    fun stopMonitoring() {
        onThermalChangedListener = null
        if (isReceiverRegistered) {
            try {
                context.unregisterReceiver(batteryReceiver)
            } catch (_: Exception) {}
            isReceiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = thermalStatusListener as? PowerManager.OnThermalStatusChangedListener
            if (listener != null) {
                try {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.removeThermalStatusListener(listener)
                } catch (_: Exception) {}
                thermalStatusListener = null
            }
        }
    }
}
