package com.quietledger.app.core.database

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 仅为需要旧账本的测试重建 1.1.16 的种子顺序。新装用例直接使用当前 SEED_CALLBACK。
 * 在空测试库首次创建时安装，发生在插入银行账户及任何流水之前。
 */
internal object LegacyAccountFixture : RoomDatabase.Callback() {
    override fun onCreate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE accounts SET id = 4 WHERE id = 3 AND account_key = 'ALIPAY_HUABEI'")
        db.execSQL("""INSERT INTO accounts
            (id,name,type,kind,account_key,balance_cents,is_included_in_net_worth,is_enabled,updated_at)
            VALUES (3,'校园卡','CAMPUS_CARD','ASSET','NEU_CAMPUS',NULL,1,0,0)""")
    }
}
