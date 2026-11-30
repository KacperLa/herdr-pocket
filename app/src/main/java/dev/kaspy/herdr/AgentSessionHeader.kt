package dev.kaspy.herdr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val AgentSessionFadeExtension=16.dp

internal data class AgentSessionHeaderMetrics(val controlSize:Dp) {
    val verticalPadding=6.dp
    val height=controlSize+verticalPadding*2
    val fadeHeight=height+AgentSessionFadeExtension
}

@Composable internal fun agentSessionHeaderMetrics() =
    AgentSessionHeaderMetrics(maxOf(48.dp,with(LocalDensity.current) {24.sp.toDp()}+16.dp))

@Composable internal fun AgentSessionHeader(
    title:String,backLabel:String,onBack:()->Unit,onDetails:()->Unit,enabled:Boolean=true,
    modifier:Modifier=Modifier,controlsModifier:Modifier=Modifier,titleModifier:Modifier=Modifier,
) {
    val metrics=agentSessionHeaderMetrics()
    Box(modifier.fillMaxWidth().height(metrics.fadeHeight)) {
        // Decoration only: gestures below the controls still reach the text behind the fade.
        Box(Modifier.matchParentSize().background(agentSessionEdgeFade(atBottom=false)))
        Row(Modifier.fillMaxWidth().then(controlsModifier).padding(horizontal=12.dp,vertical=metrics.verticalPadding),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            RoundBackArrow(backLabel,onBack,metrics.controlSize)
            Box(Modifier.weight(1f),contentAlignment=Alignment.CenterStart) {
                Surface(shape=CircleShape,color=PocketBlack,contentColor=PocketInk,border=BorderStroke(1.dp,PocketOutline)) {
                    Box(Modifier.height(metrics.controlSize),contentAlignment=Alignment.Center) {
                        Text(title.ifBlank {"Agent"},fontSize=20.sp,lineHeight=24.sp,
                            modifier=Modifier.padding(horizontal=15.dp).then(titleModifier),
                            maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
            AgentActionsMenu(metrics.controlSize,onDetails,enabled)
        }
    }
}

/** The same falloff on either edge, darkest next to the system bars. */
internal fun agentSessionEdgeFade(atBottom:Boolean):Brush =
    if(atBottom) Brush.verticalGradient(
        0f to PocketBlack.copy(alpha=0f),.22f to PocketBlack.copy(alpha=.25f),
        .55f to PocketBlack.copy(alpha=.76f),1f to PocketBlack,
    ) else Brush.verticalGradient(
        0f to PocketBlack.copy(alpha=.97f),.45f to PocketBlack.copy(alpha=.76f),
        .78f to PocketBlack.copy(alpha=.25f),1f to PocketBlack.copy(alpha=0f),
    )
