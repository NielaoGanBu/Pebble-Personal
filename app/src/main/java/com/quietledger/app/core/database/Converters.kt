package com.quietledger.app.core.database

import androidx.room.TypeConverter
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TxType

/**
 * 枚举 ↔ String 双向转换。
 *
 * 一律 `name()` 落库、`valueOf` 还原，禁止 `ordinal`：枚举顺序一旦调整，ordinal 会让历史数据
 * 静默错位。未知文本直接抛 `IllegalArgumentException`，让坏数据在边界处爆出来而不是被吞成默认值。
 */
class Converters {
    @TypeConverter fun fromAccountType(value: AccountType): String = value.name
    @TypeConverter fun toAccountType(value: String): AccountType = enumValueOf(value)

    @TypeConverter fun fromAccountKind(value: AccountKind): String = value.name
    @TypeConverter fun toAccountKind(value: String): AccountKind = enumValueOf(value)

    @TypeConverter fun fromTxType(value: TxType): String = value.name
    @TypeConverter fun toTxType(value: String): TxType = enumValueOf(value)

    @TypeConverter fun fromCaptureSource(value: CaptureSource): String = value.name
    @TypeConverter fun toCaptureSource(value: String): CaptureSource = enumValueOf(value)

    @TypeConverter fun fromSignalSource(value: SignalSource): String = value.name
    @TypeConverter fun toSignalSource(value: String): SignalSource = enumValueOf(value)

    @TypeConverter fun fromClassifyTier(value: ClassifyTier): String = value.name
    @TypeConverter fun toClassifyTier(value: String): ClassifyTier = enumValueOf(value)

    @TypeConverter fun fromReviewStatus(value: ReviewStatus): String = value.name
    @TypeConverter fun toReviewStatus(value: String): ReviewStatus = enumValueOf(value)

    @TypeConverter fun fromEnrichmentState(value: EnrichmentState): String = value.name
    @TypeConverter fun toEnrichmentState(value: String): EnrichmentState = enumValueOf(value)

    @TypeConverter fun fromAaStatus(value: AaStatus): String = value.name
    @TypeConverter fun toAaStatus(value: String): AaStatus = enumValueOf(value)
}
