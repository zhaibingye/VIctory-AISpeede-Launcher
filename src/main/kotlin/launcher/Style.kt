// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import java.awt.GraphicsEnvironment
import java.util.Locale
import androidx.compose.ui.unit.*

internal val CanvasBg=Color(0xFFF3F6F4); internal val Paper=Color(0xFFFFFFFF)
internal val Ink=Color(0xFF16332F); internal val Muted=Color(0xFF425B55); internal val Line=Color(0xFFD9E4DE)
internal val Accent=Color(0xFF006C58); internal val Mint=Color(0xFFD9F3E7); internal val Mist=Color(0xFFEEF5F1)
private val scheme=lightColorScheme(primary=Accent,onPrimary=Color.White,primaryContainer=Mint,onPrimaryContainer=Color(0xFF004F40),
    secondary=Color(0xFF46685D),secondaryContainer=Mist,background=CanvasBg,onBackground=Ink,surface=Paper,onSurface=Ink,
    surfaceContainer=Paper,surfaceContainerLow=Mist,surfaceVariant=Mist,onSurfaceVariant=Muted,outline=Color(0xFF91AAA0),outlineVariant=Line)
// Use the native Chinese UI family for mixed text instead of switching faces per glyph.
// Hint at the display's real pixel density, including fractional Windows display scales.
@OptIn(ExperimentalTextApi::class)
private fun desktopTypography(): Typography {
    val families = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames(Locale.ENGLISH).toSet()
    val face = listOf("Microsoft YaHei UI", "Microsoft YaHei", "DengXian")
        .firstOrNull { it in families }?.let { FontFamily(it) } ?: FontFamily.SansSerif
    val raster = FontRasterizationSettings(
        smoothing = FontSmoothing.AntiAlias, hinting = FontHinting.Full,
        subpixelPositioning = false, autoHintingForced = false
    )
    val paragraph = ParagraphStyle(platformStyle = PlatformParagraphStyle(raster))
    fun TextStyle.desktop() = copy(fontFamily = face, letterSpacing = 0.sp).merge(paragraph)
    return with(Typography()) {
        copy(
            displayLarge = displayLarge.desktop(), displayMedium = displayMedium.desktop(), displaySmall = displaySmall.desktop(),
            headlineLarge = headlineLarge.desktop(), headlineMedium = headlineMedium.desktop(), headlineSmall = headlineSmall.desktop(),
            titleLarge = titleLarge.desktop(), titleMedium = titleMedium.desktop(), titleSmall = titleSmall.desktop(),
            bodyLarge = bodyLarge.desktop(), bodyMedium = bodyMedium.desktop(), bodySmall = bodySmall.desktop(),
            labelLarge = labelLarge.desktop(), labelMedium = labelMedium.desktop(), labelSmall = labelSmall.desktop()
        )
    }
}

private val studioTypography by lazy(::desktopTypography)
@Composable internal fun StudioTheme(content:@Composable ()->Unit) {
    MaterialTheme(colorScheme = scheme, typography = studioTypography, content = content)
}
@Composable internal fun Body(text:String,modifier:Modifier=Modifier,color:Color=Muted) { Text(text,modifier,color=color,fontSize=15.sp,lineHeight=22.sp) }
@Composable internal fun Eyebrow(text:String,color:Color=Accent) { Text(text,color=color,fontWeight=FontWeight.Bold,fontSize=12.sp,letterSpacing=0.65.sp,lineHeight=16.sp) }
@Composable internal fun Pill(text:String,positive:Boolean=false) {
    Surface(shape=CircleShape,color=if(positive) Mint else Mist) { Text(text,Modifier.padding(horizontal=10.dp,vertical=4.dp),color=if(positive) Accent else Muted,fontSize=12.sp,lineHeight=16.sp,fontWeight=FontWeight.Medium) }
}
@Composable internal fun Action(text:String,onClick:()->Unit,enabled:Boolean=true,primary:Boolean=false,symbol:Mark?=null) {
    val inner:@Composable RowScope.()->Unit={
        if(symbol!=null) { Symbol(symbol,Modifier.size(17.dp),LocalContentColor.current); Spacer(Modifier.width(7.dp)) }
        Text(text,fontWeight=FontWeight.Medium,fontSize=15.sp)
    }
    val padding=PaddingValues(horizontal=14.dp,vertical=8.dp)
    if(primary) Button(onClick,enabled=enabled,shape=RoundedCornerShape(12.dp),contentPadding=padding,content=inner)
    else OutlinedButton(onClick,enabled=enabled,shape=RoundedCornerShape(12.dp),contentPadding=padding,
        border=BorderStroke(1.dp,if(enabled) Line else Line.copy(.65f)),content=inner)
}
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun Actions(content:@Composable FlowRowScope.()->Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        content = content
    )
}
@Composable internal fun Panel(title:String,mark:Mark,tag:String?=null,content:@Composable ColumnScope.()->Unit) {
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp),color=Paper,border=BorderStroke(1.dp,Line)) {
        Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                IconTile(mark); Text(title,Modifier.weight(1f),fontWeight=FontWeight.SemiBold,fontSize=18.sp,color=Ink); if(tag!=null) Pill(tag)
            }
            content()
        }
    }
}
@Composable internal fun IconTile(mark:Mark) { Box(Modifier.size(32.dp).background(Mist,RoundedCornerShape(9.dp)),contentAlignment=Alignment.Center) { Symbol(mark,Modifier.size(18.dp)) } }
internal enum class Mark { PLAY, DOWN, BOX, INFO, FOLDER, TOOLS, CHIP, SLIDERS, LOG, LINK, HEART, CHAT, TV, SHIELD, CHEVRON, CHECK, BOOK, SEARCH, CLOSE }
@Composable internal fun Symbol(mark:Mark,modifier:Modifier=Modifier.size(21.dp),tint:Color=Accent) {
    Canvas(modifier) {
        scale(size.width/24f,size.height/24f,Offset.Zero) {
            fun path(vararg xy:Int,close:Boolean=false) {
                val p=Path().apply { moveTo(xy[0].toFloat(),xy[1].toFloat()); for(i in 2 until xy.size step 2) lineTo(xy[i].toFloat(),xy[i+1].toFloat()); if(close) close() }
                drawPath(p,tint,style=Stroke(1.75f,cap=StrokeCap.Round,join=StrokeJoin.Round))
            }
            fun rect(x:Int,y:Int,w:Int,h:Int,r:Int) = drawRoundRect(tint,Offset(x.toFloat(),y.toFloat()),Size(w.toFloat(),h.toFloat()),CornerRadius(r.toFloat()),style=Stroke(1.65f))
            when(mark) {
                Mark.TOOLS -> { rect(2,7,20,13,2); path(8,7,8,4,16,4,16,7); path(2,12,22,12); rect(10,11,4,3,1) }
                Mark.PLAY -> { rect(2,4,20,16,4); path(10,8,16,12,10,16,close=true) }
                Mark.DOWN -> { path(12,3,12,15); path(7,10,12,15,17,10); path(3,15,3,20,21,20,21,15) }
                Mark.BOX -> { path(2,7,12,2,22,7,22,17,12,22,2,17,close=true); path(2,7,12,12,22,7); path(12,12,12,22) }
                Mark.INFO -> { drawCircle(tint,9.4f,Offset(12f,12f),style=Stroke(1.7f)); path(12,11,12,17); drawCircle(tint,1.15f,Offset(12f,7.4f)) }
                Mark.FOLDER -> path(2,5,9,5,12,8,21,8,22,9,22,19,2,19,close=true)
                Mark.CHIP -> { rect(5,5,14,14,3); rect(9,9,6,6,1); for(i in listOf(8,15)) { path(i,2,i,5);path(i,19,i,22);path(2,i,5,i);path(19,i,22,i) } }
                Mark.SLIDERS -> { path(3,7,8,7); rect(8,4,5,6,2);path(13,7,21,7);path(3,17,13,17);rect(13,14,5,6,2);path(18,17,21,17) }
                Mark.LOG -> { rect(4,3,16,18,3);path(8,8,16,8);path(8,12,16,12);path(8,16,13,16) }
                Mark.LINK -> { path(7,6,3,6,3,20,18,20,18,16);path(12,4,20,4,20,12);path(20,4,10,14) }
                Mark.CHAT -> {
                    path(3,4,21,4,21,17,10,17,5,21,5,17,3,17,close=true)
                    for (x in listOf(8f,12f,16f)) drawCircle(tint,1.05f,Offset(x,10.5f))
                }
                Mark.TV -> { rect(2,6,20,15,4); path(7,2,11,6); path(17,2,13,6); path(8,12,8,15); path(16,12,16,15) }
                Mark.HEART -> { val p=Path().apply { moveTo(12f,20f);cubicTo(7f,17f,1f,12f,3f,7f);cubicTo(5f,2f,10f,4f,12f,7f);cubicTo(16f,0f,23f,4f,21f,11f);cubicTo(20f,15f,15f,18f,12f,20f);close() };drawPath(p,tint,style=Stroke(1.7f)) }
                Mark.SHIELD -> { path(12,2,21,6,20,14,17,18,12,22,7,18,4,14,3,6,close=true);path(8,12,11,15,16,9) }
                Mark.CHEVRON -> path(6,10,12,16,18,10)
                Mark.CHECK -> path(4,12,9,17,20,6)
                Mark.BOOK -> {
                    path(12,6,8,4,2,4,2,19,8,19,12,21,16,19,22,19,22,4,16,4,12,6,12,21)
                }
                Mark.SEARCH -> {
                    drawCircle(tint,7f,Offset(10f,10f),style=Stroke(1.8f))
                    path(15,15,21,21)
                }
                Mark.CLOSE -> { path(6,6,18,18); path(6,18,18,6) }
            }
        }
    }
}
// Ordinary classpath resource, shared with the native ICO generator in scripts/.
@Suppress("DEPRECATION") // This JVM-only project does not use the multiplatform resource plugin.
@Composable internal fun launcherIcon(): Painter = painterResource("icons/launcher.svg")

@Composable internal fun BrandMark() {
    Image(launcherIcon(), contentDescription=null, modifier=Modifier.size(42.dp))
}
@Composable internal fun Hero(kicker:String,title:String,sub:String) {
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(
        Brush.horizontalGradient(listOf(Color(0xFF123C34),Color(0xFF135847),Color(0xFF227963))))) {
        val art=maxWidth>=500.dp
        if(art) Canvas(Modifier.matchParentSize()) { headerArt() }
        Column(Modifier.padding(start=22.dp,top=18.dp,bottom=20.dp,end=if(art) 167.dp else 20.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            Eyebrow(kicker,Color(0xFFAAE2CC)); Text(title,color=Color.White,fontWeight=FontWeight.Bold,fontSize=28.sp,lineHeight=36.sp)
            Text(sub,color=Color(0xFFDBEEE5),fontSize=13.sp,lineHeight=20.sp)
        }
    }
}
private fun DrawScope.headerArt() {
    val u=1.dp.toPx(); val cx=size.width-83*u; val cy=size.height*.42f
    fun at(x:Int,y:Int)=Offset(cx+x*u,cy+y*u)
    val trace=Color(0xFFB9F2CD)
    for (i in 0..11) for(j in 0..10) drawCircle(trace.copy(alpha=.13f),u*.9f,at(i*12-82,j*12-60))
    for (i in 2 downTo 0) {
        val layer=Path().apply { val points=listOf(at(-56,i*9),at(0,-24+i*9),at(56,i*9),at(0,24+i*9)); moveTo(points[0].x,points[0].y);points.drop(1).forEach { lineTo(it.x,it.y) };close() }
        drawPath(layer,Color(0xFF317E66));drawPath(layer,trace.copy(alpha=.84f-i*.19f),style=Stroke(1.2f*u))
    }
    drawLine(trace,at(-14,-1),at(-4,8),2.6f*u); drawLine(trace,at(-4,8),at(16,-8),2.6f*u)
}
