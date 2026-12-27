package com.quietledger.app.feature.ledger.ledger

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.quietledger.app.R

/** 先给金额留足空间，水岸街市只占用右侧余量。 */
@Composable
internal fun MerchantLandscape(modifier: Modifier = Modifier) {
    Image(
        painterResource(R.drawable.merchant_waterfront),
        contentDescription = null,
        modifier = modifier.height(50.dp),
        alignment = Alignment.CenterEnd,
    )
}
