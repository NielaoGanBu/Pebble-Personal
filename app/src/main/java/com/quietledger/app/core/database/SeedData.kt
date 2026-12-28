package com.quietledger.app.core.database

import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.CategoryEntity
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType

/**
 * 首启种子数据（SPEC §6）。
 *
 * 仅默认启用微信零钱。旧账本中的其他账户随原库和备份保留，不给新用户创建。
 */
object SeedData {

    const val CATEGORY_UNCATEGORIZED = "uncategorized"

    /** 内置分类，与 `assets/rules/categories_v1.json` 的 `categories` 数组逐条对齐。 */
    fun categories(): List<CategoryEntity> = listOf(
        CategoryEntity("dining", "餐饮", "restaurant", 1, true),
        CategoryEntity("shopping", "网购", "shopping_bag", 2, true),
        CategoryEntity("social_transfer", "转账", "card_giftcard", 3, true),
        CategoryEntity("transport", "交通", "directions_transit", 4, true),
        CategoryEntity("daily", "日用", "storefront", 5, true),
        CategoryEntity("utilities", "水电/通讯", "bolt", 6, true),
        CategoryEntity("entertainment", "娱乐", "movie", 7, true),
        CategoryEntity("medical", "医疗", "local_hospital", 8, true),
        CategoryEntity("education", "学习", "menu_book", 9, true),
        CategoryEntity(CATEGORY_UNCATEGORIZED, "待分类", "help_circle", 99, true)
    )

    /** 银行卡由用户自行添加。 */
    fun accounts(): List<AccountEntity> = listOf(
        AccountEntity(
            name = "微信零钱", type = AccountType.WECHAT_BALANCE, kind = AccountKind.ASSET,
            accountKey = "WECHAT_BALANCE", isEnabled = true,
        ),
        AccountEntity(
            name = "支付宝余额", type = AccountType.ALIPAY_BALANCE, kind = AccountKind.ASSET,
            accountKey = "ALIPAY_BALANCE", isEnabled = false,
        ),
        AccountEntity(
            name = "支付宝花呗", type = AccountType.ALIPAY_HUABEI, kind = AccountKind.LIABILITY,
            accountKey = "ALIPAY_HUABEI", isEnabled = false,
        ),
    )
}
