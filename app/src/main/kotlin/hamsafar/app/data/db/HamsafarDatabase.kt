package hamsafar.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [RuleEntity::class, ProxyEntity::class],
    version = 1,
    exportSchema = false
)
abstract class HamsafarDatabase : RoomDatabase() {
    abstract fun ruleDao(): RuleDao
    abstract fun proxyDao(): ProxyDao

    companion object {
        const val NAME = "hamsafar.db"

        fun build(context: Context): HamsafarDatabase =
            Room.databaseBuilder(context.applicationContext, HamsafarDatabase::class.java, NAME)
                .build()
    }
}
