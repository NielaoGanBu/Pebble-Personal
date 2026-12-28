package com.quietledger.app.core.database

import android.content.Context
import android.database.Cursor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 用随发布版入库的旧建表语句升级，逐列检查原有数据。只使用测试应用的临时库。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WeChatCmbMigrationTest {
    @Test fun upgradeFromReleasedSchemaPreservesTenThousandTransactions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = "synthetic_10_11.db"
        val path = "schemas/com.quietledger.app.core.database.AppDatabase/10.json"
        val schema = JSONObject(listOf(File(path), File("app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val tables = schema.getJSONArray("entities")
        val selects = mutableMapOf<String, String>()
        val before = mutableMapOf<String, List<String?>>()
        fun values(cursor: Cursor) = cursor.use {
            buildList {
                while (it.moveToNext()) for (i in 0 until it.columnCount) add(if (it.isNull(i)) null else it.getString(i))
            }
        }
        context.deleteDatabase(file)
        try {
            context.openOrCreateDatabase(file, Context.MODE_PRIVATE, null).use { db ->
                for (i in 0 until tables.length()) {
                    val table = tables.getJSONObject(i)
                    val name = table.getString("tableName")
                    fun create(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", name))
                    create(table.getString("createSql"))
                    val indexes = table.optJSONArray("indices")
                    if (indexes != null) for (j in 0 until indexes.length()) create(indexes.getJSONObject(j).getString("createSql"))
                    val fields = table.getJSONArray("fields")
                    val columns = (0 until fields.length()).joinToString { fields.getJSONObject(it).getString("columnName") }
                    selects[name] = "SELECT $columns FROM $name ORDER BY rowid"
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                db.version = 10
                db.execSQL("INSERT INTO categories VALUES ('dining','餐饮','d',1,1)")
                db.execSQL("""INSERT INTO accounts
                    (id,name,type,kind,account_key,balance_cents,is_included_in_net_worth,is_enabled,updated_at)
                    VALUES (1,'零钱','WECHAT_BALANCE','ASSET','WECHAT_BALANCE',7654,1,1,10),
                           (2,'校园卡','CAMPUS_CARD','ASSET','NEU_CAMPUS',4321,1,1,10)""")
                db.execSQL("""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<10000)
                    INSERT INTO transactions (id,type,amount_cents,effective_amount_cents,account_id,merchant_raw,
                        merchant_normalized,item_title,category_id,classify_tier,is_first_seen,review_status,
                        enrichment_state,dedup_hash,occurred_at,created_at,budget_locked,alipay_bill_key)
                    SELECT i,'EXPENSE',1188,1188,1+i%2,'测试商户','测试商户','午餐','dining','TIER1_MEMORY',
                        0,'USER_CONFIRMED','ENRICHED','sample-'||i,i,i,i%2,CASE WHEN i=6 THEN 'ali-demo' END FROM n""")
                db.execSQL("UPDATE transactions SET type='INCOME', refund_of_tx_id=1, effective_amount_cents=0 WHERE id=3")
                db.execSQL("UPDATE transactions SET effective_amount_cents=0 WHERE id=1")
                db.execSQL("INSERT INTO aa_receivables VALUES (1,2,1188,594,594,2,'测试分摊','OPEN',2)")
                db.execSQL("UPDATE transactions SET aa_receivable_id=1,effective_amount_cents=594 WHERE id=2")
                db.execSQL("INSERT INTO pending_signals VALUES (1,'JD_NOTIF','测试','demo',1,2,0)")
                db.execSQL("INSERT INTO raw_capture_events VALUES (1,'TEST','WECHAT_A11Y','demo','sample',1188,2,2)")
                db.execSQL("INSERT INTO merchant_memory (merchant_normalized,category_id,hit_count,last_used_at) VALUES ('测试商户','dining',2,3)")
                db.execSQL("INSERT INTO budget_configs VALUES ('2026-06',50000,1000,1)")
                db.execSQL("INSERT INTO merchant_budgets VALUES (1,'测试商户','SPREAD')")
                db.execSQL("INSERT INTO sync_reviews VALUES ('sample',1,1188,2,'测试商户',0,0,2,0,'')")
                selects.forEach { (name, sql) -> before[name] = values(db.rawQuery(sql, null)) }
            }
            val room = Room.databaseBuilder(context, AppDatabase::class.java, file)
                .allowMainThreadQueries().addMigrations(AppDatabase.MIGRATION_10_11).build()
            try {
                val db = room.openHelper.writableDatabase
                assertEquals(11, db.version)
                assertEquals(10, selects.size)
                for ((name, sql) in selects) assertTrue("原表发生改变 $name", before[name] == values(db.query(sql)))
                assertEquals(listOf("10000"), values(db.query("""SELECT COUNT(*) FROM transactions WHERE
                    payment_channel='' AND cmb_bill_key IS NULL AND wechat_bill_key IS NULL""")))
                assertTrue(values(db.query("PRAGMA foreign_key_check")).isEmpty())
                for (column in listOf("wechat_bill_key", "cmb_bill_key")) {
                    db.execSQL("UPDATE transactions SET $column='unique' WHERE id=8")
                    db.execSQL("UPDATE OR IGNORE transactions SET $column='unique' WHERE id=9")
                    assertEquals(listOf("8"), values(db.query("SELECT id FROM transactions WHERE $column='unique'")))
                }
            } finally {
                room.close()
            }
        } finally {
            context.deleteDatabase(file)
        }
    }
}
