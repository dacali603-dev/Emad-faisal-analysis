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

    private val inactiveDaysThreshold = 7L
    private val archiveSplitDays = 120L
    private val maxContactLookupsPerSync = 60

    private val archivePrefsName = "call_tracker_archive_prefs"
    private val archiveKey = "tracked_calls_json"
    private val remindersPrefsName = "call_tracker_reminders_prefs"
    private val remindersKey = "reminders_json"
    private val settingsPrefsName = "call_tracker_settings_prefs"
    private val darkModeKey = "is_dark_mode"
    private val backupFileName = "call_tracker_backup.json"

    private enum class FilterMode {
        ALL_INACTIVE,
        DAY_OF_WEEK,
        SPECIFIC_DATE,
        OLD_ARCHIVE_120_PLUS,
        DAYS_GREATER_THAN,
        DAYS_BETWEEN,
        DATE_RANGE,
        NOTES_ONLY,
        REMINDERS_LIST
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

    private var isDarkMode = false

    private lateinit var rootLayout: ViewGroup
    private lateinit var etSearch: EditText
    private lateinit var tvFilterStatus: TextView
    private lateinit var lvCalls: ListView
    private lateinit var btnAll: Button
    private lateinit var btnWeekday: Button
    private lateinit var btnAdvancedFilter: Button
    private lateinit var btnTheme: Button
    private lateinit var btnOldArchive: Button
    private lateinit var btnNotes: Button
    private lateinit var btnReminders: Button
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

        btnAdvancedFilter = Button(this).apply {
            text = "أيام/تاريخ"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
                marginEnd = 3
            }
            setOnClickListener { showAdvancedFilterMenu() }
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
        row1.addView(btnAdvancedFilter)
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
            text = "نسخ/استيراد"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 3
            }
            setOnClickListener { showBackupMenu() }
        }

        row2.addView(btnTheme)
        row2.addView(btnOldArchive)
        row2.addView(btnNotes)
        row2.addView(btnBackup)

        tvFilterStatus = TextView(this).apply {
            text = "عرض: المنقطعة من $inactiveDaysThreshold إلى $archiveSplitDays يوم"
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

        for (btn in listOf(btnAll, btnWeekday, btnAdvancedFilter, btnTheme, btnOldArchive, btnNotes, btnBackup)) {
            btn.setBackgroundColor(btnBg)
            btn.setTextColor(btnText)
        }
        updateRemindersButtonBadge()
    }

    private fun endOfTodayMillis(): Long {
        return Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis
    }

    private fun getDueOrTodayReminders(): List<FollowUpReminder> {
        val endOfToday = endOfTodayMillis()
        return remindersMap.values
            .filter { it.dueTimestamp <= endOfToday }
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
                val obj = JSONObject().apply {
                    put("phoneNumber", r.phoneNumber)
                    put("name", r.name ?: "")
                    put("dueTimestamp", r.dueTimestamp)
                    put("repeatMode", r.repeatMode.name)
                }
                root.put(k, obj)
            }
            getSharedPreferences(remindersPrefsName, Context.MODE_PRIVATE)
                .edit()
                .putString(remindersKey, root.toString())
                .apply()
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في حفظ التذكيرات", e)
        }
    }

    private fun showScheduleReminderDialog(item: TrackedEntry) {
        val cal = Calendar.getInstance()
        val displayName = item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber

        val dayOptions = arrayOf(
            "اليوم",
            "غدًا",
            "السبت القادم",
            "الأحد القادم",
            "الإثنين القادم",
            "الثلاثاء القادم",
            "الأربعاء القادم",
            "الخميس القادم",
            "الجمعة القادم"
        )

        var chosenDayOffset = 0
        var chosenTargetCalDay: Int? = null

        AlertDialog.Builder(this)
            .setTitle("تذكير لـ: $displayName")
            .setSingleChoiceItems(dayOptions, 0) { _, which ->
                chosenDayOffset = 0
                chosenTargetCalDay = when (which) {
                    0 -> null
                    1 -> {
                        chosenDayOffset = 1
                        null
                    }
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
                TimePickerDialog(
                    this,
                    { _, hourOfDay, minute ->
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
                    },
                    cal.get(Calendar.HOUR_OF_DAY),
                    cal.get(Calendar.MINUTE),
                    false
                ).show()
            }
            .setNeutralButton("إلغاء التذكير") { _, _ ->
                val key = normalizePhoneKey(item.phoneNumber)
                if (remindersMap.remove(key) != null) {
                    saveRemindersMap()
                    updateRemindersButtonBadge()
                    Toast.makeText(this, "تم إلغاء التذكير", Toast.LENGTH_SHORT).show()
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
                remindersMap[key] = FollowUpReminder(
                    phoneKey = key,
                    phoneNumber = item.phoneNumber,
                    name = item.name,
                    dueTimestamp = dueTimestamp,
                    repeatMode = repeat
                )
                saveRemindersMap()
                updateRemindersButtonBadge()
                Toast.makeText(
                    this,
                    "تم حفظ التذكير (${formatArabicDayDateAndTime(dueTimestamp)} • ${repeat.label})",
                    Toast.LENGTH_LONG
                ).show()
                renderFilteredList()
            }
            .show()
    }

    private fun showBackupMenu() {
        val options = arrayOf(
            "حفظ نسخة احتياطية في التنزيلات",
            "استيراد نسخة احتياطية"
        )
        AlertDialog.Builder(this)
            .setTitle("النسخ الاحتياطي والاستيراد")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> exportBackupToDownloads()
                    1 -> importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                }
            }
            .setNegativeButton("إغلاق", null)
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
                        ?: throw IllegalStateException("تعذر إنشاء ملف في التنزيلات")

                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(jsonBytes)
                        out.flush()
                    } ?: throw IllegalStateException("تعذر فتح مجرى الكتابة")

                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    "التنزيلات/$backupFileName"
                } else {
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (!downloadsDir.exists()) downloadsDir.mkdirs()
                    val outFile = File(downloadsDir, backupFileName)
                    FileOutputStream(outFile).use { fos ->
                        fos.write(jsonBytes)
                        fos.flush()
                    }
                    outFile.absolutePath
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "تم حفظ النسخة الاحتياطية في: $savedLocation",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                Log.e("CallTracker", "خطأ أثناء تصدير النسخة الاحتياطية", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "تعذر حفظ النسخة الاحتياطية: ${e.localizedMessage ?: "خطأ غير معروف"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun importBackupFromUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val contentText = contentResolver.openInputStream(uri)?.use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
                } ?: throw IllegalStateException("تعذر قراءة الملف المحدد")

                val parsedRoot = JSONObject(contentText)
                val recordsObj = parsedRoot.optJSONObject("records") ?: parsedRoot

                val currentMap = loadArchiveMap()
                val dao = try {
                    AppDatabase.getInstance(this@MainActivity).followUpDao()
                } catch (e: Exception) {
                    Log.e("CallTracker", "تعذر الوصول لقاعدة البيانات أثناء الاستيراد", e)
                    null
                }

                var importedCount = 0
                val keys = recordsObj.keys()
                while (keys.hasNext()) {
                    val rawKey = keys.next()
                    val obj = recordsObj.optJSONObject(rawKey) ?: continue
                    val phone = obj.optString("phoneNumber", "").trim()
                    val ts = obj.optLong("lastTimestamp", 0L)
                    if (phone.isBlank() || ts <= 0L) continue

                    val key = normalizePhoneKey(phone).ifBlank { rawKey }
                    val name = obj.optString("name", "").takeIf { it.isNotBlank() }
                    val label = obj.optString("callTypeLabel", "مكالمة").ifBlank { "مكالمة" }
                    val code = obj.optString("statusCode", "UNREACHED").ifBlank { "UNREACHED" }
                    val importedNote = obj.optString("note", "").trim()

                    val existing = currentMap[key]
                    val mergedNote = when {
                        importedNote.isNotBlank() -> importedNote
                        existing != null && existing.note.isNotBlank() -> existing.note
                        else -> ""
                    }
                    val newestTs = maxOf(ts, existing?.lastTimestamp ?: 0L)
                    val resolvedName = name ?: existing?.name

                    currentMap[key] = TrackedEntry(
                        phoneNumber = phone,
                        name = resolvedName,
                        callTypeLabel = if (newestTs == ts) label else (existing?.callTypeLabel ?: label),
                        statusCode = if (newestTs == ts) code else (existing?.statusCode ?: code),
                        lastTimestamp = newestTs,
                        daysAgo = 0L,
                        note = mergedNote
                    )

                    try {
                        dao?.upsertContact(
                            FollowUpContact(
                                phoneNumber = phone,
                                name = resolvedName,
                                status = code,
                                lastCallTimestamp = newestTs
                            )
                        )
                    } catch (e: Exception) {
                        Log.e("CallTracker", "خطأ عند حفظ المستورد في Room للرقم $phone", e)
                    }

                    importedCount++
                }

                saveArchiveMap(currentMap)

                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "تم استيراد $importedCount سجل بنجاح",
                        Toast.LENGTH_LONG
                    ).show()
                    syncAndLoadData()
                }
            } catch (e: Exception) {
                Log.e("CallTracker", "خطأ أثناء استيراد النسخة الاحتياطية", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "فشل الاستيراد: تأكد من اختيار ملف نسخة صحيحة",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showAdvancedFilterMenu() {
        val options = arrayOf(
            "أيام: أكبر من عدد أيام محدد",
            "أيام: بين فترة وفترة (من يوم إلى يوم)",
            "تاريخ: من تاريخ إلى تاريخ",
            "تاريخ: يوم واحد محدد",
            "إلغاء الفلاتر والعودة للكل"
        )

        AlertDialog.Builder(this)
            .setTitle("فلترة حسب الأيام أو التاريخ")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showGreaterThanDaysDialog()
                    1 -> showBetweenDaysDialog()
                    2 -> pickDateRangeStart()
                    3 -> showSpecificDatePickerDialog()
                    4 -> {
                        resetCustomFilters()
                        currentFilterMode = FilterMode.ALL_INACTIVE
                        renderFilteredList()
                    }
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showGreaterThanDaysDialog() {
        val input = EditText(this).apply {
            hint = "مثال: 15 أو 30"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setPadding(40, 24, 40, 24)
        }

        AlertDialog.Builder(this)
            .setTitle("الأيام أكبر من")
            .setMessage("أدخل عدد الأيام (سيتم عرض السجلات الأكبر من هذا الرقم):")
            .setView(input)
            .setPositiveButton("تطبيق") { _, _ ->
                val value = input.text.toString().trim().toLongOrNull()
                if (value != null && value >= 0L) {
                    resetCustomFilters()
                    minDaysFilter = value
                    currentFilterMode = FilterMode.DAYS_GREATER_THAN
                    renderFilteredList()
                } else {
                    Toast.makeText(this, "أدخل رقم أيام صحيح", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showBetweenDaysDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }

        val etFrom = EditText(this).apply {
            hint = "من يوم (مثال: 7)"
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
                if (fromVal != null && toVal != null && fromVal >= 0L && toVal >= fromVal) {
                    resetCustomFilters()
                    minDaysFilter = fromVal
                    maxDaysFilter = toVal
                    currentFilterMode = FilterMode.DAYS_BETWEEN
                    renderFilteredList()
                } else {
                    Toast.makeText(this, "تأكد أن البداية أصغر أو تساوي النهاية", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun pickDateRangeStart() {
        val cal = Calendar.getInstance()
        Toast.makeText(this, "اختر تاريخ البداية", Toast.LENGTH_SHORT).show()
        DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val startCal = Calendar.getInstance().apply {
                    set(Calendar.YEAR, year)
                    set(Calendar.MONTH, month)
                    set(Calendar.DAY_OF_MONTH, dayOfMonth)
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                pickDateRangeEnd(startCal.timeInMillis)
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    private fun pickDateRangeEnd(startMillis: Long) {
        val cal = Calendar.getInstance().apply { timeInMillis = startMillis }
        Toast.makeText(this, "اختر تاريخ النهاية", Toast.LENGTH_SHORT).show()
        DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val endCal = Calendar.getInstance().apply {
                    set(Calendar.YEAR, year)
                    set(Calendar.MONTH, month)
                    set(Calendar.DAY_OF_MONTH, dayOfMonth)
                    set(Calendar.HOUR_OF_DAY, 23)
                    set(Calendar.MINUTE, 59)
                    set(Calendar.SECOND, 59)
                    set(Calendar.MILLISECOND, 999)
                }
                if (endCal.timeInMillis < startMillis) {
                    Toast.makeText(this, "تاريخ النهاية يجب أن يكون بعد البداية", Toast.LENGTH_SHORT).show()
                    return@DatePickerDialog
                }
                resetCustomFilters()
                startDateMillisFilter = startMillis
                endDateMillisFilter = endCal.timeInMillis
                currentFilterMode = FilterMode.DATE_RANGE
                renderFilteredList()
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    private fun dayLabelForCalendarDay(calDay: Int): String {
        return when (calDay) {
            Calendar.SATURDAY -> "السبت"
            Calendar.SUNDAY -> "الأحد"
            Calendar.MONDAY -> "الإثنين"
            Calendar.TUESDAY -> "الثلاثاء"
            Calendar.WEDNESDAY -> "الأربعاء"
            Calendar.THURSDAY -> "الخميس"
            Calendar.FRIDAY -> "الجمعة"
            else -> "اليوم"
        }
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
        DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val picked = Calendar.getInstance().apply {
                    set(Calendar.YEAR, year)
                    set(Calendar.MONTH, month)
                    set(Calendar.DAY_OF_MONTH, dayOfMonth)
                }
                resetCustomFilters()
                currentFilterMode = FilterMode.SPECIFIC_DATE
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
        val daysAgo: Long,
        val note: String = ""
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

    private fun formatTimeOnly(timestamp: Long): String {
        return try {
            val sdf = SimpleDateFormat("hh:mm a", Locale.getDefault())
            sdf.format(Date(timestamp))
        } catch (_: Exception) {
            ""
        }
    }

    private fun formatArabicDayDateAndTime(timestamp: Long): String {
        return try {
            val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
            val dayName = dayLabelForCalendarDay(cal.get(Calendar.DAY_OF_WEEK))
            val dateStr = formatDateKey(timestamp)
            val timeStr = formatTimeOnly(timestamp)
            val datePart = if (dayName.isNotBlank()) "$dayName $dateStr" else dateStr
            if (timeStr.isNotBlank()) "$datePart • $timeStr" else datePart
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
                val note = obj.optString("note", "")
                map[k] = TrackedEntry(phone, name, label, code, ts, 0L, note)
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
                    put("note", entry.note)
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

    private fun updateNoteForNumber(phoneNumber: String, newNote: String) {
        val key = normalizePhoneKey(phoneNumber)
        if (key.isBlank()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val map = loadArchiveMap()
            val existing = map[key] ?: return@launch
            map[key] = existing.copy(note = newNote.trim())
            saveArchiveMap(map)
            withContext(Dispatchers.Main) {
                syncAndLoadData()
            }
        }
    }

    private fun reconcileRemindersWithCalls(mergedByKey: Map<String, TrackedEntry>) {
        var changed = false
        val toRemove = mutableListOf<String>()
        val toUpdate = mutableListOf<FollowUpReminder>()

        for ((key, reminder) in remindersMap) {
            val entry = mergedByKey[key] ?: continue
            if (entry.lastTimestamp >= reminder.dueTimestamp) {
                changed = true
                when (reminder.repeatMode) {
                    RepeatMode.NONE -> toRemove.add(key)
                    RepeatMode.DAILY -> {
                        val nextDue = reminder.dueTimestamp + TimeUnit.DAYS.toMillis(1)
                        toUpdate.add(reminder.copy(dueTimestamp = nextDue))
                    }
                    RepeatMode.WEEKLY -> {
                        val nextDue = reminder.dueTimestamp + TimeUnit.DAYS.toMillis(7)
                        toUpdate.add(reminder.copy(dueTimestamp = nextDue))
                    }
                }
            }
        }

        if (changed) {
            toRemove.forEach { remindersMap.remove(it) }
            toUpdate.forEach { remindersMap[it.phoneKey] = it }
            saveRemindersMap()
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

                    val mergedByKey = loadArchiveMap()
                    val latestFromSystem = scanLatestFromSystemLog(mergedByKey)

                    for ((key, sysEntry) in latestFromSystem) {
                        val existing = mergedByKey[key]
                        val newestEntry = if (existing == null || sysEntry.lastTimestamp >= existing.lastTimestamp) {
                            sysEntry.copy(
                                name = sysEntry.name ?: existing?.name,
                                note = existing?.note.orEmpty()
                            )
                        } else {
                            existing.copy(
                                name = existing.name ?: sysEntry.name
                            )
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

                    saveArchiveMap(mergedByKey)
                    reconcileRemindersWithCalls(mergedByKey)

                    mergedByKey.values.map { entry ->
                        val days = TimeUnit.MILLISECONDS.toDays((now - entry.lastTimestamp).coerceAtLeast(0L))
                        entry.copy(daysAgo = days)
                    }.sortedByDescending { it.lastTimestamp }
                }

                allTrackedEntries = allEntries
                val notesCount = allEntries.count { it.note.isNotBlank() }
                btnNotes.text = if (notesCount > 0) "الملاحظات ($notesCount)" else "الملاحظات"
                updateRemindersButtonBadge()
                renderFilteredList()
            } catch (e: Exception) {
                Log.e("CallTracker", "خطأ أثناء تحميل البيانات", e)
                Toast.makeText(this@MainActivity, "حدث خطأ أثناء تحديث السجل", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun matchesSearchQuery(entry: TrackedEntry): Boolean {
        if (searchQuery.isBlank()) return true
        val q = searchQuery.lowercase(Locale.getDefault())
        val normalizedQ = normalizePhoneKey(searchQuery)
        val nameMatch = entry.name?.lowercase(Locale.getDefault())?.contains(q) == true
        val phoneMatch = entry.phoneNumber.lowercase(Locale.getDefault()).contains(q) ||
            (normalizedQ.isNotBlank() && normalizePhoneKey(entry.phoneNumber).contains(normalizedQ))
        val noteMatch = entry.note.lowercase(Locale.getDefault()).contains(q)
        return nameMatch || phoneMatch || noteMatch
    }

    private fun buildStyledRowText(item: TrackedEntry, isNotesView: Boolean): SpannableString {
        val titleName = item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber
        val header = "$titleName • ${item.callTypeLabel}"
        val whenText = formatArabicDayDateAndTime(item.lastTimestamp)
        val details = "الرقم: ${item.phoneNumber} | منذ ${item.daysAgo} يوم ($whenText)"

        val titleColor = if (isDarkMode) Color.parseColor("#FFFFFF") else Color.parseColor("#111111")
        val noteColor = if (isDarkMode) Color.parseColor("#80D8FF") else Color.parseColor("#0D47A1")
        val metaColor = if (isDarkMode) Color.parseColor("#9E9E9E") else Color.parseColor("#6E6E6E")

        val builder = SpannableStringBuilder()

        if (isNotesView && item.note.isNotBlank()) {
            val noteFirst = "ملاحظة: ${item.note}"
            val noteStart = builder.length
            builder.append(noteFirst)
            builder.setSpan(StyleSpan(Typeface.BOLD), noteStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(ForegroundColorSpan(noteColor), noteStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(RelativeSizeSpan(1.15f), noteStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val nameLine = "\n$header"
            val nameStart = builder.length
            builder.append(nameLine)
            builder.setSpan(StyleSpan(Typeface.BOLD), nameStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(ForegroundColorSpan(titleColor), nameStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(RelativeSizeSpan(0.92f), nameStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val detailsLine = "\n$details"
            val detailsStart = builder.length
            builder.append(detailsLine)
            builder.setSpan(ForegroundColorSpan(metaColor), detailsStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(RelativeSizeSpan(0.72f), detailsStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            val headerStart = builder.length
            builder.append(header)
            builder.setSpan(StyleSpan(Typeface.BOLD), headerStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(ForegroundColorSpan(titleColor), headerStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(RelativeSizeSpan(1.05f), headerStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            if (item.note.isNotBlank()) {
                val noteLine = "\nملاحظة: ${item.note}"
                val noteStart = builder.length
                builder.append(noteLine)
                builder.setSpan(StyleSpan(Typeface.BOLD), noteStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(ForegroundColorSpan(noteColor), noteStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(RelativeSizeSpan(0.95f), noteStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            val detailsLine = "\n$details"
            val detailsStart = builder.length
            builder.append(detailsLine)
            builder.setSpan(ForegroundColorSpan(metaColor), detailsStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(RelativeSizeSpan(0.75f), detailsStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        return SpannableString(builder)
    }

    private fun renderFilteredList() {
        val notesCount = allTrackedEntries.count { it.note.isNotBlank() }
        btnNotes.text = if (notesCount > 0) "الملاحظات ($notesCount)" else "الملاحظات"
        updateRemindersButtonBadge()

        if (currentFilterMode == FilterMode.REMINDERS_LIST) {
            val now = System.currentTimeMillis()
            val list = getDueOrTodayReminders()
                .filter { r ->
                    if (searchQuery.isBlank()) true
                    else {
                        val q = searchQuery.lowercase(Locale.getDefault())
                        r.name?.lowercase(Locale.getDefault())?.contains(q) == true ||
                            r.phoneNumber.contains(q)
                    }
                }
            val overdueCount = list.count { it.dueTimestamp <= now }
            tvFilterStatus.text = "التواصل المطلوب اليوم/الفائت (${list.size}) • فائتة: $overdueCount"

            val overdueColor = Color.parseColor("#EF5350")
            val upcomingColor = if (isDarkMode) Color.parseColor("#E0E0E0") else Color.parseColor("#111111")

            val rows: List<CharSequence> = if (list.isEmpty()) {
                listOf("لا توجد مواعيد تواصل مستحقة اليوم.")
            } else {
                list.map { r ->
                    val title = r.name?.takeIf { it.isNotBlank() } ?: r.phoneNumber
                    val isOverdue = r.dueTimestamp <= now
                    val statusTag = if (isOverdue) "فائتة" else "اليوم"
                    val sb = SpannableStringBuilder()
                    val s1 = "$title • $statusTag (${r.repeatMode.label})"
                    sb.append(s1)
                    sb.setSpan(StyleSpan(Typeface.BOLD), 0, s1.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(
                        ForegroundColorSpan(if (isOverdue) overdueColor else upcomingColor),
                        0,
                        s1.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    val s2 = "\nالموعد: ${formatArabicDayDateAndTime(r.dueTimestamp)} • ${r.phoneNumber}"
                    val start2 = sb.length
                    sb.append(s2)
                    sb.setSpan(RelativeSizeSpan(0.82f), start2, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    SpannableString(sb)
                }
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

            if (list.isNotEmpty()) {
                lvCalls.setOnItemClickListener { _, _, position, _ ->
                    if (position in list.indices) {
                        val r = list[position]
                        val target = allTrackedEntries.firstOrNull { normalizePhoneKey(it.phoneNumber) == r.phoneKey }
                            ?: TrackedEntry(r.phoneNumber, r.name, "تذكير", "REMINDER", r.dueTimestamp, 0L)
                        AlertDialog.Builder(this)
                            .setTitle(r.name?.takeIf { it.isNotBlank() } ?: r.phoneNumber)
                            .setMessage("الموعد: ${formatArabicDayDateAndTime(r.dueTimestamp)}\nالتكرار: ${r.repeatMode.label}")
                            .setPositiveButton("اتصال") { _, _ -> onCallClick(FollowUpContact(r.phoneNumber, r.name, "REMINDER", r.dueTimestamp)) }
                            .setNegativeButton("حذف التذكير") { _, _ ->
                                remindersMap.remove(r.phoneKey)
                                saveRemindersMap()
                                updateRemindersButtonBadge()
                                renderFilteredList()
                            }
                            .setNeutralButton("تعديل") { _, _ -> showScheduleReminderDialog(target) }
                            .show()
                    }
                }
            } else {
                lvCalls.setOnItemClickListener(null)
            }
            return
        }

        val modeFiltered: List<TrackedEntry> = when (currentFilterMode) {
            FilterMode.NOTES_ONLY -> {
                val list = allTrackedEntries
                    .filter { it.note.isNotBlank() }
                    .sortedByDescending { it.lastTimestamp }
                tvFilterStatus.text = "الأشخاص ذوو الملاحظات (${list.size})"
                list
            }

            FilterMode.ALL_INACTIVE -> {
                val list = allTrackedEntries
                    .filter { it.daysAgo in inactiveDaysThreshold..archiveSplitDays }
                    .sortedByDescending { it.daysAgo }
                tvFilterStatus.text = "المنقطعة من $inactiveDaysThreshold إلى $archiveSplitDays يوم (${list.size})"
                list
            }

            FilterMode.OLD_ARCHIVE_120_PLUS -> {
                val list = allTrackedEntries
                    .filter { it.daysAgo > archiveSplitDays }
                    .sortedByDescending { it.daysAgo }
                tvFilterStatus.text = "الأرشيف القديم أكثر من $archiveSplitDays يوم (${list.size})"
                list
            }

            FilterMode.DAY_OF_WEEK -> {
                val targetDay = selectedCalendarDayOfWeek
                val label = selectedDayOfWeekLabel ?: ""
                val list = allTrackedEntries.filter { entry ->
                    if (targetDay == null) false
                    else {
                        val cal = Calendar.getInstance().apply { timeInMillis = entry.lastTimestamp }
                        cal.get(Calendar.DAY_OF_WEEK) == targetDay
                    }
                }
                tvFilterStatus.text = "مكالمات يوم $label (${list.size})"
                list
            }

            FilterMode.SPECIFIC_DATE -> {
                val dateKey = selectedSpecificDateKey.orEmpty()
                val list = allTrackedEntries.filter { entry ->
                    formatDateKey(entry.lastTimestamp) == dateKey
                }
                tvFilterStatus.text = "مكالمات تاريخ $dateKey (${list.size})"
                list
            }

            FilterMode.DAYS_GREATER_THAN -> {
                val minVal = minDaysFilter ?: 0L
                val list = allTrackedEntries
                    .filter { it.daysAgo > minVal }
                    .sortedByDescending { it.daysAgo }
                tvFilterStatus.text = "أيام أكبر من $minVal يوم (${list.size})"
                list
            }

            FilterMode.DAYS_BETWEEN -> {
                val minVal = minDaysFilter ?: 0L
                val maxVal = maxDaysFilter ?: Long.MAX_VALUE
                val list = allTrackedEntries
                    .filter { it.daysAgo in minVal..maxVal }
                    .sortedByDescending { it.daysAgo }
                tvFilterStatus.text = "أيام بين $minVal و $maxVal يوم (${list.size})"
                list
            }

            FilterMode.DATE_RANGE -> {
                val startMillis = startDateMillisFilter ?: 0L
                val endMillis = endDateMillisFilter ?: Long.MAX_VALUE
                val list = allTrackedEntries.filter { entry ->
                    entry.lastTimestamp in startMillis..endMillis
                }
                tvFilterStatus.text = "من ${formatDateKey(startMillis)} إلى ${formatDateKey(endMillis)} (${list.size})"
                list
            }

            FilterMode.REMINDERS_LIST -> emptyList()
        }

        val displayed = modeFiltered.filter { matchesSearchQuery(it) }
        if (searchQuery.isNotBlank()) {
            tvFilterStatus.text = "${tvFilterStatus.text} • مطابقة البحث: ${displayed.size}"
        }

        val secondaryTextColor = if (isDarkMode) Color.parseColor("#BDBDBD") else Color.parseColor("#444444")
        val isNotesView = currentFilterMode == FilterMode.NOTES_ONLY

        val rows: List<CharSequence> = if (displayed.isEmpty()) {
            listOf(
                if (isNotesView)
                    "لا توجد ملاحظات مسجلة حتى الآن."
                else
                    "لا توجد سجلات مطابقة للاختيار أو البحث الحالي."
            )
        } else {
            displayed.map { item -> buildStyledRowText(item, isNotesView) }
        }

        val adapter = object : ArrayAdapter<CharSequence>(
            this,
            android.R.layout.simple_list_item_1,
            rows
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val tv = view.findViewById<TextView>(android.R.id.text1)
                tv.textSize = 15f
                tv.setLineSpacing(6f, 1.05f)
                tv.setPadding(22, 18, 22, 18)
                if (displayed.isEmpty()) {
                    tv.setTextColor(secondaryTextColor)
                }
                return view
            }
        }

        lvCalls.adapter = adapter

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

    private fun scanLatestFromSystemLog(existingArchive: Map<String, TrackedEntry>): Map<String, TrackedEntry> {
        val map = mutableMapOf<String, TrackedEntry>()
        var lookupsUsed = 0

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

                    val cachedName = if (nameIdx >= 0) cursor.getString(nameIdx)?.takeIf { it.isNotBlank() } else null
                    val archivedName = existingArchive[key]?.name?.takeIf { it.isNotBlank() }

                    val liveContactName = if (lookupsUsed < maxContactLookupsPerSync) {
                        lookupsUsed++
                        lookupContactNameSafe(cleanNum)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }

                    val resolvedName = liveContactName ?: cachedName ?: archivedName

                    map[key] = TrackedEntry(
                        phoneNumber = cleanNum,
                        name = resolvedName,
                        callTypeLabel = label,
                        statusCode = code,
                        lastTimestamp = date,
                        daysAgo = 0L,
                        note = existingArchive[key]?.note.orEmpty()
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
        val whenText = formatArabicDayDateAndTime(item.lastTimestamp)
        val contact = FollowUpContact(
            phoneNumber = item.phoneNumber,
            name = item.name,
            status = item.statusCode,
            lastCallTimestamp = item.lastTimestamp
        )

        val message = buildString {
            append("نوع آخر مكالمة: ${item.callTypeLabel}\n")
            append("آخر اتصال: منذ ${item.daysAgo} يوم ($whenText)\n")
            append("الرقم: ${item.phoneNumber}")
            if (item.note.isNotBlank()) {
                append("\nملاحظة: ${item.note}")
            }
        }

        AlertDialog.Builder(this)
            .setTitle(displayName)
            .setMessage(message)
            .setPositiveButton("اتصال") { _, _ ->
                onCallClick(contact)
            }
            .setNegativeButton("واتساب") { _, _ ->
                onWhatsAppClick(contact)
            }
            .setNeutralButton("ملاحظة / تذكير") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle(displayName)
                    .setItems(arrayOf("إضافة أو تعديل ملاحظة", "جدولة / إلغاء تذكير")) { _, which ->
                        when (which) {
                            0 -> showEditNoteDialog(item)
                            1 -> showScheduleReminderDialog(item)
                        }
                    }
                    .show()
            }
            .show()
    }

    private fun showEditNoteDialog(item: TrackedEntry) {
        val input = EditText(this).apply {
            setText(item.note)
            hint = "اكتب ملاحظة لهذا الرقم..."
            setPadding(40, 24, 40, 24)
        }

        AlertDialog.Builder(this)
            .setTitle("ملاحظة: ${item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber}")
            .setView(input)
            .setPositiveButton("حفظ") { _, _ ->
                updateNoteForNumber(item.phoneNumber, input.text.toString())
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    fun onCallClick(contact: FollowUpContact) {
        ActionHelper.dialNumber(this, contact.phoneNumber)
    }

    fun onWhatsAppClick(contact: FollowUpContact) {
        ActionHelper.openWhatsApp(this, contact.phoneNumber, "")
    }
}
