package com.example.calltracker

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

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
            Toast.makeText(this, "تم تفعيل التتبع التلقائي بنجاح", Toast.LENGTH_SHORT).show()
            loadPendingContacts()
        } else {
            Toast.makeText(this, "التطبيق يحتاج الصلاحيات لمتابعة المكالمات", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        checkAndRequestPermissions()
        loadPendingContacts()
    }

    private fun checkAndRequestPermissions() {
        val missingPermissions = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }
    }

    private fun loadPendingContacts() {
        val dao = AppDatabase.getInstance(this).followUpDao()
        lifecycleScope.launch {
            val pending = withContext(Dispatchers.IO) {
                val unreached = dao.getContactsByStatus("UNREACHED")
                val missed = dao.getContactsByStatus("MISSED")
                (unreached + missed).sortedByDescending { it.lastCallTimestamp }
            }
            Log.d("CallTracker", "عدد الأرقام المعلقة: ${pending.size}")
            // TODO: ربط قائمة pending بـ RecyclerView لعرضها للمستخدم
        }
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
