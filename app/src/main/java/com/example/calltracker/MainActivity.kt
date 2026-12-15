package com.example.calltracker

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.util.Log
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val inactiveDaysThreshold = 7L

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
            syncAndLoadInactiveContacts()
        } else {
            Toast.makeText(this, "التطبيق يحتاج الصلاحيات لقراءة سجل المكالمات", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (hasAllPermissions()) {
            syncAndLoadInactiveContacts()
        } else {
            checkAndRequestPermissions()
        }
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

    private data class InactiveItem(
        val phoneNumber: String,
        val name: String?,
        val callTypeLabel: String,
        val statusCode: String,
        val lastTimestamp: Long,
        val daysAgo: Long
    )

    private fun syncAndLoadInactiveContacts() {
        val lvCalls = findViewById<ListView>(R.id.lvCalls) ?: return

        lifecycleScope.launch {
            try {
                val inactiveList = withContext(Dispatchers.IO) {
                    val latestMap = scanAllCallTypes()
                    val now = System.currentTimeMillis()
                    val dao = try {
                        AppDatabase.getInstance(this@MainActivity).followUpDao()
                    } catch (e: Exception) {
                        Log.e("CallTracker", "خطأ في تهيئة قاعدة البيانات", e)
                        null
                    }

                    val results = mutableListOf<InactiveItem>()

                    for (entry in latestMap.values) {
                        val days = TimeUnit.MILLISECONDS.toDays(now - entry.lastTimestamp)
                        if (days >= inactiveDaysThreshold) {
                            results.add(entry.copy(daysAgo = days))
                            try {
                                dao?.upsertContact(
                                    FollowUpContact(
                                        phoneNumber = entry.phoneNumber,
                                        name = entry.name,
                                        status = entry.statusCode,
                                        lastCallTimestamp = entry.lastTimestamp
                                    )
                                )
                            } catch (e: Exception) {
                                Log.e("CallTracker", "تعذر حفظ الرقم ${entry.phoneNumber}", e)
                            }
                        }
                    }

                    results.sortedByDescending { it.daysAgo }
                }

                val rows = if (inactiveList.isEmpty()) {
                    listOf("لا توجد مكالمات صادرة أو مستلمة أو مفقودة منذ $inactiveDaysThreshold أيام أو أكثر.")
                } else {
                    inactiveList.map { item ->
                        val title = item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber
                        "$title (${item.callTypeLabel})\n${item.phoneNumber} • منذ ${item.daysAgo} يوم"
                    }
                }

                lvCalls.adapter = ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_list_item_1,
                    rows
                )

                if (inactiveList.isNotEmpty()) {
                    lvCalls.setOnItemClickListener { _, _, position, _ ->
                        if (position in inactiveList.indices) {
                            showActionDialog(inactiveList[position])
                        }
                    }
                } else {
                    lvCalls.setOnItemClickListener(null)
                }
            } catch (e: Exception) {
                Log.e("CallTracker", "خطأ أثناء تحميل القائمة", e)
                Toast.makeText(this@MainActivity, "حدث خطأ أثناء قراءة السجل", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun scanAllCallTypes(): Map<String, InactiveItem> {
        val map = mutableMapOf<String, InactiveItem>()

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
                    if (map.containsKey(cleanNum)) continue

                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else -1
                    val (label, code) = when (type) {
                        CallLog.Calls.OUTGOING_TYPE -> "صادرة" to "OUTGOING_OLD"
                        CallLog.Calls.INCOMING_TYPE -> "مستلمة" to "INCOMING_OLD"
                        CallLog.Calls.MISSED_TYPE -> "مفقودة" to "MISSED"
                        else -> "أخرى" to "UNREACHED"
                    }

                    val cachedName = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val resolvedName = cachedName?.takeIf { it.isNotBlank() }
                        ?: lookupContactNameSafe(cleanNum)

                    map[cleanNum] = InactiveItem(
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

    private fun showActionDialog(item: InactiveItem) {
        val displayName = item.name?.takeIf { it.isNotBlank() } ?: item.phoneNumber
        val contact = FollowUpContact(
            phoneNumber = item.phoneNumber,
            name = item.name,
            status = item.statusCode,
            lastCallTimestamp = item.lastTimestamp
        )

        AlertDialog.Builder(this)
            .setTitle(displayName)
            .setMessage("نوع آخر مكالمة: ${item.callTypeLabel}\nمنذ ${item.daysAgo} يوم (${item.phoneNumber})")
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
