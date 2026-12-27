package com.quietledger.app.core.database

import com.quietledger.app.core.database.dao.AccountDao
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.Account

/**
 * 动态银行卡查找辅助，避免硬编码个人卡 `accountKey`：
 * 自动入账要求唯一匹配。招行流水限定在已启用的招行卡中，不能用默认卡代替未知尾号。
 */
object BankCardLookup {

    fun isEnabledBankCard(account: AccountEntity): Boolean =
        account.type == AccountType.BANK_CARD && account.isEnabled

    fun isCmbName(name: String?): Boolean =
        name?.contains("招商") == true || name?.contains("招行") == true

    private fun isCmb(bankName: String?, key: String) = isCmbName(bankName) || key.startsWith("CMB_")

    fun isCmbBankCard(account: AccountEntity): Boolean =
        isEnabledBankCard(account) && isCmb(account.bankName, account.accountKey)

    fun isCmbBankCard(account: Account): Boolean =
        account.type == AccountType.BANK_CARD && account.isEnabled && isCmb(account.bankName, account.accountKey)

    fun findByLast4(accounts: List<AccountEntity>, last4: String?): AccountEntity? {
        val clean = last4?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return accounts.singleOrNull { isEnabledBankCard(it) && it.cardLast4 == clean }
    }

    fun findDefaultCmb(accounts: List<AccountEntity>): AccountEntity? {
        val cmbCards = accounts.filter(::isCmbBankCard)
        return cmbCards.firstOrNull { it.accountKey.startsWith("CMB_") }
            ?: cmbCards.minByOrNull { it.id }
    }

    fun resolveCmb(accounts: List<AccountEntity>, cardLast4: String?): AccountEntity? {
        val suffix = cardLast4?.trim()
        return accounts.singleOrNull { isCmbBankCard(it) && (suffix.isNullOrEmpty() || it.cardLast4 == suffix) }
    }

    fun allCmbIds(accounts: List<AccountEntity>): Set<Long> =
        accounts.filter(::isCmbBankCard).mapTo(HashSet()) { it.id }

    suspend fun findDefaultCmb(dao: AccountDao): AccountEntity? =
        findDefaultCmb(dao.getEnabled())
}
