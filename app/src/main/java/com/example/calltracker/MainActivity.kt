package com.example.calltracker

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.text.Editable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val inactiveDaysThreshold = 6L
    private val archiveSplitDays = 120L

    private val archivePrefsName = "call_tracker_archive_prefs"
    private val archiveKey = "tracked_calls_json"
    private val remindersPrefsName = "call_tracker_reminders_prefs"
    private val remindersKey = "reminders_json"
    private val ignoredPrefsName = "call_tracker_ignored_prefs"
    private val ignoredKey = "ignored_phones_json"
    private val permanentIgnoredKey = "permanently_ignored_phones_json"
    private val settingsPrefsName = "call_tracker_settings_prefs"
    private val darkModeKey = "is_dark_mode"
    private val backupFileName = "call_tracker_backup.json"

    private enum class FilterMode {
        ALL_INACTIVE,
        DAY_OF_WEEK,
        SPECIFIC_DATE,
        OLD_ARCHIVE_120_PLUS,
        DAYS_BETWEEN,
        DATE_RANGE,
        NOTES_ONLY,
        REMINDERS_LIST
    }

    private enum class SortMode(val label: String) {
        MOST_CONTACTED("الأكثر تواصلًا"),
        NEWEST_DATE("الأحدث تاريخًا"),
        LONGEST_INACTIVE("الأطول انقطاعًا")
    }

    private enum class RepeatMode(val label: String) {
        NONE("مرة واحدة"),
        DAILY("يومي"),
        WEEKLY("أسبوعي")
    }

    private data class FollowUpReminder(
        val phoneKey: String,
        val phoneNumber: String,
        val name: String?,
        val dueTimestamp: Long,
        val repeatMode: RepeatMode = RepeatMode.NONE
    )

    private var currentFilterMode = FilterMode.ALL_INACTIVE
    private var currentSortMode = SortMode.LONGEST_INACTIVE
    private var selectedCalendarDayOfWeek: Int? = null
    private var selectedDayOfWeekLabel: String? = null
    private var selectedSpecificDateKey: String? = null

    private var minDaysFilter: Long? = null
    private var maxDaysFilter: Long? = null
    private var startDateMillisFilter: Long? = null
    private var endDateMillisFilter: Long? = null

    private var searchQuery: String = ""
    private var allTrackedEntries: List<TrackedEntry> = emptyList()
    private var remindersMap: MutableMap<String, FollowUpReminder> = mutableMapOf()
    private var ignoredPhonesSet: MutableSet<String> = mutableSetOf()
    private var permanentlyIgnoredPhonesSet: MutableSet<String> = mutableSetOf()
    private var contactsNameByKey: Map<String, String> = emptyMap()

    private var isDarkMode = false

    private lateinit var rootLayout: ViewGroup
    private lateinit var etSearch: EditText
    private lateinit var tvFilterStatus: TextView
    private lateinit var lvCalls: ListView
    private lateinit var btnAll: Button
    private lateinit var btnWeekday: Button
    private lateinit var btnSort: Button
    private lateinit var btnReminders: Button
    private lateinit var btnTheme: Button
    private lateinit var btnOldArchive: Button
    private lateinit var btnNotes: Button
    private lateinit var btnBackup: Button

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

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importBackupFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        isDarkMode = getSharedPreferences(settingsPrefsName, Context.MODE_PRIVATE)
            .getBoolean(darkModeKey, false)

        remindersMap = loadRemindersMap()
        val (tempIgnored, permIgnored) = loadIgnoredPhonesSets()
        ignoredPhonesSet = tempIgnored
        permanentlyIgnoredPhonesSet = permIgnored

        lvCalls = findViewById(R.id.lvCalls)
        rootLayout = (lvCalls.parent as? ViewGroup) ?: (findViewById(android.R.id.content) as ViewGroup)

        setupControlsAboveList()
        applyThemeColors()

        if (hasAllPermissions()) {
            syncAndLoadData()
        } else {
            checkAndRequestPermissions()
        }
    }

    private fun resetCustomFilters() {
        selectedCalendarDayOfWeek = null
        selectedDayOfWeekLabel = null
        selectedSpecificDateKey = null
        minDaysFilter = null
        maxDaysFilter = null
        startDateMillisFilter = null
        endDateMillisFilter = null
    }

    private fun setupControlsAboveList() {
        val parent = lvCalls.parent as? ViewGroup ?: return
        val indexInParent = parent.indexOfChild(lvCalls)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 8)
        }

        etSearch = EditText(this).apply {
            hint = "بحث بالاسم أو الرقم أو الملاحظة..."
            textSize = 14f
            setPadding(20, 14, 20, 14)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    renderFilteredList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 0)
        }

        btnAll = Button(this).apply {
            text = "المنقطعة"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 3
            }
            setOnClickListener {
                resetCustomFilters()
                currentFilterMode = FilterMode.ALL_INACTIVE
                renderFilteredList()
            }
        }

        btnWeekday = Button(this).apply {
            text = "يوم أسبوع"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
                marginEnd = 3
            }
            setOnClickListener { showWeekdayPickerDialog() }
        }

        btnSort = Button(this).apply {
            text = "فرز"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
                marginEnd = 3
            }
            setOnClickListener { showSortAndFilterDialog() }
        }

        btnReminders = Button(this).apply {
            text = "التذكيرات"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
            }
            setOnClickListener {
                resetCustomFilters()
                currentFilterMode = FilterMode.REMINDERS_LIST
                renderFilteredList()
            }
        }

        row1.addView(btnAll)
        row1.addView(btnWeekday)
        row1.addView(btnSort)
        row1.addView(btnReminders)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 0)
        }

        btnTheme = Button(this).apply {
            text = if (isDarkMode) "نهاري" else "داكن"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 3
            }
            setOnClickListener {
                isDarkMode = !isDarkMode
                getSharedPreferences(settingsPrefsName, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(darkModeKey, isDarkMode)
                    .apply()
                btnTheme.text = if (isDarkMode) "نهاري" else "داكن"
                applyThemeColors()
                renderFilteredList()
            }
        }

        btnOldArchive = Button(this).apply {
            text = "+120ي"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
                marginEnd = 3
            }
            setOnClickListener {
                resetCustomFilters()
                currentFilterMode = FilterMode.OLD_ARCHIVE_120_PLUS
                renderFilteredList()
            }
        }

        btnNotes = Button(this).apply {
            text = "الملاحظات"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
                marginEnd = 3
            }
            setOnClickListener {
                resetCustomFilters()
                currentFilterMode = FilterMode.NOTES_ONLY
                renderFilteredList()
            }
        }

        btnBackup = Button(this).apply {
            text = "نسخ/شطب"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
            }
            setOnClickListener { showBackupAndIgnoredMenu() }
        }

        row2.addView(btnTheme)
        row2.addView(btnOldArchive)
        row2.addView(btnNotes)
        row2.addView(btnBackup)

        tvFilterStatus = TextView(this).apply {
            text = "عرض: المنقطعة منذ $inactiveDaysThreshold أيام"
            textSize = 13f
            setPadding(4, 8, 4, 4)
        }

        container.addView(etSearch)
        container.addView(row1)
        container.addView(row2)
        container.addView(tvFilterStatus)

        parent.addView(container, indexInParent)
    }

    private fun applyThemeColors() {
        val bgColor = if (isDarkMode) Color.parseColor("#121212") else Color.parseColor("#FFFFFF")
        val subTextColor = if (isDarkMode) Color.parseColor("#B0B0B0") else Color.parseColor("#555555")
        val btnBg = if (isDarkMode) Color.parseColor("#242424") else Color.parseColor("#E8ECEF")
        val btnText = if (isDarkMode) Color.parseColor("#FFFFFF") else Color.parseColor("#111111")
        val inputBg = if (isDarkMode) Color.parseColor("#1E1E1E") else Color.parseColor("#F5F7F9")
        val inputText = if (isDarkMode) Color.parseColor("#FFFFFF") else Color.parseColor("#111111")
        val hintText = if (isDarkMode) Color.parseColor("#888888") else Color.parseColor("#777777")

        rootLayout.setBackgroundColor(bgColor)
        lvCalls.setBackgroundColor(bgColor)
        tvFilterStatus.setTextColor(subTextColor)

        etSearch.setBackgroundColor(inputBg)
        etSearch.setTextColor(inputText)
        etSearch.setHintTextColor(hintText)

        for (btn in listOf(btnAll, btnWeekday, btnSort, btnTheme, btnOldArchive, btnNotes, btnBackup)) {
            btn.setBackgroundColor(btnBg)
            btn.setTextColor(btnText)
        }
        updateRemindersButtonBadge()
    }

    private fun showSortAndFilterDialog() {
        val options = arrayOf(
            "فرز: الأكثر تواصلًا (عدد المكالمات + الدقائق)",
            "فرز: الأحدث تاريخًا",
            "فرز: الأطول انقطاعًا",
            "فلترة: أيام بين فترة وفترة",
            "فلترة: من تاريخ إلى تاريخ",
            "فلترة: يوم واحد محدد"
        )
        AlertDialog.Builder(this)
            .setTitle("الفرز والفلترة")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        currentSortMode = SortMode.MOST_CONTACTED
                        renderFilteredList()
                    }
                    1 -> {
                        currentSortMode = SortMode.NEWEST_DATE
                        renderFilteredList()
                    }
                    2 -> {
                        currentSortMode = SortMode.LONGEST_INACTIVE
                        renderFilteredList()
                    }
                    3 -> showBetweenDaysDialog()
                    4 -> pickDateRangeStart()
                    5 -> showSpecificDatePickerDialog()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun loadIgnoredPhonesSets(): Pair<MutableSet<String>, MutableSet<String>> {
        val tempSet = mutableSetOf<String>()
        val permSet = mutableSetOf<String>()
        try {
            val prefs = getSharedPreferences(ignoredPrefsName, Context.MODE_PRIVATE)
            val rawTemp = prefs.getString(ignoredKey, null)
            if (!rawTemp.isNullOrBlank()) {
                val arr = JSONArray(rawTemp)
                for (i in 0 until arr.length()) {
                    val k = normalizePhoneKey(arr.optString(i, ""))
                    if (k.isNotBlank()) tempSet.add(k)
                }
            }
            val rawPerm = prefs.getString(permanentIgnoredKey, null)
            if (!rawPerm.isNullOrBlank()) {
                val arr = JSONArray(rawPerm)
                for (i in 0 until arr.length()) {
                    val k = normalizePhoneKey(arr.optString(i, ""))
                    if (k.isNotBlank()) permSet.add(k)
                }
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في تحميل الأرقام المشطوبة", e)
        }
        return tempSet to permSet
    }

    private fun saveIgnoredPhonesSets() {
        val tempArr = JSONArray().apply { ignoredPhonesSet.forEach { put(it) } }
        val permArr = JSONArray().apply { permanentlyIgnoredPhonesSet.forEach { put(it) } }
        getSharedPreferences(ignoredPrefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(ignoredKey, tempArr.toString())
            .putString(permanentIgnoredKey, permArr.toString())
            .apply()
    }

    private fun isPhoneIgnored(key: String): Boolean =
        key in ignoredPhonesSet || key in permanentlyIgnoredPhonesSet

    private fun ignorePhoneNumberTemporarily(phoneNumber: String) {
        val key = normalizePhoneKey(phoneNumber)
        if (key.isBlank()) return
        ignoredPhonesSet.add(key)
        saveIgnoredPhonesSets()
        Toast.makeText(this, "تم شطب الرقم مؤقتًا", Toast.LENGTH_SHORT).show()
        renderFilteredList()
    }

    private fun ignorePhoneNumberPermanently(item: TrackedEntry) {
        val display = item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber
        AlertDialog.Builder(this)
            .setTitle("شطب نهائي")
            .setMessage("هل تريد شطب ($display) نهائيًا وحذف سجله وتذكيره من التطبيق؟ لا يمكن استعادته من القائمة.")
            .setPositiveButton("شطب نهائي") { _, _ ->
                val key = normalizePhoneKey(item.phoneNumber)
                if (key.isBlank()) return@setPositiveButton
                permanentlyIgnoredPhonesSet.add(key)
                ignoredPhonesSet.remove(key)
                remindersMap.remove(key)
                saveIgnoredPhonesSets()
                saveRemindersMap()
                updateRemindersButtonBadge()

                lifecycleScope.launch(Dispatchers.IO) {
                    val map = loadArchiveMap()
                    map.remove(key)
                    saveArchiveMap(map)
                    try {
                        val dao = AppDatabase.getInstance(this@MainActivity).followUpDao()
                        dao.upsertContact(
                            FollowUpContact(
                                phoneNumber = item.phoneNumber,
                                name = item.name,
                                status = "DELETED_PERMANENT",
                                lastCallTimestamp = 0L
                            )
                        )
                    } catch (_: Exception) {}
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "تم الشطب النهائي", Toast.LENGTH_SHORT).show()
                        syncAndLoadData()
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showIgnoredPhonesDialog() {
        val items = ignoredPhonesSet.toList().sorted()
        if (items.isEmpty()) {
            Toast.makeText(this, "لا توجد أرقام مشطوبة مؤقتًا (المشطوبة نهائيًا لا تُستعاد)", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("الأرقام المشطوبة مؤقتًا (${items.size}) - اضغط للاستعادة")
            .setItems(items.toTypedArray()) { _, which ->
                val key = items[which]
                ignoredPhonesSet.remove(key)
                saveIgnoredPhonesSets()
                Toast.makeText(this, "تمت استعادة الرقم", Toast.LENGTH_SHORT).show()
                syncAndLoadData()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showBackupAndIgnoredMenu() {
        val options = arrayOf(
            "حفظ نسخة احتياطية في التنزيلات",
            "استيراد نسخة احتياطية",
            "عرض الأرقام المشطوبة مؤقتًا (${ignoredPhonesSet.size})",
            "عدد المشطوبة نهائيًا: ${permanentlyIgnoredPhonesSet.size}"
        )
        AlertDialog.Builder(this)
            .setTitle("النسخ الاحتياطي والأرقام المشطوبة")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> exportBackupToDownloads()
                    1 -> importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    2 -> showIgnoredPhonesDialog()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun endOfTodayMillis(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 23)
        set(Calendar.MINUTE, 59)
        set(Calendar.SECOND, 59)
        set(Calendar.MILLISECOND, 999)
    }.timeInMillis

    private fun getDueOrTodayReminders(): List<FollowUpReminder> {
        val endOfToday = endOfTodayMillis()
        return remindersMap.values
            .filter { !isPhoneIgnored(it.phoneKey) && it.dueTimestamp <= endOfToday }
            .sortedBy { it.dueTimestamp }
    }

    private fun updateRemindersButtonBadge() {
        val now = System.currentTimeMillis()
        val dueTodayOrOverdue = getDueOrTodayReminders()
        val overdueCount = dueTodayOrOverdue.count { it.dueTimestamp <= now }

        if (overdueCount > 0) {
            btnReminders.text = "تذكير ($overdueCount)"
            btnReminders.setBackgroundColor(Color.parseColor("#C62828"))
            btnReminders.setTextColor(Color.WHITE)
        } else {
            val btnBg = if (isDarkMode) Color.parseColor("#242424") else Color.parseColor("#E8ECEF")
            val btnText = if (isDarkMode) Color.parseColor("#FFFFFF") else Color.parseColor("#111111")
            btnReminders.text = if (dueTodayOrOverdue.isNotEmpty()) "تذكير (${dueTodayOrOverdue.size})" else "التذكيرات"
            btnReminders.setBackgroundColor(btnBg)
            btnReminders.setTextColor(btnText)
        }
    }

    private fun loadRemindersMap(): MutableMap<String, FollowUpReminder> {
        val map = mutableMapOf<String, FollowUpReminder>()
        try {
            val raw = getSharedPreferences(remindersPrefsName, Context.MODE_PRIVATE)
                .getString(remindersKey, null) ?: return map
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val phone = obj.optString("phoneNumber", "")
                val due = obj.optLong("dueTimestamp", 0L)
                if (phone.isBlank() || due <= 0L) continue
                val name = obj.optString("name", "").takeIf { it.isNotBlank() }
                val repeatName = obj.optString("repeatMode", RepeatMode.NONE.name)
                val repeat = RepeatMode.entries.firstOrNull { it.name == repeatName } ?: RepeatMode.NONE
                map[k] = FollowUpReminder(k, phone, name, due, repeat)
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في تحميل التذكيرات", e)
        }
        return map
    }

    private fun saveRemindersMap() {
        try {
            val root = JSONObject()
            for ((k, r) in remindersMap) {
                root.put(k, JSONObject().apply {
                    put("phoneNumber", r.phoneNumber)
                    put("name", r.name ?: "")
                    put("dueTimestamp", r.dueTimestamp)
                    put("repeatMode", r.repeatMode.name)
                })
            }
            getSharedPreferences(remindersPrefsName, Context.MODE_PRIVATE)
                .edit().putString(remindersKey, root.toString()).apply()
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في حفظ التذكيرات", e)
        }
    }

    private fun showScheduleReminderDialog(item: TrackedEntry) {
        val cal = Calendar.getInstance()
        val displayName = resolveDisplayName(item)
        val dayOptions = arrayOf(
            "اليوم", "غدًا", "السبت القادم", "الأحد القادم",
            "الإثنين القادم", "الثلاثاء القادم", "الأربعاء القادم",
            "الخميس القادم", "الجمعة القادم"
        )
        var chosenDayOffset = 0
        var chosenTargetCalDay: Int? = null

        AlertDialog.Builder(this)
            .setTitle("تذكير لـ: $displayName")
            .setSingleChoiceItems(dayOptions, 0) { _, which ->
                chosenDayOffset = 0
                chosenTargetCalDay = when (which) {
                    0 -> null
                    1 -> { chosenDayOffset = 1; null }
                    2 -> Calendar.SATURDAY
                    3 -> Calendar.SUNDAY
                    4 -> Calendar.MONDAY
                    5 -> Calendar.TUESDAY
                    6 -> Calendar.WEDNESDAY
                    7 -> Calendar.THURSDAY
                    8 -> Calendar.FRIDAY
                    else -> null
                }
            }
            .setPositiveButton("اختيار الوقت") { _, _ ->
                TimePickerDialog(this, { _, hourOfDay, minute ->
                    val dueCal = Calendar.getInstance().apply {
                        if (chosenTargetCalDay != null) {
                            while (get(Calendar.DAY_OF_WEEK) != chosenTargetCalDay) {
                                add(Calendar.DAY_OF_YEAR, 1)
                            }
                        } else {
                            add(Calendar.DAY_OF_YEAR, chosenDayOffset)
                        }
                        set(Calendar.HOUR_OF_DAY, hourOfDay)
                        set(Calendar.MINUTE, minute)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    showRepeatModeDialog(item, dueCal.timeInMillis)
                }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false).show()
            }
            .setNeutralButton("إلغاء التذكير") { _, _ ->
                val key = normalizePhoneKey(item.phoneNumber)
                if (remindersMap.remove(key) != null) {
                    saveRemindersMap()
                    updateRemindersButtonBadge()
                    renderFilteredList()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showRepeatModeDialog(item: TrackedEntry, dueTimestamp: Long) {
        val modes = RepeatMode.entries.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("تكرار التذكير")
            .setItems(modes) { _, which ->
                val repeat = RepeatMode.entries[which]
                val key = normalizePhoneKey(item.phoneNumber)
                remindersMap[key] = FollowUpReminder(key, item.phoneNumber, resolveDisplayName(item), dueTimestamp, repeat)
                saveRemindersMap()
                updateRemindersButtonBadge()
                Toast.makeText(this, "تم حفظ التذكير", Toast.LENGTH_SHORT).show()
                renderFilteredList()
            }
            .show()
    }

    private fun exportBackupToDownloads() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val prefs = getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE)
                val rawJson = prefs.getString(archiveKey, null)
                val dataMap = loadArchiveMap()
                val root = JSONObject().apply {
                    put("exportedAt", System.currentTimeMillis())
                    put("recordsCount", dataMap.size)
                    put("ignored", JSONArray(ignoredPhonesSet.toList()))
                    put("permanentIgnored", JSONArray(permanentlyIgnoredPhonesSet.toList()))
                    put("records", if (!rawJson.isNullOrBlank()) JSONObject(rawJson) else JSONObject())
                }
                val jsonBytes = root.toString(2).toByteArray(Charsets.UTF_8)

                val savedLocation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, backupFileName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/json")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("تعذر إنشاء ملف")
                    contentResolver.openOutputStream(uri)?.use { it.write(jsonBytes) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    "التنزيلات/$backupFileName"
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, backupFileName)
                    FileOutputStream(file).use { it.write(jsonBytes) }
                    file.absolutePath
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "تم الحفظ في: $savedLocation", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Log.e("CallTracker", "خطأ في التصدير", e)
            }
        }
    }

    private fun importBackupFromUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val contentText = contentResolver.openInputStream(uri)?.use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
                } ?: return@launch

                val root = JSONObject(contentText)
                root.optJSONArray("ignored")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val k = normalizePhoneKey(arr.optString(i, ""))
                        if (k.isNotBlank() && k !in permanentlyIgnoredPhonesSet) ignoredPhonesSet.add(k)
                    }
                }
                root.optJSONArray("permanentIgnored")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val k = normalizePhoneKey(arr.optString(i, ""))
                        if (k.isNotBlank()) {
                            permanentlyIgnoredPhonesSet.add(k)
                            ignoredPhonesSet.remove(k)
                        }
                    }
                }
                saveIgnoredPhonesSets()

                val recordsObj = root.optJSONObject("records") ?: root
                val currentMap = loadArchiveMap()
                val keys = recordsObj.keys()
                while (keys.hasNext()) {
                    val rawKey = keys.next()
                    val obj = recordsObj.optJSONObject(rawKey) ?: continue
                    val phone = obj.optString("phoneNumber", "").trim()
                    val ts = obj.optLong("lastTimestamp", 0L)
                    if (phone.isBlank() || ts <= 0L) continue
                    val key = normalizePhoneKey(phone).ifBlank { rawKey }
                    if (isPhoneIgnored(key)) continue
                    val existing = currentMap[key]
                    currentMap[key] = TrackedEntry(
                        phoneNumber = phone,
                        name = obj.optString("name", "").takeIf { it.isNotBlank() } ?: existing?.name,
                        callTypeLabel = obj.optString("callTypeLabel", "مكالمة"),
                        callArrow = obj.optString("callArrow", "•"),
                        statusCode = obj.optString("statusCode", "UNREACHED"),
                        firstTimestamp = minOf(ts, existing?.firstTimestamp ?: ts),
                        lastTimestamp = maxOf(ts, existing?.lastTimestamp ?: ts),
                        callsCount = maxOf(obj.optInt("callsCount", 1), existing?.callsCount ?: 1),
                        totalDurationSeconds = maxOf(obj.optLong("totalDurationSeconds", 0L), existing?.totalDurationSeconds ?: 0L),
                        daysAgo = 0L,
                        note = obj.optString("note", "").ifBlank { existing?.note.orEmpty() }
                    )
                }
                saveArchiveMap(currentMap)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "تم الاستيراد بنجاح", Toast.LENGTH_SHORT).show()
                    syncAndLoadData()
                }
            } catch (e: Exception) {
                Log.e("CallTracker", "خطأ في الاستيراد", e)
            }
        }
    }

    private fun showBetweenDaysDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etFrom = EditText(this).apply {
            hint = "من يوم (مثال: 6)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val etTo = EditText(this).apply {
            hint = "إلى يوم (مثال: 30)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        box.addView(etFrom)
        box.addView(etTo)
        AlertDialog.Builder(this)
            .setTitle("الأيام بين فترة وفترة")
            .setView(box)
            .setPositiveButton("تطبيق") { _, _ ->
                val fromVal = etFrom.text.toString().trim().toLongOrNull()
                val toVal = etTo.text.toString().trim().toLongOrNull()
                if (fromVal != null && toVal != null && toVal >= fromVal) {
                    resetCustomFilters()
                    minDaysFilter = fromVal
                    maxDaysFilter = toVal
                    currentFilterMode = FilterMode.DAYS_BETWEEN
                    renderFilteredList()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun pickDateRangeStart() {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d ->
            val start = Calendar.getInstance().apply {
                set(y, m, d, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            pickDateRangeEnd(start)
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun pickDateRangeEnd(startMillis: Long) {
        val cal = Calendar.getInstance().apply { timeInMillis = startMillis }
        DatePickerDialog(this, { _, y, m, d ->
            val end = Calendar.getInstance().apply {
                set(y, m, d, 23, 59, 59)
                set(Calendar.MILLISECOND, 999)
            }.timeInMillis
            if (end >= startMillis) {
                resetCustomFilters()
                startDateMillisFilter = startMillis
                endDateMillisFilter = end
                currentFilterMode = FilterMode.DATE_RANGE
                renderFilteredList()
            }
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun dayLabelForCalendarDay(calDay: Int): String = when (calDay) {
        Calendar.SATURDAY -> "السبت"
        Calendar.SUNDAY -> "الأحد"
        Calendar.MONDAY -> "الإثنين"
        Calendar.TUESDAY -> "الثلاثاء"
        Calendar.WEDNESDAY -> "الأربعاء"
        Calendar.THURSDAY -> "الخميس"
        Calendar.FRIDAY -> "الجمعة"
        else -> "اليوم"
    }

    private fun showWeekdayPickerDialog() {
        val days = arrayOf(
            "السبت" to Calendar.SATURDAY, "الأحد" to Calendar.SUNDAY, "الإثنين" to Calendar.MONDAY,
            "الثلاثاء" to Calendar.TUESDAY, "الأربعاء" to Calendar.WEDNESDAY,
            "الخميس" to Calendar.THURSDAY, "الجمعة" to Calendar.FRIDAY
        )
        val labels = days.map { it.first }.toTypedArray()
        val todayCalDay = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
        val todayLabel = dayLabelForCalendarDay(todayCalDay)
        val defaultIndex = days.indexOfFirst { it.second == todayCalDay }.coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("يوم الأسبوع (الافتراضي: $todayLabel)")
            .setSingleChoiceItems(labels, defaultIndex) { dialog, which ->
                val (label, calDay) = days[which]
                resetCustomFilters()
                currentFilterMode = FilterMode.DAY_OF_WEEK
                selectedDayOfWeekLabel = label
                selectedCalendarDayOfWeek = calDay
                renderFilteredList()
                dialog.dismiss()
            }
            .setPositiveButton("تطبيق اليوم ($todayLabel)") { _, _ ->
                resetCustomFilters()
                currentFilterMode = FilterMode.DAY_OF_WEEK
                selectedDayOfWeekLabel = todayLabel
                selectedCalendarDayOfWeek = todayCalDay
                renderFilteredList()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showSpecificDatePickerDialog() {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d ->
            val picked = Calendar.getInstance().apply { set(y, m, d) }
            resetCustomFilters()
            currentFilterMode = FilterMode.SPECIFIC_DATE
            selectedSpecificDateKey = formatDateKey(picked.timeInMillis)
            renderFilteredList()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun hasAllPermissions(): Boolean = requiredPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkAndRequestPermissions() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    private data class TrackedEntry(
        val phoneNumber: String,
        val name: String?,
        val callTypeLabel: String,
        val callArrow: String,
        val statusCode: String,
        val firstTimestamp: Long,
        val lastTimestamp: Long,
        val callsCount: Int,
        val totalDurationSeconds: Long,
        val daysAgo: Long,
        val note: String = ""
    )

    private fun normalizePhoneKey(raw: String): String {
        var digits = raw.replace(Regex("[^0-9]"), "")
        if (digits.startsWith("00")) digits = digits.drop(2)
        for (prefix in listOf("967", "966", "971", "20")) {
            if (digits.startsWith(prefix) && digits.length - prefix.length >= 7) {
                digits = digits.drop(prefix.length)
                break
            }
        }
        return if (digits.length > 9) digits.takeLast(9) else digits
    }

    private fun resolveDisplayName(item: TrackedEntry): String {
        val key = normalizePhoneKey(item.phoneNumber)
        return contactsNameByKey[key]?.takeIf { it.isNotBlank() }
            ?: item.name?.takeIf { it.isNotBlank() && normalizePhoneKey(it) != key }
            ?: item.phoneNumber
    }

    private fun formatDateKey(timestamp: Long): String = try {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timestamp))
    } catch (_: Exception) { "" }

    private fun formatTimeOnly(timestamp: Long): String = try {
        SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(timestamp))
    } catch (_: Exception) { "" }

    private fun formatDayOnly(timestamp: Long): String = try {
        val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
        dayLabelForCalendarDay(cal.get(Calendar.DAY_OF_WEEK))
    } catch (_: Exception) { "" }

    private fun formatArabicDayDateAndTime(timestamp: Long): String = try {
        val dayName = formatDayOnly(timestamp)
        "$dayName ${formatDateKey(timestamp)} • ${formatTimeOnly(timestamp)}"
    } catch (_: Exception) { formatDateKey(timestamp) }

    private fun loadArchiveMap(): MutableMap<String, TrackedEntry> {
        val map = mutableMapOf<String, TrackedEntry>()
        try {
            val raw = getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE)
                .getString(archiveKey, null) ?: return map
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val phone = obj.optString("phoneNumber", "")
                val ts = obj.optLong("lastTimestamp", 0L)
                if (phone.isBlank() || ts <= 0L) continue
                val firstTs = obj.optLong("firstTimestamp", ts).let { if (it <= 0L) ts else it }
                map[k] = TrackedEntry(
                    phoneNumber = phone,
                    name = obj.optString("name", "").takeIf { it.isNotBlank() },
                    callTypeLabel = obj.optString("callTypeLabel", "مكالمة"),
                    callArrow = obj.optString("callArrow", "•"),
                    statusCode = obj.optString("statusCode", "UNREACHED"),
                    firstTimestamp = firstTs,
                    lastTimestamp = ts,
                    callsCount = obj.optInt("callsCount", 1).coerceAtLeast(1),
                    totalDurationSeconds = obj.optLong("totalDurationSeconds", 0L).coerceAtLeast(0L),
                    daysAgo = 0L,
                    note = obj.optString("note", "")
                )
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في قراءة الأرشيف", e)
        }
        return map
    }

    private fun saveArchiveMap(map: Map<String, TrackedEntry>) {
        try {
            val root = JSONObject()
            for ((k, e) in map) {
                root.put(k, JSONObject().apply {
                    put("phoneNumber", e.phoneNumber)
                    put("name", e.name ?: "")
                    put("callTypeLabel", e.callTypeLabel)
                    put("callArrow", e.callArrow)
                    put("statusCode", e.statusCode)
                    put("firstTimestamp", e.firstTimestamp)
                    put("lastTimestamp", e.lastTimestamp)
                    put("callsCount", e.callsCount)
                    put("totalDurationSeconds", e.totalDurationSeconds)
                    put("note", e.note)
                })
            }
            getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE)
                .edit().putString(archiveKey, root.toString()).apply()
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في حفظ الأرشيف", e)
        }
    }

    private fun updateNoteForNumber(phoneNumber: String, newNote: String) {
        val key = normalizePhoneKey(phoneNumber)
        if (key.isBlank()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val map = loadArchiveMap()
            val existing = map[key] ?: return@launch
            map[key] = existing.copy(note = newNote.trim())
            saveArchiveMap(map)
            withContext(Dispatchers.Main) { syncAndLoadData() }
        }
    }

    private fun reconcileRemindersWithCalls(mergedByKey: Map<String, TrackedEntry>) {
        var changed = false
        val toRemove = mutableListOf<String>()
        val toUpdate = mutableListOf<FollowUpReminder>()
        for ((key, r) in remindersMap) {
            val entry = mergedByKey[key] ?: continue
            if (entry.lastTimestamp >= r.dueTimestamp) {
                changed = true
                when (r.repeatMode) {
                    RepeatMode.NONE -> toRemove.add(key)
                    RepeatMode.DAILY -> toUpdate.add(r.copy(dueTimestamp = r.dueTimestamp + TimeUnit.DAYS.toMillis(1)))
                    RepeatMode.WEEKLY -> toUpdate.add(r.copy(dueTimestamp = r.dueTimestamp + TimeUnit.DAYS.toMillis(7)))
                }
            }
        }
        if (changed) {
            toRemove.forEach { remindersMap.remove(it) }
            toUpdate.forEach { remindersMap[it.phoneKey] = it }
            saveRemindersMap()
        }
    }

    private fun loadAllContactsNamesMap(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return map
        }
        try {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val num = if (numIdx >= 0) cursor.getString(numIdx) else null
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim() else null
                    if (num.isNullOrBlank() || name.isNullOrBlank()) continue
                    val key = normalizePhoneKey(num)
                    if (key.isNotBlank() && !map.containsKey(key)) {
                        map[key] = name
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في تحميل جهات الاتصال", e)
        }
        return map
    }

    private fun syncAndLoadData() {
        lifecycleScope.launch {
            try {
                val allEntries = withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    contactsNameByKey = loadAllContactsNamesMap()

                    val dao = try {
                        AppDatabase.getInstance(this@MainActivity).followUpDao()
                    } catch (_: Exception) { null }

                    val mergedByKey = loadArchiveMap()
                    val latestFromSystem = scanLatestFromSystemLog(mergedByKey)

                    for ((key, sysEntry) in latestFromSystem) {
                        if (isPhoneIgnored(key)) continue
                        val existing = mergedByKey[key]
                        val resolvedName = contactsNameByKey[key]
                            ?: sysEntry.name
                            ?: existing?.name

                        val newestEntry = if (existing == null || sysEntry.lastTimestamp >= existing.lastTimestamp) {
                            sysEntry.copy(
                                name = resolvedName,
                                firstTimestamp = minOf(sysEntry.firstTimestamp, existing?.firstTimestamp ?: sysEntry.firstTimestamp),
                                callsCount = maxOf(sysEntry.callsCount, existing?.callsCount ?: 0),
                                totalDurationSeconds = maxOf(sysEntry.totalDurationSeconds, existing?.totalDurationSeconds ?: 0L),
                                note = existing?.note.orEmpty()
                            )
                        } else {
                            existing.copy(name = resolvedName)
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
                        } catch (_: Exception) {}
                    }

                    // تحديث الأسماء المحفوظة في الأرشيف إذا أصبحت معروفة في جهات الاتصال
                    for ((key, entry) in mergedByKey.toMap()) {
                        val contactName = contactsNameByKey[key]
                        if (!contactName.isNullOrBlank() && entry.name != contactName) {
                            mergedByKey[key] = entry.copy(name = contactName)
                        }
                    }

                    saveArchiveMap(mergedByKey)
                    reconcileRemindersWithCalls(mergedByKey)

                    mergedByKey.values
                        .filter { !isPhoneIgnored(normalizePhoneKey(it.phoneNumber)) }
                        .map { entry ->
                            val days = TimeUnit.MILLISECONDS.toDays((now - entry.lastTimestamp).coerceAtLeast(0L))
                            val resolved = contactsNameByKey[normalizePhoneKey(entry.phoneNumber)] ?: entry.name
                            entry.copy(name = resolved, daysAgo = days)
                        }
                }

                allTrackedEntries = allEntries
                val notesCount = allEntries.count { it.note.isNotBlank() }
                btnNotes.text = if (notesCount > 0) "الملاحظات ($notesCount)" else "الملاحظات"
                updateRemindersButtonBadge()
                renderFilteredList()
            } catch (e: Exception) {
                Log.e("CallTracker", "خطأ أثناء المزامنة", e)
            }
        }
    }

    private fun applySort(list: List<TrackedEntry>): List<TrackedEntry> = when (currentSortMode) {
        SortMode.MOST_CONTACTED -> list.sortedWith(
            compareByDescending<TrackedEntry> { it.callsCount }
                .thenByDescending { it.totalDurationSeconds }
                .thenByDescending { it.lastTimestamp }
        )
        SortMode.NEWEST_DATE -> list.sortedByDescending { it.lastTimestamp }
        SortMode.LONGEST_INACTIVE -> list.sortedByDescending { it.daysAgo }
    }

    private fun matchesSearchQuery(entry: TrackedEntry): Boolean {
        if (searchQuery.isBlank()) return true
        val q = searchQuery.lowercase(Locale.getDefault())
        val nq = normalizePhoneKey(searchQuery)
        val display = resolveDisplayName(entry).lowercase(Locale.getDefault())
        return display.contains(q) ||
            entry.phoneNumber.contains(q) ||
            (nq.isNotBlank() && normalizePhoneKey(entry.phoneNumber).contains(nq)) ||
            entry.note.lowercase(Locale.getDefault()).contains(q)
    }

    private fun buildStyledRowText(item: TrackedEntry, isNotesView: Boolean, isInactiveView: Boolean): SpannableString {
        val displayTitle = resolveDisplayName(item)
        val minutes = item.totalDurationSeconds / 60L
        val statsLine = "${item.callArrow} ${item.callsCount} مكالمة • ${minutes} د • ${formatTimeOnly(item.lastTimestamp)}"
        val lastDayName = formatDayOnly(item.lastTimestamp)
        val rangeLine = if (isInactiveView) {
            "من ${formatDateKey(item.firstTimestamp)} إلى ${formatDateKey(item.lastTimestamp)} (${item.callsCount} مرة) | منذ ${item.daysAgo}ي ($lastDayName)"
        } else {
            "${item.phoneNumber} | منذ ${item.daysAgo}ي ($lastDayName • ${formatDateKey(item.lastTimestamp)})"
        }

        val titleColor = if (isDarkMode) Color.WHITE else Color.parseColor("#111111")
        val noteColor = if (isDarkMode) Color.parseColor("#80D8FF") else Color.parseColor("#0D47A1")
        val metaColor = if (isDarkMode) Color.parseColor("#9E9E9E") else Color.parseColor("#6E6E6E")

        val sb = SpannableStringBuilder()

        if (isNotesView && item.note.isNotBlank()) {
            val sNote = "ملاحظة: ${item.note}"
            sb.append(sNote)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(noteColor), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(1.15f), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val st = sb.length
            sb.append("\n$displayTitle • $statsLine")
            sb.setSpan(StyleSpan(Typeface.BOLD), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(titleColor), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.9f), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            val sTitle = "$displayTitle • $statsLine"
            sb.append(sTitle)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(titleColor), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(1.03f), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            if (item.note.isNotBlank()) {
                val st = sb.length
                sb.append("\nملاحظة: ${item.note}")
                sb.setSpan(StyleSpan(Typeface.BOLD), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(noteColor), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(0.92f), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        val sd = sb.length
        sb.append("\n$rangeLine")
        sb.setSpan(ForegroundColorSpan(metaColor), sd, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.72f), sd, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        return SpannableString(sb)
    }

    private fun renderFilteredList() {
        val notesCount = allTrackedEntries.count { it.note.isNotBlank() }
        btnNotes.text = if (notesCount > 0) "الملاحظات ($notesCount)" else "الملاحظات"
        updateRemindersButtonBadge()

        if (currentFilterMode == FilterMode.REMINDERS_LIST) {
            val now = System.currentTimeMillis()
            val list = getDueOrTodayReminders().filter { r ->
                searchQuery.isBlank() ||
                    r.name?.lowercase(Locale.getDefault())?.contains(searchQuery.lowercase(Locale.getDefault())) == true ||
                    r.phoneNumber.contains(searchQuery)
            }
            val overdueCount = list.count { it.dueTimestamp <= now }
            tvFilterStatus.text = "التواصل المطلوب اليوم/الفائت (${list.size}) • فائتة: $overdueCount"

            val rows: List<CharSequence> = if (list.isEmpty()) {
                listOf("لا توجد مواعيد تواصل مستحقة اليوم.")
            } else {
                list.map { r ->
                    val title = contactsNameByKey[r.phoneKey] ?: r.name?.takeIf { it.isNotBlank() } ?: r.phoneNumber
                    val isOverdue = r.dueTimestamp <= now
                    val sb = SpannableStringBuilder()
                    val s1 = "$title • ${if (isOverdue) "فائتة" else "اليوم"} (${r.repeatMode.label})"
                    sb.append(s1)
                    sb.setSpan(StyleSpan(Typeface.BOLD), 0, s1.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(
                        ForegroundColorSpan(if (isOverdue) Color.parseColor("#EF5350") else Color.parseColor("#111111")),
                        0, s1.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    val st = sb.length
                    sb.append("\n${formatArabicDayDateAndTime(r.dueTimestamp)} • ${r.phoneNumber}")
                    sb.setSpan(RelativeSizeSpan(0.8f), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    SpannableString(sb)
                }
            }
            lvCalls.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, rows)
            lvCalls.setOnItemClickListener { _, _, position, _ ->
                if (position in list.indices) {
                    val r = list[position]
                    val target = allTrackedEntries.firstOrNull { normalizePhoneKey(it.phoneNumber) == r.phoneKey }
                        ?: TrackedEntry(r.phoneNumber, r.name, "تذكير", "•", "REMINDER", r.dueTimestamp, r.dueTimestamp, 1, 0L, 0L)
                    showActionDialog(target)
                }
            }
            return
        }

        val isInactiveView = currentFilterMode == FilterMode.ALL_INACTIVE
        val modeFiltered: List<TrackedEntry> = when (currentFilterMode) {
            FilterMode.NOTES_ONLY -> {
                val l = allTrackedEntries.filter { it.note.isNotBlank() }
                tvFilterStatus.text = "الملاحظات (${l.size}) • ${currentSortMode.label}"
                l
            }
            FilterMode.ALL_INACTIVE -> {
                val l = allTrackedEntries.filter { it.daysAgo >= inactiveDaysThreshold && it.daysAgo <= archiveSplitDays }
                tvFilterStatus.text = "المنقطعة منذ ${inactiveDaysThreshold} أيام (${l.size}) • ${currentSortMode.label}"
                l
            }
            FilterMode.OLD_ARCHIVE_120_PLUS -> {
                val l = allTrackedEntries.filter { it.daysAgo > archiveSplitDays }
                tvFilterStatus.text = "أرشيف +${archiveSplitDays} يوم (${l.size}) • ${currentSortMode.label}"
                l
            }
            FilterMode.DAY_OF_WEEK -> {
                val targetDay = selectedCalendarDayOfWeek
                val l = allTrackedEntries.filter {
                    targetDay != null && Calendar.getInstance().apply { timeInMillis = it.lastTimestamp }.get(Calendar.DAY_OF_WEEK) == targetDay
                }
                tvFilterStatus.text = "يوم ${selectedDayOfWeekLabel.orEmpty()} (${l.size}) • ${currentSortMode.label}"
                l
            }
            FilterMode.SPECIFIC_DATE -> {
                val key = selectedSpecificDateKey.orEmpty()
                val l = allTrackedEntries.filter { formatDateKey(it.lastTimestamp) == key }
                tvFilterStatus.text = "تاريخ $key (${l.size})"
                l
            }
            FilterMode.DAYS_BETWEEN -> {
                val minVal = minDaysFilter ?: 0L
                val maxVal = maxDaysFilter ?: Long.MAX_VALUE
                val l = allTrackedEntries.filter { it.daysAgo in minVal..maxVal }
                tvFilterStatus.text = "بين $minVal و $maxVal يوم (${l.size})"
                l
            }
            FilterMode.DATE_RANGE -> {
                val s = startDateMillisFilter ?: 0L
                val e = endDateMillisFilter ?: Long.MAX_VALUE
                val l = allTrackedEntries.filter { it.lastTimestamp in s..e }
                tvFilterStatus.text = "من ${formatDateKey(s)} إلى ${formatDateKey(e)} (${l.size})"
                l
            }
            FilterMode.REMINDERS_LIST -> emptyList()
        }

        val displayed = applySort(modeFiltered.filter { matchesSearchQuery(it) })
        val isNotesView = currentFilterMode == FilterMode.NOTES_ONLY

        val rows: List<CharSequence> = if (displayed.isEmpty()) {
            listOf("لا توجد سجلات مطابقة.")
        } else {
            displayed.map { buildStyledRowText(it, isNotesView, isInactiveView) }
        }

        lvCalls.adapter = object : ArrayAdapter<CharSequence>(this, android.R.layout.simple_list_item_1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val tv = view.findViewById<TextView>(android.R.id.text1)
                tv.textSize = 15f
                tv.setLineSpacing(6f, 1.05f)
                tv.setPadding(22, 18, 22, 18)
                return view
            }
        }

        lvCalls.setOnItemClickListener { _, _, position, _ ->
            if (position in displayed.indices) showActionDialog(displayed[position])
        }
    }

    private fun scanLatestFromSystemLog(existingArchive: Map<String, TrackedEntry>): Map<String, TrackedEntry> {
        val map = mutableMapOf<String, TrackedEntry>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return map
        }

        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION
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
                val durIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)

                while (cursor.moveToNext()) {
                    val rawNum = if (numIdx >= 0) cursor.getString(numIdx) else null
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    if (rawNum.isNullOrBlank() || date <= 0L) continue

                    val cleanNum = rawNum.trim().replace(Regex("\\s+"), "")
                    val key = normalizePhoneKey(cleanNum)
                    if (key.isBlank() || isPhoneIgnored(key)) continue

                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else -1
                    val duration = if (durIdx >= 0) cursor.getLong(durIdx).coerceAtLeast(0L) else 0L
                    val (label, arrow, code) = when (type) {
                        CallLog.Calls.OUTGOING_TYPE -> Triple("صادرة", "↗", "OUTGOING_OLD")
                        CallLog.Calls.INCOMING_TYPE -> Triple("مستلمة", "↙", "INCOMING_OLD")
                        CallLog.Calls.MISSED_TYPE -> Triple("مفقودة", "⤫", "MISSED")
                        else -> Triple("مكالمة", "•", "UNREACHED")
                    }

                    val cachedName = if (nameIdx >= 0) cursor.getString(nameIdx)?.takeIf { it.isNotBlank() } else null
                    val prev = map[key]
                    if (prev == null) {
                        val resolvedName = contactsNameByKey[key] ?: cachedName ?: existingArchive[key]?.name
                        map[key] = TrackedEntry(
                            phoneNumber = cleanNum,
                            name = resolvedName,
                            callTypeLabel = label,
                            callArrow = arrow,
                            statusCode = code,
                            firstTimestamp = date,
                            lastTimestamp = date,
                            callsCount = 1,
                            totalDurationSeconds = duration,
                            daysAgo = 0L,
                            note = existingArchive[key]?.note.orEmpty()
                        )
                    } else {
                        map[key] = prev.copy(
                            firstTimestamp = minOf(prev.firstTimestamp, date),
                            callsCount = prev.callsCount + 1,
                            totalDurationSeconds = prev.totalDurationSeconds + duration
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ أثناء قراءة CallLog", e)
        }
        return map
    }

    private fun showActionDialog(item: TrackedEntry) {
        val displayName = resolveDisplayName(item)
        val minutes = item.totalDurationSeconds / 60L
        val lastDayName = formatDayOnly(item.lastTimestamp)
        val msg = buildString {
            append("الرقم: ${item.phoneNumber}\n")
            append("الإجمالي: ${item.callsCount} مكالمة • ${minutes} دقيقة (${item.callArrow} ${item.callTypeLabel})\n")
            append("آخر اتصال: منذ ${item.daysAgo}ي ($lastDayName)\n")
            append("الفترة: من ${formatDateKey(item.firstTimestamp)} إلى ${formatDateKey(item.lastTimestamp)}")
            if (item.note.isNotBlank()) append("\nملاحظة: ${item.note}")
        }

        AlertDialog.Builder(this)
            .setTitle(displayName)
            .setMessage(msg)
            .setPositiveButton("اتصال") { _, _ ->
                onCallClick(FollowUpContact(item.phoneNumber, displayName, item.statusCode, item.lastTimestamp))
            }
            .setNegativeButton("واتساب") { _, _ ->
                onWhatsAppClick(FollowUpContact(item.phoneNumber, displayName, item.statusCode, item.lastTimestamp))
            }
            .setNeutralButton("خيارات") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle(displayName)
                    .setItems(
                        arrayOf(
                            "ملاحظة",
                            "تذكير",
                            "شطب مؤقت (قابل للاستعادة)",
                            "شطب نهائي"
                        )
                    ) { _, which ->
                        when (which) {
                            0 -> showEditNoteDialog(item)
                            1 -> showScheduleReminderDialog(item)
                            2 -> ignorePhoneNumberTemporarily(item.phoneNumber)
                            3 -> ignorePhoneNumberPermanently(item)
                        }
                    }
                    .show()
            }
            .show()
    }

    private fun showEditNoteDialog(item: TrackedEntry) {
        val input = EditText(this).apply {
            setText(item.note)
            hint = "اكتب ملاحظة..."
            setPadding(40, 24, 40, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("ملاحظة: ${resolveDisplayName(item)}")
            .setView(input)
            .setPositiveButton("حفظ") { _, _ -> updateNoteForNumber(item.phoneNumber, input.text.toString()) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    fun onCallClick(contact: FollowUpContact) = ActionHelper.dialNumber(this, contact.phoneNumber)

    fun onWhatsAppClick(contact: FollowUpContact) = ActionHelper.openWhatsApp(this, contact.phoneNumber, "")
}
