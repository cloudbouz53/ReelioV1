package com.boz.reeliov1.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boz.reeliov1.R
import com.boz.reeliov1.ui.icons.ReelioIcon
import com.boz.reeliov1.ui.icons.ReelioIcons
import com.boz.reeliov1.ui.theme.ReelioTheme

private val StageCircleSize = 24.dp
private val StageConnectorGap = 4.dp
private val StageSpacing = 26.dp

@Composable
fun ProcessingStepper(
    currentStage: Int,
    modifier: Modifier = Modifier,
    /** The real step now running; replaces the active row's generic subtitle. */
    activeDetail: String? = null
) {
    fun subtitle(stage: Int, generic: String) = if (stage == currentStage && activeDetail != null) activeDetail else generic
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.Start
    ) {
        // Stage 1
        StageRow(
            stageNumber = 1,
            currentStage = currentStage,
            title = stringResource(R.string.processing_parity_preparing_title),
            subtitle = subtitle(1, stringResource(R.string.processing_parity_preparing_subtitle)),
            hasNext = true
        )

        // Stage 2
        StageRow(
            stageNumber = 2,
            currentStage = currentStage,
            title = stringResource(R.string.processing_parity_understanding_title),
            subtitle = subtitle(2, stringResource(R.string.processing_parity_understanding_subtitle)),
            hasNext = true
        )

        // Stage 3
        StageRow(
            stageNumber = 3,
            currentStage = currentStage,
            title = stringResource(R.string.processing_parity_organizing_title),
            subtitle = subtitle(3, stringResource(R.string.processing_parity_organizing_subtitle)),
            hasNext = false
        )
    }
}

@Composable
fun StageRow(
    stageNumber: Int,
    currentStage: Int,
    title: String,
    subtitle: String,
    hasNext: Boolean = false,
    modifier: Modifier = Modifier
) {
    val isComplete = currentStage > stageNumber
    val isActive = currentStage == stageNumber
    val isPending = currentStage < stageNumber

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.Top
    ) {
        val connectorColor = ReelioTheme.colors.border
        Box(
            modifier = Modifier
                .width(StageCircleSize)
                .fillMaxHeight()
                .drawBehind {
                    if (hasNext) {
                        val gap = StageConnectorGap.toPx()
                        drawLine(
                            color = connectorColor,
                            start = androidx.compose.ui.geometry.Offset(size.width / 2, StageCircleSize.toPx() + gap),
                            end = androidx.compose.ui.geometry.Offset(size.width / 2, size.height - gap),
                            strokeWidth = 1.dp.toPx()
                        )
                    }
                }
        ) {
            Box(
                modifier = Modifier
                    .size(StageCircleSize)
                    .clip(CircleShape)
                    .then(
                        when {
                            isActive -> Modifier
                                .background(ReelioTheme.colors.primary)
                                .border(1.dp, ReelioTheme.colors.primary, CircleShape)
                            isComplete -> Modifier
                                .background(ReelioTheme.colors.secondary)
                                .border(1.dp, ReelioTheme.colors.border, CircleShape)
                            else -> Modifier
                                .background(ReelioTheme.colors.secondary)
                                .border(1.dp, ReelioTheme.colors.border, CircleShape)
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                when {
                    isActive -> {
                        SmoothSpinner(color = ReelioTheme.colors.primaryForeground)
                    }
                    isComplete -> {
                        ReelioIcon(
                            imageVector = ReelioIcons.Tick02,
                            contentDescription = null,
                            size = 13.dp,
                            tint = ReelioTheme.colors.secondaryForeground
                        )
                    }
                    isPending -> {
                        // Empty pending circle
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (hasNext) StageSpacing else 0.dp)
        ) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                color = if (isPending) ReelioTheme.colors.mutedForeground else ReelioTheme.colors.cardForeground
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = ReelioTheme.colors.mutedForeground,
                modifier = Modifier.padding(top = 3.dp)
            )
        }
    }
}

@Composable
fun SmoothSpinner(
    color: Color,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "Spinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "SpinAngle"
    )

    Canvas(modifier = modifier.size(12.dp)) {
        drawArc(
            color = color,
            startAngle = angle,
            sweepAngle = 270f,
            useCenter = false,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}
