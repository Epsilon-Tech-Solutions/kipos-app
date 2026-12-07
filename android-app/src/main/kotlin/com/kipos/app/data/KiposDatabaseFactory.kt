package com.kipos.app.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.kipos.app.security.MasterKeyProvider
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/**
 * Factory for creating [KiposDatabase] instances with pluggable [SupportSQLiteOpenHelper.Factory].
 *
 * - Production uses SQLCipher [SupportOpenHelperFactory] backed by [MasterKeyProvider]
 *   (Android Keystore StrongBox -> TEE wrapped 32-byte passphrase).
 * - JVM / Robolectric tests use [FrameworkSQLiteOpenHelperFactory] so Room schema, indexes,
 *   and immutability triggers run directly on JVM without native `.so` loading errors.
 */
object KiposDatabaseFactory {
    const val DEFAULT_DB_NAME = "kipos_pos.db"

    fun createEncryptedDatabase(
        context: Context,
        masterKeyProvider: MasterKeyProvider,
        dbName: String = DEFAULT_DB_NAME,
    ): KiposDatabase {
        System.loadLibrary("sqlcipher")
        val passphrase = masterKeyProvider.getOrCreateDatabasePassphrase()
        val factory = SupportOpenHelperFactory(passphrase)
        return create(
            context = context,
            openHelperFactory = factory,
            dbName = dbName,
            allowMainThreadQueries = false,
        )
    }

    fun createInMemoryTestDatabase(
        context: Context,
        allowMainThreadQueries: Boolean = true,
    ): KiposDatabase =
        create(
            context = context,
            openHelperFactory = FrameworkSQLiteOpenHelperFactory(),
            dbName = null,
            allowMainThreadQueries = allowMainThreadQueries,
        )

    fun create(
        context: Context,
        openHelperFactory: SupportSQLiteOpenHelper.Factory,
        dbName: String? = DEFAULT_DB_NAME,
        allowMainThreadQueries: Boolean = false,
    ): KiposDatabase {
        val builder = if (dbName == null) {
            Room.inMemoryDatabaseBuilder(context.applicationContext, KiposDatabase::class.java)
        } else {
            Room.databaseBuilder(context.applicationContext, KiposDatabase::class.java, dbName)
        }
        builder
            .openHelperFactory(openHelperFactory)
            .addCallback(KiposDatabase.KiposDatabaseCallback())

        if (allowMainThreadQueries) {
            builder.allowMainThreadQueries()
        }

        return builder.build()
    }
}
