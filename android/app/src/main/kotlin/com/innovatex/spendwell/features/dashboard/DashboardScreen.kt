package com.innovatex.spendwell.features.dashboard

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.SmartDisplay
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.innovatex.spendwell.analytics.TimeGranularity
import com.innovatex.spendwell.common.Money
import com.innovatex.spendwell.designsystem.components.SpendwellEmptyState
import com.innovatex.spendwell.designsystem.components.SpendwellLoadingState
import com.innovatex.spendwell.designsystem.components.SpendwellPrimaryButton
import com.innovatex.spendwell.designsystem.theme.CardSurfaceWhite
import com.innovatex.spendwell.designsystem.theme.CrimsonTertiary
import com.innovatex.spendwell.designsystem.theme.EmeraldSecondary
import com.innovatex.spendwell.designsystem.theme.PillShape
import com.innovatex.spendwell.designsystem.theme.SquircleCardShape
import com.innovatex.spendwell.designsystem.theme.tabularNums
import com.innovatex.spendwell.domain.model.Transaction
import com.innovatex.spendwell.domain.model.TransactionType
import com.innovatex.spendwell.features.transactions.LogExpenseSheet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class DigestTab(val label: String) {
    EOD("End of Day"),
    EOW("End of Week"),
    EOM("End of Month")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onNavigateToTransactions: () -> Unit,
    onNavigateToTransactionDetail: (String) -> Unit,
    onNavigateToReviewCenter: () -> Unit,
    onNavigateToAccounts: () -> Unit,
    onNavigateToReconciliation: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToPermissions: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsState()
    var showLogExpenseSheet by remember { mutableStateOf(false) }
    var showCustomDatePicker by remember { mutableStateOf(false) }
    var showFullDigestSheet by remember { mutableStateOf(false) }
    var selectedDigestTab by remember { mutableStateOf(DigestTab.EOD) }

    val context = LocalContext.current
    var hasSmsPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        )
    }

    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.READ_SMS)
            add(Manifest.permission.RECEIVE_SMS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = (results[Manifest.permission.READ_SMS] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) &&
            (results[Manifest.permission.RECEIVE_SMS] == true ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED)
        hasSmsPermission = granted
        if (granted) {
            viewModel.importSmsHistory(
                onComplete = { result ->
                    Toast.makeText(context, "${result.imported} transactions synced", Toast.LENGTH_SHORT).show()
                },
                onError = { err ->
                    Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    LaunchedEffect(Unit) {
        if (!hasSmsPermission) {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    fun triggerSmsSync() {
        if (!hasSmsPermission) {
            permissionLauncher.launch(requiredPermissions)
        } else {
            viewModel.importSmsHistory(
                onComplete = { result ->
                    Toast.makeText(context, "${result.imported} transactions synced", Toast.LENGTH_SHORT).show()
                },
                onError = { err ->
                    Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    if (state.isLoading) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            SpendwellLoadingState()
        }
        return
    }

    if (state.error != null) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = SquircleCardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(
                        text = "Unable to Load Summary",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = state.error ?: "Please try again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
        return
    }

    if (showCustomDatePicker) {
        val dateRangeState = rememberDateRangePickerState(
            initialSelectedStartDateMillis = state.selectedCustomRange.first,
            initialSelectedEndDateMillis = state.selectedCustomRange.second
        )
        DatePickerDialog(
            onDismissRequest = { showCustomDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        val s = dateRangeState.selectedStartDateMillis
                        val e = dateRangeState.selectedEndDateMillis
                        if (s != null && e != null) {
                            viewModel.setCustomRange(s, e)
                        }
                        showCustomDatePicker = false
                    }
                ) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDatePicker = false }) { Text("Cancel") }
            }
        ) {
            DateRangePicker(state = dateRangeState, modifier = Modifier.weight(1f))
        }
    }

    if (showFullDigestSheet) {
        ModalBottomSheet(
            onDismissRequest = { showFullDigestSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.background
        ) {
            PeriodDigestSheetContent(
                state = state,
                onClose = { showFullDigestSheet = false }
            )
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Apple-Style Large Title Header (Single Clean Header, Zero Redundancy)
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Summary",
                    style = MaterialTheme.typography.displayMedium.copy(fontSize = 34.sp),
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    letterSpacing = (-0.7).sp
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HeaderCircleAction(
                        icon = if (state.isBalanceObfuscated) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (state.isBalanceObfuscated) "Show amounts" else "Hide amounts",
                        onClick = { viewModel.toggleBalanceObfuscation() }
                    )

                    HeaderCircleAction(
                        icon = Icons.Default.Sync,
                        contentDescription = "Sync SMS",
                        isLoading = state.isImporting,
                        onClick = { triggerSmsSync() }
                    )

                    Box {
                        HeaderCircleAction(
                            icon = Icons.Default.NotificationsNone,
                            contentDescription = "Review Center",
                            onClick = onNavigateToReviewCenter
                        )
                        if (state.pendingReviewCount > 0) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 6.dp, end = 6.dp)
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(CrimsonTertiary)
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .clickable { showLogExpenseSheet = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Log Transaction",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        // 2. SMS Permission Prompt (Only if missing)
        if (!hasSmsPermission) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = SquircleCardShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Sms,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Automatic SMS Tracking",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "Detect bank alerts locally with zero cloud sync.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        SpendwellPrimaryButton(
                            text = "Enable",
                            onClick = { permissionLauncher.launch(requiredPermissions) },
                            modifier = Modifier.width(82.dp)
                        )
                    }
                }
            }
        }

        // 3. Segmented Period Control (Day / Week / Month / Custom)
        item {
            AppleSegmentedControl(
                selected = state.selectedGranularity,
                onSelect = { granularity ->
                    if (granularity == TimeGranularity.CUSTOM) {
                        showCustomDatePicker = true
                    } else {
                        viewModel.setGranularity(granularity)
                    }
                }
            )
        }

        // 3b. Horizontal Date Strip (Shows each day's spend at a glance; tap any date)
        if (state.dayStrip.isNotEmpty()) {
            item {
                val stripState = rememberLazyListState(
                    initialFirstVisibleItemIndex = (state.dayStrip.size - 5).coerceAtLeast(0)
                )
                LazyRow(
                    state = stripState,
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(state.dayStrip, key = { it.timestamp }) { dayItem ->
                        val isActive = state.selectedGranularity == TimeGranularity.DAILY && dayItem.isSelected
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (isActive) MaterialTheme.colorScheme.primary
                                    else CardSurfaceWhite
                                )
                                .border(
                                    width = 0.5.dp,
                                    color = if (isActive) Color.Transparent else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                                    shape = RoundedCornerShape(14.dp)
                                )
                                .clickable { viewModel.selectDay(dayItem.timestamp) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = dayItem.dayOfWeek,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = if (isActive) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f)
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = dayItem.dayOfMonth,
                                style = MaterialTheme.typography.titleMedium.tabularNums(),
                                fontWeight = FontWeight.Bold,
                                color = if (isActive) MaterialTheme.colorScheme.onPrimary
                                else MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (state.isBalanceObfuscated) "••"
                                else if (dayItem.spent.isPositive) dayItem.spent.formatInr(false)
                                else "₹0",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp).tabularNums(),
                                fontWeight = FontWeight.Medium,
                                color = if (isActive) MaterialTheme.colorScheme.onPrimary
                                else if (dayItem.spent.isPositive) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // 4. Hero Summary Card (Adapts to Day / Week / Month / Custom)
        item {
            val (periodLabel, spent, income, net, thirdLabel, thirdValue) = when (state.selectedGranularity) {
                TimeGranularity.DAILY -> {
                    val d = state.dailySummary
                    Tuple6(
                        d?.dateLabel ?: "Today",
                        d?.totalExpenses ?: Money.ZERO,
                        d?.totalIncome ?: Money.ZERO,
                        d?.netCashFlow ?: Money.ZERO,
                        "Transactions",
                        "${d?.transactionCount ?: 0}"
                    )
                }
                TimeGranularity.WEEKLY -> {
                    val w = state.weeklySummary
                    Tuple6(
                        w?.weekLabel ?: "This Week",
                        w?.totalExpenses ?: Money.ZERO,
                        w?.totalIncome ?: Money.ZERO,
                        w?.netSavings ?: Money.ZERO,
                        "Daily Avg",
                        formatMasked(w?.averageDailySpend ?: Money.ZERO, state.isBalanceObfuscated)
                    )
                }
                TimeGranularity.MONTHLY -> {
                    val m = state.monthlySummary
                    Tuple6(
                        m?.cycleWindow?.label ?: "This Month",
                        m?.totalExpenses ?: Money.ZERO,
                        m?.totalIncome ?: Money.ZERO,
                        m?.netSavings ?: Money.ZERO,
                        "Daily Avg",
                        formatMasked(m?.averageDailySpend ?: Money.ZERO, state.isBalanceObfuscated)
                    )
                }
                TimeGranularity.CUSTOM -> {
                    val c = state.customSummary
                    Tuple6(
                        c?.rangeLabel ?: "Custom Range",
                        c?.totalExpenses ?: Money.ZERO,
                        c?.totalIncome ?: Money.ZERO,
                        c?.netSavings ?: Money.ZERO,
                        "Daily Avg",
                        formatMasked(c?.averageDailySpend ?: Money.ZERO, state.isBalanceObfuscated)
                    )
                }
            }

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), SquircleCardShape),
                shape = SquircleCardShape,
                colors = CardDefaults.cardColors(containerColor = CardSurfaceWhite),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Spent · $periodLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Medium
                        )
                        if (state.selectedGranularity == TimeGranularity.CUSTOM) {
                            Text(
                                text = "Change",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable { showCustomDatePicker = true }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Text(
                        text = formatMasked(spent, state.isBalanceObfuscated),
                        style = MaterialTheme.typography.displayMedium.tabularNums(),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), thickness = 0.5.dp)
                    Spacer(modifier = Modifier.height(12.dp))

                    Row(modifier = Modifier.fillMaxWidth()) {
                        SummaryMetricColumn(
                            label = "Income",
                            value = formatMasked(income, state.isBalanceObfuscated),
                            valueColor = EmeraldSecondary,
                            modifier = Modifier.weight(1f)
                        )
                        SummaryMetricColumn(
                            label = "Net",
                            value = formatMasked(net, state.isBalanceObfuscated),
                            valueColor = if (net.isNegative) CrimsonTertiary else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        SummaryMetricColumn(
                            label = thirdLabel,
                            value = thirdValue,
                            valueColor = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // 5. End of Day / Week / Month Digest Card
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), SquircleCardShape)
                    .clickable { showFullDigestSheet = true },
                shape = SquircleCardShape,
                colors = CardDefaults.cardColors(containerColor = CardSurfaceWhite),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            DigestTab.entries.forEach { tab ->
                                val isSel = selectedDigestTab == tab
                                Box(
                                    modifier = Modifier
                                        .clip(PillShape)
                                        .background(
                                            if (isSel) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                            else MaterialTheme.colorScheme.surfaceVariant
                                        )
                                        .clickable { selectedDigestTab = tab }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        text = tab.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isSel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        Text(
                            text = "Details",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    val digest = buildDigestPreview(selectedDigestTab, state)
                    Text(
                        text = digest.headline,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = digest.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 6. Recent Activity Section
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Recent",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "See All",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable { onNavigateToTransactions() }
                )
            }
        }

        if (state.recentTransactions.isEmpty()) {
            item {
                SpendwellEmptyState(
                    title = "No Transactions Yet",
                    description = "Tap + to log an expense or sync your SMS alerts.",
                    actionText = "Log Transaction",
                    onActionClick = { showLogExpenseSheet = true }
                )
            }
        } else {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), SquircleCardShape),
                    shape = SquircleCardShape,
                    colors = CardDefaults.cardColors(containerColor = CardSurfaceWhite),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column {
                        state.recentTransactions.forEachIndexed { idx, tx ->
                            AppleTransactionRow(
                                transaction = tx,
                                isObfuscated = state.isBalanceObfuscated,
                                onClick = { onNavigateToTransactionDetail(tx.id) }
                            )
                            if (idx < state.recentTransactions.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 64.dp),
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showLogExpenseSheet) {
        LogExpenseSheet(
            onDismiss = { showLogExpenseSheet = false },
            onSaveTransaction = { tx ->
                viewModel.saveTransaction(tx)
                showLogExpenseSheet = false
            }
        )
    }
}

@Composable
private fun HeaderCircleAction(
    icon: ImageVector,
    contentDescription: String,
    isLoading: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(CardSurfaceWhite)
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), CircleShape)
            .clickable(enabled = !isLoading) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

@Composable
private fun AppleSegmentedControl(
    selected: TimeGranularity,
    onSelect: (TimeGranularity) -> Unit
) {
    val options = listOf(
        TimeGranularity.DAILY to "Day",
        TimeGranularity.WEEKLY to "Week",
        TimeGranularity.MONTHLY to "Month",
        TimeGranularity.CUSTOM to "Custom"
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            options.forEach { (granularity, label) ->
                val isSelected = selected == granularity
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (isSelected) CardSurfaceWhite else Color.Transparent)
                        .clickable { onSelect(granularity) }
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryMetricColumn(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall.tabularNums(),
            fontWeight = FontWeight.SemiBold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AppleTransactionRow(
    transaction: Transaction,
    isObfuscated: Boolean,
    onClick: () -> Unit
) {
    val isCredit = transaction.type == TransactionType.CREDIT
    val amountColor = if (isCredit) EmeraldSecondary else MaterialTheme.colorScheme.onSurface
    val prefix = if (isCredit) "+" else "−"
    val timeText = remember(transaction.timestamp) {
        SimpleDateFormat("dd MMM · h:mm a", Locale.ENGLISH).format(Date(transaction.timestamp))
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    if (isCredit) EmeraldSecondary.copy(alpha = 0.12f)
                    else MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = categoryIconFor(transaction.categoryName),
                contentDescription = null,
                tint = if (isCredit) EmeraldSecondary else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(19.dp)
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = transaction.merchantName.ifBlank { transaction.description.ifBlank { "Transaction" } },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${transaction.categoryName} · $timeText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.width(10.dp))

        Text(
            text = if (isObfuscated) "••••" else "$prefix${transaction.amount.formatInr(true)}",
            style = MaterialTheme.typography.bodyMedium.tabularNums(),
            fontWeight = FontWeight.SemiBold,
            color = amountColor
        )
    }
}

@Composable
private fun PeriodDigestSheetContent(
    state: DashboardUiState,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Period Summaries",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            TextButton(onClick = onClose) { Text("Done") }
        }

        DigestTab.entries.forEach { tab ->
            val digest = buildDigestPreview(tab, state)
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = SquircleCardShape,
                colors = CardDefaults.cardColors(containerColor = CardSurfaceWhite)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = digest.headline,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = digest.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}

private data class DigestPreview(val headline: String, val subtitle: String)

private data class Tuple6<A, B, C, D, E, F>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
    val fifth: E,
    val sixth: F
)

private fun buildDigestPreview(tab: DigestTab, state: DashboardUiState): DigestPreview {
    val obfuscated = state.isBalanceObfuscated
    return when (tab) {
        DigestTab.EOD -> {
            val d = state.dailySummary
            if (d == null || d.transactionCount == 0) {
                DigestPreview("No spending recorded today", "Your end-of-day wrap-up updates automatically as alerts arrive.")
            } else {
                val topCat = d.categoryBreakdown.firstOrNull()?.categoryName ?: "General"
                val spentStr = formatMasked(d.totalExpenses, obfuscated)
                DigestPreview(
                    headline = "Today: $spentStr across ${d.transactionCount} item(s)",
                    subtitle = "Top category: $topCat · Micro-spends: ${d.microTxnCount}"
                )
            }
        }
        DigestTab.EOW -> {
            val w = state.weeklySummary
            if (w == null) {
                DigestPreview("Weekly summary unavailable", "Record transactions this week to see your weekly wrap-up.")
            } else {
                val spentStr = formatMasked(w.totalExpenses, obfuscated)
                val savedStr = formatMasked(w.netSavings, obfuscated)
                DigestPreview(
                    headline = "This week: $spentStr spent · $savedStr net",
                    subtitle = "Peak day: ${w.peakDayLabel.ifBlank { "—" }} · Daily avg ${formatMasked(w.averageDailySpend, obfuscated)}"
                )
            }
        }
        DigestTab.EOM -> {
            val m = state.monthlySummary
            if (m == null) {
                DigestPreview("Monthly summary unavailable", "Record transactions this month to see your month-end pace.")
            } else {
                val rate = String.format(Locale.ENGLISH, "%.1f%%", m.savingsRatePercentage)
                val spentStr = formatMasked(m.totalExpenses, obfuscated)
                val topCat = m.categoryBreakdown.firstOrNull()?.categoryName ?: "General"
                DigestPreview(
                    headline = "This month: $spentStr spent · $rate saved",
                    subtitle = "Top category: $topCat · Projected month-end ${formatMasked(m.projectedMonthEndSpend, obfuscated)}"
                )
            }
        }
    }
}

private fun formatMasked(money: Money, isObfuscated: Boolean): String {
    return if (isObfuscated) "••••" else money.formatInr(true)
}

private fun categoryIconFor(categoryName: String): ImageVector {
    val lower = categoryName.lowercase(Locale.ROOT)
    return when {
        lower.contains("food") || lower.contains("dining") -> Icons.Default.Restaurant
        lower.contains("grocer") -> Icons.Default.ShoppingCart
        lower.contains("shop") -> Icons.Default.ShoppingBag
        lower.contains("transport") || lower.contains("travel") -> Icons.Default.DirectionsCar
        lower.contains("util") || lower.contains("bill") -> Icons.Default.Bolt
        lower.contains("entertain") -> Icons.Default.SmartDisplay
        lower.contains("health") -> Icons.Default.FitnessCenter
        lower.contains("invest") -> Icons.Default.TrendingUp
        lower.contains("salary") || lower.contains("income") -> Icons.Default.Payments
        else -> Icons.Default.ReceiptLong
    }
}
