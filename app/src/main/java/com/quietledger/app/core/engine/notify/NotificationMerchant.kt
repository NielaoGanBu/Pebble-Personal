package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.privacy.SensitiveText

private val unclearMerchant = Regex("""[*＊@＠:：=＝\p{Cf}]|\d(?:[\s-]?\d){5,}|\s+\d{4,}$""")

/** 只保留短商户名。未标注的长号码、掩码或第二个字段不作为商户或核对线索。 */
internal fun String.safeNotificationMerchant(): String =
    takeIf { it.length in 2..48 && it.any(Char::isLetter) &&
        !unclearMerchant.containsMatchIn(it) && !SensitiveText.isSensitive(it) }.orEmpty()
