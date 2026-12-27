package com.quietledger.app.feature.ledger.home

import android.content.Context

/**
 * 银行卡明细排序持久化（仅使用 SharedPreferences 保存有序 `accountId` 列表，不改 Room 表结构）。
 */
object BankCardOrderStore {

    private const val PREFS_NAME = "bank_card_order_prefs"
    private const val KEY_ORDERED_IDS = "ordered_account_ids"

    fun loadOrder(context: Context): List<Long> =
        parseOrder(prefs(context).getString(KEY_ORDERED_IDS, null).orEmpty())

    fun saveOrder(context: Context, orderedIds: List<Long>) {
        prefs(context).edit()
            .putString(KEY_ORDERED_IDS, serializeOrder(orderedIds))
            .apply()
    }

    fun parseOrder(raw: String): List<Long> =
        raw.split(',')
            .mapNotNull { it.trim().toLongOrNull() }
            .distinct()

    fun serializeOrder(orderedIds: List<Long>): String =
        orderedIds.distinct().joinToString(",")

    /** 按已保存顺序排序；未出现在保存列表中的新银行卡保留原相对顺序追加在末尾。 */
    fun sortCards(cards: List<WalletCardModel>, savedOrder: List<Long>): List<WalletCardModel> {
        if (cards.size <= 1 || savedOrder.isEmpty()) return cards
        val rankById = savedOrder.withIndex().associate { it.value to it.index }
        return cards.withIndex()
            .sortedWith(
                compareBy<IndexedValue<WalletCardModel>>(
                    { rankById[it.value.accountId] ?: Int.MAX_VALUE },
                    { it.index },
                ),
            )
            .map { it.value }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
