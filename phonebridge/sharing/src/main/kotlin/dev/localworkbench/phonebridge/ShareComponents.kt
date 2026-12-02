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

internal val ShareBg = Color(0xff0c1116)
internal val SharePanel = Color(0xff1c222a)
internal val ShareAccent = Color(0xff80caff)
internal val ShareBlue = Color(0xff0872d4)
internal val ShareSelected = Color(0xff153e63)
internal val ShareMuted = Color(0xffb5c1cf)
internal val ShareEdge = Color(0xff35404d)
internal val ShareGreen = Color(0xff74db79)
internal val ShareInk = Color(0xfff4f7fc)
internal val ShareScheme = darkColorScheme(primary=ShareAccent,onPrimary=Color(0xff082943),
    primaryContainer=ShareSelected,onPrimaryContainer=ShareInk,secondary=ShareAccent,tertiary=ShareGreen,
    background=ShareBg,onBackground=ShareInk,surface=ShareBg,surfaceContainer=SharePanel,
    surfaceContainerLow=Color(0xff171d24),surfaceContainerHigh=Color(0xff252d37),surfaceContainerHighest=Color(0xff323b47),
    onSurface=ShareInk,onSurfaceVariant=ShareMuted,outline=ShareEdge,outlineVariant=Color(0xff2a3540))
private val tileBrush=Brush.linearGradient(listOf(Color(0xff252b33),Color(0xff1a2027)))
private val actionBrush=Brush.verticalGradient(listOf(Color(0xff0876da),Color(0xff0861bb)))
internal val tileShape=RoundedCornerShape(16.dp)

@Composable internal fun ShareIcon(id:Int,label:String?=null,size:Int=23,color:Color=LocalContentColor.current) {
    Icon(painterResource(id),label,Modifier.size(size.dp),tint=color)
}
@Composable internal fun ShareSwitch(checked:Boolean,onCheckedChange:((Boolean)->Unit)?,enabled:Boolean=true) {
    Switch(checked,onCheckedChange,enabled=enabled,colors=SwitchDefaults.colors(checkedThumbColor=ShareInk,checkedTrackColor=ShareBlue,
        uncheckedThumbColor=Color(0xff9aa7b6),uncheckedTrackColor=Color(0xff39414d),uncheckedBorderColor=Color(0xff46515d)))
}
@Composable internal fun ShareButton(text:String,icon:Int?=null,primary:Boolean=true,enabled:Boolean=true,click:()->Unit) {
    val shape=RoundedCornerShape(17.dp)
    Box(Modifier.fillMaxWidth().clip(shape).background(if(primary && enabled) actionBrush else tileBrush)
        .border(1.dp,if(primary && enabled) Color(0xff3389ce) else ShareEdge,shape)
        .clickable(enabled=enabled,role=Role.Button,onClick=click).heightIn(min=54.dp).padding(horizontal=14.dp,vertical=10.dp),contentAlignment=Alignment.Center) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            val ink=if(enabled) ShareInk else Color(0xff9199a3)
            if(icon!=null)ShareIcon(icon,size=22,color=ink)
            Text(text,color=ink,fontSize=16.sp,lineHeight=21.sp,fontWeight=FontWeight.SemiBold)
        }
    }
}
@Composable internal fun Radar(modifier:Modifier=Modifier) {
    Canvas(modifier.aspectRatio(1f)) {
        val d=size.minDimension
        drawCircle(Brush.radialGradient(listOf(Color(0xff192e42),Color(0xff101e2b)),radius=d*.50f),d*.496f)
        drawCircle(Brush.linearGradient(listOf(Color(0xff163d60),Color(0xff10283e))),d*.354f)
        for (r in listOf(.217f,.127f)) {
            val radius=r*d
            drawArc(Brush.verticalGradient(listOf(Color(0xff39b5ff),Color(0xff168bef))),133f,274f,false,
                Offset(center.x-radius,center.y-radius),Size(radius*2,radius*2),style=Stroke(d*.032f,cap=StrokeCap.Round))
        }
        drawCircle(Color(0xff239cfa),d*.044f)
    }
}
@Composable internal fun IconTile(icon:Int,small:Boolean=false) {
    Box(Modifier.size(if(small)36.dp else 44.dp).clip(RoundedCornerShape(if(small)11.dp else 14.dp))
        .background(Brush.linearGradient(listOf(Color(0xff454e5a),Color(0xff2d343e)))),contentAlignment=Alignment.Center){ShareIcon(icon,size=if(small)19 else 23,color=ShareInk)}
}
@Composable internal fun ItemLine(icon:Int,title:String,subtitle:String="",action:(()->Unit)?=null,end:(@Composable ()->Unit)?=null) {
    Row(Modifier.fillMaxWidth().then(if(action!=null) Modifier.clickable(role=Role.Button,onClick=action) else Modifier)
        .heightIn(min=54.dp).padding(horizontal=13.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        IconTile(icon,subtitle.isEmpty())
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
            Text(title,maxLines=2,overflow=TextOverflow.Ellipsis,fontSize=15.sp,lineHeight=19.sp,fontWeight=FontWeight.SemiBold)
            if(subtitle.isNotBlank())Text(subtitle,maxLines=2,overflow=TextOverflow.Ellipsis,color=ShareMuted,fontSize=13.sp,lineHeight=17.sp)
        }
        if(end!=null)end() else if(action!=null)ShareIcon(R.drawable.share_chevron,size=17,color=ShareMuted)
    }
}
internal fun mimeIcon(mime:String)=when(mime.substringBefore('/')) {
    "image"->R.drawable.share_image; "video"->R.drawable.share_video; "audio"->R.drawable.share_audio;else->R.drawable.share_document
}
@Composable internal fun Panel(content:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().clip(tileShape).background(tileBrush).border(.6.dp,Color(0xff2b333d),tileShape),content=content)
}
@Composable internal fun ShareHeader(title:String,back:(()->Unit)?=null,settings:(()->Unit)?=null) {
    Row(Modifier.fillMaxWidth().heightIn(min=55.dp),verticalAlignment=Alignment.CenterVertically) {
        if(back!=null)IconButton(onClick=back){ShareIcon(R.drawable.share_back,"Back",22)}
        Text(title,Modifier.weight(1f).padding(start=if(back==null)3.dp else 2.dp),fontSize=if(back==null)23.sp else 20.sp,
            fontWeight=FontWeight.Bold,letterSpacing=(-.4).sp)
        if(settings!=null)IconButton(onClick=settings){ShareIcon(R.drawable.share_settings,"Sharing settings",22)}
    }
}
/** Present the existing selection and recipient steps as a sheet. The file picker and all actions keep their original order. */
@Composable internal fun SharePageFrame(sheet:Boolean,title:String,back:(()->Unit)?,settings:(()->Unit)?,content:@Composable ColumnScope.()->Unit) {
    if(!sheet){Column(Modifier.fillMaxSize().padding(horizontal=16.dp)){ShareHeader(title,back,settings);content()};return}
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val tall=maxHeight>=560.dp
        if(tall)Box(Modifier.fillMaxWidth().height(maxHeight*.26f).clearAndSetSemantics{},contentAlignment=Alignment.Center){Radar(Modifier.size(115.dp).alpha(.32f))}
        val shape=RoundedCornerShape(topStart=26.dp,topEnd=26.dp)
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(if(tall).76f else 1f).clip(shape)
            .background(Brush.verticalGradient(listOf(Color(0xff222a33),Color(0xff121920)))).border(1.dp,ShareEdge,shape).padding(horizontal=16.dp)) {
            Spacer(Modifier.align(Alignment.CenterHorizontally).padding(top=10.dp).size(40.dp,4.dp).clip(CircleShape).background(ShareMuted.copy(alpha=.65f)))
            Row(Modifier.fillMaxWidth().heightIn(min=54.dp),verticalAlignment=Alignment.CenterVertically){
                Text(title,Modifier.weight(1f),fontSize=21.sp,fontWeight=FontWeight.Bold)
                if(back!=null)IconButton(onClick=back){ShareIcon(R.drawable.share_cross,"Back",21)}
            }
            content()
        }
    }
}
