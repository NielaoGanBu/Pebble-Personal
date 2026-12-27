package com.quietledger.app.core.engine.classify

import com.quietledger.app.core.database.SeedData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CategoryRulesSourceTest {

    @Before
    fun setUp() {
        CategoryRulesSource.resetForTest()
    }

    @After
    fun tearDown() {
        CategoryRulesSource.resetForTest()
    }

    @Test
    fun testBrokenJsonWithoutCacheFallsBackToBuiltInNineCategories() {
        val resolved = CategoryRulesSource.resolve("{broken json!!")
        assertEquals(SeedData.categories().map { it.id }.toSet(), resolved.categories.map { it.id }.toSet())
        assertEquals(10, resolved.categories.size)
        assertNotNull(CategoryRulesSource.lastFailureMessage)
        // 内置基础分类仍能识别常见商户，避免全员沦为待分类
        assertEquals("shopping", resolved.match("拼多多平台商户")?.id)
    }

    @Test
    fun testBrokenJsonAfterValidInstallKeepsLastGoodCache() {
        val validJson = """
            {
              "version": 2,
              "categories": [
                {"id": "dining", "name": "餐饮", "sortOrder": 1, "keywords": ["自选食堂"], "regexes": []},
                {"id": "uncategorized", "name": "待分类", "sortOrder": 99, "keywords": [], "regexes": []}
              ]
            }
        """.trimIndent()
        val first = CategoryRulesSource.install(validJson)
        assertNull(CategoryRulesSource.lastFailureMessage)
        assertEquals(2, first.categories.size)

        val fallback = CategoryRulesSource.resolve("{corrupted}")
        assertEquals(2, fallback.categories.size)
        assertEquals("dining", fallback.match("自选食堂")?.id)
        assertNotNull(CategoryRulesSource.lastFailureMessage)
        assertTrue(CategoryRulesSource.lastFailureMessage!!.isNotBlank())
    }
}
