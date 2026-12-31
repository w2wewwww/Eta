package io.github.mangi.eta.data.db

import android.app.Application
import android.content.Context
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Regression coverage for the official/fork v38 schema collision and installed fork v39. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class EtaMergedSchemaMigrationTest {
    @Test fun installedFork39KeepsIdentityAndRecoveryWhileAddingOfficialMindTables() = withDatabase(39) { db ->
        createLegacyProviderTables(db)
        db.execSQL("ALTER TABLE model_providers ADD COLUMN client_identity_profile TEXT NOT NULL DEFAULT 'default'")
        db.execSQL("ALTER TABLE runtime_inflight_runs ADD COLUMN pending_interaction_json TEXT NOT NULL DEFAULT ''")
        db.execSQL("UPDATE model_providers SET client_identity_profile = 'custom'")
        db.execSQL("UPDATE runtime_inflight_runs SET pending_interaction_json = '{\"question\":\"keep\"}'")
        EtaDatabase.MIGRATION_39_40.migrate(db)
        assertEquals("custom", scalar(db, "SELECT client_identity_profile FROM model_providers"))
        assertEquals("{\"question\":\"keep\"}", scalar(db, "SELECT pending_interaction_json FROM runtime_inflight_runs"))
        assertEquals("saved-provider", scalar(db, "SELECT id FROM model_providers"))
        assertMergedShape(db)
        // Repair can safely run more than once; it does not clear or duplicate application rows.
        EtaDatabase.MIGRATION_39_40.migrate(db)
        assertEquals("1", scalar(db, "SELECT COUNT(*) FROM model_providers"))
    }

    @Test fun official38KeepsMindRowsAndAcquiresForkIdentityAndInteractionFields() = withDatabase(38) { db ->
        createLegacyProviderTables(db)
        // Prepare official mind tables, then restore the old official provider/run shapes.
        EtaDatabase.MIGRATION_39_40.migrate(db)
        db.execSQL("INSERT INTO mind_ingest_watermarks VALUES ('source-1','conversation','conv-1',1,0,'record-1','digest',1)")
        db.execSQL("DROP TABLE model_providers")
        db.execSQL("DROP TABLE provider_models")
        db.execSQL("DROP TABLE runtime_inflight_runs")
        createLegacyProviderTables(db)
        EtaDatabase.MIGRATION_38_39.migrate(db)
        EtaDatabase.MIGRATION_39_40.migrate(db)
        assertEquals("source-1", scalar(db, "SELECT source_key FROM mind_ingest_watermarks"))
        assertEquals("saved-provider", scalar(db, "SELECT id FROM model_providers"))
        assertEquals("default", scalar(db, "SELECT client_identity_profile FROM model_providers"))
        assertMergedShape(db)
        db.execSQL("DELETE FROM conversations WHERE id = 'conv-1'")
        assertEquals("0", scalar(db, "SELECT COUNT(*) FROM mind_ingest_watermarks"))
    }

    @Test fun legacy37ReceivesBothFeatureSetsWithNoDestructiveFallback() = withDatabase(37) { db ->
        createLegacyProviderTables(db)
        listOf(EtaDatabase.MIGRATION_37_38, EtaDatabase.MIGRATION_38_39, EtaDatabase.MIGRATION_39_40)
            .forEach { it.migrate(db) }
        assertMergedShape(db)
        assertEquals("saved-provider", scalar(db, "SELECT id FROM model_providers"))
        assertEquals("conv-1", scalar(db, "SELECT id FROM conversations"))
    }

    private fun createLegacyProviderTables(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE model_providers (id TEXT NOT NULL PRIMARY KEY)")
        db.execSQL("CREATE TABLE provider_models (id TEXT NOT NULL PRIMARY KEY)")
        db.execSQL("CREATE TABLE runtime_inflight_runs (run_id TEXT NOT NULL PRIMARY KEY)")
        db.execSQL("INSERT INTO model_providers VALUES ('saved-provider')")
        db.execSQL("INSERT INTO provider_models VALUES ('saved-model')")
        db.execSQL("INSERT INTO runtime_inflight_runs VALUES ('saved-run')")
    }

    private fun assertMergedShape(db: SupportSQLiteDatabase) {
        assertTrue(columns(db, "model_providers").containsAll(listOf("client_identity_profile", "client_identity_user_agent",
            "client_identity_originator", "normalize_chat_content", "stream_chat_completions")))
        assertTrue(columns(db, "provider_models").contains("normalize_chat_content_override"))
        assertTrue(columns(db, "runtime_inflight_runs").containsAll(listOf("recovery_request_json", "pending_interaction_json", "phase")))
        for (table in listOf("mind_ingest_watermarks", "mind_suppression_tombstones", "mind_proactive_dispatches")) {
            assertEquals("1", scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='$table'"))
        }
    }

    private fun columns(db: SupportSQLiteDatabase, table: String): Set<String> = db.query("PRAGMA table_info($table)").use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
    }
    private fun scalar(db: SupportSQLiteDatabase, query: String): String = db.query(query).use { cursor ->
        check(cursor.moveToFirst()); cursor.getString(0)
    }

    private fun withDatabase(version: Int, block: (SupportSQLiteDatabase) -> Unit) {
        val context = RuntimeEnvironment.getApplication() as Context
        val name = "merge-schema-${UUID.randomUUID()}.db"
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name).callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE conversations (id TEXT NOT NULL PRIMARY KEY)")
                    db.execSQL("INSERT INTO conversations VALUES ('conv-1')")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        try { block(helper.writableDatabase) }
        finally { helper.close(); context.deleteDatabase(name) }
    }
}
