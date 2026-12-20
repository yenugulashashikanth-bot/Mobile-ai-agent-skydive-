package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.AgentPhase
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CoralError
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldActive
import com.example.ui.theme.IndigoSecondary

@Composable
fun NeuralOrb(
    phase: AgentPhase,
    micLevel: Float,
    isSpeaking: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    orbDiameter: Dp = 188.dp
) {
    val accentColor by animateColorAsState(
        targetValue = when (phase) {
            AgentPhase.STANDBY -> CyanPrimary.copy(alpha = 0.72f)
            AgentPhase.LISTENING -> CyanPrimary
            AgentPhase.THINKING -> IndigoSecondary
            AgentPhase.ACTING -> EmeraldActive
            AgentPhase.ERROR -> CoralError
        },
        animationSpec = tween(durationMillis = 280),
        label = "orbAccent"
    )

    val secondaryAccent by animateColorAsState(
        targetValue = when {
            isSpeaking -> EmeraldActive
            phase == AgentPhase.THINKING -> CyanPrimary
            phase == AgentPhase.ACTING -> AmberWarn
            phase == AgentPhase.ERROR -> CoralError
            else -> IndigoSecondary
        },
        animationSpec = tween(durationMillis = 320),
        label = "orbSecondaryAccent"
    )

    val transition = rememberInfiniteTransition(label = "orbPulse")
    val breath by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (phase == AgentPhase.THINKING) 1100 else 2400,
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breath"
    )
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (phase) {
                    AgentPhase.THINKING -> 2600
                    AgentPhase.ACTING -> 2000
                    AgentPhase.LISTENING -> 5200
                    else -> 12000
                },
                easing = LinearEasing
            )
        ),
        label = "rotation"
    )

    val reactiveLevel by animateFloatAsState(
        targetValue = when {
            isSpeaking -> 0.55f + breath * 0.3f
            phase == AgentPhase.LISTENING -> micLevel.coerceIn(0.08f, 1f)
            phase == AgentPhase.THINKING -> 0.38f
            phase == AgentPhase.ACTING -> 0.65f
            else -> breath * 0.14f
        },
        animationSpec = spring(stiffness = 280f, dampingRatio = 0.62f),
        label = "reactiveLevel"
    )

    val orbScale = 0.94f + reactiveLevel * 0.08f + breath * 0.015f

    Box(
        modifier = modifier
            .size(orbDiameter + 84.dp)
            .testTag("agent_orb_button")
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = false, radius = orbDiameter / 2 + 24.dp, color = accentColor),
                role = Role.Button,
                onClickLabel = stringResource(R.string.agent_mic_cd),
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val baseRadius = size.minDimension * 0.33f
            val glowRadius = baseRadius * (1.28f + reactiveLevel * 0.28f)

            // Ambient radial atmospheric glow
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accentColor.copy(alpha = 0.32f + reactiveLevel * 0.16f),
                        secondaryAccent.copy(alpha = 0.12f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = glowRadius
                ),
                radius = glowRadius,
                center = center
            )

            // Outer reactive ripple ring
            drawCircle(
                color = accentColor.copy(alpha = 0.18f + reactiveLevel * 0.22f),
                radius = baseRadius * (1.16f + reactiveLevel * 0.16f),
                center = center,
                style = Stroke(width = 1.5.dp.toPx())
            )

            // Rotating segmented precision arc
            rotate(degrees = rotation, pivot = center) {
                val arcRadius = baseRadius * 1.07f
                val arcSize = androidx.compose.ui.geometry.Size(arcRadius * 2f, arcRadius * 2f)
                val topLeft = Offset(center.x - arcRadius, center.y - arcRadius)

                drawArc(
                    brush = Brush.sweepGradient(
                        colors = listOf(
                            Color.Transparent,
                            accentColor.copy(alpha = 0.85f),
                            secondaryAccent.copy(alpha = 0.9f),
                            Color.Transparent
                        ),
                        center = center
                    ),
                    startAngle = 0f,
                    sweepAngle = 220f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        // Core liquid-glass generated neural sphere
        Image(
            painter = painterResource(id = R.drawable.img_agent_orb_1797690508367),
            contentDescription = stringResource(R.string.agent_orb_cd),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(orbDiameter)
                .scale(orbScale)
                .clip(CircleShape)
        )
    }
}
