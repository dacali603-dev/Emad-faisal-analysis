package com.example.calltracker

import android.Manifest
import android.app.DatePickerDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val inactiveDaysThreshold = 7L
    private val archivePrefsName = "call_tracker_archive_prefs"
    private val archiveKey = "tracked_calls_json"

    private enum class FilterMode {
        ALL_INACTIVE,
        DAY_OF_WEEK,
        SPECIFIC_DATE
    }

    private var currentFilterMode = FilterMode.ALL_INACTIVE
    private var selectedCalendarDayOfWeek: Int? = null // Calendar.SATURDAY .. Calendar.FRIDAY
    private var selectedDayOfWeekLabel: String? = null
    private var selectedSpecificDateKey: String? = null // yyyy-MM-dd
    private var allTrackedEntries: List<TrackedEntry> = emptyList()

    private lateinit var tvFilterStatus: TextView
    private lateinit var lvCalls: ListView

    private val requiredPermissions = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            Toast.makeText(this, "تم تفعيل المتابعة بنجاح", Toast.LENGTH_SHORT).show()
            syncAndLoadData()
        } else {
            Toast.makeText(this, "التطبيق يحتاج الصلاحيات لقراءة سجل المكالمات", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        lvCalls = findViewById(R.id.lvCalls)
        setupFilterControlsAboveList()

        if (hasAllPermissions()) {
            syncAndLoadData()
        } else {
            checkAndRequestPermissions()
        }
    }

    /**
     * يضيف شريط أزرار لاختيار (كل المنقطعين / يوم من الأسبوع مثل السبت أو الأحد / تاريخ محدد)
     * دون الحاجة لتعديل ملف XML
     */
    private fun setupFilterControlsAboveList() {
        val parent = lvCalls.parent as? ViewGroup ?: return
        val indexInParent = parent.indexOfChild(lvCalls)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 8)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val btnAll = Button(this).apply {
            text = "المنقطعة"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 6
            }
            setOnClickListener {
                currentFilterMode = FilterMode.ALL_INACTIVE
                selectedCalendarDayOfWeek = null
                selectedDayOfWeekLabel = null
                selectedSpecificDateKey = null
                renderFilteredList()
            }
        }

        val btnWeekday = Button(this).apply {
            text = "يوم أسبوع"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
                marginEnd = 3
            }
            setOnClickListener { showWeekdayPickerDialog() }
        }

        val btnDate = Button(this).apply {
            text = "تاريخ محدد"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 6
            }
            setOnClickListener { showSpecificDatePickerDialog() }
        }

        btnRow.addView(btnAll)
        btnRow.addView(btnWeekday)
        btnRow.addView(btnDate)

        tvFilterStatus = TextView(this).apply {
            text = "عرض: المنقطعة منذ $inactiveDaysThreshold أيام فأكثر"
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(4, 6, 4, 4)
        }

        container.addView(btnRow)
        container.addView(tvFilterStatus)

        parent.addView(container, indexInParent)
    }

    private fun showWeekdayPickerDialog() {
        val days = arrayOf(
            "السبت" to Calendar.SATURDAY,
            "الأحد" to Calendar.SUNDAY,
            "الإثنين" to Calendar.MONDAY,
            "الثلاثاء" to Calendar.TUESDAY,
            "الأربعاء" to Calendar.WEDNESDAY,
            "الخميس" to Calendar.THURSDAY,
            "الجمعة" to Calendar.FRIDAY
        )
        val labels = days.map { it.first }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("اختر يومًا من الأسبوع")
            .setItems(labels) { _, which ->
                val (label, calDay) = days[which]
                currentFilterMode = FilterMode.DAY_OF_WEEK
                selectedDayOfWeekLabel = label
                selectedCalendarDayOfWeek = calDay
                selectedSpecificDateKey = null
                renderFilteredList()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showSpecificDatePickerDialog() {
        val cal = Calendar.getInstance()
        DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val picked = Calendar.getInstance().apply {
                    set(Calendar.YEAR, year)
                    set(Calendar.MONTH, month)
                    set(Calendar.DAY_OF_MONTH, dayOfMonth)
                }
                currentFilterMode = FilterMode.SPECIFIC_DATE
                selectedCalendarDayOfWeek = null
                selectedDayOfWeekLabel = null
                selectedSpecificDateKey = formatDateKey(picked.timeInMillis)
                renderFilteredList()
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun checkAndRequestPermissions() {
        val missingPermissions = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }
    }

    private data class TrackedEntry(
        val phoneNumber: String,
        val name: String?,
        val callTypeLabel: String,
        val statusCode: String,
        val lastTimestamp: Long,
        val daysAgo: Long
    )

    private fun normalizePhoneKey(raw: String): String {
        val digitsOnly = raw.replace(Regex("[^0-9]"), "")
        return if (digitsOnly.length > 9) digitsOnly.takeLast(9) else digitsOnly
    }

    private fun formatDateKey(timestamp: Long): String {
        return try {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            sdf.format(Date(timestamp))
        } catch (_: Exception) {
            ""
        }
    }

    private fun formatArabicDayAndDate(timestamp: Long): String {
        return try {
            val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
            val dayName = when (cal.get(Calendar.DAY_OF_WEEK)) {
                Calendar.SATURDAY -> "السبت"
                Calendar.SUNDAY -> "الأحد"
                Calendar.MONDAY -> "الإثنين"
                Calendar.TUESDAY -> "الثلاثاء"
                Calendar.WEDNESDAY -> "الأربعاء"
                Calendar.THURSDAY -> "الخميس"
                Calendar.FRIDAY -> "الجمعة"
                else -> ""
            }
            val dateStr = formatDateKey(timestamp)
            if (dayName.isNotBlank()) "$dayName $dateStr" else dateStr
        } catch (_: Exception) {
            formatDateKey(timestamp)
        }
    }

    private fun loadArchiveMap(): MutableMap<String, TrackedEntry> {
        val map = mutableMapOf<String, TrackedEntry>()
        try {
            val prefs = getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE)
            val rawJson = prefs.getString(archiveKey, null) ?: return map
            val root = JSONObject(rawJson)
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val phone = obj.optString("phoneNumber", "")
                val ts = obj.optLong("lastTimestamp", 0L)
                if (phone.isBlank() || ts <= 0L) continue
                val name = obj.optString("name", "").takeIf { it.isNotBlank() }
                val label = obj.optString("callTypeLabel", "مكالمة").ifBlank { "مكالمة" }
                val code = obj.optString("statusCode", "UNREACHED").ifBlank { "UNREACHED" }
                map[k] = TrackedEntry(phone, name, label, code, ts, 0L)
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في قراءة الأرشيف المحلي", e)
        }
        return map
    }

    private fun saveArchiveMap(map: Map<String, TrackedEntry>) {
        try {
            val root = JSONObject()
            for ((k, entry) in map) {
                val obj = JSONObject().apply {
                    put("phoneNumber", entry.phoneNumber)
                    put("name", entry.name ?: "")
                    put("callTypeLabel", entry.callTypeLabel)
                    put("statusCode", entry.statusCode)
                    put("lastTimestamp", entry.lastTimestamp)
                }
                root.put(k, obj)
            }
            getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE)
                .edit()
                .putString(archiveKey, root.toString())
                .apply()
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في حفظ الأرشيف المحلي", e)
        }
    }

    private fun syncAndLoadData() {
        lifecycleScope.launch {
            try {
                val allEntries = withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    val dao = try {
                        AppDatabase.getInstance(this@MainActivity).followUpDao()
                    } catch (e: Exception) {
                        Log.e("CallTracker", "خطأ في تهيئة قاعدة البيانات", e)
                        null
                    }

                    // 1) تحميل الأرشيف الطويل المدى (يتجاوز حد 13 يومًا في سجل النظام)
                    val mergedByKey = loadArchiveMap()

                    // 2) قراءة أحدث عملية تواصل لكل رقم من سجل الهاتف (صادرة، واردة، مفقودة)
                    val latestFromSystem = scanLatestFromSystemLog()

                    for ((key, sysEntry) in latestFromSystem) {
                        val existing = mergedByKey[key]
                        // نعتمد دائمًا الأحدث زمنيًا؛ فإذا جاءت واردة بعد صادرة أو صادرة بعد واردة يُحدّث التاريخ والنوع
                        val newestEntry = if (existing == null || sysEntry.lastTimestamp >= existing.lastTimestamp) {
                            sysEntry.copy(name = sysEntry.name ?: existing?.name)
                        } else {
                            existing.copy(name = existing.name ?: sysEntry.name)
                        }

                        mergedByKey[key] = newestEntry

                        try {
                            dao?.upsertContact(
                                FollowUpContact(
                                    phoneNumber = newestEntry.phoneNumber,
                                    name = newestEntry.name,
                                    status = newestEntry.statusCode,
                                    lastCallTimestamp = newestEntry.lastTimestamp
                                )
                            )
                        } catch (e: Exception) {
                            Log.e("CallTracker", "تعذر حفظ ${newestEntry.phoneNumber} في Room", e)
                        }
                    }

                    for ((key, entry) in mergedByKey.toMap()) {
                        if (entry.name.isNullOrBlank()) {
                            val resolved = lookupContactNameSafe(entry.phoneNumber)
                            if (!resolved.isNullOrBlank()) {
                                mergedByKey[key] = entry.copy(name = resolved)
                            }
                        }
                    }

                    saveArchiveMap(mergedByKey)

                    mergedByKey.values.map { entry ->
                        val days = TimeUnit.MILLISECONDS.toDays((now - entry.lastTimestamp).coerceAtLeast(0L))
                        entry.copy(daysAgo = days)
                    }.sortedByDescending { it.lastTimestamp }
                }

                allTrackedEntries = allEntries
                renderFilteredList()
            } catch (e: Exception) {
                Log.e("CallTracker", "خطأ أثناء تحميل البيانات", e)
                Toast.makeText(this@MainActivity, "حدث خطأ أثناء تحديث السجل", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderFilteredList() {
        val displayed: List<TrackedEntry> = when (currentFilterMode) {
            FilterMode.ALL_INACTIVE -> {
                tvFilterStatus.text = "عرض: المنقطعة منذ $inactiveDaysThreshold أيام فأكثر (شطب من تواصل مؤخرًا)"
                allTrackedEntries
                    .filter { it.daysAgo >= inactiveDaysThreshold }
                    .sortedByDescending { it.daysAgo }
            }

            FilterMode.DAY_OF_WEEK -> {
                val targetDay = selectedCalendarDayOfWeek
                val label = selectedDayOfWeekLabel ?: ""
                tvFilterStatus.text = "عرض: مكالمات يوم $label"
                allTrackedEntries.filter { entry ->
                    if (targetDay == null) false
                    else {
                        val cal = Calendar.getInstance().apply { timeInMillis = entry.lastTimestamp }
                        cal.get(Calendar.DAY_OF_WEEK) == targetDay
                    }
                }
            }

            FilterMode.SPECIFIC_DATE -> {
                val dateKey = selectedSpecificDateKey.orEmpty()
                tvFilterStatus.text = "عرض: مكالمات تاريخ $dateKey"
                allTrackedEntries.filter { entry ->
                    formatDateKey(entry.lastTimestamp) == dateKey
                }
            }
        }

        val rows = if (displayed.isEmpty()) {
            listOf("لا توجد سجلات مطابقة للاختيار الحالي.")
        } else {
            displayed.map { item ->
                val title = item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber
                val whenText = formatArabicDayAndDate(item.lastTimestamp)
                "$title (${item.callTypeLabel}) • آخر اتصال: منذ ${item.daysAgo} يوم ($whenText)\n${item.phoneNumber}"
            }
        }

        lvCalls.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            rows
        )

        if (displayed.isNotEmpty()) {
            lvCalls.setOnItemClickListener { _, _, position, _ ->
                if (position in displayed.indices) {
                    showActionDialog(displayed[position])
                }
            }
        } else {
            lvCalls.setOnItemClickListener(null)
        }
    }

    private fun scanLatestFromSystemLog(): Map<String, TrackedEntry> {
        val map = mutableMapOf<String, TrackedEntry>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return map
        }

        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE
        )

        try {
            contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
                val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)

                // لأن الترتيب DESC فالأول لكل رقم هو أحدث عملية تواصل فعلية
                while (cursor.moveToNext()) {
                    val rawNum = if (numIdx >= 0) cursor.getString(numIdx) else null
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    if (rawNum.isNullOrBlank() || date <= 0L) continue

                    val cleanNum = rawNum.trim().replace(Regex("\\s+"), "")
                    val key = normalizePhoneKey(cleanNum)
                    if (key.isBlank() || map.containsKey(key)) continue

                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else -1
                    val (label, code) = when (type) {
                        CallLog.Calls.OUTGOING_TYPE -> "صادرة" to "OUTGOING_OLD"
                        CallLog.Calls.INCOMING_TYPE -> "مستلمة" to "INCOMING_OLD"
                        CallLog.Calls.MISSED_TYPE -> "مفقودة" to "MISSED"
                        else -> "مكالمة" to "UNREACHED"
                    }

                    val cachedName = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val resolvedName = cachedName?.takeIf { it.isNotBlank() }
                        ?: lookupContactNameSafe(cleanNum)

                    map[key] = TrackedEntry(
                        phoneNumber = cleanNum,
                        name = resolvedName,
                        callTypeLabel = label,
                        statusCode = code,
                        lastTimestamp = date,
                        daysAgo = 0L
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ أثناء قراءة CallLog", e)
        }

        return map
    }

    private fun lookupContactNameSafe(phoneNumber: String): String? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        return try {
            val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon()
                .appendPath(phoneNumber)
                .build()
            contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showActionDialog(item: TrackedEntry) {
        val displayName = item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber
        val whenText = formatArabicDayAndDate(item.lastTimestamp)
        val contact = FollowUpContact(
            phoneNumber = item.phoneNumber,
            name = item.name,
            status = item.statusCode,
            lastCallTimestamp = item.lastTimestamp
        )

        AlertDialog.Builder(this)
            .setTitle(displayName)
            .setMessage("آخر عملية تواصل: ${item.callTypeLabel}\nالتاريخ واليوم: $whenText (منذ ${item.daysAgo} يوم)\nالرقم: ${item.phoneNumber}")
            .setPositiveButton("اتصال") { _, _ ->
                onCallClick(contact)
            }
            .setNegativeButton("واتساب") { _, _ ->
                onWhatsAppClick(contact)
            }
            .setNeutralButton("إغلاق", null)
            .show()
    }

    fun onCallClick(contact: FollowUpContact) {
        ActionHelper.dialNumber(this, contact.phoneNumber)
    }

    fun onWhatsAppClick(contact: FollowUpContact) {
        val namePart = contact.name?.takeIf { it.isNotBlank() } ?: ""
        val message = "مرحباً $namePart، حاولت الاتصال بك بخصوص المتابعة."
        ActionHelper.openWhatsApp(this, contact.phoneNumber, message)
    }
}
