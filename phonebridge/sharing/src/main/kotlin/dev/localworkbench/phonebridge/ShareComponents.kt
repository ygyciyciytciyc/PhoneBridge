package dev.localworkbench.phonebridge

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import dev.localworkbench.sharing.R

internal val ShareBg = Color(0xff15151d)
internal val SharePanel = Color(0xff262631)
internal val ShareLavender = Color(0xffc0adff)
internal val ShareMuted = Color(0xffc2bfce)
internal val ShareEdge = Color(0xff3d3b49)
internal val ShareGreen = Color(0xff91eab0)
internal val ShareScheme = darkColorScheme(primary=ShareLavender, onPrimary=Color(0xff201536),
    background=ShareBg, surface=ShareBg, surfaceContainer=SharePanel, onSurface=Color(0xfff4f2f8),
    onSurfaceVariant=ShareMuted, outline=ShareEdge)

@Composable internal fun ShareIcon(id: Int, label: String? = null, size: Int = 23, color: Color = LocalContentColor.current) {
    Icon(painterResource(id), label, Modifier.size(size.dp), tint=color)
}
@Composable internal fun ShareButton(text: String, icon: Int? = null, primary: Boolean = true, enabled: Boolean = true, click: () -> Unit) {
    Button(onClick=click, enabled=enabled, modifier=Modifier.fillMaxWidth().heightIn(min=53.dp),
        shape=RoundedCornerShape(18.dp), border=if(primary) null else BorderStroke(1.dp,ShareEdge),
        colors=ButtonDefaults.buttonColors(containerColor=if(primary) ShareLavender else SharePanel,
            contentColor=if(primary) Color(0xff211831) else Color.White)) {
        if (icon != null) { ShareIcon(icon,size=20); Spacer(Modifier.width(10.dp)) }
        Text(text, fontSize=16.sp, fontWeight=FontWeight.SemiBold)
    }
}
@Composable internal fun Radar(modifier: Modifier = Modifier) {
    Canvas(modifier.aspectRatio(1f)) {
        val unit = size.minDimension
        drawCircle(Color(0xff202030), unit * .49f)
        drawCircle(Color(0xff2b2941), unit * .375f)
        drawCircle(Color(0xff3e375e), unit * .252f)
        drawCircle(Color(0xff51476f), unit * .252f, style=Stroke(1.dp.toPx()))
        for (r in listOf(.155f,.107f,.058f)) {
            val radius = r * unit
            drawArc(ShareLavender, 134f, 272f, false, Offset(center.x-radius,center.y-radius),
                Size(radius*2,radius*2),style=Stroke(unit*.022f,cap=StrokeCap.Round))
        }
        drawCircle(ShareLavender,unit*.016f)
    }
}
@Composable internal fun ItemLine(icon: Int, title: String, subtitle: String = "", action: (() -> Unit)? = null, end: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().then(if(action!=null) Modifier.clickable(onClick=action) else Modifier)
        .padding(horizontal=13.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xff393548)),contentAlignment=Alignment.Center) {
            ShareIcon(icon, color=ShareLavender)
        }
        Column(Modifier.weight(1f)) {
            Text(title,maxLines=2,overflow=TextOverflow.Ellipsis,fontSize=15.sp,fontWeight=FontWeight.Medium)
            if (subtitle.isNotBlank()) Text(subtitle,maxLines=2,overflow=TextOverflow.Ellipsis,color=ShareMuted,fontSize=13.sp)
        }
        end()
    }
}
internal fun mimeIcon(mime: String) = when (mime.substringBefore('/')) {
    "image" -> R.drawable.share_image
    "video" -> R.drawable.share_video
    "audio" -> R.drawable.share_audio
    else -> R.drawable.share_document
}
@Composable internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(SharePanel),content=content)
}
@Composable internal fun ShareHeader(title: String, back: (() -> Unit)? = null, settings: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min=52.dp),verticalAlignment=Alignment.CenterVertically) {
        if(back!=null)IconButton(onClick=back){ShareIcon(R.drawable.share_back,"Back",21)}
        Text(title,Modifier.weight(1f),fontSize=19.sp,fontWeight=FontWeight.SemiBold)
        if(settings!=null)IconButton(onClick=settings){ShareIcon(R.drawable.share_settings,"Sharing settings",22)}
    }
}
