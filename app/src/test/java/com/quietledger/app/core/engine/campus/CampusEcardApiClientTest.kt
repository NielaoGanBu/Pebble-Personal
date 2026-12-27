package com.quietledger.app.core.engine.campus

import com.quietledger.app.core.model.LedgerZone
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CampusEcardApiClientTest {

    @Test
    fun jsEncode_matchesUrlSearchParamsRules() {
        val raw = "aZ09*-._ /+=\$查  询"
        val encoded = CampusEcardApiClient.jsEncode(raw)
        assertEquals("aZ09*-._+%2F%2B%3D%24%E6%9F%A5++%E8%AF%A2", encoded)
    }

    @Test
    fun page1AndPage2Forms_matchWebFormsContract() {
        val page1 = CampusEcardApiClient.buildPage1FormFields(
            viewState = "vs/1+a=",
            eventValidation = "ev/2+b=",
            startDate = "2026-11-01",
            endDate = "2026-11-04",
        )
        val body1 = CampusEcardApiClient.buildFormEncodedBody(page1)
        assertTrue(body1.contains("ctl00%24ContentPlaceHolder1%24btnSearch=%E6%9F%A5++%E8%AF%A2"))
        assertTrue(body1.contains("__VIEWSTATE=vs%2F1%2Ba%3D"))
        assertTrue(body1.contains("__EVENTVALIDATION=ev%2F2%2Bb%3D"))

        val page2 = CampusEcardApiClient.buildNextPageFormFields(
            page = 2,
            viewState = "vs/next+2=",
            eventValidation = "ev/next+2=",
            startDate = "2026-11-01",
            endDate = "2026-11-04",
        )
        val body2 = CampusEcardApiClient.buildFormEncodedBody(page2)
        assertFalse(body2.contains("btnSearch"))
        assertTrue(body2.contains("__EVENTTARGET=ctl00%24ContentPlaceHolder1%24AspNetPager1"))
        assertTrue(body2.contains("__EVENTARGUMENT=2"))
        assertTrue(body2.contains("__VIEWSTATE=vs%2Fnext%2B2%3D"))
    }

    @Test
    fun parseConsumeRows_and_extractHiddenField_parseRealisticHtml() {
        val html = """
            <html><body>
            <form>
              <input value="/wEPDwUKLTE=" id="__VIEWSTATE" type="hidden" name="__VIEWSTATE" />
              <input type='hidden' name='__EVENTVALIDATION' value='/wEdAAI+9=' />
              <table>
                <tr><th>时间</th><th>科目</th><th>金额</th><th>手续费</th><th>余额</th><th>钱包</th><th>卡类</th><th>终端</th></tr>
                <tr>
                  <td>2026/11/2 17:13:26</td>
                  <td><span>餐费支出</span></td>
                  <td>12.50</td>
                  <td>0.00</td>
                  <td>87.50</td>
                  <td>电子账户</td>
                  <td>学生卡</td>
                  <td>星河食堂乙窗口&nbsp;</td>
                </tr>
                <tr>
                  <td>2026/11/02 07:23:44</td>
                  <td>浴资支出</td>
                  <td>3.20</td>
                  <td>0.00</td>
                  <td>100.00</td>
                  <td>电子账户</td>
                  <td>学生卡</td>
                  <td>示例浴室8#</td>
                </tr>
                <tr><td colspan="8">合计</td></tr>
              </table>
              <a href="javascript:__doPostBack('ctl00${'$'}ContentPlaceHolder1${'$'}AspNetPager1','2')">2</a>
            </form>
            </body></html>
        """.trimIndent()

        assertEquals("/wEPDwUKLTE=", CampusEcardApiClient.extractHiddenField(html, "__VIEWSTATE"))
        assertEquals("/wEdAAI+9=", CampusEcardApiClient.extractHiddenField(html, "__EVENTVALIDATION"))
        assertTrue(CampusEcardApiClient.hasPageLink(html, 2))
        assertFalse(CampusEcardApiClient.hasPageLink(html, 3))

        val rows = CampusEcardApiClient.parseConsumeRows(html, LedgerZone.DEFAULT)
        assertEquals(2, rows.size)

        val expectedTs1 = LocalDateTime.of(2026, 11, 2, 17, 13, 26)
            .atZone(LedgerZone.DEFAULT).toInstant().toEpochMilli()
        assertEquals(expectedTs1, rows[0].occurredAt)
        assertEquals("餐费支出", rows[0].subject)
        assertEquals(1250L, rows[0].amountCents)
        assertEquals(0L, rows[0].feeCents)
        assertEquals(8750L, rows[0].balanceAfterCents)
        assertEquals("星河食堂乙窗口", rows[0].terminal)
        assertFalse(rows[0].isCredit)

        assertEquals(320L, rows[1].amountCents)
        assertEquals(10000L, rows[1].balanceAfterCents)
        assertEquals("示例浴室8#", rows[1].terminal)
    }

    @Test
    fun hasPageLink_matchesHtmlEntityEncodedQuotes() {
        val html = """<a href="javascript:__doPostBack(&#39;ctl00${'$'}ContentPlaceHolder1${'$'}AspNetPager1&#39;,&#39;2&#39;)">2</a>"""
        assertTrue(CampusEcardApiClient.hasPageLink(html, 2))
        assertFalse(CampusEcardApiClient.hasPageLink(html, 3))

        val htmlApos = """<a href="javascript:__doPostBack(&apos;ctl00${'$'}ContentPlaceHolder1${'$'}AspNetPager1&apos;,&apos;4&apos;)">4</a>"""
        assertTrue(CampusEcardApiClient.hasPageLink(htmlApos, 4))
    }

    @Test
    fun isAllowedUrl_enforcesStrictHostWhitelist() {
        assertTrue(CampusEcardApiClient.isAllowedUrl(CampusEcardApiClient.CONSUME_INFO_URL))
        assertTrue(CampusEcardApiClient.isAllowedUrl("https://pass.neu.edu.cn/tpass/login"))
        assertFalse(CampusEcardApiClient.isAllowedUrl("http://webvpn.neu.edu.cn/http/1234/ConsumeInfo.aspx"))
        assertFalse(CampusEcardApiClient.isAllowedUrl("http://pass.neu.edu.cn/tpass/login"))
        assertFalse(CampusEcardApiClient.isAllowedUrl("https://evil-webvpn.neu.edu.cn/ConsumeInfo.aspx"))
        assertFalse(CampusEcardApiClient.isAllowedUrl("https://www.baidu.com/"))
        assertFalse(CampusEcardApiClient.isAllowedUrl("javascript:alert(1)"))
    }

    @Test
    fun authExpired_detectsSelfsearchLoginRedirectAnd200LoginHtmlWithViewState() {
        assertTrue(
            CampusEcardApiClient.isAuthRedirectUrl(
                "https://webvpn.neu.edu.cn/http/1234/selfsearch/Login.aspx?ReturnUrl=%2Fselfsearch%2FUser%2FConsumeInfo.aspx",
            ),
        )
        assertTrue(
            CampusEcardApiClient.isAuthRedirectUrl(
                "https://webvpn.neu.edu.cn/http/1234/selfsearch/login",
            ),
        )
        assertTrue(CampusEcardApiClient.isAuthRedirectUrl("https://pass.neu.edu.cn/tpass/login"))
        assertFalse(CampusEcardApiClient.isAuthRedirectUrl(CampusEcardApiClient.CONSUME_INFO_URL))

        val selfsearchLoginHtml = """
            <html><body>
            <form action="./Login.aspx" method="post">
              <input type="hidden" name="__VIEWSTATE" value="/wEPDwULLTE=" />
              <input type="hidden" name="__EVENTVALIDATION" value="/wEdAAI=" />
              <input type="text" id="txtUserName" name="txtUserName" />
              <img src="chkcode.aspx" />
            </form>
            </body></html>
        """.trimIndent()
        assertTrue(CampusEcardApiClient.isLoginPageBody(selfsearchLoginHtml))

        val step1Expired = CampusEcardApiClient.fetchConsumeRecordsWithRequester(
            cookie = "wengine_vpn_ticket=demo_test",
            startDate = java.time.LocalDate.of(2026, 12, 1),
            endDate = java.time.LocalDate.of(2026, 12, 2),
        ) { _, _, _, _ ->
            CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = selfsearchLoginHtml)
        }
        assertEquals(CampusEcardApiClient.FetchResult.AuthExpired, step1Expired)

        val validQueryHtml = """
            <html><body>
            <form action="ConsumeInfo.aspx" method="post">
              <input type="hidden" name="__VIEWSTATE" value="/wEPDwUKLTE=" />
              <input type="hidden" name="__EVENTVALIDATION" value="/wEdAAI+9=" />
              <input type="text" id="txtStartDate" name="ctl00${'$'}ContentPlaceHolder1${'$'}txtStartDate" />
              <input type="submit" id="btnSearch" name="ctl00${'$'}ContentPlaceHolder1${'$'}btnSearch" value="查  询" />
            </form>
            </body></html>
        """.trimIndent()
        val step2Expired = CampusEcardApiClient.fetchConsumeRecordsWithRequester(
            cookie = "wengine_vpn_ticket=demo_test",
            startDate = java.time.LocalDate.of(2026, 12, 1),
            endDate = java.time.LocalDate.of(2026, 12, 2),
        ) { _, method, _, _ ->
            if (method == "GET") {
                CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = validQueryHtml)
            } else {
                CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = selfsearchLoginHtml)
            }
        }
        assertEquals(CampusEcardApiClient.FetchResult.AuthExpired, step2Expired)

        val missingControlsHtml = """
            <html><body>
            <form>
              <input type="hidden" name="__VIEWSTATE" value="/wEPDwUKLTE=" />
              <input type="hidden" name="__EVENTVALIDATION" value="/wEdAAI+9=" />
            </form>
            </body></html>
        """.trimIndent()
        val missingControlsResult = CampusEcardApiClient.fetchConsumeRecordsWithRequester(
            cookie = "wengine_vpn_ticket=demo_test",
            startDate = java.time.LocalDate.of(2026, 12, 1),
            endDate = java.time.LocalDate.of(2026, 12, 2),
        ) { _, _, _, _ ->
            CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = missingControlsHtml)
        }
        assertEquals(CampusEcardApiClient.FetchResult.AuthExpired, missingControlsResult)
    }

    @Test
    fun pingSession_distinguishesAliveCookieMergeAuthExpiredAndNetworkError() {
        val validQueryHtml = """
            <html><body>
            <form action="ConsumeInfo.aspx" method="post">
              <input type="text" id="txtStartDate" name="ctl00${'$'}ContentPlaceHolder1${'$'}txtStartDate" />
              <input type="submit" id="btnSearch" name="ctl00${'$'}ContentPlaceHolder1${'$'}btnSearch" value="查  询" />
            </form>
            </body></html>
        """.trimIndent()

        // 1. 200 正常查询页并下发 Set-Cookie：返回 Alive 且正确合并新 Cookie，且只做 1 次 GET CONSUME_INFO_URL
        var requestCount = 0
        var seenMethod = ""
        var seenUrl = ""
        val aliveMerged = CampusEcardApiClient.pingSessionWithRequester(
            cookie = "wengine_vpn_ticket=demo_ticket1",
        ) { url, method, _, postBody ->
            requestCount++
            seenMethod = method
            seenUrl = url
            assertEquals(null, postBody)
            CampusEcardApiClient.HttpResponseSnapshot(
                statusCode = 200,
                body = validQueryHtml,
                setCookies = listOf("ASP.NET_SessionId=demo_sess_fresh; Path=/; HttpOnly"),
            )
        }
        assertEquals(1, requestCount)
        assertEquals("GET", seenMethod)
        assertEquals(CampusEcardApiClient.CONSUME_INFO_URL, seenUrl)
        assertEquals(
            CampusEcardApiClient.PingResult.Alive("wengine_vpn_ticket=demo_ticket1; ASP.NET_SessionId=demo_sess_fresh"),
            aliveMerged,
        )

        // 1b. 无 Set-Cookie 响应同样返回 Alive(updatedCookie = null)
        val aliveNoCookie = CampusEcardApiClient.pingSessionWithRequester(
            cookie = "wengine_vpn_ticket=demo_ticket1",
        ) { _, _, _, _ ->
            CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = validQueryHtml)
        }
        assertEquals(CampusEcardApiClient.PingResult.Alive(null), aliveNoCookie)

        // 2. 重定向 Login.aspx（authExpired=true）或返回登录页 / 缺少查询控件：一律返回 AuthExpired
        val redirectExpired = CampusEcardApiClient.pingSessionWithRequester(
            cookie = "wengine_vpn_ticket=demo_ticket1",
        ) { _, _, _, _ ->
            CampusEcardApiClient.HttpResponseSnapshot(statusCode = 302, authExpired = true)
        }
        assertEquals(CampusEcardApiClient.PingResult.AuthExpired, redirectExpired)

        val loginBodyExpired = CampusEcardApiClient.pingSessionWithRequester(
            cookie = "wengine_vpn_ticket=demo_ticket1",
        ) { _, _, _, _ ->
            CampusEcardApiClient.HttpResponseSnapshot(
                statusCode = 200,
                body = "<html><form action='./Login.aspx'><input id='txtUserName'/><img src='chkcode.aspx'/></form></html>",
            )
        }
        assertEquals(CampusEcardApiClient.PingResult.AuthExpired, loginBodyExpired)

        val missingControlsExpired = CampusEcardApiClient.pingSessionWithRequester(
            cookie = "wengine_vpn_ticket=demo_ticket1",
        ) { _, _, _, _ ->
            CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = "<html><body>empty</body></html>")
        }
        assertEquals(CampusEcardApiClient.PingResult.AuthExpired, missingControlsExpired)

        // 3. 网络异常（IOException/5xx）：返回 NetworkError，绝不误判为 AuthExpired
        val netErr = CampusEcardApiClient.pingSessionWithRequester(
            cookie = "wengine_vpn_ticket=demo_ticket1",
        ) { _, _, _, _ ->
            CampusEcardApiClient.HttpResponseSnapshot(error = "connect timed out")
        }
        assertEquals(CampusEcardApiClient.PingResult.NetworkError("connect timed out"), netErr)
    }

    @Test
    fun reloginSelfSearch_formContract_retriesCaptchaOnce_abortsOnWrongPassword_andDetectsCasExpired() {
        // 1. 验证 POST 表单严格对齐真实字段
        val form = CampusEcardApiClient.buildSelfSearchLoginFields(
            viewState = "vs+1=",
            eventValidation = "ev/2=",
            studentId = "00000042",
            queryPassword = "123456",
            captchaCode = "4829",
        )
        val encodedForm = CampusEcardApiClient.buildFormEncodedBody(form)
        assertTrue(encodedForm.contains("__LASTFOCUS="))
        assertTrue(encodedForm.contains("__EVENTTARGET=btnLogin"))
        assertTrue(encodedForm.contains("__EVENTARGUMENT="))
        assertTrue(encodedForm.contains("txtUserName=00000042"))
        assertTrue(encodedForm.contains("txtPassword=123456"))
        assertTrue(encodedForm.contains("txtVaildateCode=4829"))
        assertTrue(encodedForm.contains("hfIsManager=0"))

        val loginHtml1 = """
            <html><body><form action="login.aspx">
              <input type="hidden" name="__VIEWSTATE" value="vs_init" />
              <input type="hidden" name="__EVENTVALIDATION" value="ev_init" />
              <input name="txtUserName" type="text" />
            </form></body></html>
        """.trimIndent()
        val loginHtmlRetry = """
            <html><body><form action="login.aspx">
              <input type="hidden" name="__VIEWSTATE" value="vs_next" />
              <input type="hidden" name="__EVENTVALIDATION" value="ev_next" />
              <input name="txtUserName" type="text" />
              <span>验证码错误</span>
            </form></body></html>
        """.trimIndent()
        val consumeHtml = """
            <html><body><form action="ConsumeInfo.aspx">
              <input id="txtStartDate" name="ctl00${'$'}ContentPlaceHolder1${'$'}txtStartDate" />
              <input id="btnSearch" name="ctl00${'$'}ContentPlaceHolder1${'$'}btnSearch" value="查  询" />
            </form></body></html>
        """.trimIndent()

        // 2. 第 1 次验证码识别失败（返回 3 位），第 2 次识别成功并跳入 ConsumeInfo.aspx 返回 Success
        var captchaCalls = 0
        var postCount = 0
        val retrySuccess = CampusEcardApiClient.reloginSelfSearchWithRequester(
            cookie = "wengine_vpn_ticket=demo_vpn_ok",
            studentId = "00000042",
            queryPassword = "123456",
            recognizeCaptcha = {
                captchaCalls++
                if (captchaCalls == 1) "12a" else "4829"
            },
        ) { url, method, _, postBody ->
            when {
                method == "GET" && url == CampusEcardApiClient.LOGIN_URL ->
                    CampusEcardApiClient.HttpResponseSnapshot(
                        statusCode = 200,
                        body = loginHtml1,
                        setCookies = listOf("ASP.NET_SessionId=demo_sess1; Path=/"),
                    )
                method == "GET" && url.startsWith(CampusEcardApiClient.CAPTCHA_URL_BASE) ->
                    CampusEcardApiClient.HttpResponseSnapshot(
                        statusCode = 200,
                        bodyBytes = byteArrayOf(1, 2, 3, 4),
                        setCookies = listOf("CheckCode=c$captchaCalls; Path=/"),
                    )
                method == "POST" && url == CampusEcardApiClient.LOGIN_URL -> {
                    postCount++
                    assertTrue(postBody!!.contains("txtVaildateCode=4829"))
                    CampusEcardApiClient.HttpResponseSnapshot(
                        statusCode = 200,
                        body = consumeHtml,
                        finalUrl = CampusEcardApiClient.CONSUME_INFO_URL,
                        setCookies = listOf(".ASPXAUTH=auth_ok; Path=/"),
                    )
                }
                else -> error("unexpected request: $method $url")
            }
        }
        assertEquals(2, captchaCalls)
        assertEquals(1, postCount)
        assertTrue(retrySuccess is CampusEcardApiClient.ReloginResult.Success)
        val mergedCookie = (retrySuccess as CampusEcardApiClient.ReloginResult.Success).updatedCookie
        assertTrue(mergedCookie.contains("wengine_vpn_ticket=demo_vpn_ok"))
        assertTrue(mergedCookie.contains("ASP.NET_SessionId=demo_sess1"))
        assertTrue(mergedCookie.contains(".ASPXAUTH=auth_ok"))

        // 2b. 第 1 次 POST 返回验证码错误、第 2 次刷新隐藏域再成功
        var round = 0
        val postRetrySuccess = CampusEcardApiClient.reloginSelfSearchWithRequester(
            cookie = "wengine_vpn_ticket=demo_vpn_ok",
            studentId = "00000042",
            queryPassword = "123456",
            recognizeCaptcha = { "9527" },
        ) { url, method, _, postBody ->
            when {
                method == "GET" && url == CampusEcardApiClient.LOGIN_URL ->
                    CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = loginHtml1)
                method == "GET" && url.startsWith(CampusEcardApiClient.CAPTCHA_URL_BASE) ->
                    CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, bodyBytes = byteArrayOf(9))
                method == "POST" && url == CampusEcardApiClient.LOGIN_URL -> {
                    round++
                    if (round == 1) {
                        assertTrue(postBody!!.contains("__VIEWSTATE=vs_init"))
                        CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = loginHtmlRetry)
                    } else {
                        assertTrue(postBody!!.contains("__VIEWSTATE=vs_next"))
                        CampusEcardApiClient.HttpResponseSnapshot(
                            statusCode = 302,
                            finalUrl = "https://webvpn.neu.edu.cn/http/1234/selfsearch/User/Default.aspx",
                        )
                    }
                }
                else -> error("unexpected request: $method $url")
            }
        }
        assertEquals(2, round)
        assertTrue(postRetrySuccess is CampusEcardApiClient.ReloginResult.Success)

        // 3. 密码错误时立刻停止重试返回 InvalidCredentials（POST 次数 == 1，绝不锁号）
        var wrongPwdPostCount = 0
        val wrongPwdResult = CampusEcardApiClient.reloginSelfSearchWithRequester(
            cookie = "wengine_vpn_ticket=demo_vpn_ok",
            studentId = "00000042",
            queryPassword = "000000",
            recognizeCaptcha = { "1234" },
        ) { url, method, _, _ ->
            when {
                method == "GET" && url == CampusEcardApiClient.LOGIN_URL ->
                    CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = loginHtml1)
                method == "GET" && url.startsWith(CampusEcardApiClient.CAPTCHA_URL_BASE) ->
                    CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, bodyBytes = byteArrayOf(5))
                method == "POST" && url == CampusEcardApiClient.LOGIN_URL -> {
                    wrongPwdPostCount++
                    CampusEcardApiClient.HttpResponseSnapshot(
                        statusCode = 200,
                        body = "<html><body><form><span>密码错误，请重新输入</span></form></body></html>",
                    )
                }
                else -> error("unexpected request: $method $url")
            }
        }
        assertEquals(1, wrongPwdPostCount)
        assertTrue(wrongPwdResult is CampusEcardApiClient.ReloginResult.InvalidCredentials)

        // 4. GET login.aspx 302 跳转 pass.neu.edu.cn 直接返回 WebVpnExpired
        var casRequests = 0
        val casExpiredResult = CampusEcardApiClient.reloginSelfSearchWithRequester(
            cookie = "wengine_vpn_ticket=demo_expired",
            studentId = "00000042",
            queryPassword = "123456",
            recognizeCaptcha = { error("should not recognize captcha when CAS expired") },
        ) { _, _, _, _ ->
            casRequests++
            CampusEcardApiClient.HttpResponseSnapshot(
                statusCode = 302,
                finalUrl = "https://pass.neu.edu.cn/tpass/login",
                authExpired = true,
                casExpired = true,
            )
        }
        assertEquals(1, casRequests)
        assertEquals(CampusEcardApiClient.ReloginResult.WebVpnExpired, casExpiredResult)

        // 5. 验证码字符清洗：按 left 排序 + 归一 I/l/|/O/o/S/s + 仅接受 4 位数字
        val boxes = listOf(
            com.quietledger.app.core.engine.ocr.OcrBox("O9", 30f, 0f, 50f, 20f, 0.9f),
            com.quietledger.app.core.engine.ocr.OcrBox("lS", 5f, 0f, 25f, 20f, 0.9f),
        )
        assertEquals("1509", CampusEcardCaptchaOcr.cleanCaptchaDigits(boxes))
        assertEquals(null, CampusEcardCaptchaOcr.cleanDigitsString("123"))
        assertEquals(null, CampusEcardCaptchaOcr.cleanDigitsString("12345"))
    }
    private val reloginLoginHtml = """
        <html><body><form action="login.aspx">
          <input type="hidden" name="__VIEWSTATE" value="vs_init" />
          <input type="hidden" name="__EVENTVALIDATION" value="ev_init" />
          <input name="txtUserName" type="text" />
        </form></body></html>
    """.trimIndent()

    /** 固定登录页 + 验证码，POST 返回由 [postBodyOf] 决定；返回 (结果, POST 次数)。 */
    private fun runRelogin(postBodyOf: (round: Int) -> String): Pair<CampusEcardApiClient.ReloginResult, Int> {
        var posts = 0
        val result = CampusEcardApiClient.reloginSelfSearchWithRequester(
            cookie = "wengine_vpn_ticket=demo_vpn_ok",
            studentId = "00000042",
            queryPassword = "123456",
            recognizeCaptcha = { "1234" },
        ) { url, method, _, _ ->
            when {
                method == "GET" && url == CampusEcardApiClient.LOGIN_URL ->
                    CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = reloginLoginHtml)
                method == "GET" && url.startsWith(CampusEcardApiClient.CAPTCHA_URL_BASE) ->
                    CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, bodyBytes = byteArrayOf(1))
                method == "POST" && url == CampusEcardApiClient.LOGIN_URL -> {
                    posts++
                    CampusEcardApiClient.HttpResponseSnapshot(statusCode = 200, body = postBodyOf(posts))
                }
                else -> error("unexpected request: $method $url")
            }
        }
        return result to posts
    }

    @Test
    fun relogin_wrongPasswordWordingVariants_stopAfterFirstPost() {
        listOf("密码输入错误", "查询密码有误", "该用户不存在", "学号不存在，请核对").forEach { msg ->
            val (result, posts) = runRelogin { "<html><body><form><span>$msg</span></form></body></html>" }
            assertTrue("「$msg」应判为凭证错误：$result", result is CampusEcardApiClient.ReloginResult.InvalidCredentials)
            assertEquals("「$msg」只允许提交 1 次，防锁号", 1, posts)
        }
    }

    @Test
    fun relogin_captchaNotFoundPage_isRetriedNotTreatedAsWrongPassword() {
        val (result, posts) = runRelogin { round ->
            if (round == 1) {
                reloginLoginHtml.replace("</form>", "<span>验证码不存在或已过期</span></form>")
            } else {
                """<html><body><input id="txtStartDate" /><input id="btnSearch" /></body></html>"""
            }
        }
        assertTrue("验证码失效不能停掉自动续签：$result", result is CampusEcardApiClient.ReloginResult.Success)
        assertEquals(2, posts)
    }

    @Test
    fun relogin_unrecognizedFailureWording_isBoundedByMaxAttempts() {
        // 万一学校改了提示文案、关键词全部失配：最多提交 maxAttempts(3) 次即放弃，
        // 且上层随即 markAuthExpired 清 Cookie，后续不会再自动尝试，直到用户手动重新登录。
        val (result, posts) = runRelogin { reloginLoginHtml.replace("</form>", "<span>登录失败</span></form>") }
        assertTrue(result is CampusEcardApiClient.ReloginResult.Failed)
        assertEquals(3, posts)
    }
}
