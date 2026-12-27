package com.quietledger.app.feature.capture.ecard

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.campus.CampusEcardApiClient.EcardConsumeRecord
import com.quietledger.app.core.engine.campus.CampusEcardApiClient.FetchResult
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CampusEcardSyncCoordinatorTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TestCampusKeyStore.install()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        rulesJson = context.assets.open("rules/categories_v1.json").bufferedReader().use { it.readText() }
        CampusEcardCookieStore.clearCookie(context)
        runBlocking {
            db.accountDao().setEnabled(db.accountDao().findByAccountKey("NEU_CAMPUS")!!.id, true)
        }
    }

    @After
    fun tearDown() {
        db.close()
        TestCampusKeyStore.uninstall()
    }

    private fun ts(year: Int, month: Int, day: Int, hour: Int, min: Int, sec: Int): Long =
        LocalDateTime.of(year, month, day, hour, min, sec)
            .atZone(LedgerZone.DEFAULT)
            .toInstant()
            .toEpochMilli()

    @Test
    fun sync_insertsRecords_setsDining_calibratesBalance_notifiesTodayOnly_andIsIdempotent() = runBlocking {
        val now = ts(2026, 11, 2, 19, 0, 0)
        val todayTs = ts(2026, 11, 2, 18, 33, 19)
        val yesterdayTs = ts(2026, 11, 1, 12, 10, 0)

        val fetchedRecords = listOf(
            EcardConsumeRecord(
                occurredAt = todayTs,
                occurredAtText = "2026/11/2 18:33:19",
                subject = "餐费支出",
                amountCents = 1450L,
                feeCents = 0L,
                balanceAfterCents = 8550L,
                terminal = "神秘3楼99#窗口",
                isCredit = false,
            ),
            EcardConsumeRecord(
                occurredAt = yesterdayTs,
                occurredAtText = "2026/11/1 12:10:00",
                subject = "餐费支出",
                amountCents = 1200L,
                feeCents = 0L,
                balanceAfterCents = 10000L,
                terminal = "星河食堂乙窗口",
                isCredit = false,
            ),
        )

        var capturedRange: Pair<LocalDate, LocalDate>? = null
        val notified = mutableListOf<Pair<EcardConsumeRecord, String>>()

        val first = CampusEcardSyncCoordinator.syncWithFetcher(
            db = db,
            cookie = "wengine_vpn_ticket=demo_test123",
            isInitialSync = true,
            rulesJson = rulesJson,
            nowMillis = now,
            zone = LedgerZone.DEFAULT,
            notifier = { rec, merchant -> notified += rec to merchant },
            fetcher = { s, e ->
                capturedRange = s to e
                FetchResult.Success(fetchedRecords, updatedCookie = "wengine_vpn_ticket=demo_test456")
            },
        )

        assertTrue(first is CampusEcardSyncCoordinator.SyncOutcome.Success)
        first as CampusEcardSyncCoordinator.SyncOutcome.Success
        assertEquals(2, first.inserted)
        assertEquals(8550L, first.latestBalanceAfterCents)
        assertEquals(LocalDate.of(2026, 10, 3), capturedRange?.first)
        assertEquals(LocalDate.of(2026, 11, 2), capturedRange?.second)

        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        assertEquals(8550L, campus.balanceCents)

        val txs = db.transactionDao().findBetween(0L, Long.MAX_VALUE).filter { it.accountId == campus.id }
        assertEquals(2, txs.size)
        txs.forEach { assertEquals("dining", it.categoryId) }
        assertEquals("神秘3楼99#窗口", txs.first { it.occurredAt == todayTs }.merchantRaw)

        // 仅当日消费发送通知，昨日回溯不轰炸。
        assertEquals(1, notified.size)
        assertEquals(1450L, notified[0].first.amountCents)
        assertEquals("神秘3楼99#窗口", notified[0].second)

        // 二次同步同批数据严格幂等。
        val notifiedAgain = mutableListOf<EcardConsumeRecord>()
        val second = CampusEcardSyncCoordinator.syncWithFetcher(
            db = db,
            cookie = "wengine_vpn_ticket=demo_test456",
            isInitialSync = false,
            rulesJson = rulesJson,
            nowMillis = now + 60_000L,
            zone = LedgerZone.DEFAULT,
            notifier = { rec, _ -> notifiedAgain += rec },
            fetcher = { s, e ->
                capturedRange = s to e
                FetchResult.Success(fetchedRecords)
            },
        ) as CampusEcardSyncCoordinator.SyncOutcome.Success
        assertEquals(0, second.inserted)
        assertEquals(2, second.skipped)
        assertTrue(notifiedAgain.isEmpty())
        assertEquals(LocalDate.of(2026, 10, 30), capturedRange?.first)
    }

    @Test
    fun sync_deduplicatesAgainstLegacyRpaWithin60s_butKeepsDistinctRapidPurchases() = runBlocking {
        val now = ts(2026, 11, 2, 19, 0, 0)
        val rpaTs = ts(2026, 11, 2, 12, 0, 0)
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().updateBalance(campus.id, 10_000L, rpaTs)

        // 预埋一笔旧无障碍 RPA 抓到的校园卡消费（orderId == null）
        UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
            ingest(
                CaptureSignal(
                    source = CaptureSource.NEU_CAMPUS_A11Y,
                    packageName = "com.sunyt.testdemo",
                    type = TxType.EXPENSE,
                    amountCents = 800L,
                    accountId = campus.id,
                    merchantRaw = "校园卡消费",
                    dedupHash = DedupHash.txHash(rpaTs, 800L, "校园卡消费"),
                    occurredAt = rpaTs,
                    applyBalanceDelta = true,
                ),
            )
        }

        // WebVPN 返回 3 条：第 1 条与 RPA 同笔（相差 20s），第 2/3 条为同分钟连买两瓶水（余额不同）
        val rapid1Ts = ts(2026, 11, 2, 13, 0, 10)
        val rapid2Ts = ts(2026, 11, 2, 13, 0, 35)
        val webvpnRecords = listOf(
            EcardConsumeRecord(rapid2Ts, "2026/11/2 13:00:35", "购物支出", 200L, 0L, 8800L, "售货机A", false),
            EcardConsumeRecord(rapid1Ts, "2026/11/2 13:00:10", "购物支出", 200L, 0L, 9000L, "售货机A", false),
            EcardConsumeRecord(rpaTs + 20_000L, "2026/11/2 12:00:20", "餐费支出", 800L, 0L, 9200L, "二食堂1#", false),
        )

        val out = CampusEcardSyncCoordinator.syncWithFetcher(
            db = db,
            cookie = "cookie=ok",
            rulesJson = rulesJson,
            nowMillis = now,
            zone = LedgerZone.DEFAULT,
            fetcher = { _, _ -> FetchResult.Success(webvpnRecords) },
        ) as CampusEcardSyncCoordinator.SyncOutcome.Success

        assertEquals(2, out.inserted)
        assertEquals(1, out.skipped)
        val allCampusTxs = db.transactionDao().findBetween(0L, Long.MAX_VALUE).filter { it.accountId == campus.id }
        assertEquals(3, allCampusTxs.size)
        assertEquals(8800L, db.accountDao().findByAccountKey("NEU_CAMPUS")!!.balanceCents)
    }

    @Test
    fun sync_preservesSubsequentRechargeAfterLatestConsume() = runBlocking {
        val consumeAt = ts(2026, 11, 2, 12, 0, 0)
        val rechargeAt = ts(2026, 11, 2, 14, 0, 0)
        val syncAt = ts(2026, 11, 2, 14, 30, 0)

        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val cmb = db.accountDao().findByAccountKey("CMB_4601")
            ?: db.accountDao().getAll().first { it.id != campus.id }

        db.accountDao().updateBalance(campus.id, 1000L, consumeAt)

        // 14:00 招行卡向校园卡充值 ¥100.00，校园卡余额变为 ¥110.00（11000 分）
        UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
            ingest(
                CaptureSignal(
                    source = CaptureSource.CMB_APP_NOTIF,
                    packageName = "cmb.pb",
                    type = TxType.TRANSFER,
                    amountCents = 10_000L,
                    effectiveAmountCents = 0L,
                    accountId = cmb.id,
                    targetAccountId = campus.id,
                    merchantRaw = "校园卡充值",
                    fixedCategoryId = "social_transfer",
                    dedupHash = DedupHash.txHash(rechargeAt, 10_000L, "cmb_campus_recharge"),
                    occurredAt = rechargeAt,
                    applyBalanceDelta = true,
                ),
            )
        }
        assertEquals(11_000L, db.accountDao().findByAccountKey("NEU_CAMPUS")!!.balanceCents)

        // 14:30 再次同步拉回 12:00 消费（balanceAfterCents = ¥10.00），绝不能把余额倒退回 1000 分
        val consumeRecord = EcardConsumeRecord(
            occurredAt = consumeAt,
            occurredAtText = "2026/11/2 12:00:00",
            subject = "餐费支出",
            amountCents = 1500L,
            feeCents = 0L,
            balanceAfterCents = 1000L,
            terminal = "一食堂一楼1#",
            isCredit = false,
        )

        val out = CampusEcardSyncCoordinator.syncWithFetcher(
            db = db,
            cookie = "cookie=ok",
            rulesJson = rulesJson,
            nowMillis = syncAt,
            zone = LedgerZone.DEFAULT,
            fetcher = { _, _ -> FetchResult.Success(listOf(consumeRecord)) },
        ) as CampusEcardSyncCoordinator.SyncOutcome.Success

        assertEquals(1, out.inserted)
        assertEquals(11_000L, db.accountDao().findByAccountKey("NEU_CAMPUS")!!.balanceCents)
    }

    @Test
    fun cookieStore_rateLimitsAuthExpiredAlertOncePerDay() {
        val day1 = LocalDate.of(2026, 11, 2)
        val day2 = LocalDate.of(2026, 11, 3)

        assertTrue(CampusEcardCookieStore.shouldSendAuthExpiredAlert(context, day1))
        CampusEcardCookieStore.markAuthExpiredAlertSent(context, day1)
        assertFalse(CampusEcardCookieStore.shouldSendAuthExpiredAlert(context, day1))
        assertTrue(CampusEcardCookieStore.shouldSendAuthExpiredAlert(context, day2))
    }

    @Test
    fun syncIfStale_skipsWhenMissingCookieOrExpiredOrWithinInterval_andRunsAfterStale() = runBlocking {
        var calls = 0
        val baseNow = ts(2026, 12, 2, 10, 0, 0)

        // 1. 无 Cookie：直接返回 null，不触发同步
        CampusEcardCookieStore.clearCookie(context)
        val noCookieRes = CampusEcardSyncCoordinator.syncIfStaleWithRunner(
            context = context,
            minIntervalMs = 60_000L,
            nowMillis = baseNow,
        ) {
            calls++
            CampusEcardSyncCoordinator.SyncOutcome.Success(0, 0, 0, null)
        }
        assertEquals(null, noCookieRes)
        assertEquals(0, calls)

        // 2. 已标记 AuthExpired：直接返回 null，避免重复撞墙
        CampusEcardCookieStore.saveCookie(context, "wengine_vpn_ticket=demo_valid")
        CampusEcardCookieStore.markAuthExpired(context)
        val expiredRes = CampusEcardSyncCoordinator.syncIfStaleWithRunner(
            context = context,
            minIntervalMs = 60_000L,
            nowMillis = baseNow,
        ) {
            calls++
            CampusEcardSyncCoordinator.SyncOutcome.Success(0, 0, 0, null)
        }
        assertEquals(null, expiredRes)
        assertEquals(0, calls)

        // 3. 距上次同步未满 minIntervalMs：跳过不触发
        CampusEcardCookieStore.saveCookie(context, "wengine_vpn_ticket=demo_valid")
        CampusEcardCookieStore.markSyncedOnce(context, baseNow)
        val freshRes = CampusEcardSyncCoordinator.syncIfStaleWithRunner(
            context = context,
            minIntervalMs = 60_000L,
            nowMillis = baseNow + 30_000L,
        ) {
            calls++
            CampusEcardSyncCoordinator.SyncOutcome.Success(1, 0, 1, 1000L)
        }
        assertEquals(null, freshRes)
        assertEquals(0, calls)

        // 4. 超过 minIntervalMs 后：正常触发同步
        val staleRes = CampusEcardSyncCoordinator.syncIfStaleWithRunner(
            context = context,
            minIntervalMs = 60_000L,
            nowMillis = baseNow + 65_000L,
        ) {
            calls++
            CampusEcardSyncCoordinator.SyncOutcome.Success(2, 1, 1, 2500L)
        }
        assertTrue(staleRes is CampusEcardSyncCoordinator.SyncOutcome.Success)
        assertEquals(1, calls)
    }

    @Test
    fun cookieStore_markAuthExpiredClearsSavedCookieAndMigratesLegacyValues() {
        CampusEcardCookieStore.saveCookie(context, "wengine_vpn_ticket=demo_abc123")
        assertEquals("wengine_vpn_ticket=demo_abc123", CampusEcardCookieStore.getCookie(context))
        assertFalse(CampusEcardCookieStore.isAuthExpired(context))

        CampusEcardCookieStore.markAuthExpired(context)
        assertTrue(CampusEcardCookieStore.isAuthExpired(context))
        assertEquals(null, CampusEcardCookieStore.getCookie(context))

        // 验证历史明文遗留可读且不崩溃
        context.getSharedPreferences("campus_ecard_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("webvpn_cookie", "wengine_vpn_ticket=demo_legacy_plain")
            .putBoolean("auth_expired", false)
            .commit()
        assertEquals("wengine_vpn_ticket=demo_legacy_plain", CampusEcardCookieStore.getCookie(context))
        val store = context.getSharedPreferences("campus_ecard_prefs", Context.MODE_PRIVATE)
        assertTrue(store.getString("webvpn_cookie", "")!!.startsWith("enc_v1:"))
        store.edit().putString("auto_relogin_student_id", "student")
            .putString("auto_relogin_query_pwd", "654321").commit()
        assertEquals("student" to "654321", CampusEcardCookieStore.getAutoReloginCredentials(context))
        for (key in listOf("auto_relogin_student_id", "auto_relogin_query_pwd")) {
            assertTrue(store.getString(key, "")!!.startsWith("enc_v1:"))
        }
    }

    @Test fun unavailableKeyNeverStoresPlaintextOrOverwritesTheLastEncryptedPair() {
        val store = context.getSharedPreferences("campus_ecard_prefs", Context.MODE_PRIVATE)
        assertTrue(CampusEcardCookieStore.saveCookie(context, "session-before"))
        assertTrue(CampusEcardCookieStore.saveAutoReloginCredentials(context, "student", "123456"))
        val before = store.all.toMap()
        TestCampusKeyStore.uninstall()
        assertFalse(CampusEcardCookieStore.saveCookie(context, "session-after"))
        assertFalse(CampusEcardCookieStore.saveAutoReloginCredentials(context, "other", "654321"))
        assertEquals(null, CampusEcardCookieStore.getCookie(context))
        assertEquals(null, CampusEcardCookieStore.getAutoReloginCredentials(context))
        assertEquals(before, store.all)
        store.edit().clear().putString("webvpn_cookie", "legacy")
            .putString("auto_relogin_student_id", "student")
            .putString("auto_relogin_query_pwd", "654321").commit()
        assertEquals(null, CampusEcardCookieStore.getCookie(context))
        assertEquals(null, CampusEcardCookieStore.getAutoReloginCredentials(context))
        assertTrue(CampusEcardCookieStore.isAuthExpired(context))
        assertTrue(store.all.values.none { it is String })
    }

    @Test
    fun autoReloginCredentials_surviveMarkAuthExpired_andSyncContextSilentlyReloginsOnSelfsearchExpired() = runBlocking {
        CampusEcardCookieStore.saveCookie(context, "wengine_vpn_ticket=demo_vpn_ok; ASP.NET_SessionId=demo_stale")
        CampusEcardCookieStore.saveAutoReloginCredentials(context, "00000042", "654321")
        assertTrue(CampusEcardCookieStore.hasAutoReloginCredentials(context))

        // markAuthExpired 只清理 Cookie，不清除用户主动保存的自动续签凭证
        CampusEcardCookieStore.markAuthExpired(context)
        assertTrue(CampusEcardCookieStore.isAuthExpired(context))
        assertEquals(null, CampusEcardCookieStore.getCookie(context))
        assertEquals("00000042" to "654321", CampusEcardCookieStore.getAutoReloginCredentials(context))

        // 恢复 Cookie 模拟 WebVPN 仍有效但 selfsearch 过期：第一次 fetch 返回 AuthExpired -> 静默续签并重试成功
        CampusEcardCookieStore.saveCookie(context, "wengine_vpn_ticket=demo_vpn_ok; ASP.NET_SessionId=demo_stale")
        val now = ts(2026, 11, 2, 19, 0, 0)
        val recTs = ts(2026, 11, 2, 18, 0, 0)
        var fetchCalls = 0
        var reloginCalls = 0

        val outcome = CampusEcardSyncCoordinator.syncWithContextInternal(
            context = context,
            db = db,
            nowMillis = now,
            recordsFetcher = { cookie, _, _, _, _ ->
                fetchCalls++
                if (fetchCalls == 1) {
                    assertTrue(cookie.contains("stale"))
                    FetchResult.AuthExpired
                } else {
                    assertEquals("wengine_vpn_ticket=demo_vpn_ok; ASP.NET_SessionId=demo_fresh_relogin", cookie)
                    FetchResult.Success(
                        records = listOf(
                            EcardConsumeRecord(
                                occurredAt = recTs,
                                occurredAtText = "2026/11/2 18:00:00",
                                subject = "餐费支出",
                                amountCents = 900L,
                                feeCents = 0L,
                                balanceAfterCents = 9_100L,
                                terminal = "一食堂2楼",
                                isCredit = false,
                            ),
                        ),
                    )
                }
            },
            selfSearchReloginer = { _, studentId, queryPassword ->
                reloginCalls++
                assertEquals("00000042", studentId)
                assertEquals("654321", queryPassword)
                com.quietledger.app.core.engine.campus.CampusEcardApiClient.ReloginResult.Success(
                    "wengine_vpn_ticket=demo_vpn_ok; ASP.NET_SessionId=demo_fresh_relogin",
                )
            },
        )
        assertEquals(2, fetchCalls)
        assertEquals(1, reloginCalls)
        assertTrue(outcome is CampusEcardSyncCoordinator.SyncOutcome.Success)
        val success = outcome as CampusEcardSyncCoordinator.SyncOutcome.Success
        assertEquals(1, success.inserted)
        assertFalse(CampusEcardCookieStore.isAuthExpired(context))
        assertEquals(
            "wengine_vpn_ticket=demo_vpn_ok; ASP.NET_SessionId=demo_fresh_relogin",
            CampusEcardCookieStore.getCookie(context),
        )

        // 若密码错误返回 InvalidCredentials：直接返回 InvalidCredentials 并停止重试
        val wrongOutcome = CampusEcardSyncCoordinator.syncWithContextInternal(
            context = context,
            db = db,
            nowMillis = now,
            recordsFetcher = { _, _, _, _, _ -> FetchResult.AuthExpired },
            selfSearchReloginer = { _, _, _ ->
                com.quietledger.app.core.engine.campus.CampusEcardApiClient.ReloginResult.InvalidCredentials("密码错误")
            },
        )
        assertTrue(wrongOutcome is CampusEcardSyncCoordinator.SyncOutcome.InvalidCredentials)
        assertTrue(CampusEcardCookieStore.isAuthExpired(context))

        CampusEcardCookieStore.clearAutoReloginCredentials(context)
        assertFalse(CampusEcardCookieStore.hasAutoReloginCredentials(context))
    }
    @Test
    fun concurrentSyncs_readCookieInsideLock_soLaterCallerNeverReloginsWithStaleCookieOrWipesFreshOne() = runBlocking {
        CampusEcardCookieStore.saveCookie(context, "wengine_vpn_ticket=demo_vpn_ok; ASP.NET_SessionId=demo_old")
        CampusEcardCookieStore.saveAutoReloginCredentials(context, "00000042", "654321")
        val now = ts(2026, 11, 2, 19, 0, 0)
        val fresh = "wengine_vpn_ticket=demo_vpn_ok; ASP.NET_SessionId=demo_fresh"
        var reloginCalls = 0
        val cookiesSeenByFetcher = mutableListOf<String>()

        suspend fun runOnce() = CampusEcardSyncCoordinator.syncWithContextInternal(
            context = context,
            db = db,
            nowMillis = now,
            recordsFetcher = { cookie, _, _, _, _ ->
                cookiesSeenByFetcher += cookie
                if (cookie.contains("old")) FetchResult.AuthExpired else FetchResult.Success(emptyList())
            },
            selfSearchReloginer = { _, _, _ ->
                reloginCalls++
                delay(50) // 模拟验证码识别 + 登录耗时，让第二个同步在此期间启动
                if (reloginCalls == 1) {
                    com.quietledger.app.core.engine.campus.CampusEcardApiClient.ReloginResult.Success(fresh)
                } else {
                    com.quietledger.app.core.engine.campus.CampusEcardApiClient.ReloginResult.Failed("验证码识别失败")
                }
            },
        )

        // 例如后台 Worker 与回到前台同时触发
        val first = async { runOnce() }
        val second = async { runOnce() }
        val outcomes = listOf(first.await(), second.await())

        assertTrue(outcomes.all { it is CampusEcardSyncCoordinator.SyncOutcome.Success })
        assertEquals("只允许重登一次，后到者必须直接用新 Cookie", 1, reloginCalls)
        assertEquals(listOf("wengine_vpn_ticket=demo_vpn_ok; ASP.NET_SessionId=demo_old", fresh, fresh), cookiesSeenByFetcher)
        assertEquals("有效的新 Cookie 不能被后到者清掉", fresh, CampusEcardCookieStore.getCookie(context))
        assertFalse(CampusEcardCookieStore.isAuthExpired(context))
        CampusEcardCookieStore.clearAutoReloginCredentials(context)
    }

    @Test fun regressionDisabledCampusSkipsNetworkAndWrites() = runBlocking {
        val card = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().setEnabled(card.id, false)
        var calls = 0
        CampusEcardSyncCoordinator.syncWithFetcher(db, "cookie") { _, _ ->
            calls++
            FetchResult.Success(emptyList(), updatedCookie = null)
        }
        assertEquals(0, calls)
        assertEquals(card.balanceCents, db.accountDao().findById(card.id)!!.balanceCents)
    }

    @Test fun regressionCampusDisabledDuringFetchDropsResponse() = runBlocking {
        val card = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val now = ts(2026, 11, 2, 19, 0, 0)
        val out = CampusEcardSyncCoordinator.syncWithFetcher(db, "cookie", nowMillis = now) { _, _ ->
            db.accountDao().setEnabled(card.id, false)
            FetchResult.Success(listOf(EcardConsumeRecord(now, "2026/11/2 19:00:00", "餐费支出", 500, 0, 8000, "一食堂", false)))
        }
        assertEquals(CampusEcardSyncCoordinator.SyncOutcome.Disabled, out)
        assertEquals(0, db.transactionDao().count())
        assertEquals(card.balanceCents, db.accountDao().findById(card.id)!!.balanceCents)
    }
}
