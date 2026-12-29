package com.example.calltracker

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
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
import androidx.core.content.FileProvider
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
import java.util.UUID
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val inactiveDaysThreshold = 6L
    private val archiveSplitDays = 120L

    private val archivePrefsName = "call_tracker_archive_prefs"
    private val archiveKey = "tracked_calls_json"
    private val extraNotesPrefsName = "call_tracker_extra_notes_prefs"
    private val extraNotesKey = "extra_notes_json"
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

    private data class ExtraNote(
        val id: String,
        val title: String,
        val body: String,
        val imageUri: String? = null,
        val createdAt: Long = System.currentTimeMillis()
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
    private var extraNotesMap: MutableMap<String, MutableList<ExtraNote>> = mutableMapOf()
    private var ignoredPhonesSet: MutableSet<String> = mutableSetOf()
    private var permanentlyIgnoredPhonesSet: MutableSet<String> = mutableSetOf()
    private var contactsNameByKey: Map<String, String> = emptyMap()

    private var pendingSharedText: String? = null
    private var pendingSharedImageUri: Uri? = null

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

    private val pickNoteImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            pendingSharedImageUri = copySharedImageToCache(uri) ?: uri
            Toast.makeText(this, "تم إرفاق الصورة", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        isDarkMode = getSharedPreferences(settingsPrefsName, Context.MODE_PRIVATE)
            .getBoolean(darkModeKey, false)

        remindersMap = loadRemindersMap()
        extraNotesMap = loadExtraNotesMap()
        val (tempIgnored, permIgnored) = loadIgnoredPhonesSets()
        ignoredPhonesSet = tempIgnored
        permanentlyIgnoredPhonesSet = permIgnored

        lvCalls = findViewById(R.id.lvCalls)
        rootLayout = (lvCalls.parent as? ViewGroup) ?: (findViewById(android.R.id.content) as ViewGroup)

        setupControlsAboveList()
        applyThemeColors()

        handleIncomingShareIntent(intent)

        if (hasAllPermissions()) {
            syncAndLoadData()
        } else {
            checkAndRequestPermissions()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        val streamUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }

        if (!text.isNullOrBlank()) pendingSharedText = text
        if (streamUri != null) {
            pendingSharedImageUri = copySharedImageToCache(streamUri) ?: streamUri
        }

        if (pendingSharedText != null || pendingSharedImageUri != null) {
            currentFilterMode = FilterMode.NOTES_ONLY
            renderFilteredList()
            Toast.makeText(
                this,
                "تم استلام مشاركة خارجية — اختر اسمًا من الملاحظات لحفظها",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun copySharedImageToCache(sourceUri: Uri): Uri? {
        return try {
            val dir = File(cacheDir, "shared_notes").apply { if (!exists()) mkdirs() }
            val outFile = File(dir, "note_${System.currentTimeMillis()}.jpg")
            contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(outFile).use { output -> input.copyTo(output) }
            } ?: return null
            Uri.fromFile(outFile)
        } catch (_: Exception) {
            null
        }
    }

    private fun loadExtraNotesMap(): MutableMap<String, MutableList<ExtraNote>> {
        val map = mutableMapOf<String, MutableList<ExtraNote>>()
        try {
            val raw = getSharedPreferences(extraNotesPrefsName, Context.MODE_PRIVATE)
                .getString(extraNotesKey, null) ?: return map
            val root = JSONObject(raw)
            root.keys().forEach { key ->
                val arr = root.optJSONArray(key) ?: return@forEach
                val list = mutableListOf<ExtraNote>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    list.add(
                        ExtraNote(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            title = obj.optString("title", "ملاحظة"),
                            body = obj.optString("body", ""),
                            imageUri = obj.optString("imageUri", "").takeIf { it.isNotBlank() },
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                }
                if (list.isNotEmpty()) map[key] = list
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في تحميل الملاحظات الخارجية", e)
        }
        return map
    }

    private fun saveExtraNotesMap() {
        try {
            val root = JSONObject()
            extraNotesMap.forEach { (key, list) ->
                val arr = JSONArray()
                list.forEach { n ->
                    arr.put(JSONObject().apply {
                        put("id", n.id)
                        put("title", n.title)
                        put("body", n.body)
                        put("imageUri", n.imageUri ?: "")
                        put("createdAt", n.createdAt)
                    })
                }
                root.put(key, arr)
            }
            getSharedPreferences(extraNotesPrefsName, Context.MODE_PRIVATE)
                .edit().putString(extraNotesKey, root.toString()).apply()
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في حفظ الملاحظات الخارجية", e)
        }
    }

    private fun showNotesHubForEntry(item: TrackedEntry) {
        val key = normalizePhoneKey(item.phoneNumber)
        val displayName = resolveDisplayName(item)
        val extras = extraNotesMap.getOrPut(key) { mutableListOf() }

        val rows = mutableListOf<String>()
        rows.add("➕ إضافة ملاحظة معنونة جديدة")
        if (pendingSharedText != null || pendingSharedImageUri != null) {
            rows.add("📥 حفظ المشاركة الخارجية هنا")
        }
        if (item.note.isNotBlank()) {
            rows.add("📝 ملاحظة سريعة: ${item.note}")
        }
        extras.forEachIndexed { idx, n ->
            val imgTag = if (!n.imageUri.isNullOrBlank()) " [صورة]" else ""
            rows.add("📌 ${n.title}$imgTag — ${n.body.take(45)}")
        }
        rows.add("📤 مشاركة جميع ملاحظات $displayName")

        AlertDialog.Builder(this)
            .setTitle("ملاحظات: $displayName")
            .setItems(rows.toTypedArray()) { _, which ->
                when {
                    which == 0 -> showAddOrEditExtraNoteDialog(item, null)
                    (pendingSharedText != null || pendingSharedImageUri != null) && which == 1 -> {
                        extras.add(
                            0,
                            ExtraNote(
                                id = UUID.randomUUID().toString(),
                                title = "مشاركة خارجية",
                                body = pendingSharedText.orEmpty(),
                                imageUri = pendingSharedImageUri?.toString()
                            )
                        )
                        pendingSharedText = null
                        pendingSharedImageUri = null
                        saveExtraNotesMap()
                        renderFilteredList()
                    }
                    which == rows.lastIndex -> shareEntryWithNotes(item, extras.firstOrNull()?.imageUri)
                    else -> {
                        val hasPending = pendingSharedText != null || pendingSharedImageUri != null
                        val offset = if (hasPending) 2 else 1
                        val hasQuickNote = item.note.isNotBlank()
                        val idxInDialog = which - offset
                        if (hasQuickNote && idxInDialog == 0) {
                            showEditNoteDialog(item)
                        } else {
                            val extraIdx = if (hasQuickNote) idxInDialog - 1 else idxInDialog
                            extras.getOrNull(extraIdx)?.let { showSingleExtraNoteActions(item, it) }
                        }
                    }
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showAddOrEditExtraNoteDialog(item: TrackedEntry, existing: ExtraNote?) {
        val key = normalizePhoneKey(item.phoneNumber)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etTitle = EditText(this).apply {
            hint = "عنوان الملاحظة (مثال: متابعة دفعة / طلبية)"
            setText(existing?.title ?: if (pendingSharedText != null) "ملاحظة خارجية" else "")
        }
        val etBody = EditText(this).apply {
            hint = "نص الملاحظة..."
            setText(existing?.body ?: pendingSharedText ?: "")
            minLines = 3
        }
        val btnPickImg = Button(this).apply {
            text = if (existing?.imageUri != null || pendingSharedImageUri != null) "تم إرفاق صورة (تغيير)" else "إرفاق صورة"
            setOnClickListener { pickNoteImageLauncher.launch("image/*") }
        }
        box.addView(etTitle)
        box.addView(etBody)
        box.addView(btnPickImg)

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "ملاحظة معنونة جديدة" else "تعديل الملاحظة")
            .setView(box)
            .setPositiveButton("حفظ") { _, _ ->
                val title = etTitle.text.toString().trim().ifBlank { "ملاحظة" }
                val body = etBody.text.toString().trim()
                val img = pendingSharedImageUri?.toString() ?: existing?.imageUri
                val list = extraNotesMap.getOrPut(key) { mutableListOf() }
                if (existing != null) {
                    val idx = list.indexOfFirst { it.id == existing.id }
                    if (idx >= 0) list[idx] = existing.copy(title = title, body = body, imageUri = img)
                } else {
                    list.add(0, ExtraNote(UUID.randomUUID().toString(), title, body, img))
                }
                pendingSharedText = null
                pendingSharedImageUri = null
                saveExtraNotesMap()
                renderFilteredList()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showSingleExtraNoteActions(item: TrackedEntry, note: ExtraNote) {
        val key = normalizePhoneKey(item.phoneNumber)
        val formattedText = buildFormattedNoteShareText(item, note)
        AlertDialog.Builder(this)
            .setTitle(note.title)
            .setMessage(note.body.ifBlank { "(مرفق صورة)" })
            .setPositiveButton("إرسال لواتساب") { _, _ ->
                if (!note.imageUri.isNullOrBlank()) {
                    shareNoteWithImage(formattedText, Uri.parse(note.imageUri), "com.whatsapp")
                } else {
                    ActionHelper.openWhatsApp(this, item.phoneNumber, formattedText)
                }
            }
            .setNeutralButton("مشاركة") { _, _ ->
                if (!note.imageUri.isNullOrBlank()) {
                    shareNoteWithImage(formattedText, Uri.parse(note.imageUri), null)
                } else {
                    shareTextOnly(formattedText)
                }
            }
            .setNegativeButton("حذف") { _, _ ->
                extraNotesMap[key]?.removeAll { it.id == note.id }
                saveExtraNotesMap()
                renderFilteredList()
            }
            .show()
    }

    private fun buildFormattedNoteShareText(item: TrackedEntry, note: ExtraNote? = null): String {
        val name = resolveDisplayName(item)
        val key = normalizePhoneKey(item.phoneNumber)
        val extras = extraNotesMap[key].orEmpty()
        return buildString {
            append("الاسم: $name\n")
            append("الرقم: ${item.phoneNumber}\n")
            if (item.note.isNotBlank()) append("ملاحظة سريعة: ${item.note}\n")
            if (note != null) {
                append("• ${note.title}: ${note.body}\n")
            } else if (extras.isNotEmpty()) {
                append("الملاحظات:\n")
                extras.forEach { append("• ${it.title}: ${it.body}\n") }
            }
        }.trim()
    }

    private fun shareEntryWithNotes(item: TrackedEntry, includeImageUri: String?) {
        val text = buildFormattedNoteShareText(item)
        if (!includeImageUri.isNullOrBlank()) {
            shareNoteWithImage(text, Uri.parse(includeImageUri), null)
        } else {
            shareTextOnly(text)
        }
    }

    private fun shareTextOnly(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "مشاركة النص والملاحظات"))
    }

    private fun shareNoteWithImage(text: String, rawUri: Uri, targetPackage: String?) {
        try {
            val contentUri = if (rawUri.scheme == "file") {
                val file = File(rawUri.path ?: return)
                FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            } else {
                rawUri
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_TEXT, text)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (targetPackage != null) setPackage(targetPackage)
            }
            startActivity(Intent.createChooser(intent, "مشاركة الصورة والملاحظات"))
        } catch (e: Exception) {
            Log.e("CallTracker", "تعذر مشاركة الصورة", e)
            shareTextOnly(text)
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
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 3 }
            setOnClickListener { resetCustomFilters(); currentFilterMode = FilterMode.ALL_INACTIVE; renderFilteredList() }
        }

        btnWeekday = Button(this).apply {
            text = "يوم أسبوع"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 3; marginEnd = 3 }
            setOnClickListener { showWeekdayPickerDialog() }
        }

        btnSort = Button(this).apply {
            text = "فرز"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 3; marginEnd = 3 }
            setOnClickListener { showSortAndFilterDialog() }
        }

        btnReminders = Button(this).apply {
            text = "التذكيرات"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 3 }
            setOnClickListener { resetCustomFilters(); currentFilterMode = FilterMode.REMINDERS_LIST; renderFilteredList() }
        }

        row1.addView(btnAll); row1.addView(btnWeekday); row1.addView(btnSort); row1.addView(btnReminders)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 0)
        }

        btnTheme = Button(this).apply {
            text = if (isDarkMode) "نهاري" else "داكن"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 3 }
            setOnClickListener {
                isDarkMode = !isDarkMode
                getSharedPreferences(settingsPrefsName, Context.MODE_PRIVATE).edit().putBoolean(darkModeKey, isDarkMode).apply()
                btnTheme.text = if (isDarkMode) "نهاري" else "داكن"
                applyThemeColors()
                renderFilteredList()
            }
        }

        btnOldArchive = Button(this).apply {
            text = "+120ي"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 3; marginEnd = 3 }
            setOnClickListener { resetCustomFilters(); currentFilterMode = FilterMode.OLD_ARCHIVE_120_PLUS; renderFilteredList() }
        }

        btnNotes = Button(this).apply {
            text = "الملاحظات"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 3; marginEnd = 3 }
            setOnClickListener { resetCustomFilters(); currentFilterMode = FilterMode.NOTES_ONLY; renderFilteredList() }
        }

        btnBackup = Button(this).apply {
            text = "نسخ/شطب"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 3 }
            setOnClickListener { showBackupAndIgnoredMenu() }
        }

        row2.addView(btnTheme); row2.addView(btnOldArchive); row2.addView(btnNotes); row2.addView(btnBackup)

        tvFilterStatus = TextView(this).apply {
            text = "عرض: المنقطعة منذ $inactiveDaysThreshold أيام"
            textSize = 13f
            setPadding(4, 8, 4, 4)
        }

        container.addView(etSearch); container.addView(row1); container.addView(row2); container.addView(tvFilterStatus)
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
        etSearch.setBackgroundColor(inputBg); etSearch.setTextColor(inputText); etSearch.setHintTextColor(hintText)
        for (btn in listOf(btnAll, btnWeekday, btnSort, btnTheme, btnOldArchive, btnNotes, btnBackup)) {
            btn.setBackgroundColor(btnBg); btn.setTextColor(btnText)
        }
        updateRemindersButtonBadge()
    }

    private fun showActionDialog(item: TrackedEntry) {
        val displayName = resolveDisplayName(item)
        val key = normalizePhoneKey(item.phoneNumber)
        val extrasCount = extraNotesMap[key]?.size ?: 0
        val minutes = item.totalDurationSeconds / 60L
        val lastDayName = formatDayOnly(item.lastTimestamp)
        val msg = buildString {
            append("الرقم: ${item.phoneNumber}\n")
            append("الإجمالي: ${item.callsCount} مكالمة • ${minutes} دقيقة (${item.callArrow} ${item.callTypeLabel})\n")
            append("آخر اتصال: منذ ${item.daysAgo}ي ($lastDayName)\n")
            append("الفترة: من ${formatDateKey(item.firstTimestamp)} إلى ${formatDateKey(item.lastTimestamp)}")
            if (item.note.isNotBlank()) append("\nملاحظة: ${item.note}")
            if (extrasCount > 0) append("\nملاحظات خارجية: $extrasCount")
        }

        AlertDialog.Builder(this)
            .setTitle(displayName)
            .setMessage(msg)
            .setPositiveButton("اتصال") { _, _ -> onCallClick(FollowUpContact(item.phoneNumber, displayName, item.statusCode, item.lastTimestamp)) }
            .setNegativeButton("واتساب") { _, _ -> onWhatsAppClick(FollowUpContact(item.phoneNumber, displayName, item.statusCode, item.lastTimestamp)) }
            .setNeutralButton("خيارات") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle(displayName)
                    .setItems(
                        arrayOf(
                            "ملاحظات الشخص ($extrasCount)",
                            "مشاركة النص مع الملاحظات",
                            "تذكير",
                            "شطب مؤقت",
                            "شطب نهائي"
                        )
                    ) { _, which ->
                        when (which) {
                            0 -> showNotesHubForEntry(item)
                            1 -> shareEntryWithNotes(item, extraNotesMap[key]?.firstOrNull()?.imageUri)
                            2 -> showScheduleReminderDialog(item)
                            3 -> ignorePhoneNumberTemporarily(item.phoneNumber)
                            4 -> ignorePhoneNumberPermanently(item)
                        }
                    }
                    .show()
            }
            .show()
    }

    private fun showSortAndFilterDialog() {
        val options = arrayOf("فرز: الأكثر تواصلًا", "فرز: الأحدث تاريخًا", "فرز: الأطول انقطاعًا", "فلترة: أيام بين فترة وفترة", "فلترة: من تاريخ إلى تاريخ", "فلترة: يوم واحد محدد")
        AlertDialog.Builder(this).setTitle("الفرز والفلترة").setItems(options) { _, which ->
            when (which) {
                0 -> { currentSortMode = SortMode.MOST_CONTACTED; renderFilteredList() }
                1 -> { currentSortMode = SortMode.NEWEST_DATE; renderFilteredList() }
                2 -> { currentSortMode = SortMode.LONGEST_INACTIVE; renderFilteredList() }
                3 -> showBetweenDaysDialog()
                4 -> pickDateRangeStart()
                5 -> showSpecificDatePickerDialog()
            }
        }.setNegativeButton("إغلاق", null).show()
    }

    private fun loadIgnoredPhonesSets(): Pair<MutableSet<String>, MutableSet<String>> {
        val tempSet = mutableSetOf<String>(); val permSet = mutableSetOf<String>()
        try {
            val prefs = getSharedPreferences(ignoredPrefsName, Context.MODE_PRIVATE)
            prefs.getString(ignoredKey, null)?.let { JSONArray(it) }?.let { arr ->
                for (i in 0 until arr.length()) normalizePhoneKey(arr.optString(i, "")).takeIf { k -> k.isNotBlank() }?.let(tempSet::add)
            }
            prefs.getString(permanentIgnoredKey, null)?.let { JSONArray(it) }?.let { arr ->
                for (i in 0 until arr.length()) normalizePhoneKey(arr.optString(i, "")).takeIf { k -> k.isNotBlank() }?.let(permSet::add)
            }
        } catch (_: Exception) {}
        return tempSet to permSet
    }

    private fun saveIgnoredPhonesSets() {
        getSharedPreferences(ignoredPrefsName, Context.MODE_PRIVATE).edit()
            .putString(ignoredKey, JSONArray(ignoredPhonesSet.toList()).toString())
            .putString(permanentIgnoredKey, JSONArray(permanentlyIgnoredPhonesSet.toList()).toString()).apply()
    }

    private fun isPhoneIgnored(key: String): Boolean = key in ignoredPhonesSet || key in permanentlyIgnoredPhonesSet

    private fun ignorePhoneNumberTemporarily(phoneNumber: String) {
        val key = normalizePhoneKey(phoneNumber); if (key.isBlank()) return
        ignoredPhonesSet.add(key); saveIgnoredPhonesSets(); renderFilteredList()
    }

    private fun ignorePhoneNumberPermanently(item: TrackedEntry) {
        val key = normalizePhoneKey(item.phoneNumber); if (key.isBlank()) return
        permanentlyIgnoredPhonesSet.add(key); ignoredPhonesSet.remove(key); remindersMap.remove(key)
        saveIgnoredPhonesSets(); saveRemindersMap(); updateRemindersButtonBadge()
        lifecycleScope.launch(Dispatchers.IO) {
            val map = loadArchiveMap(); map.remove(key); saveArchiveMap(map)
            withContext(Dispatchers.Main) { syncAndLoadData() }
        }
    }

    private fun showIgnoredPhonesDialog() {
        val items = ignoredPhonesSet.toList().sorted()
        if (items.isEmpty()) { Toast.makeText(this, "لا توجد أرقام مشطوبة مؤقتًا", Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(this).setTitle("الأرقام المشطوبة مؤقتًا (${items.size})").setItems(items.toTypedArray()) { _, w ->
            ignoredPhonesSet.remove(items[w]); saveIgnoredPhonesSets(); syncAndLoadData()
        }.setNegativeButton("إغلاق", null).show()
    }

    private fun showBackupAndIgnoredMenu() {
        AlertDialog.Builder(this).setTitle("النسخ الاحتياطي والأرقام المشطوبة").setItems(
            arrayOf("حفظ نسخة احتياطية في التنزيلات", "استيراد نسخة احتياطية", "الأرقام المشطوبة مؤقتًا (${ignoredPhonesSet.size})", "المشطوبة نهائيًا: ${permanentlyIgnoredPhonesSet.size}")
        ) { _, w ->
            when (w) {
                0 -> exportBackupToDownloads()
                1 -> importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                2 -> showIgnoredPhonesDialog()
            }
        }.setNegativeButton("إغلاق", null).show()
    }

    private fun endOfTodayMillis(): Long = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59); set(Calendar.SECOND, 59); set(Calendar.MILLISECOND, 999) }.timeInMillis
    private fun getDueOrTodayReminders(): List<FollowUpReminder> = remindersMap.values.filter { !isPhoneIgnored(it.phoneKey) && it.dueTimestamp <= endOfTodayMillis() }.sortedBy { it.dueTimestamp }

    private fun updateRemindersButtonBadge() {
        val now = System.currentTimeMillis(); val due = getDueOrTodayReminders(); val overdue = due.count { it.dueTimestamp <= now }
        if (overdue > 0) { btnReminders.text = "تذكير ($overdue)"; btnReminders.setBackgroundColor(Color.parseColor("#C62828")); btnReminders.setTextColor(Color.WHITE) }
        else {
            val btnBg = if (isDarkMode) Color.parseColor("#242424") else Color.parseColor("#E8ECEF")
            val btnText = if (isDarkMode) Color.WHITE else Color.parseColor("#111111")
            btnReminders.text = if (due.isNotEmpty()) "تذكير (${due.size})" else "التذكيرات"
            btnReminders.setBackgroundColor(btnBg); btnReminders.setTextColor(btnText)
        }
    }

    private fun loadRemindersMap(): MutableMap<String, FollowUpReminder> {
        val map = mutableMapOf<String, FollowUpReminder>()
        try {
            val raw = getSharedPreferences(remindersPrefsName, Context.MODE_PRIVATE).getString(remindersKey, null) ?: return map
            val root = JSONObject(raw)
            root.keys().forEach { k ->
                val obj = root.optJSONObject(k) ?: return@forEach
                val phone = obj.optString("phoneNumber", ""); val due = obj.optLong("dueTimestamp", 0L)
                if (phone.isNotBlank() && due > 0L) {
                    val repeat = RepeatMode.entries.firstOrNull { it.name == obj.optString("repeatMode", "NONE") } ?: RepeatMode.NONE
                    map[k] = FollowUpReminder(k, phone, obj.optString("name", "").takeIf { it.isNotBlank() }, due, repeat)
                }
            }
        } catch (_: Exception) {}
        return map
    }

    private fun saveRemindersMap() {
        val root = JSONObject()
        remindersMap.forEach { (k, r) -> root.put(k, JSONObject().apply { put("phoneNumber", r.phoneNumber); put("name", r.name ?: ""); put("dueTimestamp", r.dueTimestamp); put("repeatMode", r.repeatMode.name) }) }
        getSharedPreferences(remindersPrefsName, Context.MODE_PRIVATE).edit().putString(remindersKey, root.toString()).apply()
    }

    private fun showScheduleReminderDialog(item: TrackedEntry) {
        val cal = Calendar.getInstance(); val displayName = resolveDisplayName(item)
        val days = arrayOf("اليوم", "غدًا", "السبت القادم", "الأحد القادم", "الإثنين القادم", "الثلاثاء القادم", "الأربعاء القادم", "الخميس القادم", "الجمعة القادم")
        var offset = 0; var targetDay: Int? = null
        AlertDialog.Builder(this).setTitle("تذكير لـ: $displayName").setSingleChoiceItems(days, 0) { _, w ->
            offset = 0; targetDay = when (w) { 1 -> { offset = 1; null }; 2 -> Calendar.SATURDAY; 3 -> Calendar.SUNDAY; 4 -> Calendar.MONDAY; 5 -> Calendar.TUESDAY; 6 -> Calendar.WEDNESDAY; 7 -> Calendar.THURSDAY; 8 -> Calendar.FRIDAY; else -> null }
        }.setPositiveButton("اختيار الوقت") { _, _ ->
            TimePickerDialog(this, { _, h, m ->
                val dueCal = Calendar.getInstance().apply {
                    if (targetDay != null) while (get(Calendar.DAY_OF_WEEK) != targetDay) add(Calendar.DAY_OF_YEAR, 1) else add(Calendar.DAY_OF_YEAR, offset)
                    set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }
                showRepeatModeDialog(item, dueCal.timeInMillis)
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false).show()
        }.setNegativeButton("إغلاق", null).show()
    }

    private fun showRepeatModeDialog(item: TrackedEntry, dueTimestamp: Long) {
        AlertDialog.Builder(this).setTitle("تكرار التذكير").setItems(RepeatMode.entries.map { it.label }.toTypedArray()) { _, w ->
            val key = normalizePhoneKey(item.phoneNumber)
            remindersMap[key] = FollowUpReminder(key, item.phoneNumber, resolveDisplayName(item), dueTimestamp, RepeatMode.entries[w])
            saveRemindersMap(); updateRemindersButtonBadge(); renderFilteredList()
        }.show()
    }

    private fun exportBackupToDownloads() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val root = JSONObject().apply {
                    put("exportedAt", System.currentTimeMillis())
                    put("records", JSONObject(getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE).getString(archiveKey, "{}") ?: "{}"))
                    put("extraNotes", JSONObject(getSharedPreferences(extraNotesPrefsName, Context.MODE_PRIVATE).getString(extraNotesKey, "{}") ?: "{}"))
                }
                val bytes = root.toString(2).toByteArray(Charsets.UTF_8)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, backupFileName); put(MediaStore.Downloads.MIME_TYPE, "application/json"); put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS); put(MediaStore.Downloads.IS_PENDING, 1) }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@launch
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0); contentResolver.update(uri, values, null, null)
                } else {
                    FileOutputStream(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), backupFileName)).use { it.write(bytes) }
                }
                withContext(Dispatchers.Main) { Toast.makeText(this@MainActivity, "تم الحفظ في التنزيلات/$backupFileName", Toast.LENGTH_LONG).show() }
            } catch (_: Exception) {}
        }
    }

    private fun importBackupFromUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val text = contentResolver.openInputStream(uri)?.use { BufferedReader(InputStreamReader(it)).readText() } ?: return@launch
                val root = JSONObject(text)
                root.optJSONObject("records")?.let { getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE).edit().putString(archiveKey, it.toString()).apply() }
                root.optJSONObject("extraNotes")?.let { getSharedPreferences(extraNotesPrefsName, Context.MODE_PRIVATE).edit().putString(extraNotesKey, it.toString()).apply() }
                extraNotesMap = loadExtraNotesMap()
                withContext(Dispatchers.Main) { syncAndLoadData() }
            } catch (_: Exception) {}
        }
    }

    private fun showBetweenDaysDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 24, 40, 12) }
        val etFrom = EditText(this).apply { hint = "من يوم"; inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        val etTo = EditText(this).apply { hint = "إلى يوم"; inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        box.addView(etFrom); box.addView(etTo)
        AlertDialog.Builder(this).setTitle("الأيام بين فترة وفترة").setView(box).setPositiveButton("تطبيق") { _, _ ->
            val f = etFrom.text.toString().toLongOrNull(); val t = etTo.text.toString().toLongOrNull()
            if (f != null && t != null && t >= f) { resetCustomFilters(); minDaysFilter = f; maxDaysFilter = t; currentFilterMode = FilterMode.DAYS_BETWEEN; renderFilteredList() }
        }.setNegativeButton("إلغاء", null).show()
    }

    private fun pickDateRangeStart() {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d -> pickDateRangeEnd(Calendar.getInstance().apply { set(y, m, d, 0, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis) }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun pickDateRangeEnd(startMillis: Long) {
        val cal = Calendar.getInstance().apply { timeInMillis = startMillis }
        DatePickerDialog(this, { _, y, m, d ->
            val end = Calendar.getInstance().apply { set(y, m, d, 23, 59, 59); set(Calendar.MILLISECOND, 999) }.timeInMillis
            if (end >= startMillis) { resetCustomFilters(); startDateMillisFilter = startMillis; endDateMillisFilter = end; currentFilterMode = FilterMode.DATE_RANGE; renderFilteredList() }
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun dayLabelForCalendarDay(calDay: Int): String = when (calDay) {
        Calendar.SATURDAY -> "السبت"; Calendar.SUNDAY -> "الأحد"; Calendar.MONDAY -> "الإثنين"; Calendar.TUESDAY -> "الثلاثاء"; Calendar.WEDNESDAY -> "الأربعاء"; Calendar.THURSDAY -> "الخميس"; Calendar.FRIDAY -> "الجمعة"; else -> "اليوم"
    }

    private fun showWeekdayPickerDialog() {
        val days = arrayOf("السبت" to Calendar.SATURDAY, "الأحد" to Calendar.SUNDAY, "الإثنين" to Calendar.MONDAY, "الثلاثاء" to Calendar.TUESDAY, "الأربعاء" to Calendar.WEDNESDAY, "الخميس" to Calendar.THURSDAY, "الجمعة" to Calendar.FRIDAY)
        val today = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
        AlertDialog.Builder(this).setTitle("يوم الأسبوع").setSingleChoiceItems(days.map { it.first }.toTypedArray(), days.indexOfFirst { it.second == today }.coerceAtLeast(0)) { d, w ->
            resetCustomFilters(); currentFilterMode = FilterMode.DAY_OF_WEEK; selectedDayOfWeekLabel = days[w].first; selectedCalendarDayOfWeek = days[w].second; renderFilteredList(); d.dismiss()
        }.setNegativeButton("إغلاق", null).show()
    }

    private fun showSpecificDatePickerDialog() {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d -> resetCustomFilters(); currentFilterMode = FilterMode.SPECIFIC_DATE; selectedSpecificDateKey = formatDateKey(Calendar.getInstance().apply { set(y, m, d) }.timeInMillis); renderFilteredList() }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun hasAllPermissions(): Boolean = requiredPermissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    private fun checkAndRequestPermissions() { requiredPermissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }.takeIf { it.isNotEmpty() }?.let { permissionLauncher.launch(it.toTypedArray()) } }

    private data class TrackedEntry(val phoneNumber: String, val name: String?, val callTypeLabel: String, val callArrow: String, val statusCode: String, val firstTimestamp: Long, val lastTimestamp: Long, val callsCount: Int, val totalDurationSeconds: Long, val daysAgo: Long, val note: String = "")

    private fun normalizePhoneKey(raw: String): String {
        var digits = raw.replace(Regex("[^0-9]"), "")
        if (digits.startsWith("00")) digits = digits.drop(2)
        for (prefix in listOf("967", "966", "971", "20")) if (digits.startsWith(prefix) && digits.length - prefix.length >= 7) { digits = digits.drop(prefix.length); break }
        return if (digits.length > 9) digits.takeLast(9) else digits
    }

    private fun resolveDisplayName(item: TrackedEntry): String {
        val key = normalizePhoneKey(item.phoneNumber)
        return contactsNameByKey[key]?.takeIf { it.isNotBlank() } ?: item.name?.takeIf { it.isNotBlank() && normalizePhoneKey(it) != key } ?: item.phoneNumber
    }

    private fun formatDateKey(ts: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))
    private fun formatTimeOnly(ts: Long): String = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(ts))
    private fun formatDayOnly(ts: Long): String = dayLabelForCalendarDay(Calendar.getInstance().apply { timeInMillis = ts }.get(Calendar.DAY_OF_WEEK))
    private fun formatArabicDayDateAndTime(ts: Long): String = "${formatDayOnly(ts)} ${formatDateKey(ts)} • ${formatTimeOnly(ts)}"

    private fun loadArchiveMap(): MutableMap<String, TrackedEntry> {
        val map = mutableMapOf<String, TrackedEntry>()
        try {
            val raw = getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE).getString(archiveKey, null) ?: return map
            val root = JSONObject(raw)
            root.keys().forEach { k ->
                val obj = root.optJSONObject(k) ?: return@forEach
                val phone = obj.optString("phoneNumber", ""); val ts = obj.optLong("lastTimestamp", 0L)
                if (phone.isNotBlank() && ts > 0L) {
                    map[k] = TrackedEntry(phone, obj.optString("name", "").takeIf { it.isNotBlank() }, obj.optString("callTypeLabel", "مكالمة"), obj.optString("callArrow", "•"), obj.optString("statusCode", "UNREACHED"), obj.optLong("firstTimestamp", ts).let { if (it <= 0L) ts else it }, ts, obj.optInt("callsCount", 1).coerceAtLeast(1), obj.optLong("totalDurationSeconds", 0L).coerceAtLeast(0L), 0L, obj.optString("note", ""))
                }
            }
        } catch (_: Exception) {}
        return map
    }

    private fun saveArchiveMap(map: Map<String, TrackedEntry>) {
        val root = JSONObject()
        map.forEach { (k, e) -> root.put(k, JSONObject().apply { put("phoneNumber", e.phoneNumber); put("name", e.name ?: ""); put("callTypeLabel", e.callTypeLabel); put("callArrow", e.callArrow); put("statusCode", e.statusCode); put("firstTimestamp", e.firstTimestamp); put("lastTimestamp", e.lastTimestamp); put("callsCount", e.callsCount); put("totalDurationSeconds", e.totalDurationSeconds); put("note", e.note) }) }
        getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE).edit().putString(archiveKey, root.toString()).apply()
    }

    private fun updateNoteForNumber(phoneNumber: String, newNote: String) {
        val key = normalizePhoneKey(phoneNumber); if (key.isBlank()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val map = loadArchiveMap(); val existing = map[key] ?: return@launch
            map[key] = existing.copy(note = newNote.trim()); saveArchiveMap(map)
            withContext(Dispatchers.Main) { syncAndLoadData() }
        }
    }

    private fun loadAllContactsNamesMap(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return map
        try {
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME), null, null, null)?.use { c ->
                val ni = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER); val di = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val num = if (ni >= 0) c.getString(ni) else null; val name = if (di >= 0) c.getString(di)?.trim() else null
                    val k = num?.let(::normalizePhoneKey).orEmpty()
                    if (k.isNotBlank() && !name.isNullOrBlank() && !map.containsKey(k)) map[k] = name
                }
            }
        } catch (_: Exception) {}
        return map
    }

    private fun syncAndLoadData() {
        lifecycleScope.launch {
            val allEntries = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                contactsNameByKey = loadAllContactsNamesMap()
                val merged = loadArchiveMap()
                val sys = scanLatestFromSystemLog(merged)
                sys.forEach { (key, s) ->
                    if (isPhoneIgnored(key)) return@forEach
                    val ex = merged[key]
                    val resolvedName = contactsNameByKey[key] ?: s.name ?: ex?.name
                    merged[key] = if (ex == null || s.lastTimestamp >= ex.lastTimestamp) s.copy(name = resolvedName, firstTimestamp = minOf(s.firstTimestamp, ex?.firstTimestamp ?: s.firstTimestamp), callsCount = maxOf(s.callsCount, ex?.callsCount ?: 0), totalDurationSeconds = maxOf(s.totalDurationSeconds, ex?.totalDurationSeconds ?: 0L), note = ex?.note.orEmpty()) else ex.copy(name = resolvedName)
                }
                merged.forEach { (k, e) -> contactsNameByKey[k]?.takeIf { it.isNotBlank() }?.let { if (e.name != it) merged[k] = e.copy(name = it) } }
                saveArchiveMap(merged)
                merged.values.filter { !isPhoneIgnored(normalizePhoneKey(it.phoneNumber)) }.map { e ->
                    val days = TimeUnit.MILLISECONDS.toDays((now - e.lastTimestamp).coerceAtLeast(0L))
                    e.copy(name = contactsNameByKey[normalizePhoneKey(e.phoneNumber)] ?: e.name, daysAgo = days)
                }
            }
            allTrackedEntries = allEntries
            val notesCount = allEntries.count { it.note.isNotBlank() || !extraNotesMap[normalizePhoneKey(it.phoneNumber)].isNullOrEmpty() }
            btnNotes.text = if (notesCount > 0) "الملاحظات ($notesCount)" else "الملاحظات"
            updateRemindersButtonBadge()
            renderFilteredList()
        }
    }

    private fun applySort(list: List<TrackedEntry>): List<TrackedEntry> = when (currentSortMode) {
        SortMode.MOST_CONTACTED -> list.sortedWith(compareByDescending<TrackedEntry> { it.callsCount }.thenByDescending { it.totalDurationSeconds }.thenByDescending { it.lastTimestamp })
        SortMode.NEWEST_DATE -> list.sortedByDescending { it.lastTimestamp }
        SortMode.LONGEST_INACTIVE -> list.sortedByDescending { it.daysAgo }
    }

    private fun matchesSearchQuery(entry: TrackedEntry): Boolean {
        if (searchQuery.isBlank()) return true
        val q = searchQuery.lowercase(Locale.getDefault()); val nq = normalizePhoneKey(searchQuery)
        val extraMatch = extraNotesMap[normalizePhoneKey(entry.phoneNumber)].orEmpty().any { it.title.lowercase().contains(q) || it.body.lowercase().contains(q) }
        return resolveDisplayName(entry).lowercase().contains(q) || entry.phoneNumber.contains(q) || (nq.isNotBlank() && normalizePhoneKey(entry.phoneNumber).contains(nq)) || entry.note.lowercase().contains(q) || extraMatch
    }

    private fun buildNotesCategoryRowText(item: TrackedEntry): SpannableString {
        val key = normalizePhoneKey(item.phoneNumber)
        val name = resolveDisplayName(item)
        val extras = extraNotesMap[key].orEmpty()
        val totalNotes = (if (item.note.isNotBlank()) 1 else 0) + extras.size
        val titlesPreview = buildList {
            if (item.note.isNotBlank()) add("سريعة")
            extras.take(3).forEach { add(it.title) }
        }.joinToString(" • ")

        val sb = SpannableStringBuilder()
        val header = "📁 $name ($totalNotes)"
        sb.append(header)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, header.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(if (isDarkMode) Color.WHITE else Color.parseColor("#111111")), 0, header.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        val sub = "\nالعناوين: $titlesPreview"
        val start = sb.length
        sb.append(sub)
        sb.setSpan(ForegroundColorSpan(if (isDarkMode) Color.parseColor("#80CBC4") else Color.parseColor("#00695C")), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.84f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return SpannableString(sb)
    }

    private fun buildStyledRowText(item: TrackedEntry, isInactiveView: Boolean): SpannableString {
        val displayTitle = resolveDisplayName(item)
        val key = normalizePhoneKey(item.phoneNumber)
        val extras = extraNotesMap[key].orEmpty()
        val minutes = item.totalDurationSeconds / 60L
        val statsLine = "${item.callArrow} ${item.callsCount} مكالمة • ${minutes} د • ${formatTimeOnly(item.lastTimestamp)}"
        val lastDayName = formatDayOnly(item.lastTimestamp)
        val rangeLine = if (isInactiveView) "من ${formatDateKey(item.firstTimestamp)} إلى ${formatDateKey(item.lastTimestamp)} (${item.callsCount} مرة) | منذ ${item.daysAgo}ي ($lastDayName)" else "${item.phoneNumber} | منذ ${item.daysAgo}ي ($lastDayName • ${formatDateKey(item.lastTimestamp)})"
        val sb = SpannableStringBuilder()
        sb.append("$displayTitle • $statsLine")
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (item.note.isNotBlank()) { val st = sb.length; sb.append("\nملاحظة: ${item.note}"); sb.setSpan(ForegroundColorSpan(Color.parseColor("#0D47A1")), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        if (extras.isNotEmpty()) { val st = sb.length; sb.append("\n[${extras.first().title}] ${extras.first().body.take(40)}"); sb.setSpan(ForegroundColorSpan(Color.parseColor("#00796B")), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        val sd = sb.length; sb.append("\n$rangeLine"); sb.setSpan(RelativeSizeSpan(0.72f), sd, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return SpannableString(sb)
    }

    private fun renderFilteredList() {
        val notesEntries = allTrackedEntries
            .filter { it.note.isNotBlank() || !extraNotesMap[normalizePhoneKey(it.phoneNumber)].isNullOrEmpty() }
            .sortedBy { resolveDisplayName(it) }

        btnNotes.text = if (notesEntries.isNotEmpty()) "الملاحظات (${notesEntries.size})" else "الملاحظات"
        updateRemindersButtonBadge()

        if (currentFilterMode == FilterMode.NOTES_ONLY) {
            val displayedNotes = notesEntries.filter(::matchesSearchQuery)
            tvFilterStatus.text = "تصنيف الملاحظات حسب الاسم (${displayedNotes.size})"
            val rows: List<CharSequence> = if (displayedNotes.isEmpty()) {
                listOf("لا توجد ملاحظات مسجلة حتى الآن.")
            } else {
                displayedNotes.map(::buildNotesCategoryRowText)
            }
            lvCalls.adapter = object : ArrayAdapter<CharSequence>(this, android.R.layout.simple_list_item_1, rows) {
                override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                    val v = super.getView(position, convertView, parent)
                    v.findViewById<TextView>(android.R.id.text1).apply { textSize = 15f; setPadding(22, 18, 22, 18) }
                    return v
                }
            }
            lvCalls.setOnItemClickListener { _, _, pos, _ ->
                if (pos in displayedNotes.indices) showNotesHubForEntry(displayedNotes[pos])
            }
            return
        }

        if (currentFilterMode == FilterMode.REMINDERS_LIST) {
            val list = getDueOrTodayReminders()
            tvFilterStatus.text = "التواصل المطلوب اليوم/الفائت (${list.size})"
            val rows = if (list.isEmpty()) listOf("لا توجد مواعيد تواصل مستحقة اليوم.") else list.map { "${contactsNameByKey[it.phoneKey] ?: it.name ?: it.phoneNumber} • ${formatArabicDayDateAndTime(it.dueTimestamp)}" }
            lvCalls.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, rows)
            return
        }

        val isInactiveView = currentFilterMode == FilterMode.ALL_INACTIVE
        val modeFiltered = when (currentFilterMode) {
            FilterMode.ALL_INACTIVE -> allTrackedEntries.filter { it.daysAgo >= inactiveDaysThreshold && it.daysAgo <= archiveSplitDays }
            FilterMode.OLD_ARCHIVE_120_PLUS -> allTrackedEntries.filter { it.daysAgo > archiveSplitDays }
            FilterMode.DAY_OF_WEEK -> allTrackedEntries.filter { selectedCalendarDayOfWeek != null && Calendar.getInstance().apply { timeInMillis = it.lastTimestamp }.get(Calendar.DAY_OF_WEEK) == selectedCalendarDayOfWeek }
            FilterMode.SPECIFIC_DATE -> allTrackedEntries.filter { formatDateKey(it.lastTimestamp) == selectedSpecificDateKey.orEmpty() }
            FilterMode.DAYS_BETWEEN -> allTrackedEntries.filter { it.daysAgo in (minDaysFilter ?: 0L)..(maxDaysFilter ?: Long.MAX_VALUE) }
            FilterMode.DATE_RANGE -> allTrackedEntries.filter { it.lastTimestamp in (startDateMillisFilter ?: 0L)..(endDateMillisFilter ?: Long.MAX_VALUE) }
            FilterMode.NOTES_ONLY, FilterMode.REMINDERS_LIST -> emptyList()
        }

        val displayed = applySort(modeFiltered.filter(::matchesSearchQuery))
        tvFilterStatus.text = "${currentSortMode.label} (${displayed.size})"
        val rows: List<CharSequence> = if (displayed.isEmpty()) listOf("لا توجد سجلات مطابقة.") else displayed.map { buildStyledRowText(it, isInactiveView) }
        lvCalls.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, rows)
        lvCalls.setOnItemClickListener { _, _, pos, _ -> if (pos in displayed.indices) showActionDialog(displayed[pos]) }
    }

    private fun scanLatestFromSystemLog(existingArchive: Map<String, TrackedEntry>): Map<String, TrackedEntry> {
        val map = mutableMapOf<String, TrackedEntry>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return map
        contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION), null, null, "${CallLog.Calls.DATE} DESC")?.use { c ->
            val ni = c.getColumnIndex(CallLog.Calls.NUMBER); val di = c.getColumnIndex(CallLog.Calls.CACHED_NAME); val ti = c.getColumnIndex(CallLog.Calls.TYPE); val dai = c.getColumnIndex(CallLog.Calls.DATE); val duri = c.getColumnIndex(CallLog.Calls.DURATION)
            while (c.moveToNext()) {
                val raw = if (ni >= 0) c.getString(ni) else null; val date = if (dai >= 0) c.getLong(dai) else 0L
                if (raw.isNullOrBlank() || date <= 0L) continue
                val clean = raw.trim().replace(Regex("\\s+"), ""); val key = normalizePhoneKey(clean)
                if (key.isBlank() || isPhoneIgnored(key)) continue
                val dur = if (duri >= 0) c.getLong(duri).coerceAtLeast(0L) else 0L
                val (label, arrow, code) = when (if (ti >= 0) c.getInt(ti) else -1) {
                    CallLog.Calls.OUTGOING_TYPE -> Triple("صادرة", "↗", "OUTGOING_OLD")
                    CallLog.Calls.INCOMING_TYPE -> Triple("مستلمة", "↙", "INCOMING_OLD")
                    CallLog.Calls.MISSED_TYPE -> Triple("مفقودة", "⤫", "MISSED")
                    else -> Triple("مكالمة", "•", "UNREACHED")
                }
                val prev = map[key]
                if (prev == null) map[key] = TrackedEntry(clean, contactsNameByKey[key] ?: (if (di >= 0) c.getString(di)?.takeIf { it.isNotBlank() } else null) ?: existingArchive[key]?.name, label, arrow, code, date, date, 1, dur, 0L, existingArchive[key]?.note.orEmpty())
                else map[key] = prev.copy(firstTimestamp = minOf(prev.firstTimestamp, date), callsCount = prev.callsCount + 1, totalDurationSeconds = prev.totalDurationSeconds + dur)
            }
        }
        return map
    }

    private fun showEditNoteDialog(item: TrackedEntry) {
        val input = EditText(this).apply { setText(item.note); hint = "اكتب ملاحظة سريعة..."; setPadding(40, 24, 40, 24) }
        AlertDialog.Builder(this).setTitle("ملاحظة: ${resolveDisplayName(item)}").setView(input).setPositiveButton("حفظ") { _, _ -> updateNoteForNumber(item.phoneNumber, input.text.toString()) }.setNegativeButton("إلغاء", null).show()
    }

    fun onCallClick(contact: FollowUpContact) = ActionHelper.dialNumber(this, contact.phoneNumber)
    fun onWhatsAppClick(contact: FollowUpContact) = ActionHelper.openWhatsApp(this, contact.phoneNumber, "")
}
