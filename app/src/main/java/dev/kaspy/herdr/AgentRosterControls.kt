package dev.kaspy.herdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity

internal enum class AgentRosterView(val label:Int) {
    AGENTS(R.string.agent_roster_agents),
    SPACES(R.string.agent_roster_spaces),
}

/** Available single-line label width inside one roster tab, keeping clearance inside the selected border. */
internal fun agentRosterTabLabelBudget(
    maxWidthPx:Int,tabGapPx:Int,tabInsetPx:Int,selectedBorderPx:Int,labelInsetPx:Int,
):Int = (maxWidthPx-tabGapPx)/2-2*tabInsetPx-2*selectedBorderPx-2*labelInsetPx

/** Both tabs use icons if either localized label cannot fit on one line. */
@Composable internal fun AgentRosterViewSwitch(
    view:AgentRosterView,
    onViewChange:(AgentRosterView)->Unit,
    modifier:Modifier=Modifier,
) {
    Surface(
        modifier=modifier.widthIn(max=280.dp).fillMaxWidth(),
        shape=CircleShape,
        border=BorderStroke(1.dp,PocketOutline),
        color=PocketBlack,
        contentColor=PocketInk,
        shadowElevation=0.dp,
    ) {
        BoxWithConstraints {
            val agentsLabel=stringResource(AgentRosterView.AGENTS.label)
            val spacesLabel=stringResource(AgentRosterView.SPACES.label)
            val labelStyle=MaterialTheme.typography.titleMedium.copy(fontWeight=FontWeight.SemiBold)
            val measure=rememberTextMeasurer()
            val tabGap=2.dp
            val tabInset=3.dp
            val selectedBorder=2.dp
            val labelInset=4.dp
            val labelBudget=with(LocalDensity.current) {
                agentRosterTabLabelBudget(
                    maxWidthPx=constraints.maxWidth,
                    tabGapPx=tabGap.roundToPx(),
                    tabInsetPx=tabInset.roundToPx(),
                    selectedBorderPx=selectedBorder.roundToPx(),
                    labelInsetPx=labelInset.roundToPx(),
                )
            }
            val compact=maxOf(
                measure.measure(agentsLabel,style=labelStyle,softWrap=false,maxLines=1).size.width,
                measure.measure(spacesLabel,style=labelStyle,softWrap=false,maxLines=1).size.width,
            )>labelBudget
            Row(
                Modifier.selectableGroup().heightIn(min=48.dp),
                horizontalArrangement=Arrangement.spacedBy(tabGap),
                verticalAlignment=Alignment.CenterVertically,
            ) {
                for(option in AgentRosterView.entries) {
                    val selected=option==view
                    val label=if(option==AgentRosterView.AGENTS) agentsLabel else spacesLabel
                    Box(
                        // Inset only the highlight, not the 48dp tab hit area.
                        modifier=Modifier.weight(1f).heightIn(min=48.dp)
                            .clip(CircleShape)
                            .selectable(selected=selected,role=Role.Tab,onClick={onViewChange(option)})
                            .then(if(compact) Modifier.semantics {contentDescription=label} else Modifier)
                            .padding(tabInset),
                        contentAlignment=Alignment.Center,
                    ) {
                        Box(
                            Modifier.fillMaxWidth().heightIn(min=42.dp)
                                .background(if(selected) PocketSelected else PocketBlack,CircleShape)
                                .then(if(selected) Modifier.border(selectedBorder,PocketInk,CircleShape) else Modifier)
                                .padding(horizontal=labelInset,vertical=4.dp),
                            contentAlignment=Alignment.Center,
                        ) {
                            if(compact) {
                                RosterViewGlyph(option)
                            } else Text(
                                text=label,
                                style=labelStyle,
                                color=PocketInk,
                                textAlign=TextAlign.Center,
                                maxLines=1,
                                softWrap=false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun RosterViewGlyph(view:AgentRosterView) {
    Canvas(Modifier.size(24.dp)) {
        val unit=size.width/24f
        val width=PocketGlyphStroke.toPx()
        val stroke=Stroke(width,cap=StrokeCap.Round,join=StrokeJoin.Round)
        fun point(x:Float,y:Float)=Offset(x*unit,y*unit)
        fun line(x1:Float,y1:Float,x2:Float,y2:Float) {
            drawLine(PocketInk,point(x1,y1),point(x2,y2),width,StrokeCap.Round)
        }
        fun outline(x:Float,y:Float,w:Float,h:Float,r:Float) {
            drawRoundRect(PocketInk,point(x,y),Size(w*unit,h*unit),CornerRadius(r*unit),style=stroke)
        }
        when(view) {
            AgentRosterView.AGENTS -> {
                outline(4f,7f,16f,13f,3.5f)
                line(12f,7f,12f,4f)
                drawCircle(PocketInk,1.2f*unit,point(12f,3f))
                line(2f,12.5f,4f,12.5f)
                line(20f,12.5f,22f,12.5f)
                drawCircle(PocketInk,1.2f*unit,point(9f,13f))
                drawCircle(PocketInk,1.2f*unit,point(15f,13f))
            }
            AgentRosterView.SPACES -> {
                val rear=Path().apply {
                    moveTo(7f*unit,7f*unit)
                    lineTo(7f*unit,3f*unit)
                    lineTo(22f*unit,3f*unit)
                    lineTo(22f*unit,16f*unit)
                    lineTo(18f*unit,16f*unit)
                }
                drawPath(rear,PocketInk,style=stroke)
                outline(2f,7f,16f,14f,2f)
                line(2f,11f,18f,11f)
            }
        }
    }
}
