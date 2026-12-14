package com.example.calltracker

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

@Entity(tableName = "followup_contacts")
data class FollowUpContact(
    @PrimaryKey val phoneNumber: String,
    val name: String?,
    val status: String, // مثال: "UNREACHED" لم يرد، "MISSED" فائتة، "CONTACTED" تم التواصل
    val lastCallTimestamp: Long,
    val note: String? = null
)

@Dao
interface FollowUpDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertContact(contact: FollowUpContact)

    @Query("SELECT * FROM followup_contacts WHERE status = :status ORDER BY lastCallTimestamp DESC")
    suspend fun getContactsByStatus(status: String): List<FollowUpContact>

    @Query("SELECT * FROM followup_contacts ORDER BY lastCallTimestamp DESC")
    suspend fun getAllContacts(): List<FollowUpContact>
}

@Database(entities = [FollowUpContact::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun followUpDao(): FollowUpDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "call_tracker_db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
