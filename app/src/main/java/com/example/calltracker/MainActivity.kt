package com.example.calltracker

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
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
        val personName: String,
        val phoneNumber: String,
        val body: String,
        val imageUri: String? = null,
        val createdAt: Long = System.currentTimeMillis(),
        val updatedAt: Long = System.currentTimeMillis()
    )

    private data class CallLogDetail(
        val typeLabel: String,
        val arrow: String,
        val timestamp: Long,
        val durationSec: Long
    )

    private data class CallBreakdown(
        val outgoingCount: Int,
        val outgoingDurationSec: Long,
        val incomingCount: Int,
        val incomingDurationSec: Long,
        val missedCount: Int,
        val lastTimestamp: Long,
        val details: List<CallLogDetail>
    )

    private data class ContactItem(val name: String, val phone: String)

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
    private var weekdayBreakdownByKey: Map<String, CallBreakdown> = emptyMap()
    private var remindersMap: MutableMap<String, FollowUpReminder> = mutableMapOf()
    private var extraNotesMap: MutableMap<String, MutableList<ExtraNote>> = mutableMapOf()
    private var ignoredPhonesSet: MutableSet<String> = mutableSetOf()
    private var permanentlyIgnoredPhonesSet: MutableSet<String> = mutableSetOf()
    private var contactsNameByKey: Map<String, String> = emptyMap()
    private var contactsList: List<ContactItem> = emptyList()

    private var pendingSharedText: String? = null
    private var pendingSharedImageUri: Uri? = null
    private var onImagePickedCallback: ((Uri) -> Unit)? = null
    private var selectedNoteTopicFilter: String? = null
    private val expandedTopicKeys = mutableSetOf<String>()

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
        if (permissions.entries.all { it.value }) {
            contactsNameByKey = loadAllContactsNamesMap()
            syncAndLoadData()
        } else {
            Toast.makeText(this, "التطبيق يحتاج الصلاحيات لقراءة سجل المكالمات", Toast.LENGTH_LONG).show()
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) importBackupFromUri(uri)
    }

    private val pickNoteImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            val cached = copySharedImageToCache(uri) ?: uri
            pendingSharedImageUri = cached
            onImagePickedCallback?.invoke(cached)
        }
    }

    private fun colorBg() = if (isDarkMode) Color.parseColor("#121212") else Color.parseColor("#FFFFFF")
    private fun colorCard() = if (isDarkMode) Color.parseColor("#1E1E1E") else Color.parseColor("#F3F4F6")
    private fun colorFolderBg() = if (isDarkMode) Color.parseColor("#252932") else Color.parseColor("#E5E7EB")
    private fun colorText() = if (isDarkMode) Color.parseColor("#F3F4F6") else Color.parseColor("#111827")
    private fun colorSubText() = if (isDarkMode) Color.parseColor("#9CA3AF") else Color.parseColor("#4B5563")
    private fun colorAccent() = if (isDarkMode) Color.parseColor("#60A5FA") else Color.parseColor("#1D4ED8")
    private fun colorBtnBg() = if (isDarkMode) Color.parseColor("#262626") else Color.parseColor("#E5E7EB")
    private fun colorOverdueRed() = if (isDarkMode) Color.parseColor("#EF4444") else Color.parseColor("#B91C1C")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        isDarkMode = getSharedPreferences(settingsPrefsName, Context.MODE_PRIVATE).getBoolean(darkModeKey, false)
        remindersMap = loadRemindersMap()
        extraNotesMap = loadExtraNotesMap()
        val (tempIgnored, permIgnored) = loadIgnoredPhonesSets()
        ignoredPhonesSet = tempIgnored
        permanentlyIgnoredPhonesSet = permIgnored

        lvCalls = findViewById(R.id.lvCalls)
        rootLayout = (lvCalls.parent as? ViewGroup) ?: (findViewById(android.R.id.content) as ViewGroup)

        setupControlsAboveList()
        applyThemeColors()

        if (hasAllPermissions()) {
            contactsNameByKey = loadAllContactsNamesMap()
            syncAndLoadData()
        } else {
            checkAndRequestPermissions()
        }

        handleIncomingShareIntent(intent)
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
        if (streamUri != null) pendingSharedImageUri = copySharedImageToCache(streamUri) ?: streamUri

        if (pendingSharedText != null || pendingSharedImageUri != null) {
            currentFilterMode = FilterMode.NOTES_ONLY
            renderFilteredList()
            showSaveNoteDialog(
                initialText = pendingSharedText.orEmpty(),
                initialImageUri = pendingSharedImageUri
            )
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

    // ==================== عرض الصورة بملء الشاشة ====================

    private fun showFullScreenImageDialog(uri: Uri) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(16, 24, 16, 24)
        }
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        loadImageIntoView(iv, uri)
        container.addView(iv)

        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            .setView(container)
            .create()
        iv.setOnClickListener { dlg.dismiss() }
        dlg.show()
    }

    // ==================== الملاحظات داخل واجهة التطبيق ====================

    private fun showSaveNoteDialog(
        initialTopic: String = "",
        initialPerson: String = "",
        initialPhone: String = "",
        initialText: String = "",
        initialImageUri: Uri? = null,
        editingNoteId: String? = null,
        editingGroupKey: String? = null
    ) {
        var currentImageUri = initialImageUri
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 16)
            setBackgroundColor(colorBg())
        }

        val ivPreview = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = 420
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = if (currentImageUri != null) View.VISIBLE else View.GONE
            currentImageUri?.let { uri ->
                loadImageIntoView(this, uri)
                setOnClickListener { showFullScreenImageDialog(uri) }
            }
        }

        val btnPickImg = Button(this).apply {
            text = "اختيار / تغيير صورة"
            setBackgroundColor(colorBtnBg())
            setTextColor(colorText())
            setOnClickListener {
                onImagePickedCallback = { uri ->
                    currentImageUri = uri
                    ivPreview.visibility = View.VISIBLE
                    loadImageIntoView(ivPreview, uri)
                    ivPreview.setOnClickListener { showFullScreenImageDialog(uri) }
                }
                pickNoteImageLauncher.launch("image/*")
            }
        }

        val btnPickContact = Button(this).apply {
            text = "اختيار شخص من جهات الاتصال (${contactsList.size})"
            setBackgroundColor(colorBtnBg())
            setTextColor(colorText())
        }

        val etTopic = EditText(this).apply {
            hint = "العنوان / الاسم الرئيسي (مثال: كشوفات / متابعة)"
            setText(initialTopic)
            setTextColor(colorText())
            setHintTextColor(colorSubText())
        }
        val etPerson = EditText(this).apply {
            hint = "اسم الشخص"
            setText(initialPerson)
            setTextColor(colorText())
            setHintTextColor(colorSubText())
        }
        val etPhone = EditText(this).apply {
            hint = "رقم الهاتف (للواتساب أو الرسالة النصية)"
            setText(initialPhone)
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setTextColor(colorText())
            setHintTextColor(colorSubText())
        }
        val etBody = EditText(this).apply {
            hint = "بيان الملاحظة..."
            setText(initialText)
            minLines = 3
            setTextColor(colorText())
            setHintTextColor(colorSubText())
        }

        btnPickContact.setOnClickListener {
            showContactSearchPickerDialog { c ->
                etPerson.setText(c.name)
                etPhone.setText(c.phone)
            }
        }

        box.addView(ivPreview)
        box.addView(btnPickImg)
        box.addView(btnPickContact)
        box.addView(etTopic)
        box.addView(etPerson)
        box.addView(etPhone)
        box.addView(etBody)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 18, 0, 0)
        }
        val btnSave = Button(this).apply {
            text = "حفظ"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 8 }
            setBackgroundColor(colorAccent())
            setTextColor(Color.WHITE)
        }
        val btnResend = Button(this).apply {
            text = "إعادة إرسال"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 8 }
            setBackgroundColor(Color.parseColor("#15803D"))
            setTextColor(Color.WHITE)
        }
        row.addView(btnSave)
        row.addView(btnResend)
        box.addView(row)
        scroll.addView(box)

        val dlg = AlertDialog.Builder(this)
            .setTitle("ملاحظة")
            .setView(scroll)
            .setNegativeButton("إغلاق", null)
            .create()

        fun saveNote(): Pair<String, ExtraNote> {
            val topic = etTopic.text.toString().trim().ifBlank { "عام" }
            val person = etPerson.text.toString().trim().ifBlank { "بدون اسم" }
            val phone = etPhone.text.toString().trim()
            val body = etBody.text.toString().trim()
            val groupKey = "TOPIC_${topic.lowercase(Locale.getDefault())}"
            val now = System.currentTimeMillis()

            if (editingGroupKey != null && editingNoteId != null) {
                extraNotesMap[editingGroupKey]?.removeAll { it.id == editingNoteId }
                if (extraNotesMap[editingGroupKey]?.isEmpty() == true) extraNotesMap.remove(editingGroupKey)
            }

            val note = ExtraNote(
                id = editingNoteId ?: UUID.randomUUID().toString(),
                title = topic,
                personName = person,
                phoneNumber = phone,
                body = body,
                imageUri = currentImageUri?.toString(),
                createdAt = now,
                updatedAt = now
            )
            extraNotesMap.getOrPut(groupKey) { mutableListOf() }.add(0, note)
            expandedTopicKeys.add(groupKey)
            saveExtraNotesMap()
            pendingSharedText = null
            pendingSharedImageUri = null
            currentFilterMode = FilterMode.NOTES_ONLY
            renderFilteredList()
            return groupKey to note
        }

        btnSave.setOnClickListener {
            saveNote()
            Toast.makeText(this, "تم الحفظ", Toast.LENGTH_SHORT).show()
            dlg.dismiss()
        }
        btnResend.setOnClickListener {
            val (_, note) = saveNote()
            dlg.dismiss()
            showResendChannelDialog(listOf(note))
        }
        dlg.show()
    }

    private fun showResendChannelDialog(notesToSend: List<ExtraNote>) {
        if (notesToSend.isEmpty()) return
        val first = notesToSend.first()
        val messageBody = notesToSend.joinToString("\n\n") { n ->
            if (n.body.isNotBlank()) n.body.trim() else n.title.trim()
        }.trim()

        val channels = arrayOf("واتساب", "رسالة نصية (SMS)")
        AlertDialog.Builder(this)
            .setTitle("إعادة إرسال بيان الرسالة")
            .setItems(channels) { _, which ->
                if (which == 0) {
                    if (!first.imageUri.isNullOrBlank()) {
                        shareNoteWithImage(messageBody, Uri.parse(first.imageUri), "com.whatsapp")
                    } else if (first.phoneNumber.isNotBlank()) {
                        ActionHelper.openWhatsApp(this, first.phoneNumber, messageBody)
                    } else {
                        shareTextOnly(messageBody, "com.whatsapp")
                    }
                } else {
                    val smsIntent = Intent(Intent.ACTION_SENDTO).apply {
                        data = Uri.parse("smsto:${first.phoneNumber}")
                        putExtra("sms_body", messageBody)
                    }
                    try {
                        startActivity(smsIntent)
                    } catch (_: Exception) {
                        shareTextOnly(messageBody, null)
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showSelectNotesToResendDialog(topic: String, notes: List<ExtraNote>) {
        val labels = notes.map { "${it.personName}: ${it.body.ifBlank { it.title }.take(40)}" }.toTypedArray()
        val checked = BooleanArray(notes.size) { true }
        AlertDialog.Builder(this)
            .setTitle("اختر الملاحظات لإرسالها ($topic)")
            .setMultiChoiceItems(labels, checked) { _, i, isChecked -> checked[i] = isChecked }
            .setPositiveButton("متابعة") { _, _ ->
                val chosen = notes.filterIndexed { i, _ -> checked[i] }
                if (chosen.isNotEmpty()) showResendChannelDialog(chosen)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun loadImageIntoView(imageView: ImageView, uri: Uri) {
        try {
            val stream = if (uri.scheme == "file") {
                File(uri.path ?: return).inputStream()
            } else {
                contentResolver.openInputStream(uri)
            }
            stream?.use {
                val bmp = BitmapFactory.decodeStream(it)
                if (bmp != null) imageView.setImageBitmap(bmp)
            }
        } catch (_: Exception) {
        }
    }

    private fun notesForPhoneKey(phoneKey: String): List<ExtraNote> {
        return extraNotesMap.values.flatten().filter { n ->
            n.phoneNumber.isNotBlank() && normalizePhoneKey(n.phoneNumber) == phoneKey
        }
    }

    private fun renderNotesInMainList() {
        val topicEntries = extraNotesMap.entries
            .filter { it.value.isNotEmpty() }
            .map { (key, list) -> key to list }
            .filter { (_, list) ->
                if (searchQuery.isBlank()) return@filter true
                list.any {
                    it.title.contains(searchQuery, true) ||
                        it.personName.contains(searchQuery, true) ||
                        it.body.contains(searchQuery, true)
                }
            }
            .sortedBy { it.second.first().title.lowercase(Locale.getDefault()) }

        val filterBanner = if (selectedNoteTopicFilter != null) " • العنوان: $selectedNoteTopicFilter" else ""
        tvFilterStatus.text = "الملاحظات مرتبة حسب الاسم الرئيسي (${topicEntries.size})$filterBanner"

        val scroll = ScrollView(this).apply { setBackgroundColor(colorBg()) }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 10, 16, 24)
            setBackgroundColor(colorBg())
        }

        val actionBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnNewNote = Button(this).apply {
            text = "+ ملاحظة جديدة"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 6 }
            setBackgroundColor(colorBtnBg())
            setTextColor(colorText())
            setOnClickListener { showSaveNoteDialog(initialTopic = selectedNoteTopicFilter.orEmpty()) }
        }
        val btnClearFilter = Button(this).apply {
            text = if (selectedNoteTopicFilter != null) "كل الأسماء" else "إعادة إرسال"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 6 }
            setBackgroundColor(colorBtnBg())
            setTextColor(colorText())
            setOnClickListener {
                if (selectedNoteTopicFilter != null) {
                    selectedNoteTopicFilter = null
                    renderFilteredList()
                } else {
                    val all = extraNotesMap.values.flatten()
                    if (all.isNotEmpty()) showSelectNotesToResendDialog("الكل", all)
                }
            }
        }
        actionBar.addView(btnNewNote)
        actionBar.addView(btnClearFilter)
        container.addView(actionBar)

        val filteredTopics = if (selectedNoteTopicFilter != null) {
            topicEntries.filter { it.second.first().title == selectedNoteTopicFilter }
        } else {
            topicEntries
        }

        for ((groupKey, notes) in filteredTopics) {
            val topicTitle = notes.first().title
            val isExpanded = groupKey in expandedTopicKeys || filteredTopics.size == 1

            val folderBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(colorFolderBg())
                setPadding(16, 14, 16, 14)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 12 }
            }

            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvTopic = TextView(this).apply {
                val arrow = if (isExpanded) "▾" else "▸"
                text = "$arrow $topicTitle (${notes.size})"
                textSize = 18f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(colorText())
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (groupKey in expandedTopicKeys) expandedTopicKeys.remove(groupKey)
                    else expandedTopicKeys.add(groupKey)
                    renderFilteredList()
                }
            }
            val btnSendTopic = Button(this).apply {
                text = "إرسال"
                textSize = 12f
                setBackgroundColor(colorAccent())
                setTextColor(Color.WHITE)
                setOnClickListener {
                    if (notes.size == 1) showResendChannelDialog(notes)
                    else showSelectNotesToResendDialog(topicTitle, notes)
                }
            }
            headerRow.addView(tvTopic)
            headerRow.addView(btnSendTopic)
            folderBox.addView(headerRow)

            if (isExpanded) {
                for (note in notes) {
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(colorCard())
                        setPadding(16, 12, 16, 12)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = 8 }
                        setOnClickListener {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("${note.personName} — ${note.title}")
                                .setItems(arrayOf("إعادة إرسال", "تعديل", "حذف")) { _, w ->
                                    when (w) {
                                        0 -> showResendChannelDialog(listOf(note))
                                        1 -> showSaveNoteDialog(
                                            note.title,
                                            note.personName,
                                            note.phoneNumber,
                                            note.body,
                                            note.imageUri?.let(Uri::parse),
                                            note.id,
                                            groupKey
                                        )
                                        2 -> {
                                            extraNotesMap[groupKey]?.removeAll { it.id == note.id }
                                            if (extraNotesMap[groupKey]?.isEmpty() == true) extraNotesMap.remove(groupKey)
                                            saveExtraNotesMap()
                                            renderFilteredList()
                                        }
                                    }
                                }
                                .show()
                        }
                    }

                    val tvPerson = TextView(this).apply {
                        text = note.personName
                        textSize = 16f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(colorText())
                    }
                    card.addView(tvPerson)

                    if (note.body.isNotBlank()) {
                        val tvBody = TextView(this).apply {
                            text = note.body
                            textSize = 13.5f
                            setTextColor(colorText())
                        }
                        card.addView(tvBody)
                    }

                    if (!note.imageUri.isNullOrBlank()) {
                        val imgUri = Uri.parse(note.imageUri)
                        val iv = ImageView(this).apply {
                            adjustViewBounds = true
                            maxHeight = 460
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = 8 }
                            setOnClickListener { showFullScreenImageDialog(imgUri) }
                        }
                        loadImageIntoView(iv, imgUri)
                        card.addView(iv)
                    }

                    val tvDate = TextView(this).apply {
                        text = formatArabicDayDateAndTime(note.createdAt)
                        textSize = 11.5f
                        setTextColor(colorSubText())
                    }
                    card.addView(tvDate)
                    folderBox.addView(card)
                }
            }
            container.addView(folderBox)
        }

        scroll.addView(container)
        val idx = rootLayout.indexOfChild(lvCalls)
        if (idx >= 0) {
            rootLayout.removeViewAt(idx)
            scroll.id = R.id.lvCalls
            lvCalls = ListView(this).apply { id = R.id.lvCalls }
            rootLayout.addView(scroll, idx)
        }
    }

    private fun restoreListViewIfNeeded() {
        val existing = rootLayout.findViewById<View>(R.id.lvCalls)
        if (existing !is ListView) {
            val idx = if (existing != null) rootLayout.indexOfChild(existing) else rootLayout.childCount
            if (existing != null) rootLayout.removeViewAt(idx)
            lvCalls = ListView(this).apply {
                id = R.id.lvCalls
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            rootLayout.addView(lvCalls, idx)
            lvCalls.setBackgroundColor(colorBg())
        }
    }

    // ==================== يوم أسبوع + رسالة المتصلين بالترتيب ====================

    private fun computeWeekdayBreakdown(calDay: Int): Map<String, CallBreakdown> {
        val detailsByKey = mutableMapOf<String, MutableList<CallLogDetail>>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return emptyMap()
        }
        val cal = Calendar.getInstance()
        contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            null,
            null,
            "${CallLog.Calls.DATE} ASC"
        )?.use { c ->
            val ni = c.getColumnIndex(CallLog.Calls.NUMBER)
            val ti = c.getColumnIndex(CallLog.Calls.TYPE)
            val di = c.getColumnIndex(CallLog.Calls.DATE)
            val duri = c.getColumnIndex(CallLog.Calls.DURATION)
            while (c.moveToNext()) {
                val raw = if (ni >= 0) c.getString(ni) else null
                val ts = if (di >= 0) c.getLong(di) else 0L
                if (raw.isNullOrBlank() || ts <= 0L) continue
                cal.timeInMillis = ts
                if (cal.get(Calendar.DAY_OF_WEEK) != calDay) continue
                val key = normalizePhoneKey(raw)
                if (key.isBlank() || isPhoneIgnored(key)) continue
                val type = if (ti >= 0) c.getInt(ti) else -1
                val dur = if (duri >= 0) c.getLong(duri).coerceAtLeast(0L) else 0L
                val (label, arrow) = when (type) {
                    CallLog.Calls.OUTGOING_TYPE -> "صادرة" to "↗"
                    CallLog.Calls.INCOMING_TYPE -> "مستلمة" to "↙"
                    CallLog.Calls.MISSED_TYPE -> "فائتة" to "⤫"
                    else -> "مكالمة" to "•"
                }
                detailsByKey.getOrPut(key) { mutableListOf() }.add(CallLogDetail(label, arrow, ts, dur))
            }
        }

        return detailsByKey.mapValues { (_, list) ->
            val outList = list.filter { it.arrow == "↗" }
            val inList = list.filter { it.arrow == "↙" }
            val missList = list.filter { it.arrow == "⤫" }
            CallBreakdown(
                outgoingCount = outList.size,
                outgoingDurationSec = outList.sumOf { it.durationSec },
                incomingCount = inList.size,
                incomingDurationSec = inList.sumOf { it.durationSec },
                missedCount = missList.size,
                lastTimestamp = list.maxOf { it.timestamp },
                details = list.sortedByDescending { it.timestamp }
            )
        }
    }

    private fun buildWeekdaySummaryMessage(list: List<TrackedEntry>, map: Map<String, CallBreakdown>): String {
        val dayLabel = selectedDayOfWeekLabel.orEmpty()
        val ordered = list
            .mapNotNull { item -> map[normalizePhoneKey(item.phoneNumber)]?.let { b -> item to b } }
            .sortedBy { it.second.lastTimestamp }
        if (ordered.isEmpty()) return "لا توجد اتصالات في يوم $dayLabel."
        return buildString {
            append("اتصل بك يوم $dayLabel (مرتبة حسب الوقت):\n")
            ordered.forEachIndexed { idx, (item, b) ->
                val name = resolveDisplayName(item)
                append("${idx + 1}. $name — ${formatTimeOnly(b.lastTimestamp)} (↗${b.outgoingCount} ↙${b.incomingCount} ⤫${b.missedCount})\n")
            }
        }.trim()
    }

    private fun showWeekdayBreakdownDetails(item: TrackedEntry, b: CallBreakdown) {
        val name = resolveDisplayName(item)
        val details = buildString {
            append("الرقم: ${item.phoneNumber}\n")
            append("آخر اتصال: ${formatArabicDayDateAndTime(b.lastTimestamp)}\n")
            append("عدد الاتصالات: ${b.details.size} (↗${b.outgoingCount}  ↙${b.incomingCount}  ⤫${b.missedCount})\n\n")
            b.details.forEach { d ->
                append("${d.arrow} ${d.typeLabel} • ${formatDateKey(d.timestamp)} • ${formatTimeOnly(d.timestamp)} • ${d.durationSec / 60L} د (${d.durationSec % 60L} ث)\n")
            }
        }.trim()

        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(details)
            .setPositiveButton("اتصال") { _, _ ->
                onCallClick(FollowUpContact(item.phoneNumber, name, item.statusCode, item.lastTimestamp))
            }
            .setNegativeButton("واتساب") { _, _ ->
                onWhatsAppClick(FollowUpContact(item.phoneNumber, name, item.statusCode, item.lastTimestamp))
            }
            .setNeutralButton("خيارات") { _, _ -> showActionDialog(item) }
            .show()
    }

    // ==================== عرض القائمة الرئيسية ====================

    private fun renderFilteredList() {
        val totalNotes = extraNotesMap.values.sumOf { it.size }
        btnNotes.text = if (totalNotes > 0) "الملاحظات ($totalNotes)" else "الملاحظات"
        updateRemindersButtonBadge()

        if (currentFilterMode == FilterMode.NOTES_ONLY) {
            renderNotesInMainList()
            return
        }

        restoreListViewIfNeeded()

        if (currentFilterMode == FilterMode.REMINDERS_LIST) {
            val now = System.currentTimeMillis()
            val list = getDueOrTodayReminders().filter { r ->
                searchQuery.isBlank() ||
                    r.name?.contains(searchQuery, true) == true ||
                    r.phoneNumber.contains(searchQuery)
            }
            tvFilterStatus.text = "التواصل المطلوب اليوم/الفائت (${list.size})"
            val rows: List<CharSequence> = if (list.isEmpty()) {
                listOf("لا توجد مواعيد تواصل مستحقة اليوم.")
            } else {
                list.map { r ->
                    val title = contactsNameByKey[r.phoneKey] ?: r.name?.takeIf { it.isNotBlank() } ?: r.phoneNumber
                    val isOverdue = r.dueTimestamp <= now
                    val statusTag = if (isOverdue) "انتهى الوقت — مطلوب الاتصال" else "موعد اليوم"
                    SpannableStringBuilder().apply {
                        append(title)
                        setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(ForegroundColorSpan(if (isOverdue) colorOverdueRed() else colorText()), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        val s = length
                        append("\n$statusTag • ${formatArabicDayDateAndTime(r.dueTimestamp)} • ${r.phoneNumber}")
                        setSpan(ForegroundColorSpan(if (isOverdue) colorOverdueRed() else colorSubText()), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(RelativeSizeSpan(0.8f), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }
            lvCalls.adapter = object : ArrayAdapter<CharSequence>(this, android.R.layout.simple_list_item_1, rows) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent)
                    val tv = v.findViewById<TextView>(android.R.id.text1)
                    val isOverdue = position in list.indices && list[position].dueTimestamp <= now
                    tv.setTextColor(if (isOverdue) colorOverdueRed() else colorText())
                    tv.setPadding(22, 18, 22, 18)
                    return v
                }
            }
            lvCalls.setOnItemClickListener { _, _, pos, _ ->
                if (pos in list.indices) {
                    val r = list[pos]
                    val target = allTrackedEntries.firstOrNull { normalizePhoneKey(it.phoneNumber) == r.phoneKey }
                        ?: TrackedEntry(r.phoneNumber, r.name, "تذكير", "•", "REMINDER", r.dueTimestamp, r.dueTimestamp, 1, 0L, 0L)
                    showActionDialog(target)
                }
            }
            return
        }

        if (currentFilterMode == FilterMode.DAY_OF_WEEK && selectedCalendarDayOfWeek != null) {
            val map = weekdayBreakdownByKey
            val list = allTrackedEntries
                .filter { map.containsKey(normalizePhoneKey(it.phoneNumber)) }
                .distinctBy { normalizePhoneKey(it.phoneNumber) }
                .filter(::matchesSearchQuery)
                .sortedBy { map[normalizePhoneKey(it.phoneNumber)]?.lastTimestamp ?: 0L }

            val summaryMsg = buildWeekdaySummaryMessage(list, map)
            tvFilterStatus.text = "يوم ${selectedDayOfWeekLabel.orEmpty()} (${list.size}) — اضغط لنسخ/إرسال ملخص الأوقات"
            tvFilterStatus.setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("weekday_summary", summaryMsg))
                AlertDialog.Builder(this)
                    .setTitle("ملخص المتصلين — ${selectedDayOfWeekLabel.orEmpty()}")
                    .setMessage(summaryMsg)
                    .setPositiveButton("مشاركة") { _, _ -> shareTextOnly(summaryMsg, null) }
                    .setNegativeButton("تم النسخ", null)
                    .show()
            }

            val rows: List<CharSequence> = if (list.isEmpty()) {
                listOf("لا توجد اتصالات في هذا اليوم.")
            } else {
                list.map { item ->
                    val b = map[normalizePhoneKey(item.phoneNumber)]!!
                    val name = resolveDisplayName(item)
                    val totalCalls = b.details.size
                    val lastInfo = "آخر اتصال: ${formatTimeOnly(b.lastTimestamp)} • عدد الاتصالات: $totalCalls"
                    val arrows = "↗${b.outgoingCount}  ↙${b.incomingCount}  ⤫${b.missedCount}"
                    val notesCount = item.note.isNotBlank().let { if (it) 1 else 0 } + notesForPhoneKey(normalizePhoneKey(item.phoneNumber)).size
                    SpannableStringBuilder().apply {
                        append(name)
                        setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(RelativeSizeSpan(1.2f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        val s = length
                        append("\n$lastInfo  ($arrows)")
                        setSpan(ForegroundColorSpan(colorAccent()), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(RelativeSizeSpan(0.84f), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (notesCount > 0) {
                            val sn = length
                            append("\nملاحظات: $notesCount")
                            setSpan(ForegroundColorSpan(colorSubText()), sn, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            setSpan(RelativeSizeSpan(0.78f), sn, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                }
            }
            lvCalls.adapter = object : ArrayAdapter<CharSequence>(this, android.R.layout.simple_list_item_1, rows) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent)
                    v.findViewById<TextView>(android.R.id.text1).apply {
                        setTextColor(colorText())
                        setPadding(22, 18, 22, 18)
                    }
                    return v
                }
            }
            lvCalls.setOnItemClickListener { _, _, pos, _ ->
                if (pos in list.indices) {
                    val item = list[pos]
                    val b = map[normalizePhoneKey(item.phoneNumber)] ?: return@setOnItemClickListener
                    showWeekdayBreakdownDetails(item, b)
                }
            }
            return
        }

        tvFilterStatus.setOnClickListener(null)

        val isInactiveView = currentFilterMode == FilterMode.ALL_INACTIVE
        val modeFiltered = when (currentFilterMode) {
            FilterMode.ALL_INACTIVE -> allTrackedEntries.filter { it.daysAgo >= inactiveDaysThreshold && it.daysAgo <= archiveSplitDays }
            FilterMode.OLD_ARCHIVE_120_PLUS -> allTrackedEntries.filter { it.daysAgo > archiveSplitDays }
            FilterMode.SPECIFIC_DATE -> allTrackedEntries.filter { formatDateKey(it.lastTimestamp) == selectedSpecificDateKey.orEmpty() }
            FilterMode.DAYS_BETWEEN -> allTrackedEntries.filter { it.daysAgo in (minDaysFilter ?: 0L)..(maxDaysFilter ?: Long.MAX_VALUE) }
            FilterMode.DATE_RANGE -> allTrackedEntries.filter { it.lastTimestamp in (startDateMillisFilter ?: 0L)..(endDateMillisFilter ?: Long.MAX_VALUE) }
            else -> allTrackedEntries
        }
        val displayed = applySort(modeFiltered.distinctBy { normalizePhoneKey(it.phoneNumber) }.filter(::matchesSearchQuery))
        tvFilterStatus.text = "${currentSortMode.label} (${displayed.size})"
        val rows: List<CharSequence> = if (displayed.isEmpty()) {
            listOf("لا توجد سجلات مطابقة.")
        } else {
            displayed.map { buildStyledRowText(it, isInactiveView) }
        }
        lvCalls.adapter = object : ArrayAdapter<CharSequence>(this, android.R.layout.simple_list_item_1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                v.findViewById<TextView>(android.R.id.text1).apply {
                    setTextColor(colorText())
                    setPadding(22, 18, 22, 18)
                }
                return v
            }
        }
        lvCalls.setOnItemClickListener { _, _, pos, _ ->
            if (pos in displayed.indices) showActionDialog(displayed[pos])
        }
    }

    private fun buildStyledRowText(item: TrackedEntry, isInactiveView: Boolean): SpannableString {
        val displayTitle = resolveDisplayName(item)
        val key = normalizePhoneKey(item.phoneNumber)
        val minutes = item.totalDurationSeconds / 60L
        val statsLine = "${item.callArrow} ${item.callsCount} مكالمة • ${minutes} د • ${formatTimeOnly(item.lastTimestamp)}"
        val lastDayName = formatDayOnly(item.lastTimestamp)
        val rangeLine = if (isInactiveView) {
            "من ${formatDateKey(item.firstTimestamp)} إلى ${formatDateKey(item.lastTimestamp)} (${item.callsCount} مرة) | منذ ${item.daysAgo}ي ($lastDayName)"
        } else {
            "${item.phoneNumber} | منذ ${item.daysAgo}ي ($lastDayName • ${formatDateKey(item.lastTimestamp)})"
        }
        val extraNotes = notesForPhoneKey(key)

        return SpannableStringBuilder().apply {
            append(displayTitle)
            setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(1.22f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val s = length
            append("\n$statsLine")
            setSpan(ForegroundColorSpan(colorSubText()), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(0.84f), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            if (item.note.isNotBlank()) {
                val sn = length
                append("\nملاحظة: ${item.note}")
                setSpan(ForegroundColorSpan(colorAccent()), sn, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.82f), sn, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            if (extraNotes.isNotEmpty()) {
                val se = length
                val preview = extraNotes.take(2).joinToString(" | ") { "${it.title}: ${it.body.ifBlank { "صورة" }}" }
                append("\nملاحظات (${extraNotes.size}): $preview")
                setSpan(ForegroundColorSpan(colorAccent()), se, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.78f), se, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            val sd = length
            append("\n$rangeLine")
            setSpan(ForegroundColorSpan(colorSubText()), sd, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(0.74f), sd, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }.let(::SpannableString)
    }

    // ==================== الشطب التلقائي للتذكيرات عند الاتصال أو الاستلام ====================

    private fun autoClearCompletedRemindersFromCallLog() {
        if (remindersMap.isEmpty()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return
        val latestAnsweredOrOutgoingByKey = mutableMapOf<String, Long>()
        contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE),
            null,
            null,
            "${CallLog.Calls.DATE} DESC"
        )?.use { c ->
            val ni = c.getColumnIndex(CallLog.Calls.NUMBER)
            val ti = c.getColumnIndex(CallLog.Calls.TYPE)
            val di = c.getColumnIndex(CallLog.Calls.DATE)
            while (c.moveToNext()) {
                val raw = if (ni >= 0) c.getString(ni) else null
                val type = if (ti >= 0) c.getInt(ti) else -1
                val ts = if (di >= 0) c.getLong(di) else 0L
                if (raw.isNullOrBlank() || ts <= 0L) continue
                if (type == CallLog.Calls.OUTGOING_TYPE || type == CallLog.Calls.INCOMING_TYPE) {
                    val key = normalizePhoneKey(raw)
                    if (key.isNotBlank()) {
                        val prev = latestAnsweredOrOutgoingByKey[key] ?: 0L
                        if (ts > prev) latestAnsweredOrOutgoingByKey[key] = ts
                    }
                }
            }
        }

        var changed = false
        val iterator = remindersMap.entries.iterator()
        while (iterator.hasNext()) {
            val (key, reminder) = iterator.next()
            val lastCallTs = latestAnsweredOrOutgoingByKey[key] ?: 0L
            if (lastCallTs >= reminder.dueTimestamp) {
                iterator.remove()
                changed = true
            }
        }
        if (changed) saveRemindersMap()
    }

    // ==================== الدوال المساعدة والمزامنة ====================

    private fun setupControlsAboveList() {
        val parent = lvCalls.parent as? ViewGroup ?: return
        val idx = parent.indexOfChild(lvCalls)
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
            setOnClickListener { resetCustomFilters(); selectedNoteTopicFilter = null; currentFilterMode = FilterMode.NOTES_ONLY; renderFilteredList() }
        }
        btnBackup = Button(this).apply {
            text = "نسخ/شطب"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = 3 }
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
        parent.addView(container, idx)
    }

    private fun applyThemeColors() {
        rootLayout.setBackgroundColor(colorBg())
        lvCalls.setBackgroundColor(colorBg())
        tvFilterStatus.setTextColor(colorSubText())
        etSearch.setBackgroundColor(colorCard())
        etSearch.setTextColor(colorText())
        etSearch.setHintTextColor(colorSubText())
        for (btn in listOf(btnAll, btnWeekday, btnSort, btnTheme, btnOldArchive, btnNotes, btnBackup)) {
            btn.setBackgroundColor(colorBtnBg())
            btn.setTextColor(colorText())
        }
        updateRemindersButtonBadge()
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
        val today = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
        AlertDialog.Builder(this)
            .setTitle("يوم الأسبوع")
            .setSingleChoiceItems(
                days.map { it.first }.toTypedArray(),
                days.indexOfFirst { it.second == today }.coerceAtLeast(0)
            ) { d, w ->
                resetCustomFilters()
                selectedDayOfWeekLabel = days[w].first
                selectedCalendarDayOfWeek = days[w].second
                weekdayBreakdownByKey = computeWeekdayBreakdown(days[w].second)
                currentFilterMode = FilterMode.DAY_OF_WEEK
                renderFilteredList()
                d.dismiss()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showContactSearchPickerDialog(onSelect: (ContactItem) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 20, 32, 10)
        }
        val etFilter = EditText(this).apply {
            hint = "ابحث بالاسم أو الرقم..."
            setTextColor(colorText())
            setHintTextColor(colorSubText())
        }
        val listView = ListView(this)
        box.addView(etFilter)
        box.addView(listView)
        val dlg = AlertDialog.Builder(this)
            .setTitle("جهات الاتصال (${contactsList.size})")
            .setView(box)
            .setNegativeButton("إغلاق", null)
            .create()

        fun updateList(q: String) {
            val filtered = if (q.isBlank()) contactsList else contactsList.filter {
                it.name.contains(q, true) || it.phone.contains(q)
            }
            listView.adapter = ArrayAdapter(
                this,
                android.R.layout.simple_list_item_1,
                filtered.map { "${it.name} • ${it.phone}" }
            )
            listView.setOnItemClickListener { _, _, pos, _ ->
                onSelect(filtered[pos])
                dlg.dismiss()
            }
        }
        updateList("")
        etFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateList(s?.toString()?.trim().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        dlg.show()
    }

    private fun shareTextOnly(text: String, targetPackage: String?) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            if (targetPackage != null) setPackage(targetPackage)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }, "مشاركة"))
        }
    }

    private fun shareNoteWithImage(text: String, rawUri: Uri, targetPackage: String?) {
        try {
            val contentUri = if (rawUri.scheme == "file") {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", File(rawUri.path ?: return))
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
            try {
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent.createChooser(intent, "مشاركة"))
            }
        } catch (_: Exception) {
            shareTextOnly(text, null)
        }
    }

    private fun showActionDialog(item: TrackedEntry) {
        val displayName = resolveDisplayName(item)
        val minutes = item.totalDurationSeconds / 60L
        val msg = "الرقم: ${item.phoneNumber}\nالإجمالي: ${item.callsCount} مكالمة • ${minutes} د\nآخر اتصال: منذ ${item.daysAgo}ي (${formatDayOnly(item.lastTimestamp)})"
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
                    .setItems(arrayOf("إضافة ملاحظة", "تذكير", "شطب مؤقت", "شطب نهائي")) { _, w ->
                        when (w) {
                            0 -> showSaveNoteDialog(initialTopic = displayName, initialPerson = displayName, initialPhone = item.phoneNumber)
                            1 -> showScheduleReminderDialog(item)
                            2 -> ignorePhoneNumberTemporarily(item.phoneNumber)
                            3 -> ignorePhoneNumberPermanently(item)
                        }
                    }
                    .show()
            }
            .show()
    }

    private fun loadExtraNotesMap(): MutableMap<String, MutableList<ExtraNote>> {
        val map = mutableMapOf<String, MutableList<ExtraNote>>()
        try {
            val raw = getSharedPreferences(extraNotesPrefsName, Context.MODE_PRIVATE).getString(extraNotesKey, null) ?: return map
            val root = JSONObject(raw)
            root.keys().forEach { key ->
                val arr = root.optJSONArray(key) ?: return@forEach
                val list = mutableListOf<ExtraNote>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val created = obj.optLong("createdAt", System.currentTimeMillis())
                    list.add(
                        ExtraNote(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            title = obj.optString("title", "عام"),
                            personName = obj.optString("personName", "بدون اسم"),
                            phoneNumber = obj.optString("phoneNumber", ""),
                            body = obj.optString("body", ""),
                            imageUri = obj.optString("imageUri", "").takeIf { it.isNotBlank() },
                            createdAt = created,
                            updatedAt = obj.optLong("updatedAt", created)
                        )
                    )
                }
                if (list.isNotEmpty()) map[key] = list
            }
        } catch (e: Exception) {
            Log.e("CallTracker", "خطأ في تحميل الملاحظات", e)
        }
        return map
    }

    private fun saveExtraNotesMap() {
        val root = JSONObject()
        extraNotesMap.forEach { (key, list) ->
            root.put(key, JSONArray().apply {
                list.forEach { n ->
                    put(JSONObject().apply {
                        put("id", n.id)
                        put("title", n.title)
                        put("personName", n.personName)
                        put("phoneNumber", n.phoneNumber)
                        put("body", n.body)
                        put("imageUri", n.imageUri ?: "")
                        put("createdAt", n.createdAt)
                        put("updatedAt", n.updatedAt)
                    })
                }
            })
        }
        getSharedPreferences(extraNotesPrefsName, Context.MODE_PRIVATE).edit().putString(extraNotesKey, root.toString()).apply()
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

    private fun showSortAndFilterDialog() {
        val options = arrayOf(
            "فرز: الأكثر تواصلًا",
            "فرز: الأحدث تاريخًا",
            "فرز: الأطول انقطاعًا",
            "فلترة: أيام بين فترة وفترة",
            "فلترة: من تاريخ إلى تاريخ",
            "فلترة: يوم واحد محدد"
        )
        AlertDialog.Builder(this)
            .setTitle("الفرز والفلترة")
            .setItems(options) { _, w ->
                when (w) {
                    0 -> { currentSortMode = SortMode.MOST_CONTACTED; renderFilteredList() }
                    1 -> { currentSortMode = SortMode.NEWEST_DATE; renderFilteredList() }
                    2 -> { currentSortMode = SortMode.LONGEST_INACTIVE; renderFilteredList() }
                    3 -> showBetweenDaysDialog()
                    4 -> pickDateRangeStart()
                    5 -> showSpecificDatePickerDialog()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun loadIgnoredPhonesSets(): Pair<MutableSet<String>, MutableSet<String>> {
        val t = mutableSetOf<String>()
        val p = mutableSetOf<String>()
        try {
            val prefs = getSharedPreferences(ignoredPrefsName, Context.MODE_PRIVATE)
            prefs.getString(ignoredKey, null)?.let { JSONArray(it) }?.let { arr ->
                for (i in 0 until arr.length()) normalizePhoneKey(arr.optString(i, "")).takeIf { it.isNotBlank() }?.let(t::add)
            }
            prefs.getString(permanentIgnoredKey, null)?.let { JSONArray(it) }?.let { arr ->
                for (i in 0 until arr.length()) normalizePhoneKey(arr.optString(i, "")).takeIf { it.isNotBlank() }?.let(p::add)
            }
        } catch (_: Exception) {
        }
        return t to p
    }

    private fun saveIgnoredPhonesSets() {
        getSharedPreferences(ignoredPrefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(ignoredKey, JSONArray(ignoredPhonesSet.toList()).toString())
            .putString(permanentIgnoredKey, JSONArray(permanentlyIgnoredPhonesSet.toList()).toString())
            .apply()
    }

    private fun isPhoneIgnored(key: String): Boolean = key in ignoredPhonesSet || key in permanentlyIgnoredPhonesSet

    private fun ignorePhoneNumberTemporarily(phoneNumber: String) {
        val k = normalizePhoneKey(phoneNumber)
        if (k.isBlank()) return
        ignoredPhonesSet.add(k)
        saveIgnoredPhonesSets()
        renderFilteredList()
    }

    private fun ignorePhoneNumberPermanently(item: TrackedEntry) {
        val k = normalizePhoneKey(item.phoneNumber)
        if (k.isBlank()) return
        permanentlyIgnoredPhonesSet.add(k)
        ignoredPhonesSet.remove(k)
        remindersMap.remove(k)
        saveIgnoredPhonesSets()
        saveRemindersMap()
        updateRemindersButtonBadge()
        lifecycleScope.launch(Dispatchers.IO) {
            val m = loadArchiveMap()
            m.remove(k)
            saveArchiveMap(m)
            withContext(Dispatchers.Main) { syncAndLoadData() }
        }
    }

    private fun showIgnoredPhonesDialog() {
        val items = ignoredPhonesSet.toList().sorted()
        if (items.isEmpty()) {
            Toast.makeText(this, "لا توجد أرقام مشطوبة مؤقتًا", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("الأرقام المشطوبة مؤقتًا (${items.size})")
            .setItems(items.toTypedArray()) { _, w ->
                ignoredPhonesSet.remove(items[w])
                saveIgnoredPhonesSets()
                syncAndLoadData()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showBackupAndIgnoredMenu() {
        AlertDialog.Builder(this)
            .setTitle("النسخ الاحتياطي والأرقام المشطوبة")
            .setItems(
                arrayOf(
                    "حفظ نسخة احتياطية في التنزيلات",
                    "استيراد نسخة احتياطية",
                    "الأرقام المشطوبة مؤقتًا (${ignoredPhonesSet.size})",
                    "المشطوبة نهائيًا: ${permanentlyIgnoredPhonesSet.size}"
                )
            ) { _, w ->
                when (w) {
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

    private fun getDueOrTodayReminders(): List<FollowUpReminder> =
        remindersMap.values.filter { !isPhoneIgnored(it.phoneKey) && it.dueTimestamp <= endOfTodayMillis() }
            .sortedBy { it.dueTimestamp }

    private fun updateRemindersButtonBadge() {
        val now = System.currentTimeMillis()
        val due = getDueOrTodayReminders()
        val overdue = due.count { it.dueTimestamp <= now }
        if (overdue > 0) {
            btnReminders.text = "تذكير ($overdue)"
            btnReminders.setBackgroundColor(Color.parseColor("#C62828"))
            btnReminders.setTextColor(Color.WHITE)
        } else {
            btnReminders.text = if (due.isNotEmpty()) "تذكير (${due.size})" else "التذكيرات"
            btnReminders.setBackgroundColor(colorBtnBg())
            btnReminders.setTextColor(colorText())
        }
    }

    private fun loadRemindersMap(): MutableMap<String, FollowUpReminder> {
        val map = mutableMapOf<String, FollowUpReminder>()
        try {
            val raw = getSharedPreferences(remindersPrefsName, Context.MODE_PRIVATE).getString(remindersKey, null) ?: return map
            val root = JSONObject(raw)
            root.keys().forEach { k ->
                val obj = root.optJSONObject(k) ?: return@forEach
                val phone = obj.optString("phoneNumber", "")
                val due = obj.optLong("dueTimestamp", 0L)
                if (phone.isNotBlank() && due > 0L) {
                    map[k] = FollowUpReminder(
                        k,
                        phone,
                        obj.optString("name", "").takeIf { it.isNotBlank() },
                        due,
                        RepeatMode.entries.firstOrNull { it.name == obj.optString("repeatMode", "NONE") } ?: RepeatMode.NONE
                    )
                }
            }
        } catch (_: Exception) {
        }
        return map
    }

    private fun saveRemindersMap() {
        val root = JSONObject()
        remindersMap.forEach { (k, r) ->
            root.put(k, JSONObject().apply {
                put("phoneNumber", r.phoneNumber)
                put("name", r.name ?: "")
                put("dueTimestamp", r.dueTimestamp)
                put("repeatMode", r.repeatMode.name)
            })
        }
        getSharedPreferences(remindersPrefsName, Context.MODE_PRIVATE).edit().putString(remindersKey, root.toString()).apply()
    }

    private fun showScheduleReminderDialog(item: TrackedEntry) {
        val cal = Calendar.getInstance()
        val displayName = resolveDisplayName(item)
        val days = arrayOf("اليوم", "غدًا", "السبت القادم", "الأحد القادم", "الإثنين القادم", "الثلاثاء القادم", "الأربعاء القادم", "الخميس القادم", "الجمعة القادم")
        var offset = 0
        var targetDay: Int? = null
        AlertDialog.Builder(this)
            .setTitle("تذكير لـ: $displayName")
            .setSingleChoiceItems(days, 0) { _, w ->
                offset = 0
                targetDay = when (w) {
                    1 -> { offset = 1; null }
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
                TimePickerDialog(this, { _, h, m ->
                    val dueCal = Calendar.getInstance().apply {
                        if (targetDay != null) while (get(Calendar.DAY_OF_WEEK) != targetDay) add(Calendar.DAY_OF_YEAR, 1)
                        else add(Calendar.DAY_OF_YEAR, offset)
                        set(Calendar.HOUR_OF_DAY, h)
                        set(Calendar.MINUTE, m)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    showRepeatModeDialog(item, dueCal.timeInMillis)
                }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false).show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showRepeatModeDialog(item: TrackedEntry, dueTimestamp: Long) {
        AlertDialog.Builder(this)
            .setTitle("تكرار التذكير")
            .setItems(RepeatMode.entries.map { it.label }.toTypedArray()) { _, w ->
                val k = normalizePhoneKey(item.phoneNumber)
                remindersMap[k] = FollowUpReminder(k, item.phoneNumber, resolveDisplayName(item), dueTimestamp, RepeatMode.entries[w])
                saveRemindersMap()
                updateRemindersButtonBadge()
                renderFilteredList()
            }
            .show()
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
                    val v = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, backupFileName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/json")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return@launch
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    v.clear()
                    v.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, v, null, null)
                } else {
                    FileOutputStream(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), backupFileName)).use { it.write(bytes) }
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "تم الحفظ في التنزيلات/$backupFileName", Toast.LENGTH_LONG).show()
                }
            } catch (_: Exception) {
            }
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
            } catch (_: Exception) {
            }
        }
    }

    private fun showBetweenDaysDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 24, 40, 12) }
        val f = EditText(this).apply { hint = "من يوم"; inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        val t = EditText(this).apply { hint = "إلى يوم"; inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        box.addView(f); box.addView(t)
        AlertDialog.Builder(this).setTitle("الأيام بين فترة وفترة").setView(box).setPositiveButton("تطبيق") { _, _ ->
            val fv = f.text.toString().toLongOrNull(); val tv = t.text.toString().toLongOrNull()
            if (fv != null && tv != null && tv >= fv) { resetCustomFilters(); minDaysFilter = fv; maxDaysFilter = tv; currentFilterMode = FilterMode.DAYS_BETWEEN; renderFilteredList() }
        }.setNegativeButton("إلغاء", null).show()
    }

    private fun pickDateRangeStart() {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d ->
            val start = Calendar.getInstance().apply { set(y, m, d, 0, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
            pickDateRangeEnd(start)
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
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

    private fun showSpecificDatePickerDialog() {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d -> resetCustomFilters(); currentFilterMode = FilterMode.SPECIFIC_DATE; selectedSpecificDateKey = formatDateKey(Calendar.getInstance().apply { set(y, m, d) }.timeInMillis); renderFilteredList() }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun hasAllPermissions(): Boolean = requiredPermissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    private fun checkAndRequestPermissions() { requiredPermissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }.takeIf { it.isNotEmpty() }?.let { permissionLauncher.launch(it.toTypedArray()) } }

    private fun normalizePhoneKey(raw: String): String {
        var d = raw.replace(Regex("[^0-9]"), "")
        if (d.startsWith("00")) d = d.drop(2)
        for (p in listOf("967", "966", "971", "20")) if (d.startsWith(p) && d.length - p.length >= 7) { d = d.drop(p.length); break }
        return if (d.length > 9) d.takeLast(9) else d
    }

    private fun resolveDisplayName(item: TrackedEntry): String {
        val k = normalizePhoneKey(item.phoneNumber)
        return contactsNameByKey[k]?.takeIf { it.isNotBlank() } ?: item.name?.takeIf { it.isNotBlank() && normalizePhoneKey(it) != k } ?: item.phoneNumber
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
                val o = root.optJSONObject(k) ?: return@forEach
                val ph = o.optString("phoneNumber", ""); val ts = o.optLong("lastTimestamp", 0L)
                if (ph.isNotBlank() && ts > 0L) {
                    map[k] = TrackedEntry(ph, o.optString("name", "").takeIf { it.isNotBlank() }, o.optString("callTypeLabel", "مكالمة"), o.optString("callArrow", "•"), o.optString("statusCode", "UNREACHED"), o.optLong("firstTimestamp", ts).let { if (it <= 0L) ts else it }, ts, o.optInt("callsCount", 1).coerceAtLeast(1), o.optLong("totalDurationSeconds", 0L).coerceAtLeast(0L), 0L, o.optString("note", ""))
                }
            }
        } catch (_: Exception) {
        }
        return map
    }

    private fun saveArchiveMap(map: Map<String, TrackedEntry>) {
        val root = JSONObject()
        map.forEach { (k, e) -> root.put(k, JSONObject().apply { put("phoneNumber", e.phoneNumber); put("name", e.name ?: ""); put("callTypeLabel", e.callTypeLabel); put("callArrow", e.callArrow); put("statusCode", e.statusCode); put("firstTimestamp", e.firstTimestamp); put("lastTimestamp", e.lastTimestamp); put("callsCount", e.callsCount); put("totalDurationSeconds", e.totalDurationSeconds); put("note", e.note) }) }
        getSharedPreferences(archivePrefsName, Context.MODE_PRIVATE).edit().putString(archiveKey, root.toString()).apply()
    }

    private fun loadAllContactsNamesMap(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val list = mutableListOf<ContactItem>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return map
        try {
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME), null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")?.use { c ->
                val ni = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val di = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val num = if (ni >= 0) c.getString(ni)?.trim() else null
                    val name = if (di >= 0) c.getString(di)?.trim() else null
                    val k = num?.let(::normalizePhoneKey).orEmpty()
                    if (k.isNotBlank() && !name.isNullOrBlank()) {
                        if (!map.containsKey(k)) map[k] = name
                        list.add(ContactItem(name, num!!))
                    }
                }
            }
        } catch (_: Exception) {
        }
        contactsList = list.distinctBy { "${it.name}|${normalizePhoneKey(it.phone)}" }
        return map
    }

    private fun syncAndLoadData() {
        lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                contactsNameByKey = loadAllContactsNamesMap()
                autoClearCompletedRemindersFromCallLog()
                val merged = loadArchiveMap()
                scanLatestFromSystemLog(merged).forEach { (key, s) ->
                    if (isPhoneIgnored(key)) return@forEach
                    val ex = merged[key]
                    val resolved = contactsNameByKey[key] ?: s.name ?: ex?.name
                    merged[key] = if (ex == null || s.lastTimestamp >= ex.lastTimestamp) {
                        s.copy(
                            name = resolved,
                            firstTimestamp = minOf(s.firstTimestamp, ex?.firstTimestamp ?: s.firstTimestamp),
                            callsCount = maxOf(s.callsCount, ex?.callsCount ?: 0),
                            totalDurationSeconds = maxOf(s.totalDurationSeconds, ex?.totalDurationSeconds ?: 0L),
                            note = ex?.note.orEmpty()
                        )
                    } else {
                        ex.copy(name = resolved)
                    }
                }
                merged.forEach { (k, e) -> contactsNameByKey[k]?.takeIf { it.isNotBlank() }?.let { if (e.name != it) merged[k] = e.copy(name = it) } }
                saveArchiveMap(merged)
                merged.values.filter { !isPhoneIgnored(normalizePhoneKey(it.phoneNumber)) }.map { e ->
                    e.copy(
                        name = contactsNameByKey[normalizePhoneKey(e.phoneNumber)] ?: e.name,
                        daysAgo = TimeUnit.MILLISECONDS.toDays((now - e.lastTimestamp).coerceAtLeast(0L))
                    )
                }
            }
            allTrackedEntries = all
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
        val q = searchQuery.lowercase(Locale.getDefault())
        val nq = normalizePhoneKey(searchQuery)
        return resolveDisplayName(entry).lowercase().contains(q) || entry.phoneNumber.contains(q) || (nq.isNotBlank() && normalizePhoneKey(entry.phoneNumber).contains(nq)) || entry.note.lowercase().contains(q)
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

    fun onCallClick(contact: FollowUpContact) = ActionHelper.dialNumber(this, contact.phoneNumber)
    fun onWhatsAppClick(contact: FollowUpContact) = ActionHelper.openWhatsApp(this, contact.phoneNumber, "")
}
