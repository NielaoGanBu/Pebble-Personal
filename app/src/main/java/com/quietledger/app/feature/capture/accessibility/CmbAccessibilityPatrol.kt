package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.engine.cmb.CmbBillRow
import com.quietledger.app.core.engine.cmb.CmbQueryMatcher
import com.quietledger.app.core.engine.cmb.CmbQueryMatcher.Verified
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Evidence
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Row
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.LedgerZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate

/** 所有卡读取完成、回到招行首页并再次核实前台后，才将一批结果交给账本。 */
internal class CmbAccessibilityPatrol(
    private val driver: Driver,
    private val cards: List<String>,
    private val deep: Boolean,
    private val now: Long = System.currentTimeMillis(),
    private val trace: SyncTrace = SyncTrace("cmb_nodes"),
    private val cache: CmbQueryCache? = null,
) {
    interface Driver {
        fun read(): CmbScreen
        fun refresh(page: CmbScreen): Boolean = false
        fun click(screen: CmbScreen, index: Int): Boolean
        fun back(screen: CmbScreen): Boolean
        fun scroll(screen: CmbScreen, down: Boolean): Boolean
        fun uptimeMillis(): Long = System.nanoTime() / 1_000_000L
        suspend fun pause(ms: Long) = delay(ms)
    }

    data class Result(val message: String, val inserted: Int = 0, val stayOnScreen: Boolean = false)
    private class Stop(val reason: String, val hint: String, val stay: Boolean = false) : Exception()
    private val zone = LedgerZone.current
    private val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    private val earliest = if (deep) today.minusMonths(1) else today.minusDays(6)
    private val range = if (deep) "最近一月" else "最近一周"
    private var entered = false
    private var verificationStarted: Long? = null
    private var stage = "start"
    private var missing = 0
    private var funds = 0
    private var details = 0
    private val readings = linkedMapOf<Row, Verified?>()
    private val cachedAuthorizations = mutableListOf<Evidence>()
    private var reused = 0
    private var verified = emptyList<Verified>()

    suspend fun run(timeout: Long, save: suspend (List<CmbBillRow>) -> CmbBillWriter.Outcome): Result {
        trace.event("start", "cards" to cards.size, "deep" to deep)
        try {
            if (cards.isEmpty() || cards.distinct().size != cards.size || cards.any { !it.matches(Regex("""\d{4}""")) })
                stop("cards", "请检查已启用的招行卡尾号是否完整且唯一")
            val snapshot = if (deep) null else cache?.read(today, trace)
            trace.event("strategy", "incremental" to (snapshot != null))
            val rows = withTimeoutOrNull(timeout) {
                val batch = collect(snapshot)
                val landing = checked()
                if (verificationStarted != null) waitForVerification(landing) { it.isHome }
                else if (!landing.isHome || landing.busy) stop("changed", "页面已切换，本轮未入账", true)
                batch
            } ?: stop("timeout", "读取超时，本轮未入账，请登录后重试", true)
            currentCoroutineContext().ensureActive()
            val outcome = if (rows.isEmpty()) CmbBillWriter.Outcome() else save(rows)
            val (added, merged, skipped, _, failed, updated, conflicts) = outcome
            if (missing == 0 && failed == 0) {
                currentCoroutineContext().ensureActive()
                cache?.publish(today, snapshot?.fullDate ?: today, verified, trace)
            }
            trace.event("complete", "reused" to reused, "cards" to cards.size, "rows" to rows.size, "funds" to funds,
                "details" to details, "missing" to missing, "inserted" to added, "merged" to merged,
                "skipped" to skipped, "updated" to updated, "conflicts" to conflicts, "failed" to failed)
            val message = buildString {
                append("招商银行：$range，核对 " + rows.size + " 笔，新增 $added 笔")
                if (updated > 0) append("，补全 $updated 笔")
                if (conflicts > 0) append("，待核对 $conflicts 笔")
                if (missing > 0) append("，$missing 笔信息不全未入账")
                if (failed > 0) append("，$failed 笔入账失败")
            }
            return Result(message, added)
        } catch (e: Stop) {
            trace.event("stop", "stage" to stage, "reason" to e.reason, "stay" to e.stay)
            return Result("招商银行：" + e.hint, stayOnScreen = e.stay)
        } catch (e: CancellationException) {
            trace.event("cancel", "stage" to stage)
            throw e
        } catch (e: Exception) {
            trace.event("failure", "stage" to stage, "exception" to e.javaClass.name)
            return Result("招商银行：同步中断，请检查账单及同步日志", stayOnScreen = true)
        }
    }

    private fun stop(reason: String, hint: String, stay: Boolean = false): Nothing = throw Stop(reason, hint, stay)

    private suspend fun checked(): CmbScreen {
        currentCoroutineContext().ensureActive()
        val page = driver.read()
        if (page.block == CmbScreen.Block.SECURITY || page.texts.any(CmbScreen::isSecurityWarning))
            stop("security", "遇到招行安全提示，已停止，本轮未入账", true)
        if (page.block != null) stop("interrupted", "页面读取中断，本轮未入账", true)
        if (page.pkg == PackageWhitelist.CMB) entered = true
        else if ((entered || verificationStarted != null) && PatrolForeground.hasLeftTargetPackage(page.pkg, PackageWhitelist.CMB))
            stop("left", "已切出招商银行，本轮已停止", true)
        if (page.loginCancelled) stop("auth_cancelled", "验证已取消，本轮未入账", true)
        if (page.login && verificationStarted == null) {
            verificationStarted = driver.uptimeMillis()
            trace.event("auth_wait", "stage" to stage)
        }
        return page
    }

    // 指纹、密码或系统确认框出现后，只观察目标页。弹窗消失本身不能证明登录成功。
    private suspend fun waitForVerification(first: CmbScreen, matches: (CmbScreen) -> Boolean): CmbScreen {
        val start = requireNotNull(verificationStarted)
        var page = first
        fun ready(p: CmbScreen) = p.pkg == PackageWhitelist.CMB && !p.login && !p.busy && matches(p)
        while (true) {
            if (ready(page)) {
                driver.pause(240L)
                val next = checked()
                if (ready(next) && (next.texts == page.texts || (page.isHome && next.isHome))) {
                    trace.event("auth_resumed", "stage" to stage, "waitMs" to driver.uptimeMillis() - start)
                    verificationStarted = null
                    return next
                }
            }
            val remaining = 8_000L - (driver.uptimeMillis() - start)
            if (remaining <= 0L) stop("auth_timeout", "已等待验证 8 秒，本轮未入账，请登录后重试", true)
            driver.pause(minOf(500L, remaining))
            page = checked()
        }
    }

    private suspend fun waitPage(name: String, polls: Int = 30, matches: (CmbScreen) -> Boolean): CmbScreen {
        stage = name
        var last: CmbScreen? = null
        var stable: List<String>? = null
        // 最后一段等待也可能弹出指纹框，超时前按当前窗口决定是否停留。
        repeat(polls + 1) {
            val current = checked()
            if (verificationStarted != null) return waitForVerification(current, matches)
            last = current
            if (current.pkg == PackageWhitelist.CMB && !current.busy && matches(current)) {
                if (stable == current.texts || (stable != null && current.isHome)) return current
                stable = current.texts
            } else {
                stable = null
                // 有些内嵌网页先给出标题栏，内容渲染后无障碍树仍停留在旧版。只刷新本服务的节点快照。
                if ((it == 6 || it == 16) && current.pkg == PackageWhitelist.CMB &&
                    current.nodes.size <= 16 &&
                    (current.isMessageList || "交易查询" in current.texts || "交易详情" in current.texts)) {
                    trace.event("refresh", "page" to name, "accepted" to driver.refresh(current))
                }
            }
            if (it < polls) driver.pause(240L)
        }
        val page = last
        trace.event("unreadable", "page" to name, "count" to page?.nodes?.size,
            "markers" to page?.markers(), "visible" to page?.nodes?.count { it.visible },
            "card" to page?.texts?.any { CmbQueryParser.cardNumber(it) != null },
            "rows" to page?.query?.rows?.size, "messages" to page?.isMessageList, "login" to page?.login)
        stop("not_ready", "未能读取" + when {
            name == "home" -> "首页，请完成登录后重试"
            name.startsWith("msg") -> "动账通知，本轮未入账"
            name == "detail" -> "交易详情，本轮未入账"
            else -> "交易查询，本轮未入账"
        }, page?.pkg != PackageWhitelist.CMB)
    }

    // 窗口可能在定位和执行之间改变。若验证刚弹出，交给下一步等待预期页面，不重放旧动作。
    private suspend fun failedAction(reason: String, hint: String) {
        val page = checked()
        if (verificationStarted == null) stop(reason, hint, page.pkg != PackageWhitelist.CMB || page.nodes.isEmpty())
    }

    private suspend fun click(page: CmbScreen, index: Int?, action: String) {
        currentCoroutineContext().ensureActive()
        stage = action
        if (index == null || !driver.click(page, index)) {
            trace.event("unavailable", "actionId" to action, "located" to (index != null), "markers" to page.markers())
            return failedAction("click", "查询入口已变化，本轮未入账")
        }
        trace.event("navigate", "step" to action)
        driver.pause(520L)
    }

    private suspend fun back(page: CmbScreen) {
        currentCoroutineContext().ensureActive()
        if (!driver.back(page)) return failedAction("back", "无法返回查询页面，本轮未入账")
        driver.pause(540L)
    }

    private suspend fun scroll(page: CmbScreen, down: Boolean = true) {
        currentCoroutineContext().ensureActive()
        if (!driver.scroll(page, down)) return failedAction("scroll", "无法继续读取，本轮未入账")
        driver.pause(940L)
    }

    private suspend fun home(): CmbScreen {
        repeat(5) {
            val page = waitPage("home", polls = 120) {
                it.isHome || it.isCenter || it.isMessageList || it.isFunctions || it.queryReady || it.isDetail ||
                    (it.button("退出登录") != null && it.button("首页") != null)
            }
            if (page.isHome) return page
            if (page.button("退出登录") != null) click(page, page.visible { it.label == "首页" && it.y > .78f }, "homeTab")
            else back(page)
        }
        stop("home", "请回到招商银行首页后重试")
    }

    private suspend fun readMessages(home: CmbScreen, since: LocalDate): List<Evidence> {
        val icon = home.visible { it.x > .6f && it.y < .16f && (it.label == "消息" ||
            (it.label.startsWith("消息") && it.label.contains("未读消息"))) } ?: return emptyList()
        click(home, icon, "msgCenter")
        val center = waitPage("msgCenter") { it.isCenter }
        click(center, center.button("动账通知"), "msgEnter")
        var page = waitPage("msgList") { it.isMessageList && (it.isEmpty || "交易账户" in it.texts) }
        var best = CmbQueryParser.messages(page.texts, today)
        var swipes = 0
        var unchanged = 0
        while (best.isNotEmpty() && best.minOf { it.key.date } >= since &&
            swipes < (if (deep) 34 else 12) && unchanged < 2 && !page.texts.contains("已加载全部")) {
            val old = page.viewport
            scroll(page)
            swipes++
            page = waitPage("msgScroll") { it.isMessageList && "交易账户" in it.texts }
            val batch = CmbQueryParser.messages(page.texts, today)
            if (batch.size >= best.size) best = batch
            unchanged = if (old == page.viewport) unchanged + 1 else 0
        }
        trace.event("messages", "count" to best.size, "swipes" to swipes, "auth" to best.count { it.authorized != null })
        back(page)
        return best.filter { it.key.card in cards && it.key.date >= since }
    }

    private suspend fun openQuery(): CmbScreen {
        val landing = home()
        click(landing, landing.button("全部"), "all")
        var all = waitPage("functions") { it.isFunctions || it.button("全部功能") != null }
        if (all.button("交易查询") == null) {
            scroll(all)
            all = waitPage("functionsScroll") { it.isFunctions && it.button("交易查询") != null }
        }
        click(all, all.button("交易查询"), "openQuery")
        // 登录后可能先出现空列表、单独的余额或旧页面。等到同一张卡的完整流水稳定后再动。
        val page = waitPage("query", polls = 100) {
            it.queryReady && (verificationStarted == null ||
                it.query?.let { q -> q.rows.isNotEmpty() && q.incomplete == 0 } == true)
        }
        trace.event("query_ready", "rows" to page.query?.rows?.size)
        return page
    }

    private suspend fun select(page: CmbScreen, card: String): CmbScreen {
        var current = page
        if (current.query?.card != card) {
            val active = current.query ?: stop("account", "未能核实卡尾号")
            click(current, current.visible { CmbQueryParser.cardNumber(it.text) == active.card }, "cardMenu")
            val menu = waitPage("cardMenu") { it.isCardPicker }
            val target = menu.nodes.indices.singleOrNull {
                menu.nodes[it].visible && CmbQueryParser.optionNumber(menu.nodes[it].text) == card
            } ?: stop("card", "未找到唯一的已启用招行卡，本轮未入账")
            click(menu, target, "selectCard")
            driver.pause(850L)
            current = waitPage("switchCard") { it.queryReady && it.query?.card == card }
            if (active.rows.isNotEmpty() && active.rows.map { it.copy(key = it.key.copy(card = card)) } == current.query?.rows)
                stop("stale_card", "切卡后未能确认流水已刷新，本轮未入账")
        }
        if (range !in current.texts) {
            val choice = current.visible { it.label in listOf("最近一周", "最近一月", "最近三月") }
            click(current, choice, "rangeMenu")
            val menu = waitPage("rangeMenu") { it.isRangePicker }
            click(menu, menu.button(range), "selectRange")
            driver.pause(800L)
            current = waitPage("newRange") { it.queryReady && it.query?.card == card && range in it.texts }
        }
        return current
    }

    private fun sameRow(a: Row, b: Row) = a.key == b.key && a.kind == b.kind && a.balance == b.balance

    private suspend fun queryPage(card: String): CmbScreen = waitPage("list") {
        it.queryReady && it.query?.card == card && range in it.texts
    }

    private suspend fun reveal(page: CmbScreen, index: Int, row: Row): Pair<CmbScreen, Int>? {
        var current = page
        repeat(28) {
            val rows = current.query?.rows ?: return null
            val actual = rows.getOrNull(index)
            if (actual != null && !sameRow(row, actual)) stop("list_changed", "查询结果已变化，请重新同步")
            val item = actual?.let { current.nodes[it.node] }
            if (item != null && item.visible && item.y in .145f.. .89f) return current to actual.node
            val down = if (item != null && item.y > 0f) item.y > .5f else
                rows.indexOfFirst { current.nodes[it.node].visible && current.nodes[it.node].y > .14f } <= index
            val before = current.viewport
            scroll(current, down)
            current = queryPage(row.key.card)
            if (current.viewport == before) return null
        }
        return null
    }

    private suspend fun readCard(
        first: CmbScreen, card: String, snapshot: CmbQueryCache.Snapshot?,
    ): CmbScreen {
        var page = first
        var query = requireNotNull(page.query)
        var scrolls = 0
        // 查询页已在节点树中给出屏外行。只在达到银行单页上限且仍在目标日期内时向下加载。
        while (query.rows.size >= 50 && query.rows.last().key.date >= earliest &&
            page.texts.none { it.contains("没有更多") || it.contains("已加载全部") || it.contains("到底了") }) {
            if (++scrolls > 45) stop("page_limit", "交易过多，无法确认已读完，本轮未入账")
            val previous = page.viewport
            scroll(page)
            page = queryPage(card)
            val more = requireNotNull(page.query)
            if (more.rows.size < query.rows.size || query.rows.indices.any { !sameRow(query.rows[it], more.rows[it]) })
                stop("list_changed", "翻页时流水发生变化，请重新同步")
            if (previous == page.viewport && more.rows.size == query.rows.size) {
                if (more.rows.size % 50 == 0) stop("page_end", "无法确认已读完所有流水，本轮未入账")
                break
            }
            query = more
        }
        if (query.incomplete > 0) {
            trace.event("malformed", "rows" to query.rows.size, "broken" to query.incomplete, "markers" to page.markers())
            stop("malformed", "交易行信息不全，本轮未入账")
        }
        val selected = query.rows.filter { it.key.date in earliest..today }
        if (query.rows.any { it.key.date > today }) stop("future", "出现未来交易日期，本轮未入账")
        val entries = selected.filterNot { it.fund }
        val hits = snapshot?.match(entries).orEmpty()
        funds += selected.size - entries.size
        trace.event("query", "rows" to query.rows.size, "inRange" to selected.size, "payments" to entries.size,
            "reused" to hits.values.count { it.fromDetail }, "scrolls" to scrolls)
        for (row in entries) {
            val hit = hits[row]
            if (hit != null && hit.fromDetail) {
                readings[row] = hit
                reused++
                continue
            }
            // 旧缓存里的通知简称和分钟时间不能替代交易详情，只留授权时间供后续交叉核实。
            if (hit?.evidence?.authorized != null && row.overseasPurchase) cachedAuthorizations += hit.evidence
            val index = query.rows.indexOf(row)
            val target = reveal(page, index, row)
            if (target == null) {
                readings[row] = null
                page = queryPage(card)
                trace.event("not_visible", "index" to index)
                continue
            }
            click(target.first, target.second, "openDetail")
            val detail = waitPage("detail") { it.isDetail && "银行交易类型" in it.texts }
            val evidence = CmbQueryParser.detail(detail.texts, row)
            trace.event("detail", "index" to index, "verified" to (evidence != null),
                "memo" to !evidence?.merchant.isNullOrBlank())
            if (evidence == null) {
                trace.event("mismatch", "markers" to detail.markers(), "count" to detail.nodes.size)
                stop("detail_mismatch", "详情与列表不一致，本轮未入账")
            }
            readings[row] = Verified(row, evidence)
            details++
            back(detail)
            page = queryPage(card)
        }
        // 点开详情期间发生插单或列表截断，不可把两个版本拼成一次成功的同步。
        val latest = requireNotNull(page.query)
        if (latest.incomplete > 0 || latest.rows.size != query.rows.size ||
            query.rows.indices.any { !sameRow(query.rows[it], latest.rows[it]) })
            stop("list_changed", "查询结果已变化，请重新同步")
        return page
    }

    // 看完下方详情后在原交易查询中滚回卡片选择器，避免重新进入银行网页或重新发起查询。
    private suspend fun cardHeader(start: CmbScreen): CmbScreen {
        var page = start
        val card = requireNotNull(start.query).card
        repeat(28) {
            if (page.visible { CmbQueryParser.cardNumber(it.text) == card && it.y in .10f.. .84f } != null) return page
            val old = page.viewport
            scroll(page, down = false)
            page = queryPage(card)
            if (old == page.viewport) stop("header", "未找到卡片选择器，本轮未入账")
        }
        stop("header", "未能返回卡片选择器，本轮未入账")
    }

    private suspend fun collect(snapshot: CmbQueryCache.Snapshot?): List<CmbBillRow> {
        var page = openQuery()
        val first = page.query?.card
        for (card in cards.sortedBy { it != first }) {
            if (page.query?.card != card) page = cardHeader(page)
            page = readCard(select(page, card), card, snapshot)
        }
        back(page)
        val landing = home()
        // 保留所有卡的银行顺序。若同额组缺一笔，无法安全地给同分钟的其余流水编号。
        val multiplicity = readings.keys.groupingBy { it.key }.eachCount()
        verified = readings.mapNotNull { (row, result) ->
            if (result == null || result.posted().atZone(zone).toInstant().toEpochMilli() > now + 300_000L) {
                if (multiplicity.getValue(row.key) > 1)
                    stop("incomplete_group", "同额交易详情不完整，本轮未入账，请重新同步")
                missing++
                null
            } else result
        }
        if (cachedAuthorizations.isNotEmpty())
            verified = CmbQueryMatcher.supplementAuthorizations(verified, cachedAuthorizations)
        val pending = CmbQueryMatcher.missingAuthorizations(verified)
        if (pending.isNotEmpty()) {
            val messages = readMessages(landing, pending.minOf { it.row.key.date })
            home()
            verified = CmbQueryMatcher.supplementAuthorizations(verified, messages)
            trace.event("authorization", "needed" to pending.size,
                "remaining" to CmbQueryMatcher.missingAuthorizations(verified).size)
        }
        stage = "save"
        return CmbQueryMatcher.bills(verified, zone)
    }
}
