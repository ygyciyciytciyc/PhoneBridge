package dev.localworkbench.phonebridge

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import dev.localworkbench.sharing.R
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable internal fun ShareHistory(a:ShareExperienceActivity,active:TransferDetails?,history:List<TransferDetails>,open:(String)->Unit) {
    val zone=ZoneId.systemDefault();val today=LocalDate.now(zone)
    val days=remember(history,zone){history.groupBy{Instant.ofEpochMilli(it.finishedAt).atZone(zone).toLocalDate()}}
    LazyColumn(Modifier.fillMaxSize(),verticalArrangement=Arrangement.spacedBy(7.dp),contentPadding=PaddingValues(bottom=12.dp)) {
        if(active!=null)item(key="current") { Panel {
            ItemLine(R.drawable.share_transfers,"Current transfer",active.peer,{open("")})
            if(active.total>0)LinearProgressIndicator(progress={(active.bytes.toDouble()/active.total).toFloat().coerceIn(0f,1f)},
                modifier=Modifier.fillMaxWidth().padding(start=70.dp,end=18.dp,bottom=12.dp),color=ShareAccent,trackColor=ShareEdge)
        } }
        if(days.isEmpty() && active==null)item { Text("Completed transfers will appear here.",Modifier.padding(12.dp),color=ShareMuted) }
        days.forEach { (day,rows)->
            item(key=day.toString()){Text(when(day){today->"Today";today.minusDays(1)->"Yesterday";else->day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))},
                Modifier.padding(start=5.dp,top=10.dp,bottom=2.dp),color=ShareMuted,fontSize=13.sp,fontWeight=FontWeight.SemiBold)}
            items(rows,key={it.id}) { row->Panel {
                ItemLine(if(row.sending)R.drawable.share_send else R.drawable.share_receive,row.files.firstOrNull()?.name ?: row.peer,
                    (if(row.sending)"To " else "From ")+row.peer+" · "+Formatter.formatShortFileSize(a,row.bytes),{open(row.id)}) {
                    val done=row.stage==TransferStage.COMPLETE
                    ShareIcon(if(done)R.drawable.share_complete else R.drawable.share_info,if(done)"Completed" else "Stopped",22,if(done)ShareGreen else ShareMuted)
                }
            } }
        }
    }
}
