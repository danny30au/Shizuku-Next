package moe.shizuku.manager.manage

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuApplication
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.runShellCommand
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * What the device is and what its battery is doing, assembled from the places that will answer.
 *
 * The obvious source is `/sys/class/power_supply/battery`, which is where the battery apps read
 * `charge_full`, `charge_full_design` and `cycle_count` from - and on this device it answers
 * "Permission denied" even to the shell, so it is not a source at all: those apps would show
 * nothing here either. What does answer is the platform's own dump, which the shell can read and
 * an app cannot, and the battery service, which an app can read itself:
 *
 *     dumpsys battery        every live figure, including current and the charge counter
 *     dumpsys batterystats   the learned capacity, and a timestamped history to draw
 *     BatteryManager         the same live figures without a shell, as a fallback
 *
 * Everything here degrades rather than lies: a figure that cannot be read comes back absent, and
 * the screen shows the dash instead of a zero.
 */
object DeviceInfo {

    /** The battery as it is now. Anything null could not be read on this device. */
    data class Battery(
        val level: Int?,
        val status: Int?,
        val health: Int?,
        val plugged: Int?,
        val temperatureC: Double?,
        val voltageMv: Int?,
        val currentUa: Int?,
        /**
         * The average the battery service keeps, which is the figure worth showing: the instant
         * one moves by milliamps between reads and reads as zero whenever the device is idle.
         */
        val currentAverageUa: Int?,
        val chargeCounterUah: Long?,
        val technology: String?,
        val maxChargingCurrentMa: Int?,
        val maxChargingVoltageMv: Int?
    ) {
        val charging: Boolean get() = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    /**
     * What the battery holds, in mAh, as the platform has learned it.
     *
     * [estimated] is what the fuel gauge believes now; the learned three are the range it has
     * settled on over time. The design capacity is deliberately absent: the platform does not
     * report it, the model's figure has to come from outside, and a health percentage invented
     * from a wrong design capacity is worse than no percentage.
     */
    data class Capacity(
        val estimated: Int?,
        val last: Int?,
        val min: Int?,
        val max: Int?,
        /** What the model was rated at, and what it was designed for - from the same dump. */
        val rated: Int? = null,
        val typical: Int? = null
    )

    /** One point of the platform's own battery history. */
    data class Sample(
        val at: Long,
        val level: Int?,
        val temperatureC: Double?,
        val voltageMv: Int?,
        val currentUa: Int?
    )

    /**
     * Samsung's own figures, kept in the battery service's backup and printed by `dumpsys battery`.
     *
     * This is where health and cycle count actually live on a Samsung device: the fuel gauge
     * nodes are denied to every uid but root, and the platform's health flag is a verdict rather
     * than a number. `mSavedBatteryBsoh` is the figure a battery-health app exists to show, and
     * `mSavedBatteryUsage` is hundredths of a cycle, which is why 67150 is 671.
     */
    data class Samsung(
        val asocPercent: Int?,
        val bsohPercent: Int?,
        val cycles: Double?,
        val firstUse: String?,
        val maxTemperatureC: Double?,
        val maxCurrentMa: Int?
    ) {
        /** Whether anything was found at all, which is false on any non-Samsung device. */
        val present: Boolean
            get() = asocPercent != null || bsohPercent != null || cycles != null
    }

    private val SAMSUNG_FIRST_USE = Regex("""battery FirstUseDate:\s*\[(\d{8})]""")
    private val SAMSUNG_ASOC = Regex("""mSavedBatteryAsoc:\s*\[(\d+)]""")
    private val SAMSUNG_BSOH = Regex("""mSavedBatteryBsoh:\s*([0-9.]+)""")
    private val SAMSUNG_USAGE = Regex("""mSavedBatteryUsage:\s*\[(\d+)]""")
    private val SAMSUNG_MAX_TEMP = Regex("""mSavedBatteryMaxTemp:\s*(\d+)""")
    private val SAMSUNG_MAX_CURRENT = Regex("""mSavedBatteryMaxCurrent:\s*(-?\d+)""")

    fun samsung(dumpText: String? = null): Samsung {
        val dump = dumpText ?: runShellCommand("dumpsys battery")
            ?: return Samsung(null, null, null, null, null, null)

        fun first(pattern: Regex): String? = pattern.find(dump)?.groupValues?.get(1)

        val firstUse = first(SAMSUNG_FIRST_USE)

        return Samsung(
            asocPercent = first(SAMSUNG_ASOC)?.toIntOrNull(),
            bsohPercent = first(SAMSUNG_BSOH)
                ?.toDoubleOrNull()?.roundToInt(),
            cycles = first(SAMSUNG_USAGE)
                ?.toDoubleOrNull()?.div(100.0),
            firstUse = firstUse?.let { "${it.take(4)}-${it.substring(4, 6)}-${it.substring(6)}" },
            maxTemperatureC = first(SAMSUNG_MAX_TEMP)
                ?.toDoubleOrNull()?.div(10.0),
            maxCurrentMa = first(SAMSUNG_MAX_CURRENT)
                ?.toIntOrNull()?.div(1000)
        )
    }

    /**
     * The platform's own time counters: screen on, on battery, screen off, doze.
     *
     * They reset every time the battery is charged to full, so a phone charged an hour ago reads
     * seconds here and one that has been off the charger all day reads hours. That is worth
     * showing rather than hiding, because the number is otherwise read as wrong.
     */
    data class Usage(
        val screenOn: String?,
        val onBattery: String?,
        val screenOff: String?,
        val doze: String?
    ) {
        val present: Boolean get() = screenOn != null || onBattery != null
    }

    fun usage(dumpText: String? = null): Usage {
        val dump = dumpText ?: runShellCommand("dumpsys batterystats") ?: return Usage(null, null, null, null)

        var screenOn: String? = null
        var onBattery: String? = null
        var screenOff: String? = null
        var doze: String? = null

        fun extractSpan(line: String): String? = line.substringAfter(':').trim()
            .substringBefore('(').trim()
            .takeIf { it.isNotEmpty() }

        for (line in dump.lineSequence()) {
            if (screenOn == null && line.startsWith("  Screen on:")) {
                screenOn = extractSpan(line)
            } else if (onBattery == null && line.startsWith("  Time on battery:")) {
                onBattery = extractSpan(line)
            } else if (screenOff == null && line.startsWith("  Time on battery screen off:")) {
                screenOff = extractSpan(line)
            } else if (doze == null && line.startsWith("  Time on battery screen doze:")) {
                doze = extractSpan(line)
            }
            if (screenOn != null && onBattery != null && screenOff != null && doze != null) break
        }

        return Usage(screenOn, onBattery, screenOff, doze)
    }

    /**
     * What used the battery, by component, in mAh, biggest first.
     *
     * Not per app, and that is the platform's doing rather than a shortcut: the dump this build
     * prints attributes power to components - screen, cpu, radio, video - and keeps per-app
     * figures only as wake locks and times. A list headed "what is draining the battery" with
     * invented per-app numbers under it would be the one thing this screen must not do.
     */
    fun drain(dumpText: String? = null): List<Pair<String, Double>> {
        val dump = dumpText ?: runShellCommand("dumpsys batterystats --charged")
            ?: return emptyList()

        val values = mutableListOf<Pair<String, Double>>()
        var inGlobal = false
        for (line in dump.lineSequence()) {
            if (!inGlobal) {
                if (line.contains("Estimated power use")) inGlobal = true
                continue
            }
            // The Global block is over when the states with a qualifier begin: they repeat the
            // same names with smaller numbers beside them, and adding those would double count.
            if (line.contains('(')) break
            val match = DRAIN.find(line) ?: continue
            val name = match.groupValues[1]
            val amount = match.groupValues[2].toDoubleOrNull() ?: continue
            if (amount > 0.0) values += name to amount
        }
        values.sortByDescending { it.second }
        return values
    }

    private val DRAIN = Regex("""^\s{4}([a-z_]+):\s*([0-9.]+)""")

    /** The component names the dump uses, as words: it writes "scrn" and "blue". */
    fun drainLabel(name: String): String = when (name) {
        "scrn", "screen" -> "Screen"
        "cpu" -> "CPU"
        "blue", "bluetooth" -> "Bluetooth"
        "mobile_radio", "radio" -> "Mobile radio"
        "gnss" -> "Location"
        "wifi" -> "Wi-Fi"
        "sensors" -> "Sensors"
        "audio" -> "Audio"
        "video" -> "Video"
        "camera" -> "Camera"
        "flashlight" -> "Flashlight"
        "wakelock" -> "Wake locks"
        else -> name.replaceFirstChar { it.uppercase() }.replace('_', ' ')
    }

    // ---- the battery, live --------------------------------------------------------

    /**
     * Everything on the screen, from the three dumps it needs.
     *
     * One call rather than one per section, because each of these is a shell round trip of half a
     * second: asking five times for three dumps is the difference between a screen that opens and
     * one that is seen to be loading.
     */
    data class Snapshot(
        val battery: Battery,
        val samsung: Samsung,
        val capacity: Capacity,
        val history: List<Sample>,
        val drain: List<Pair<String, Double>>,
        val usage: Usage,
        val system: SystemFacts,
        val thermal: Thermal,
        val cpu: Cpu,
        val shizuku: ShizukuState
    )

    fun snapshot(): Snapshot {
        // Parse and drop each shell dump immediately so multi-megabyte strings (such as
        // `dumpsys batterystats`) are eligible for GC before invoking the next command.
        val (battery, samsung) = run {
            val batteryDump = runShellCommand("dumpsys battery")
            battery(batteryDump) to samsung(batteryDump)
        }
        val (capacity, history, usage) = parseBatteryStats(runShellCommand("dumpsys batterystats"))
        val drain = drain(runShellCommand("dumpsys batterystats --charged"))
        val cpu = cpu(runShellCommand("dumpsys cpuinfo"))
        val thermal = thermal(runShellCommand(THERMAL_COMMAND))

        return Snapshot(
            battery = battery,
            samsung = samsung,
            capacity = capacity,
            history = history,
            drain = drain,
            usage = usage,
            system = system(),
            thermal = thermal,
            cpu = cpu,
            shizuku = shizuku()
        )
    }

    /**
     * Concurrent version of [snapshot] for coroutine callers. Runs the lightweight probes in
     * parallel while keeping the two multi-MB `dumpsys batterystats` dumps sequential so peak
     * heap usage stays bounded while cutting wall-clock latency nearly in half.
     */
    suspend fun snapshotAsync(): Snapshot = coroutineScope {
        val batteryPair = async(Dispatchers.IO) {
            val batteryDump = runShellCommand("dumpsys battery")
            battery(batteryDump) to samsung(batteryDump)
        }
        val cpuDeferred = async(Dispatchers.IO) {
            cpu(runShellCommand("dumpsys cpuinfo"))
        }
        val thermalDeferred = async(Dispatchers.IO) {
            thermal(runShellCommand(THERMAL_COMMAND))
        }
        val systemDeferred = async(Dispatchers.IO) { system() }
        val shizukuDeferred = async(Dispatchers.IO) { shizuku() }

        val (capacity, history, usage) = withContext(Dispatchers.IO) {
            parseBatteryStats(runShellCommand("dumpsys batterystats"))
        }
        val drain = withContext(Dispatchers.IO) {
            drain(runShellCommand("dumpsys batterystats --charged"))
        }

        val (battery, samsung) = batteryPair.await()
        Snapshot(
            battery = battery,
            samsung = samsung,
            capacity = capacity,
            history = history,
            drain = drain,
            usage = usage,
            system = systemDeferred.await(),
            thermal = thermalDeferred.await(),
            cpu = cpuDeferred.await(),
            shizuku = shizukuDeferred.await()
        )
    }

    /**
     * Single-pass parser for `dumpsys batterystats` extracting [Capacity], [Sample] history, and
     * [Usage] counters in one linear scan instead of three full passes over a multi-MB string.
     */
    internal fun parseBatteryStats(dump: String?): Triple<Capacity, List<Sample>, Usage> {
        if (dump == null) {
            return Triple(
                Capacity(null, null, null, null),
                emptyList(),
                Usage(null, null, null, null)
            )
        }

        var estimated: Int? = null
        var last: Int? = null
        var min: Int? = null
        var max: Int? = null
        var rated: Int? = null
        var typical: Int? = null
        var capacityDone = false

        var screenOn: String? = null
        var onBattery: String? = null
        var screenOff: String? = null
        var doze: String? = null
        var usageDone = false

        val stampCache = HistoryStampCache()
        val samples = ArrayDeque<Sample>(MAX_HISTORY_SAMPLES + 1)
        var lastLevel: Int? = null
        var lastTemp: Double? = null
        var lastVolt: Int? = null
        var lastCurrent: Int? = null

        fun extractSpan(line: String): String? = line.substringAfter(':').trim()
            .substringBefore('(').trim()
            .takeIf { it.isNotEmpty() }

        for (line in dump.lineSequence()) {
            val len = line.length
            var pos = 0
            while (pos < len && line[pos].isWhitespace()) pos++

            // Fast-path history timestamp match: "MM-dd HH:mm:ss.SSS" + whitespace + level.
            if (pos + 20 <= len &&
                line[pos + 2] == '-' && line[pos + 5] == ' ' &&
                line[pos + 8] == ':' && line[pos + 11] == ':' && line[pos + 14] == '.'
            ) {
                val month = twoDigits(line, pos)
                val day = if (month != null) twoDigits(line, pos + 3) else null
                val hour = if (day != null) twoDigits(line, pos + 6) else null
                val minute = if (hour != null) twoDigits(line, pos + 9) else null
                val second = if (minute != null) twoDigits(line, pos + 12) else null
                val millis = if (second != null) threeDigits(line, pos + 15) else null
                if (month != null && day != null && hour != null &&
                    minute != null && second != null && millis != null
                ) {
                    var afterStamp = pos + 18
                    if (afterStamp < len && line[afterStamp].isWhitespace()) {
                        while (afterStamp < len && line[afterStamp].isWhitespace()) afterStamp++
                        var levelDigitsEnd = afterStamp
                        var levelAcc = 0
                        while (levelDigitsEnd < len) {
                            val d = line[levelDigitsEnd] - '0'
                            if (d !in 0..9) break
                            levelAcc = levelAcc * 10 + d
                            levelDigitsEnd++
                        }
                        if (levelDigitsEnd > afterStamp) {
                            val level = levelAcc
                            val temperature = findIntField(line, "temp=", allowNegative = false)?.let { it / 10.0 }
                            val voltage = findIntField(line, "volt=", allowNegative = false)
                            val current = findIntField(line, "current=", allowNegative = true)

                            val changed = temperature != null || voltage != null || current != null
                            val levelMoved = level != lastLevel
                            if ((changed || levelMoved) &&
                                !(changed && temperature == lastTemp && voltage == lastVolt && current == lastCurrent)
                            ) {
                                val at = stampCache.millisOf(month, day, hour, minute, second, millis)

                                if (samples.size >= MAX_HISTORY_SAMPLES) {
                                    samples.removeFirst()
                                }
                                samples.addLast(
                                    Sample(
                                        at = at,
                                        level = level,
                                        temperatureC = temperature ?: lastTemp,
                                        voltageMv = voltage ?: lastVolt,
                                        currentUa = current ?: lastCurrent
                                    )
                                )
                                lastLevel = level
                                lastTemp = temperature ?: lastTemp
                                lastVolt = voltage ?: lastVolt
                                lastCurrent = current ?: lastCurrent
                            }
                            continue
                        }
                    }
                }
            }

            if (!usageDone && len >= 12 && line[0] == ' ' && line[1] == ' ') {
                if (screenOn == null && line.startsWith("  Screen on:")) {
                    screenOn = extractSpan(line)
                    usageDone = screenOn != null && onBattery != null && screenOff != null && doze != null
                    continue
                } else if (onBattery == null && line.startsWith("  Time on battery:")) {
                    onBattery = extractSpan(line)
                    usageDone = screenOn != null && onBattery != null && screenOff != null && doze != null
                    continue
                } else if (screenOff == null && line.startsWith("  Time on battery screen off:")) {
                    screenOff = extractSpan(line)
                    usageDone = screenOn != null && onBattery != null && screenOff != null && doze != null
                    continue
                } else if (doze == null && line.startsWith("  Time on battery screen doze:")) {
                    doze = extractSpan(line)
                    usageDone = screenOn != null && onBattery != null && screenOff != null && doze != null
                    continue
                }
            }

            if (!capacityDone) {
                if (estimated == null && line.contains("Estimated battery capacity", ignoreCase = true)) {
                    estimated = CAPACITY_MAH.find(line)?.groupValues?.get(1)?.toIntOrNull()
                } else if (last == null && line.contains("Last learned battery capacity", ignoreCase = true)) {
                    last = CAPACITY_MAH.find(line)?.groupValues?.get(1)?.toIntOrNull()
                } else if (min == null && line.contains("Min learned battery capacity", ignoreCase = true)) {
                    min = CAPACITY_MAH.find(line)?.groupValues?.get(1)?.toIntOrNull()
                } else if (max == null && line.contains("Max learned battery capacity", ignoreCase = true)) {
                    max = CAPACITY_MAH.find(line)?.groupValues?.get(1)?.toIntOrNull()
                }
                if (rated == null && line.contains("Rated:")) {
                    rated = CAPACITY_RATED.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    typical = CAPACITY_TYPICAL.find(line)?.groupValues?.get(1)?.toIntOrNull()
                }
                capacityDone = estimated != null && last != null && min != null && max != null &&
                    rated != null && typical != null
            }
        }

        return Triple(
            Capacity(
                estimated = estimated,
                last = last,
                min = min,
                max = max,
                rated = rated,
                typical = typical
            ),
            samples.toList(),
            Usage(screenOn, onBattery, screenOff, doze)
        )
    }

    /**
     * The live figures.
     *
     * The shell first, because it is the only route to the current and the charge counter on
     * devices that hide them from apps, and the battery service second so that the screen still
     * has something to show with Shizuku stopped.
     */
    fun battery(dumpText: String? = null): Battery {
        val fromShell = dumpText ?: runShellCommand("dumpsys battery")
        return if (fromShell != null) parseBattery(fromShell) else batteryFromService()
    }

    private fun parseBattery(dump: String): Battery {
        val map = HashMap<String, String>()
        dump.lineSequence().forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                map[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
            }
        }

        fun value(name: String): String? = map[name]
        fun int(name: String): Int? = map[name]?.toIntOrNull()

        return Battery(
            level = int("level"),
            status = int("status"),
            health = int("health"),
            plugged = when (value("USB powered")) {
                "true" -> BatteryManager.BATTERY_PLUGGED_USB
                else -> when (value("AC powered")) {
                    "true" -> BatteryManager.BATTERY_PLUGGED_AC
                    else -> when (value("Wireless powered")) {
                        "true" -> BatteryManager.BATTERY_PLUGGED_WIRELESS
                        else -> 0
                    }
                }
            },
            // Tenths of a degree, which is what the platform reports.
            temperatureC = int("temperature")?.let { it / 10.0 },
            voltageMv = int("voltage"),
            // Microamps, and negative while discharging: the sign is the fact, not noise.
            currentUa = int("current now") ?: int("current_now"),
            currentAverageUa = batteryProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
            chargeCounterUah = value("charge counter")?.toLongOrNull()
                ?: value("Charge counter")?.toLongOrNull(),
            technology = value("technology"),
            maxChargingCurrentMa = int("Max charging current"),
            maxChargingVoltageMv = int("Max charging voltage")
        )
    }

    private val batteryManager: BatteryManager? by lazy {
        ShizukuApplication.application.getSystemService(BatteryManager::class.java)
    }

    private val activityManager: ActivityManager? by lazy {
        ShizukuApplication.application.getSystemService(ActivityManager::class.java)
    }

    /**
     * One battery property, read from the service.
     *
     * Any app may ask for these, so this is the half of the screen that works with Shizuku
     * stopped - and the average current in particular is only available this way.
     */
    private fun batteryProperty(property: Int): Int? = runCatching {
        batteryManager?.getIntProperty(property)
    }.getOrNull()

    /** The same question asked of the battery service, for when there is no shell. */
    private fun batteryFromService(): Battery {
        val context = ShizukuApplication.application
        val sticky = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val manager = batteryManager

        fun extra(name: String): Int? = sticky?.getIntExtra(name, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }

        val level = extra(BatteryManager.EXTRA_LEVEL)
        val scale = extra(BatteryManager.EXTRA_SCALE)?.takeIf { it > 0 }
        val temperature = extra(BatteryManager.EXTRA_TEMPERATURE)

        return Battery(
            level = if (level != null && scale != null) level * 100 / scale else level,
            status = extra(BatteryManager.EXTRA_STATUS),
            health = extra(BatteryManager.EXTRA_HEALTH),
            plugged = extra(BatteryManager.EXTRA_PLUGGED),
            temperatureC = temperature?.let { it / 10.0 },
            voltageMv = extra(BatteryManager.EXTRA_VOLTAGE),
            currentUa = batteryProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            currentAverageUa = batteryProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
            chargeCounterUah = manager
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
                ?.toLong(),
            technology = sticky?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY),
            maxChargingCurrentMa = null,
            maxChargingVoltageMv = null
        )
    }

    // ---- capacity, and the history to draw ----------------------------------------

    /**
     * The learned capacity. Needs the shell: it exists only in the battery statistics dump.
     */
    private val CAPACITY_MAH = Regex("""(\d+)\s*mAh""")
    private val CAPACITY_RATED = Regex("""Rated:\s*(\d+)""")
    private val CAPACITY_TYPICAL = Regex("""Typical:\s*(\d+)""")

    fun capacity(dumpText: String? = null): Capacity {
        val dump = dumpText ?: runShellCommand("dumpsys batterystats")
            ?: return Capacity(null, null, null, null)

        var estimated: Int? = null
        var last: Int? = null
        var min: Int? = null
        var max: Int? = null
        var rated: Int? = null
        var typical: Int? = null

        for (line in dump.lineSequence()) {
            if (estimated == null && line.contains("Estimated battery capacity", ignoreCase = true)) {
                estimated = CAPACITY_MAH.find(line)?.groupValues?.get(1)?.toIntOrNull()
            } else if (last == null && line.contains("Last learned battery capacity", ignoreCase = true)) {
                last = CAPACITY_MAH.find(line)?.groupValues?.get(1)?.toIntOrNull()
            } else if (min == null && line.contains("Min learned battery capacity", ignoreCase = true)) {
                min = CAPACITY_MAH.find(line)?.groupValues?.get(1)?.toIntOrNull()
            } else if (max == null && line.contains("Max learned battery capacity", ignoreCase = true)) {
                max = CAPACITY_MAH.find(line)?.groupValues?.get(1)?.toIntOrNull()
            }
            if (rated == null && line.contains("Rated:")) {
                rated = CAPACITY_RATED.find(line)?.groupValues?.get(1)?.toIntOrNull()
                typical = CAPACITY_TYPICAL.find(line)?.groupValues?.get(1)?.toIntOrNull()
            }
            if (estimated != null && last != null && min != null && max != null &&
                rated != null && typical != null
            ) {
                break
            }
        }

        return Capacity(
            estimated = estimated,
            last = last,
            min = min,
            max = max,
            rated = rated,
            typical = typical
        )
    }

    /**
     * The platform's own history, oldest first.
     *
     * Two kinds of line carry a point: one where the battery state changed, which has the
     * temperature, voltage and current written out, and the ordinary lines that carry only the
     * level. A point is kept whenever there is something new to say, so the series is the shape of
     * the discharge rather than a fixed interval padded with repeats.
     */
    fun history(dumpText: String? = null): List<Sample> {
        val dump = dumpText ?: runShellCommand("dumpsys batterystats") ?: return emptyList()

        // The bare month and day, with the year taken from now: this is a rolling window of the
        // last few days, so the year is never in question.
        val stampCache = HistoryStampCache()

        val samples = ArrayDeque<Sample>(MAX_HISTORY_SAMPLES + 1)
        var lastLevel: Int? = null
        var lastTemp: Double? = null
        var lastVolt: Int? = null
        var lastCurrent: Int? = null

        for (line in dump.lineSequence()) {
            val len = line.length
            var pos = 0
            while (pos < len && line[pos].isWhitespace()) pos++
            // Stamp prefix is fixed-width: "MM-dd HH:mm:ss.SSS" (18 chars) + whitespace + digits.
            if (pos + 20 > len) continue
            if (line[pos + 2] != '-' || line[pos + 5] != ' ' ||
                line[pos + 8] != ':' || line[pos + 11] != ':' || line[pos + 14] != '.'
            ) continue
            val month = twoDigits(line, pos) ?: continue
            val day = twoDigits(line, pos + 3) ?: continue
            val hour = twoDigits(line, pos + 6) ?: continue
            val minute = twoDigits(line, pos + 9) ?: continue
            val second = twoDigits(line, pos + 12) ?: continue
            val millis = threeDigits(line, pos + 15) ?: continue

            var afterStamp = pos + 18
            if (afterStamp >= len || !line[afterStamp].isWhitespace()) continue
            while (afterStamp < len && line[afterStamp].isWhitespace()) afterStamp++
            var levelDigitsEnd = afterStamp
            var levelAcc = 0
            while (levelDigitsEnd < len) {
                val d = line[levelDigitsEnd] - '0'
                if (d !in 0..9) break
                levelAcc = levelAcc * 10 + d
                levelDigitsEnd++
            }
            if (levelDigitsEnd == afterStamp) continue
            val level = levelAcc

            val temperature = findIntField(line, "temp=", allowNegative = false)?.let { it / 10.0 }
            val voltage = findIntField(line, "volt=", allowNegative = false)
            val current = findIntField(line, "current=", allowNegative = true)

            val changed = temperature != null || voltage != null || current != null
            val levelMoved = level != lastLevel

            if (!changed && !levelMoved) continue

            // A state line repeats its values on every following line; keeping only the first
            // stops a flat stretch from becoming a thousand identical points.
            if (changed && temperature == lastTemp && voltage == lastVolt && current == lastCurrent) {
                continue
            }

            val at = stampCache.millisOf(month, day, hour, minute, second, millis)

            if (samples.size >= MAX_HISTORY_SAMPLES) {
                samples.removeFirst()
            }
            samples.addLast(
                Sample(
                    at = at,
                    level = level,
                    temperatureC = temperature ?: lastTemp,
                    voltageMv = voltage ?: lastVolt,
                    currentUa = current ?: lastCurrent
                )
            )
            lastLevel = level
            lastTemp = temperature ?: lastTemp
            lastVolt = voltage ?: lastVolt
            lastCurrent = current ?: lastCurrent
        }

        return samples.toList()
    }

    private const val MAX_HISTORY_SAMPLES = 400

    private class HistoryStampCache {
        private val cal = Calendar.getInstance()
        private val year = cal.get(Calendar.YEAR)
        private var lastMonth = -1
        private var lastDay = -1
        private var lastHour = -1
        private var lastMinute = -1
        private var lastSecond = -1
        private var lastBaseMillis = 0L

        fun millisOf(
            month: Int,
            day: Int,
            hour: Int,
            minute: Int,
            second: Int,
            millis: Int
        ): Long {
            if (month != lastMonth || day != lastDay || hour != lastHour ||
                minute != lastMinute || second != lastSecond
            ) {
                cal.clear()
                cal.set(year, month - 1, day, hour, minute, second)
                cal.set(Calendar.MILLISECOND, 0)
                lastBaseMillis = cal.timeInMillis
                lastMonth = month
                lastDay = day
                lastHour = hour
                lastMinute = minute
                lastSecond = second
            }
            return lastBaseMillis + millis
        }
    }

    private fun twoDigits(s: String, index: Int): Int? {
        val a = s[index] - '0'
        val b = s[index + 1] - '0'
        return if (a in 0..9 && b in 0..9) a * 10 + b else null
    }

    private fun threeDigits(s: String, index: Int): Int? {
        val a = s[index] - '0'
        val b = s[index + 1] - '0'
        val c = s[index + 2] - '0'
        return if (a in 0..9 && b in 0..9 && c in 0..9) a * 100 + b * 10 + c else null
    }

    private fun isWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    /*
     * Word boundaries, and not decoration: this device writes its own temperatures on the same
     * line as the battery's - `ap_temp=34 pa_temp=34 skin_temp=32` beside `temp=305` - and a bare
     * `temp=` matches those too. The first version of this read them and drew a chart whose range
     * was 3-32 degrees, because 34 tenths of a degree is 3.4.
     */
    private fun findIntField(line: String, key: String, allowNegative: Boolean): Int? {
        var searchFrom = 0
        val len = line.length
        while (true) {
            val idx = line.indexOf(key, searchFrom)
            if (idx < 0) return null
            searchFrom = idx + key.length
            if (idx > 0 && isWordChar(line[idx - 1])) continue
            var pos = searchFrom
            if (pos >= len) return null
            val negative = allowNegative && line[pos] == '-'
            if (negative) pos++
            if (pos >= len || line[pos] !in '0'..'9') continue
            var acc = 0L
            while (pos < len) {
                val d = line[pos] - '0'
                if (d !in 0..9) break
                acc = acc * 10 + d
                if (acc > Int.MAX_VALUE) break
                pos++
            }
            val signed = if (negative) -acc else acc
            if (signed in Int.MIN_VALUE..Int.MAX_VALUE) return signed.toInt()
        }
    }

    private val clockFormat = SimpleDateFormat("HH:mm", Locale.US)
    private val clockDate = Date()
    private val dayFormat = SimpleDateFormat("MMM d", Locale.US)
    private val dayDate = Date()

    /** Formatters the screen reuses, so a timestamp reads the same everywhere. */
    fun clock(at: Long): String = synchronized(clockFormat) {
        clockDate.time = at
        clockFormat.format(clockDate)
    }

    fun day(at: Long): String = synchronized(dayFormat) {
        dayDate.time = at
        dayFormat.format(dayDate)
    }

    // ---- the rest of the device ---------------------------------------------------

    data class SystemFacts(
        val model: String,
        val device: String,
        val brand: String,
        val android: String,
        val sdk: Int,
        val kernel: String,
        val abi: String,
        val uptimeMillis: Long,
        val memoryTotalMb: Int?,
        val memoryUsedMb: Int?,
        val storageTotalMb: Int?,
        val storageFreeMb: Int?,
        val cpuCores: Int
    )

    fun system(): SystemFacts {
        val activity = activityManager
        val memory = ActivityManager.MemoryInfo().also { activity?.getMemoryInfo(it) }
        val storage = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()

        val totalMb = (memory.totalMem / 1024 / 1024).toInt()
        val availMb = (memory.availMem / 1024 / 1024).toInt()

        return SystemFacts(
            model = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            device = Build.DEVICE,
            brand = Build.BRAND,
            android = Build.VERSION.RELEASE,
            sdk = Build.VERSION.SDK_INT,
            // `os.version` first, because it is the only route an app has: /proc/version is
            // denied to app domains on Android 11 and up, which is what made this read "unknown".
            // The shell can still read the file, so it is the second try rather than a guess.
            kernel = kernelRelease(
                System.getProperty("os.version").orEmpty().ifBlank {
                    runShellCommand("cat /proc/version")
                        ?.trim()
                        ?.substringAfter("version ")
                        ?.substringBefore(" #")
                        ?: "—"
                }
            ),
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
            uptimeMillis = SystemClock.elapsedRealtime(),
            memoryTotalMb = totalMb,
            memoryUsedMb = (totalMb - availMb).coerceAtLeast(0),
            storageTotalMb = storage?.let { (it.totalBytes / 1024 / 1024).toInt() },
            storageFreeMb = storage?.let { (it.availableBytes / 1024 / 1024).toInt() },
            cpuCores = Runtime.getRuntime().availableProcessors()
        )
    }

    /**
     * The release out of a kernel string: `6.6.98-android15-8-pd6ff1cd-abogkiS938USQSCCZF9-4k` is
     * a build fingerprint, and `6.6.98` is the part somebody reads. Anything that does not start
     * with a number is handed back whole rather than mangled into an empty string.
     */
    private val KERNEL_RELEASE = Regex("""^\d+(\.\d+)+""")

    private fun kernelRelease(build: String): String =
        KERNEL_RELEASE.find(build)?.value ?: build

    // ---- how warm, and how busy ---------------------------------------------------

    /** One thermal sensor: what it watches over, and how hot it reads. */
    data class Zone(val name: String, val temperatureC: Double)

    /**
     * The kernel's thermal sensors, hottest first.
     *
     * The kernel puts every one of them in `/sys/class/thermal/thermal_zoneN`: the sensor's own
     * name in `type` and its reading in `temp`, in thousandths of a degree. Not every entry is a
     * temperature, though - a radio sensor with nothing attached reports the -273 sentinel, and
     * the power-supply `bcl` entries are trip levels, which read 0 - so only readings above zero
     * are kept. [total] is how many zones the kernel listed, kept so the screen can say how many
     * were left off.
     */
    data class Thermal(val zones: List<Zone>, val total: Int) {
        val present: Boolean get() = zones.isNotEmpty()
    }

    /**
     * Read the zones with two `cat`s rather than a loop, and pair them up by glob order.
     *
     * One `cat` prints every sensor name, one a line, in the same order the second prints every
     * reading, so the two lists line up. Shelling a `cat` per zone instead is a process per file -
     * a hundred and thirty of them on this device - for a single screen.
     */
    private const val THERMAL_COMMAND =
        "cat /sys/class/thermal/thermal_zone*/type; echo ---; cat /sys/class/thermal/thermal_zone*/temp"

    fun thermal(dumpText: String? = null): Thermal {
        val out = dumpText ?: runShellCommand(THERMAL_COMMAND)
            ?: return Thermal(emptyList(), 0)

        val names = mutableListOf<String>()
        var pastSeparator = false
        var tempCount = 0
        val zones = mutableListOf<Zone>()

        for (line in out.lineSequence()) {
            if (!pastSeparator) {
                if (line == "---") {
                    pastSeparator = true
                } else {
                    names.add(line)
                }
                continue
            }
            if (tempCount < names.size) {
                val celsius = line.trim().toIntOrNull()?.div(1000.0)
                if (celsius != null && celsius > 0.0) {
                    zones.add(Zone(names[tempCount].trim(), celsius))
                }
            }
            tempCount++
        }
        if (!pastSeparator) return Thermal(emptyList(), 0)

        zones.sortByDescending { it.temperatureC }
        return Thermal(zones, minOf(names.size, tempCount))
    }

    /** One process's share of the CPU over the dump's window. */
    data class Process(val name: String, val percent: Double)

    /**
     * The kernel's accounting: the load average, and which processes were running.
     *
     * `dumpsys cpuinfo` is the shell's view of it - the app cannot read it itself - and it is a
     * snapshot rather than an instantaneous one: each figure is the process's share over the
     * interval named at the top of the dump. The names are the kernel's, so some of what is busiest
     * is a kernel worker rather than an app, and the list says so rather than pretending otherwise.
     */
    data class Cpu(val load: List<Double>, val processes: List<Process>) {
        val present: Boolean get() = processes.isNotEmpty() || load.isNotEmpty()
    }

    fun cpu(dumpText: String? = null): Cpu {
        val dump = dumpText ?: runShellCommand("dumpsys cpuinfo") ?: return Cpu(emptyList(), emptyList())

        var load: List<Double> = emptyList()
        val processes = mutableListOf<Process>()
        for (line in dump.lineSequence()) {
            if (load.isEmpty() && line.startsWith("Load:")) {
                val afterColon = line.substringAfter(':')
                val parsed = ArrayList<Double>(3)
                var start = 0
                while (start <= afterColon.length) {
                    val slash = afterColon.indexOf('/', start).let { if (it < 0) afterColon.length else it }
                    afterColon.substring(start, slash).trim().toDoubleOrNull()?.let { parsed.add(it) }
                    start = slash + 1
                }
                load = parsed
            }
            // The window ends at the total, and the lines past it belong to the next one.
            if (line.contains("TOTAL")) break
            val match = CPU_PROCESS.find(line) ?: continue
            val percent = match.groupValues[1].toDoubleOrNull() ?: continue
            if (percent <= 0.0) continue
            processes += Process(match.groupValues[2], percent)
        }

        // Ordered here rather than trusted from the dump: the kernel sorts its own list, but
        // the list is the point of the section, and a screen that reads 10%, 3%, 0.1%, 2% is
        // read as broken however the dump wrote it.
        processes.sortByDescending { it.percent }
        return Cpu(load, processes)
    }

    // "  19% 4762/com.android.systemui: 15% user + 3.5% kernel / ...", and the same line with a
    // leading + when a process is new since the last dump. The name is lazy so that a name with a
    // colon in it - crtc_commit:203 - is taken whole rather than cut at the first one.
    private val CPU_PROCESS = Regex("""^\s*\+?([0-9.]+)%\s+\d+/(.+?):\s""")

    /** Load averages as "1.51 / 0.51 / 0.10", the one, five and fifteen minute figures. */
    fun loadAverage(load: List<Double>): String =
        if (load.size < 3) "—" else load.take(3).joinToString(" / ") {
            String.format(Locale.US, "%.2f", it)
        }

    /** Uptime as "3 d 4 h 12 m", which is how somebody reads it. */
    fun uptime(millis: Long): String {
        val minutes = millis / 60_000
        val days = minutes / (60 * 24)
        val hours = minutes % (60 * 24) / 60
        val mins = minutes % 60
        return buildString {
            if (days > 0) append("$days d ")
            if (days > 0 || hours > 0) append("$hours h ")
            append("$mins m")
        }
    }

    /** Megabytes as gigabytes, for the figures that read better that way. */
    fun gigabytes(mb: Int?): String =
        if (mb == null) "—" else String.format(Locale.US, "%.1f GB", mb / 1024.0)

    /** How full something is, as a percentage, or null when the whole is unknown. */
    fun percent(part: Int?, whole: Int?): Int? {
        if (part == null || whole == null || whole <= 0) return null
        return ((part.toLong() * 100) / whole).toInt().coerceIn(0, 100)
    }

    /** Volts from millivolts. */
    fun volts(mv: Int?): String =
        if (mv == null) "—" else String.format(Locale.US, "%.3f V", mv / 1000.0)

    /**
     * Milliamps from microamps, with the sign kept: negative is discharging.
     *
     * One decimal, because the readings that matter are small ones - an idle phone on the charger
     * draws a milliamp or three, and rounding those to whole numbers turned them into zero.
     */
    fun amps(ua: Int?): String =
        if (ua == null) "—" else String.format(Locale.US, "%.1f mA", ua / 1000.0)

    /** Degrees, one decimal. */
    fun celsius(t: Double?): String =
        if (t == null) "—" else String.format(Locale.US, "%.1f °C", t)

    /**
     * A thermal zone's name as a label: the kernel writes them lowercase and hyphenated, and
     * `gpuss-0` reads better as `GPUSS-0`.
     */
    fun thermalLabel(name: String): String = name.uppercase(Locale.US)

    /** A process's share of the CPU, one decimal. */
    fun percentText(percent: Double): String =
        String.format(Locale.US, "%.1f%%", percent)

    /** The battery's status, as words. */
    fun statusText(status: Int?): String = when (status) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
        BatteryManager.BATTERY_STATUS_FULL -> "Full"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
        else -> "—"
    }

    /** The platform's health flag, which is a verdict rather than a number. */
    fun healthText(health: Int?): String = when (health) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheating"
        BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
        BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Failure"
        else -> "—"
    }

    /** Where the charge is coming from, or none. */
    fun plugText(plugged: Int?): String = when (plugged) {
        BatteryManager.BATTERY_PLUGGED_AC -> "AC"
        BatteryManager.BATTERY_PLUGGED_USB -> "USB"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
        else -> "Not plugged in"
    }

    // ---- and Shizuku itself -------------------------------------------------------

    /**
     * The app's own state, which is the part no battery app has: what the manager is doing, how
     * its server is running and whether the hiding lists are holding anything.
     */
    data class ShizukuState(
        val running: Boolean,
        val uid: Int?,
        val version: Int?,
        val startMethod: String,
        val transport: String,
        val watchdog: Boolean,
        val hiddenFor: String?,
        val heldSignals: List<String>
    )

    fun shizuku(): ShizukuState {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val version = runCatching { Shizuku.getVersion() }.getOrNull()

        return ShizukuState(
            running = running,
            uid = if (running) runCatching { Shizuku.getUid() }.getOrNull() else null,
            version = version,
            startMethod = when (ShizukuSettings.getRunningStartMethod()) {
                ShizukuSettings.StartMethod.WIRELESS -> "Wireless debugging"
                // A method of its own and not a variant of the one above: it brings up a
                // local-only hotspot rather than using a network there is one of.
                ShizukuSettings.StartMethod.WIRELESS_NO_NETWORK ->
                    "Wireless debugging, no network"

                ShizukuSettings.StartMethod.USB -> "USB debugging"
                ShizukuSettings.StartMethod.SYSTEM -> "System"
                ShizukuSettings.StartMethod.ROOT -> "Root"
                else -> "Not started by this app"
            },
            transport = when (ShizukuSettings.getLastAdbTransport()) {
                ShizukuSettings.ADB_TRANSPORT_TCP -> "ADB port"
                ShizukuSettings.ADB_TRANSPORT_TLS -> "Wireless debugging"
                else -> "—"
            },
            watchdog = ShizukuSettings.getWatchdog(),
            hiddenFor = Hiding.foregroundPackage(),
            heldSignals = Signal.entries
                .filter { Hiding.isSignalEnabled(it) && Hiding.appsFor(it).isNotEmpty() }
                .map { it.name }
        )
    }
}
