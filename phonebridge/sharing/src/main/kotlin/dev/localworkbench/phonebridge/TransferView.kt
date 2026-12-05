package dev.localworkbench.phonebridge

import android.text.format.Formatter
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import dev.localworkbench.sharing.R
import kotlin.math.ceil

@Composable internal fun ColumnScope.TransferView(a: ShareExperienceActivity, r: TransferDetails, cancel: () -> Unit, retry: () -> Unit, more: () -> Unit, done: () -> Unit, diagnostics: () -> Unit) {
    val finished=r.finishedAt!=0L
    val complete=r.stage==TransferStage.COMPLETE
    val color=if(complete) ShareGreen else ShareAccent
    val title=when(r.stage) {
        TransferStage.COMPLETE->"Transfer complete"
        TransferStage.STOPPED->"Transfer stopped"
        else->(if(r.sending)"Sending to " else "Receiving from ")+r.peer
    }
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical=16.dp),
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
        Box(Modifier.size(92.dp).clip(CircleShape).background(color.copy(alpha=.12f)).border(3.dp,color,CircleShape),
            contentAlignment=Alignment.Center) {
            ShareIcon(when { complete->R.drawable.share_check; finished->R.drawable.share_cross
                r.sending->R.drawable.share_send;else->R.drawable.share_receive },size=42,color=color)
        }
        Text(title,Modifier.padding(top=22.dp),fontSize=25.sp,lineHeight=31.sp,fontWeight=FontWeight.Bold,textAlign=TextAlign.Center)
        val count=r.files.size
        val total=Formatter.formatShortFileSize(a,r.total)
        Text(if(count>0) "$count "+(if(count==1)"file" else "files")+" · "+total else "Waiting for file details…",
            Modifier.padding(top=8.dp),color=ShareMuted)
        Spacer(Modifier.height(32.dp))
        if(r.skippedFiles>0)Text("Identical files skipped · "+r.skippedFiles,color=ShareMuted)
        if(r.reusedBytes>0)Text("Already on receiver · "+Formatter.formatShortFileSize(a,r.reusedBytes),color=ShareMuted)
        if(finished) {
            if(r.stage==TransferStage.STOPPED)Text(r.message+" Choose the same files and receiver to resume.",Modifier.padding(bottom=15.dp),color=ShareMuted,textAlign=TextAlign.Center)
            if(r.files.isNotEmpty())Panel {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max=320.dp)) { items(r.files) { f->ItemLine(mimeIcon(f.mime),f.name,Formatter.formatShortFileSize(a,f.size)) {
                    if(complete)ShareIcon(R.drawable.share_check,"Verified",18,ShareGreen)
                } } }
            }
            if(r.bytes>0)Text("Average "+bitRateText(r.bitsPerSecond),Modifier.padding(top=14.dp),color=ShareMuted)
        } else {
            if(r.stage==TransferStage.CONNECTING) { LinearProgressIndicator(modifier=Modifier.fillMaxWidth(),color=color,trackColor=ShareEdge)
                Text("Connecting…",Modifier.padding(top=12.dp),color=ShareMuted) }
            else {
                val fraction=if(r.total>0)(r.bytes.toFloat()/r.total).coerceIn(0f,1f) else 0f
                LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth().height(9.dp).clip(RoundedCornerShape(8.dp)),
                    color=color,trackColor=ShareEdge)
                Text("${(fraction*100).toInt()}%   "+Formatter.formatShortFileSize(a,r.bytes)+" / "+total,
                    Modifier.padding(top=14.dp),fontWeight=FontWeight.Medium)
                Text(bitRateText(r.bitsPerSecond),Modifier.padding(top=7.dp),color=ShareAccent,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
                val seconds=if(r.bitsPerSecond>0) ceil((r.total-r.bytes).coerceAtLeast(0)*8.0/r.bitsPerSecond).toLong() else 0L
                if(seconds>0)Text(if(seconds<60)"About $seconds s left" else "About ${(seconds+59)/60} min left",
                    Modifier.padding(top=5.dp),color=ShareMuted)
            }
        }
    }
    TextButton(onClick=diagnostics,modifier=Modifier.align(Alignment.CenterHorizontally)){Text("Diagnostics")}
    if(finished) {
        if(r.sending && !complete){ShareButton("Resume transfer",R.drawable.share_send,click=retry);Spacer(Modifier.height(9.dp))}
        ShareButton("Send more",R.drawable.share_send,click=more);Spacer(Modifier.height(9.dp))
        ShareButton("Done",primary=false,click=done)
    } else ShareButton("Cancel transfer",primary=false,click=cancel)
    Spacer(Modifier.height(16.dp))
}
