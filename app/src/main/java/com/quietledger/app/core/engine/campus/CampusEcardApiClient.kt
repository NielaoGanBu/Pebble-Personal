package com.quietledger.app.core.engine.campus

import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * 东北大学校园卡 WebVPN 消费明细客户端（纯 Kotlin + `HttpURLConnection`）。
 *
 * 严格安全约束：
 * - 仅允许访问 [ALLOWED_HOSTS]（`webvpn.neu.edu.cn` 与 `pass.neu.edu.cn`），
 *   发请求前与每次手工处理 3xx 重定向时均校验目标主机名；
 * - 禁止自动跟随重定向到任何白名单外主机，重定向到 `pass.neu.edu.cn` 一律判为 [FetchResult.AuthExpired]；
 * - 金额全程以 `Long` 整数分表示，日期时间按 [LedgerZone] 解释。
 */
object CampusEcardApiClient {

    const val WEBVPN_HOST = "webvpn.neu.edu.cn"
    const val PASS_HOST = "pass.neu.edu.cn"
    val ALLOWED_HOSTS: Set<String> = setOf(WEBVPN_HOST, PASS_HOST)

    const val CONSUME_INFO_URL =
        "https://webvpn.neu.edu.cn/http/62304135386136393339346365373340b5e2a52d8e8b48d8e7566e77934bd689/selfsearch/User/ConsumeInfo.aspx"
    const val LOGIN_URL =
        "https://webvpn.neu.edu.cn/http/62304135386136393339346365373340b5e2a52d8e8b48d8e7566e77934bd689/selfsearch/login.aspx"
    const val CAPTCHA_URL_BASE =
        "https://webvpn.neu.edu.cn/http/62304135386136393339346365373340b5e2a52d8e8b48d8e7566e77934bd689/selfsearch/validateimage.ashx"
    const val WEBVPN_ORIGIN = "https://webvpn.neu.edu.cn"

    private const val SEARCH_BTN_TEXT = "查  询" // 必须是两个半角空格
    private const val EVENT_TARGET_PAGER = "ctl00\$ContentPlaceHolder1\$AspNetPager1"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val TIME_ROW_REGEX = Regex("""^\d{4}/\d{1,2}/\d{1,2}\s+\d{1,2}:\d{2}:\d{2}$""")
    private val FOUR_DIGITS_REGEX = Regex("""^\d{4}$""")
    /**
     * 命中即判「学号/查询密码错误」并立刻停止重试（防锁号）。
     * 刻意不用裸的「不存在」：验证码失效页（如「验证码不存在」）也含该词，会被误判成密码错误而停掉自动续签。
     */
    private val CREDENTIAL_ERROR_KEYWORDS = listOf(
        "密码错误", "密码输入错误", "密码有误", "密码不正确", "用户名或密码",
        "账户已锁定", "账号已锁定",
        "用户不存在", "账号不存在", "账户不存在", "学号不存在", "卡号不存在",
    )
    private val ROW_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss", Locale.US)
    private val DATE_PARAM_FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE

    private val TR_REGEX = Regex("""<tr\b[^>]*>(.*?)</tr>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TD_REGEX = Regex("""<td\b[^>]*>(.*?)</td>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val INPUT_REGEX = Regex("""<input\b[^>]*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TAG_REGEX = Regex("""<[^>]+>""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    data class EcardConsumeRecord(
        val occurredAt: Long,
        val occurredAtText: String,
        val subject: String,
        val amountCents: Long,
        val feeCents: Long,
        val balanceAfterCents: Long,
        val terminal: String,
        val isCredit: Boolean,
    )

    sealed interface FetchResult {
        data class Success(
            val records: List<EcardConsumeRecord>,
            val updatedCookie: String? = null,
        ) : FetchResult

        data object AuthExpired : FetchResult

        data class NetworkError(val reason: String) : FetchResult
    }

    sealed interface PingResult {
        data class Alive(val updatedCookie: String? = null) : PingResult
        data object AuthExpired : PingResult
        data class NetworkError(val reason: String) : PingResult
    }

    sealed interface ReloginResult {
        data class Success(val updatedCookie: String) : ReloginResult
        data object WebVpnExpired : ReloginResult
        data class InvalidCredentials(val reason: String) : ReloginResult
        data class Failed(val reason: String) : ReloginResult
    }

    /** 检查 URL 是否属于白名单域名且严格为 HTTPS（`webvpn.neu.edu.cn` / `pass.neu.edu.cn`）。 */
    fun isAllowedUrl(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "https") return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return host in ALLOWED_HOSTS
    }

    /**
     * 严格复刻浏览器 JS `URLSearchParams` 百分号编码规则：
     * - 空格 `' '` -> `'+'`
     * - 仅 ASCII 字母数字与 `*` `-` `.` `_` 不编码
     * - 其余所有字符（含 `/` `+` `=` `$` 及中文等非 ASCII）按 UTF-8 字节输出大写 `%XX`
     */
    fun jsEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (rawByte in bytes) {
            val b = rawByte.toInt() and 0xFF
            when {
                b == 0x20 -> sb.append('+')
                b in 'A'.code..'Z'.code ||
                    b in 'a'.code..'z'.code ||
                    b in '0'.code..'9'.code ||
                    b == '*'.code ||
                    b == '-'.code ||
                    b == '.'.code ||
                    b == '_'.code -> sb.append(b.toChar())
                else -> {
                    sb.append('%')
                    sb.append(HEX_CHARS[b ushr 4])
                    sb.append(HEX_CHARS[b and 0x0F])
                }
            }
        }
        return sb.toString()
    }

    fun buildFormEncodedBody(fields: List<Pair<String, String>>): String =
        fields.joinToString("&") { (k, v) -> "${jsEncode(k)}=${jsEncode(v)}" }

    /** 构造一卡通 `selfsearch/login.aspx` 登录表单参数（严格对齐校方原字段拼写，含 `txtVaildateCode`）。 */
    fun buildSelfSearchLoginFields(
        viewState: String,
        eventValidation: String,
        studentId: String,
        queryPassword: String,
        captchaCode: String,
    ): List<Pair<String, String>> = listOf(
        "__LASTFOCUS" to "",
        "__EVENTTARGET" to "btnLogin",
        "__EVENTARGUMENT" to "",
        "__VIEWSTATE" to viewState,
        "__EVENTVALIDATION" to eventValidation,
        "txtUserName" to studentId,
        "txtPassword" to queryPassword,
        "txtVaildateCode" to captchaCode,
        "hfIsManager" to "0",
    )

    /** 构造第 1 页查询表单参数（包含 `btnSearch = "查  询"`）。 */
    fun buildPage1FormFields(
        viewState: String,
        eventValidation: String,
        startDate: String,
        endDate: String,
    ): List<Pair<String, String>> = listOf(
        "__EVENTTARGET" to "",
        "__EVENTARGUMENT" to "",
        "__VIEWSTATE" to viewState,
        "__EVENTVALIDATION" to eventValidation,
        "ctl00\$ContentPlaceHolder1\$rbtnType" to "0",
        "ctl00\$ContentPlaceHolder1\$txtStartDate" to startDate,
        "ctl00\$ContentPlaceHolder1\$txtEndDate" to endDate,
        "ctl00\$ContentPlaceHolder1\$btnSearch" to SEARCH_BTN_TEXT,
    )

    /** 构造第 2 页起翻页表单参数（严禁携带 `btnSearch`）。 */
    fun buildNextPageFormFields(
        page: Int,
        viewState: String,
        eventValidation: String,
        startDate: String,
        endDate: String,
    ): List<Pair<String, String>> = listOf(
        "__EVENTTARGET" to EVENT_TARGET_PAGER,
        "__EVENTARGUMENT" to page.toString(),
        "__VIEWSTATE" to viewState,
        "__EVENTVALIDATION" to eventValidation,
        "ctl00\$ContentPlaceHolder1\$rbtnType" to "0",
        "ctl00\$ContentPlaceHolder1\$txtStartDate" to startDate,
        "ctl00\$ContentPlaceHolder1\$txtEndDate" to endDate,
    )

    /** 从 ASP.NET WebForms HTML 中提取隐藏域（支持任意属性顺序与单/双引号）。 */
    fun extractHiddenField(html: String, fieldName: String): String? {
        for (match in INPUT_REGEX.findAll(html)) {
            val tag = match.value
            val nameAttr = extractAttr(tag, "name")
            val idAttr = extractAttr(tag, "id")
            if (nameAttr == fieldName || idAttr == fieldName) {
                return decodeHtmlEntities(extractAttr(tag, "value") ?: "")
            }
        }
        return null
    }

    /** 解析 ConsumeInfo.aspx 返回 HTML 中所有符合 8 列格式的消费记录行。 */
    fun parseConsumeRows(
        html: String,
        zone: ZoneId = LedgerZone.current,
    ): List<EcardConsumeRecord> {
        val out = ArrayList<EcardConsumeRecord>()
        for (trMatch in TR_REGEX.findAll(html)) {
            val cells = TD_REGEX.findAll(trMatch.groupValues[1])
                .map { cleanCellText(it.groupValues[1]) }
                .toList()
            if (cells.size != 8) continue
            val timeText = cells[0]
            if (!TIME_ROW_REGEX.matches(timeText)) continue

            val occurredAt = runCatching {
                LocalDateTime.parse(timeText, ROW_TIME_FORMATTER)
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull() ?: continue

            val subject = cells[1]
            val rawAmount = Money.fromYuan(cells[2]) ?: continue
            val amountCents = abs(rawAmount)
            val feeCents = abs(Money.fromYuan(cells[3]) ?: 0L)
            val balanceAfterCents = Money.fromYuan(cells[4]) ?: continue
            val terminal = cells[7]
            val isCredit = isCreditSubject(subject)

            out += EcardConsumeRecord(
                occurredAt = occurredAt,
                occurredAtText = timeText,
                subject = subject,
                amountCents = amountCents,
                feeCents = feeCents,
                balanceAfterCents = balanceAfterCents,
                terminal = terminal,
                isCredit = isCredit,
            )
        }
        return out
    }

    /** 判断当前 HTML 中是否存在指定下一页的 AspNetPager 翻页触发点（兼容 HTML 实体引号转义）。 */
    fun hasPageLink(html: String, page: Int): Boolean {
        val normalized = html
            .replace("&#39;", "'")
            .replace("&apos;", "'", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
        val targetPattern = Regex(
            """AspNetPager1['"]\s*,\s*['"]$page['"]""",
            RegexOption.IGNORE_CASE,
        )
        return targetPattern.containsMatchIn(normalized)
    }

    /**
     * 轻量会话保活心跳：仅发起 1 次 `GET CONSUME_INFO_URL` 刷新 ASP.NET 与 WebVPN 滑动过期计时器，
     * 不做 POST 查询、不翻页；严格复用白名单主机与登录页检测逻辑。必须在后台/IO 线程调用。
     */
    fun pingSession(cookie: String): PingResult =
        pingSessionWithRequester(cookie = cookie) { url, method, ck, postBody ->
            executeRequest(urlStr = url, method = method, cookie = ck, postBody = postBody)
        }

    internal fun pingSessionWithRequester(
        cookie: String,
        requester: (urlStr: String, method: String, cookie: String, postBody: String?) -> HttpResponseSnapshot,
    ): PingResult {
        val trimmed = cookie.trim()
        if (trimmed.isEmpty()) return PingResult.AuthExpired

        val resp = requester(CONSUME_INFO_URL, "GET", trimmed, null)
        if (resp.authExpired || isLoginPageBody(resp.body)) return PingResult.AuthExpired
        if (resp.error != null) return PingResult.NetworkError(resp.error)
        if (!hasConsumeQueryControls(resp.body)) return PingResult.AuthExpired

        val merged = mergeCookies(trimmed, resp.setCookies)
        val updatedCookie = merged.takeIf { resp.setCookies.isNotEmpty() && it.isNotBlank() && it != trimmed }
        return PingResult.Alive(updatedCookie = updatedCookie)
    }

    /**
     * 当 WebVPN（CAS）仍有效、仅一卡通 `selfsearch` 子系统空闲过期时，利用本机安全存储的学号与 6 位查询密码
     * 自动识别验证码并静默重登；命中密码/账号错误立刻止损防锁号，命中 CAS 过期立即返回 [ReloginResult.WebVpnExpired]。
     */
    fun reloginSelfSearch(
        cookie: String,
        studentId: String,
        queryPassword: String,
        recognizeCaptcha: (ByteArray) -> String?,
        maxAttempts: Int = 3,
    ): ReloginResult = reloginSelfSearchWithRequester(
        cookie = cookie,
        studentId = studentId,
        queryPassword = queryPassword,
        recognizeCaptcha = recognizeCaptcha,
        maxAttempts = maxAttempts,
    ) { url, method, ck, postBody ->
        val ref = if (url.startsWith(CONSUME_INFO_URL)) CONSUME_INFO_URL else LOGIN_URL
        executeRequest(
            urlStr = url,
            method = method,
            cookie = ck,
            postBody = postBody,
            referer = ref,
            preserveLoginBody = true,
        )
    }

    internal fun reloginSelfSearchWithRequester(
        cookie: String,
        studentId: String,
        queryPassword: String,
        recognizeCaptcha: (ByteArray) -> String?,
        maxAttempts: Int = 3,
        requester: (urlStr: String, method: String, cookie: String, postBody: String?) -> HttpResponseSnapshot,
    ): ReloginResult {
        var currentCookie = cookie.trim()
        if (currentCookie.isEmpty()) return ReloginResult.WebVpnExpired
        val cleanId = studentId.trim()
        val cleanPwd = queryPassword.trim()
        if (cleanId.isEmpty() || cleanPwd.isEmpty()) {
            return ReloginResult.InvalidCredentials("未配置学号或 6 位查询密码")
        }

        val loginResp = requester(LOGIN_URL, "GET", currentCookie, null)
        currentCookie = mergeCookies(currentCookie, loginResp.setCookies)
        if (loginResp.casExpired ||
            isCasRedirectUrl(loginResp.finalUrl) ||
            isCasLoginBody(loginResp.body) ||
            (loginResp.authExpired && !isLoginPageBody(loginResp.body))
        ) {
            return ReloginResult.WebVpnExpired
        }
        if (loginResp.error != null) return ReloginResult.Failed(loginResp.error)
        if (hasConsumeQueryControls(loginResp.body)) return ReloginResult.Success(currentCookie)

        var viewState = extractHiddenField(loginResp.body, "__VIEWSTATE")
            ?.takeIf { it.isNotBlank() } ?: return ReloginResult.Failed("登录页缺少 __VIEWSTATE")
        var eventValidation = extractHiddenField(loginResp.body, "__EVENTVALIDATION")
            ?.takeIf { it.isNotBlank() } ?: return ReloginResult.Failed("登录页缺少 __EVENTVALIDATION")

        val attempts = maxAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            val captchaUrl = "$CAPTCHA_URL_BASE?${Math.random()}"
            val capResp = requester(captchaUrl, "GET", currentCookie, null)
            currentCookie = mergeCookies(currentCookie, capResp.setCookies)
            if (capResp.casExpired ||
                isCasRedirectUrl(capResp.finalUrl) ||
                isCasLoginBody(capResp.body) ||
                capResp.authExpired
            ) {
                return ReloginResult.WebVpnExpired
            }
            if (capResp.error != null) return ReloginResult.Failed(capResp.error)

            val captchaCode = recognizeCaptcha(capResp.bodyBytes)
                ?.trim()
                ?.takeIf { FOUR_DIGITS_REGEX.matches(it) }
                ?: continue

            val postBody = buildFormEncodedBody(
                buildSelfSearchLoginFields(
                    viewState = viewState,
                    eventValidation = eventValidation,
                    studentId = cleanId,
                    queryPassword = cleanPwd,
                    captchaCode = captchaCode,
                ),
            )
            val postResp = requester(LOGIN_URL, "POST", currentCookie, postBody)
            currentCookie = mergeCookies(currentCookie, postResp.setCookies)
            if (postResp.casExpired || isCasRedirectUrl(postResp.finalUrl) || isCasLoginBody(postResp.body)) {
                return ReloginResult.WebVpnExpired
            }
            if (postResp.error != null) return ReloginResult.Failed(postResp.error)

            extractCredentialError(postResp.body)?.let { credErr ->
                return ReloginResult.InvalidCredentials(credErr)
            }

            if (hasConsumeQueryControls(postResp.body) ||
                isSelfSearchUserPage(postResp.finalUrl, postResp.body)
            ) {
                return ReloginResult.Success(currentCookie)
            }

            if (!postResp.authExpired && !isLoginPageBody(postResp.body)) {
                val verifyResp = requester(CONSUME_INFO_URL, "GET", currentCookie, null)
                currentCookie = mergeCookies(currentCookie, verifyResp.setCookies)
                if (verifyResp.casExpired ||
                    isCasRedirectUrl(verifyResp.finalUrl) ||
                    isCasLoginBody(verifyResp.body)
                ) {
                    return ReloginResult.WebVpnExpired
                }
                if (verifyResp.error == null && hasConsumeQueryControls(verifyResp.body)) {
                    return ReloginResult.Success(currentCookie)
                }
            }

            extractHiddenField(postResp.body, "__VIEWSTATE")?.takeIf { it.isNotBlank() }?.let { viewState = it }
            extractHiddenField(postResp.body, "__EVENTVALIDATION")?.takeIf { it.isNotBlank() }?.let { eventValidation = it }
        }
        return ReloginResult.Failed("一卡通自动续签失败，请重试或手动登录")
    }

    /**
     * 执行完整 WebVPN 消费明细拉取（Step 1 GET -> Step 2 POST 第 1 页 -> 按需翻页到 [maxPages]）。
     * 必须在后台线程/IO 调度器调用。
     */
    fun fetchConsumeRecords(
        cookie: String,
        startDate: LocalDate,
        endDate: LocalDate,
        maxPages: Int = 5,
        zone: ZoneId = LedgerZone.current,
    ): FetchResult = fetchConsumeRecordsWithRequester(
        cookie = cookie,
        startDate = startDate,
        endDate = endDate,
        maxPages = maxPages,
        zone = zone,
    ) { url, method, ck, postBody ->
        executeRequest(urlStr = url, method = method, cookie = ck, postBody = postBody)
    }

    internal fun fetchConsumeRecordsWithRequester(
        cookie: String,
        startDate: LocalDate,
        endDate: LocalDate,
        maxPages: Int = 5,
        zone: ZoneId = LedgerZone.current,
        requester: (urlStr: String, method: String, cookie: String, postBody: String?) -> HttpResponseSnapshot,
    ): FetchResult {
        if (cookie.isBlank()) return FetchResult.AuthExpired
        val startStr = startDate.format(DATE_PARAM_FORMATTER)
        val endStr = endDate.format(DATE_PARAM_FORMATTER)
        var currentCookie = cookie.trim()

        val step1 = requester(CONSUME_INFO_URL, "GET", currentCookie, null)
        currentCookie = mergeCookies(currentCookie, step1.setCookies)
        if (step1.authExpired || isLoginPageBody(step1.body)) return FetchResult.AuthExpired
        if (step1.error != null) return FetchResult.NetworkError(step1.error)
        if (!hasConsumeQueryControls(step1.body)) return FetchResult.AuthExpired

        val initialViewState = extractHiddenField(step1.body, "__VIEWSTATE")
            ?.takeIf { it.isNotBlank() } ?: return FetchResult.AuthExpired
        val initialEventValidation = extractHiddenField(step1.body, "__EVENTVALIDATION")
            ?.takeIf { it.isNotBlank() } ?: return FetchResult.AuthExpired
        var viewState: String = initialViewState
        var eventValidation: String = initialEventValidation

        val allRecords = ArrayList<EcardConsumeRecord>()
        val seenKeys = HashSet<String>()
        var page = 1

        while (page <= maxPages) {
            val fields = if (page == 1) {
                buildPage1FormFields(viewState, eventValidation, startStr, endStr)
            } else {
                buildNextPageFormFields(page, viewState, eventValidation, startStr, endStr)
            }
            val postResp = requester(CONSUME_INFO_URL, "POST", currentCookie, buildFormEncodedBody(fields))
            currentCookie = mergeCookies(currentCookie, postResp.setCookies)
            if (postResp.authExpired || isLoginPageBody(postResp.body)) return FetchResult.AuthExpired
            if (postResp.error != null) return FetchResult.NetworkError(postResp.error)
            if (page == 1 && !hasConsumeQueryControls(postResp.body)) return FetchResult.AuthExpired

            val nextVs = extractHiddenField(postResp.body, "__VIEWSTATE")
            val nextEv = extractHiddenField(postResp.body, "__EVENTVALIDATION")
            if (page == 1 && (nextVs.isNullOrBlank() || nextEv.isNullOrBlank())) {
                return FetchResult.AuthExpired
            }

            val pageRows = parseConsumeRows(postResp.body, zone)
            var newlyAddedOnPage = 0
            pageRows.forEach { rec ->
                val rowKey = "${rec.occurredAt}|${rec.amountCents}|${rec.balanceAfterCents}|${rec.terminal}"
                if (seenKeys.add(rowKey)) {
                    allRecords += rec
                    newlyAddedOnPage++
                }
            }

            if (nextVs.isNullOrBlank() || nextEv.isNullOrBlank()) {
                // 后续页缺少表单状态时保守停止翻页
                break
            }
            viewState = nextVs
            eventValidation = nextEv

            if (pageRows.isEmpty() || newlyAddedOnPage == 0) break
            val nextPage = page + 1
            if (nextPage > maxPages || !hasPageLink(postResp.body, nextPage)) break
            page = nextPage
        }

        val sorted = allRecords.sortedByDescending { it.occurredAt }
        return FetchResult.Success(
            records = sorted,
            updatedCookie = currentCookie.takeIf { it.isNotBlank() },
        )
    }

    internal data class HttpResponseSnapshot(
        val statusCode: Int = 0,
        val body: String = "",
        val bodyBytes: ByteArray = ByteArray(0),
        val finalUrl: String = "",
        val setCookies: List<String> = emptyList(),
        val authExpired: Boolean = false,
        val casExpired: Boolean = false,
        val error: String? = null,
    )

    private fun executeRequest(
        urlStr: String,
        method: String,
        cookie: String,
        postBody: String?,
        referer: String = CONSUME_INFO_URL,
        preserveLoginBody: Boolean = false,
        redirectDepth: Int = 0,
        accumulatedSetCookies: List<String> = emptyList(),
    ): HttpResponseSnapshot {
        if (!isAllowedUrl(urlStr)) {
            return HttpResponseSnapshot(error = "不允许访问非白名单地址: $urlStr")
        }
        val uriHost = URI(urlStr).host?.lowercase(Locale.US)
        if (uriHost == PASS_HOST) {
            return HttpResponseSnapshot(
                finalUrl = urlStr,
                setCookies = accumulatedSetCookies,
                authExpired = true,
                casExpired = true,
            )
        }

        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 20_000
                requestMethod = method
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                if (cookie.isNotBlank()) {
                    setRequestProperty("Cookie", cookie)
                }
                if (method == "POST") {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    setRequestProperty("Origin", WEBVPN_ORIGIN)
                    setRequestProperty("Referer", referer)
                }
            }

            if (method == "POST" && postBody != null) {
                conn.outputStream.use { os ->
                    os.write(postBody.toByteArray(Charsets.UTF_8))
                }
            }

            val code = conn.responseCode
            val setCookies = collectSetCookies(conn)
            val allSetCookies = accumulatedSetCookies + setCookies
            val mergedCookie = mergeCookies(cookie, setCookies)

            if (code in 300..399) {
                val location = conn.getHeaderField("Location").orEmpty().trim()
                if (location.isBlank()) {
                    return HttpResponseSnapshot(
                        statusCode = code,
                        finalUrl = urlStr,
                        setCookies = allSetCookies,
                        authExpired = true,
                    )
                }
                val resolvedUrl = runCatching { URI(urlStr).resolve(location).toString() }.getOrNull()
                    ?: return HttpResponseSnapshot(error = "无效重定向地址: $location")
                if (!isAllowedUrl(resolvedUrl)) {
                    return HttpResponseSnapshot(error = "拦截白名单外重定向: $resolvedUrl")
                }
                if (isCasRedirectUrl(resolvedUrl)) {
                    return HttpResponseSnapshot(
                        statusCode = code,
                        finalUrl = resolvedUrl,
                        setCookies = allSetCookies,
                        authExpired = true,
                        casExpired = true,
                    )
                }
                if (!preserveLoginBody && isAuthRedirectUrl(resolvedUrl)) {
                    return HttpResponseSnapshot(
                        statusCode = code,
                        finalUrl = resolvedUrl,
                        setCookies = allSetCookies,
                        authExpired = true,
                    )
                }
                if (redirectDepth >= 5) {
                    return HttpResponseSnapshot(error = "WebVPN 重定向次数过多")
                }
                return executeRequest(
                    urlStr = resolvedUrl,
                    method = "GET",
                    cookie = mergedCookie,
                    postBody = null,
                    referer = referer,
                    preserveLoginBody = preserveLoginBody,
                    redirectDepth = redirectDepth + 1,
                    accumulatedSetCookies = allSetCookies,
                )
            }

            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val rawBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            val isBinary = urlStr.contains("validateimage.ashx", ignoreCase = true)
            val body = if (isBinary) "" else String(rawBytes, Charsets.UTF_8)
            if (code !in 200..299) {
                return HttpResponseSnapshot(
                    statusCode = code,
                    body = body,
                    bodyBytes = rawBytes,
                    finalUrl = urlStr,
                    setCookies = allSetCookies,
                    error = "HTTP $code",
                )
            }
            if (!isBinary) {
                if (isCasLoginBody(body)) {
                    return HttpResponseSnapshot(
                        statusCode = code,
                        body = body,
                        finalUrl = urlStr,
                        setCookies = allSetCookies,
                        authExpired = true,
                        casExpired = true,
                    )
                }
                // WebVPN / 一卡通平台有时返回 HTTP 200 的 selfsearch 登录页 HTML
                if (!preserveLoginBody && isLoginPageBody(body)) {
                    return HttpResponseSnapshot(
                        statusCode = code,
                        finalUrl = urlStr,
                        setCookies = allSetCookies,
                        authExpired = true,
                    )
                }
            }
            HttpResponseSnapshot(
                statusCode = code,
                body = body,
                bodyBytes = rawBytes,
                finalUrl = urlStr,
                setCookies = allSetCookies,
            )
        } catch (e: IOException) {
            HttpResponseSnapshot(error = e.message ?: "网络异常")
        } finally {
            conn?.disconnect()
        }
    }

    internal fun isCasRedirectUrl(resolvedUrl: String): Boolean {
        val nextHost = runCatching { URI(resolvedUrl).host?.lowercase(Locale.US) }.getOrNull()
        return nextHost == PASS_HOST ||
            resolvedUrl.contains("/cas/login", ignoreCase = true) ||
            resolvedUrl.contains("/tpass/login", ignoreCase = true)
    }

    internal fun isCasLoginBody(body: String): Boolean =
        body.contains("pass.neu.edu.cn", ignoreCase = true) &&
            body.contains("cas/login", ignoreCase = true)

    internal fun isAuthRedirectUrl(resolvedUrl: String): Boolean {
        return isCasRedirectUrl(resolvedUrl) ||
            resolvedUrl.contains("login.aspx", ignoreCase = true) ||
            resolvedUrl.contains("/selfsearch/login", ignoreCase = true)
    }

    internal fun isLoginPageBody(body: String): Boolean {
        if (body.isBlank()) return false
        if (isCasLoginBody(body)) return true
        return body.contains("Login.aspx", ignoreCase = true) ||
            body.contains("chkcode", ignoreCase = true) ||
            body.contains("txtUserName", ignoreCase = true) ||
            (body.contains("用户登录") && body.contains("验证码"))
    }

    private fun isSelfSearchUserPage(finalUrl: String, body: String): Boolean =
        finalUrl.contains("/selfsearch/User/", ignoreCase = true) &&
            !finalUrl.contains("login", ignoreCase = true) &&
            !isLoginPageBody(body)

    internal fun extractCredentialError(body: String): String? {
        if (body.isBlank()) return null
        val matched = CREDENTIAL_ERROR_KEYWORDS.firstOrNull { body.contains(it) } ?: return null
        return "自动续签失败：$matched，请核对学号与 6 位查询密码（已停止重试）"
    }

    internal fun hasConsumeQueryControls(body: String): Boolean =
        body.contains("txtStartDate", ignoreCase = true) &&
            body.contains("btnSearch", ignoreCase = true)

    private fun collectSetCookies(conn: HttpURLConnection): List<String> {
        val result = ArrayList<String>()
        conn.headerFields?.forEach { (key, values) ->
            if (key != null && key.equals("Set-Cookie", ignoreCase = true) && values != null) {
                result += values
            }
        }
        return result
    }

    internal fun mergeCookies(existing: String, setCookies: List<String>): String {
        if (setCookies.isEmpty()) return existing
        val map = LinkedHashMap<String, String>()
        existing.split(";").forEach { raw ->
            val part = raw.trim()
            val eq = part.indexOf('=')
            if (eq > 0) {
                map[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
        }
        setCookies.forEach { header ->
            val pair = header.substringBefore(';').trim()
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (name.isNotBlank()) map[name] = value
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun isCreditSubject(subject: String): Boolean {
        val creditKeywords = listOf("退款", "退费", "充值", "圈存", "转入", "补助", "补贴", "领款")
        return creditKeywords.any { subject.contains(it) }
    }

    private fun extractAttr(tag: String, attrName: String): String? {
        val pattern = Regex(
            """\b$attrName\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
            RegexOption.IGNORE_CASE,
        )
        val match = pattern.find(tag) ?: return null
        return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: ""
    }

    private fun cleanCellText(rawHtml: String): String {
        val noTags = TAG_REGEX.replace(rawHtml, " ")
        val decoded = decodeHtmlEntities(noTags)
        return WHITESPACE_REGEX.replace(decoded, " ").trim()
    }

    private fun decodeHtmlEntities(text: String): String = text
        .replace("&nbsp;", " ", ignoreCase = true)
        .replace("&amp;", "&", ignoreCase = true)
        .replace("&lt;", "<", ignoreCase = true)
        .replace("&gt;", ">", ignoreCase = true)
        .replace("&quot;", "\"", ignoreCase = true)
        .replace("&#39;", "'")
        .replace("&apos;", "'", ignoreCase = true)

    private val HEX_CHARS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')
}
