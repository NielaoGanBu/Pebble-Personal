package com.quietledger.app.core.model

// SPEC §6 枚举定义；持久化一律 name()，禁用 ordinal。
enum class AccountType { BANK_CARD, WECHAT_BALANCE, ALIPAY_BALANCE, ALIPAY_HUABEI, CAMPUS_CARD }

enum class AccountKind { ASSET, LIABILITY }

enum class TxType { EXPENSE, INCOME, TRANSFER }

enum class CaptureSource {
    CMB_APP_NOTIF, UNIONPAY_NOTIF, UNIONPAY_A11Y, PDD_NOTIF, PDD_A11Y, TAOBAO_NOTIF,
    JD_NOTIF, WECHAT_NOTIF, WECHAT_A11Y, ALIPAY_NOTIF, ALIPAY_A11Y, NEU_CAMPUS_A11Y, BANK_APP_NOTIF
}

enum class SignalSource { PDD_NOTIF, TAOBAO_NOTIF, JD_NOTIF, MEITUAN_NOTIF, WECHAT_NOTIF, ALIPAY_NOTIF }

enum class ClassifyTier { TIER1_MEMORY, TIER2_RULE, TIER3_HEURISTIC, UNCLASSIFIED }

enum class ReviewStatus { AUTO_CONFIRMED, PENDING, USER_CONFIRMED, IGNORED }

enum class EnrichmentState { RAW, CONTEXT_LINKED, ENRICHED }

/** SPEC §6 `aa_receivables.status`（OPEN/SETTLED）。 */
enum class AaStatus { OPEN, SETTLED }
