package dev.localworkbench.phone

import android.Manifest.permission.*
import android.content.*
import android.database.ContentObserver
import android.net.Uri
import android.os.*
import android.provider.CallLog.Calls
import android.provider.ContactsContract
import android.telecom.TelecomManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

val tabs=listOf("Keypad" to R.drawable.i_keypad,"Recents" to R.drawable.i_recent,"Contacts" to R.drawable.i_person,"Favorites" to R.drawable.i_star)
@Composable fun Home(a:MainActivity){
    val page=a.page;val tabsPage=tabs.any{it.first==page}
    var menu by remember{mutableStateOf(false)}
    var searchOn by rememberSaveable(page){mutableStateOf(false)}
    var search by rememberSaveable(page){mutableStateOf("")}
    var look by remember{mutableStateOf<PersonRow?>(null)}
    var history by remember{mutableStateOf<List<Recent>?>(null)}
    var list by remember{mutableStateOf(emptyList<PersonRow>())}
    var log by remember{mutableStateOf(emptyList<Recent>())}
    var confirm by remember{mutableStateOf<Pair<String,()->Unit>?>(null)}
    var select by remember(page){mutableStateOf(false)};val marked=remember(page){mutableStateListOf<Long>()}
    val ctx=a;val changes=a.rev
    val needsPeople=page in setOf("Contacts","Favorites","Keypad")
    val uri=when {needsPeople && a.granted(READ_CONTACTS)->ContactsContract.CommonDataKinds.Phone.CONTENT_URI;page=="Recents" && a.granted(READ_CALL_LOG)->Calls.CONTENT_URI;else->null}
    DisposableEffect(uri){val o=object:ContentObserver(Handler(Looper.getMainLooper())){override fun onChange(self:Boolean){a.rev++}}
        if(uri!=null)runCatching{a.contentResolver.registerContentObserver(uri,true,o)}
        onDispose{if(uri!=null)runCatching{a.contentResolver.unregisterContentObserver(o)}}}
    LaunchedEffect(page,changes){
        if(needsPeople){list=withContext(Dispatchers.IO){runCatching{a.app.book.people()}.getOrDefault(emptyList())}}
        if(page=="Recents")log=withContext(Dispatchers.IO){runCatching{a.app.book.history()}.getOrDefault(emptyList())}
    }
    BackHandler(enabled=!tabsPage || searchOn || select || page!="Keypad"){
        when{select->{select=false;marked.clear()};searchOn->{searchOn=false;search=""};!tabsPage && page !in listOf("Settings","Voicemail") ->a.page="Settings";else->a.page="Keypad"}
    }
    val snack=remember{SnackbarHostState()}
    LaunchedEffect(a.notice){if(a.notice.isNotBlank()){val msg=a.notice;a.notice="";snack.showSnackbar(msg)}}
    Scaffold(containerColor=MaterialTheme.colorScheme.background,snackbarHost={SnackbarHost(snack)},bottomBar={
        if(tabsPage)NavigationBar(containerColor=MaterialTheme.colorScheme.background,tonalElevation=0.dp,windowInsets=WindowInsets.navigationBars){
            tabs.forEach{(n,i)->NavigationBarItem(page==n,{a.page=n},{Glyph(i,null,size=22)},label={Text(n,fontSize=11.sp)},colors=NavigationBarItemDefaults.colors(selectedIconColor=Blue,selectedTextColor=Blue,indicatorColor=Color.Transparent))}
        }
    }) {inner-> Column(Modifier.fillMaxSize().padding(inner).padding(horizontal=20.dp)){
        Row(Modifier.fillMaxWidth().height(if(page=="Keypad")52.dp else 66.dp),verticalAlignment=Alignment.CenterVertically){
            if(!tabsPage)IconAction(R.drawable.i_back,"Back"){a.page=if(page in listOf("Settings","Voicemail"))"Keypad" else "Settings"}
            if(page!="Keypad")Text(page,Modifier.weight(1f),fontSize=if(tabsPage)32.sp else 25.sp,fontWeight=FontWeight.Bold,maxLines=2,lineHeight=27.sp)
            else Spacer(Modifier.weight(1f))
            if(page in setOf("Contacts","Keypad","Favorites"))IconAction(R.drawable.i_plus,"Add contact"){a.addContact(if(page=="Keypad")a.dial else "")}
            if(page=="Recents")IconAction(R.drawable.i_search,"Search call history"){searchOn=!searchOn;if(!searchOn)search=""}
            Box{IconAction(R.drawable.i_more,"More options"){menu=true};DropdownMenu(menu,{menu=false}){
                fun go(n:String){a.page=n;menu=false}
                if(page=="Keypad")listOf("Paste number" to {a.paste()},"Copy number" to {a.copy(a.dial)},"Add pause" to {a.appendDigits(",")},"Add wait" to {a.appendDigits(";")},"Video call" to {a.call(a.dial,true)}).forEach{(n,f)->DropdownMenuItem({Text(n)},{menu=false;f()})}
                if(page=="Recents"){DropdownMenuItem({Text(if(select)"Done selecting" else "Select entries")},{menu=false;select=!select;marked.clear()})
                    DropdownMenuItem({Text("Clear call history")},{menu=false;val ids=log.map{it.id};confirm="Remove all ${ids.size} call entries?" to {a.job{"Removed ${a.app.book.deleteHistory(ids)} entries"}}})}
                listOf("Voicemail","Settings").forEach{n->DropdownMenuItem({Text(n)},{go(n)})}
            }}
        }
        if(a.app.calls.entries.isNotEmpty())RowAction("Return to call",icon=R.drawable.i_call){a.open(Intent(a,CallActivity::class.java))}
        when(page){
            "Keypad"->KeypadPage(a,list){look=it}
            "Contacts","Favorites"->{
                if(!a.granted(READ_CONTACTS))AccessCard("Show phone contacts","Use the contacts already on this Galaxy, including Samsung Contacts."){a.allow(READ_CONTACTS)}
                else if(page=="Contacts"){
                    SearchBox(search,{search=it},"Search contacts")
                    val rows=list.filter{matchPerson(it.name,it.number,search)}.distinctBy{it.id}
                    if(rows.isEmpty())EmptyLabel(if(search.isBlank())"No contacts with phone numbers" else "No matching contacts")
                    LazyColumn {var initial="";rows.forEach{p->val first=p.name.take(1).uppercase();if(first!=initial){initial=first;item{Section(first)}};item(key=p.id){PersonLine(p){look=p}}}}
                }else{val fav=list.filter{it.favorite}.distinctBy{it.id}
                    if(fav.isEmpty())AccessCard("No favorites yet","Open a contact and choose Add to favorites."){a.page="Contacts"}
                    LazyVerticalGrid(GridCells.Fixed(2),horizontalArrangement=Arrangement.spacedBy(10.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                        items(fav,key={it.id}){p->Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceContainer).clickable{look=p}.padding(16.dp),horizontalAlignment=Alignment.CenterHorizontally){Photo(p.photo,p.name,63);Spacer(Modifier.height(9.dp));Text(p.name,maxLines=1,overflow=TextOverflow.Ellipsis)}}
                    }
                }
            }
            "Recents"->{
                if(!a.granted(READ_CALL_LOG))AccessCard("Show recent calls","Read call history from Android on this phone."){a.allow(READ_CALL_LOG)}
                else{
                    if(searchOn)SearchBox(search,{search=it},"Search calls")
                    var filter by rememberSaveable{mutableStateOf("All")}
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){listOf("All","Missed","Incoming","Outgoing","Rejected","Voicemail").forEach{n->
                        FilterChip(filter==n,{filter=n},label={Text(n)},shape=CircleShape)
                    }}
                    if(select && marked.isNotEmpty())TextButton(onClick={val ids=marked.toList();confirm="Delete ${ids.size} selected entries?" to {a.job{"Removed ${a.app.book.deleteHistory(ids)} entries"};marked.clear();select=false}}){Text("Delete selected (${marked.size})")}
                    val groups=log.filter{(filter=="All" || kindLabel(it.kind)==filter) && (search.isBlank() || matchPerson(it.caller,it.number,search))}.groupBy{it.group}.values.toList()
                    if(groups.isEmpty())EmptyLabel("No calls match this view")
                    LazyColumn{items(groups,key={it.first().id}){g->
                        val e=g.first();val go={if(select){if(marked.containsAll(g.map{it.id}))marked.removeAll(g.map{it.id}.toSet())else g.forEach{if(it.id !in marked)marked.add(it.id)}}else history=g}
                        val threshold=with(LocalDensity.current){80.dp.toPx()}
                        val swipe=if(a.app.book.prefs.getBoolean("swipeHistory",true) && e.number.isNotEmpty() && !select)Modifier.pointerInput(e.id){var delta=0f
                            detectHorizontalDragGestures(onDragStart={delta=0f},onDragEnd={if(delta>threshold)a.call(e.number) else if(delta < -threshold)a.sms(e.number)}){change,dx->delta+=dx;change.consume()}
                        }else Modifier
                        Row(Modifier.fillMaxWidth().then(swipe).clickable{go()}.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically){
                            if(select)Checkbox(e.id in marked,{go()}) else Photo(null,e.name,42)
                            Column(Modifier.weight(1f).padding(horizontal=11.dp)){Text(e.caller+(if(g.size>1)" (${g.size})" else ""),fontWeight=FontWeight.Medium,maxLines=1,overflow=TextOverflow.Ellipsis,color=if(e.kind==Calls.MISSED_TYPE) Red else MaterialTheme.colorScheme.onSurface)
                                Text(kindLabel(e.kind)+(if(e.duration>0)" · "+elapsedLabel(e.duration) else "")+(if(e.video)" · Video" else ""),fontSize=13.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)}
                            Text(android.text.format.DateUtils.getRelativeTimeSpanString(e.date).toString(),fontSize=11.sp,maxLines=1)
                        }
                    }}
                }
            }
            else->PreferencesPage(a,page)
        }
    }}
    look?.let{person->val numbers=list.filter{it.id==person.id}.distinctBy{it.number};val opts=buildList<Pair<String,()->Unit>>{
        numbers.forEach{p->add("Call "+p.label+" · "+p.number to {a.call(p.number)});add("Video call "+p.number to {a.call(p.number,true)})}
        add("Send message" to {a.sms(person.number)});add("Copy number" to {a.copy(person.number)})
        add((if(person.favorite)"Remove from favorites" else "Add to favorites") to {a.allow(WRITE_CONTACTS){a.job{a.app.book.favorite(person);"Favorites updated"}}})
        add("Open contact card" to {a.open(Intent(Intent.ACTION_VIEW,ContactsContract.Contacts.getLookupUri(person.id,person.lookup)))})
        add("Use a video calling app" to {a.externalVideo(person.id)})
    };Options(person.name,opts){look=null}}
    history?.let{group->HistoryDetail(a,group,{history=null},{title,action->history=null;confirm=title to action})}
    confirm?.let{p->Confirm("Call history",p.first,{confirm=null},p.second)}
    if(a.carrierResponse.isNotEmpty())AlertDialog(onDismissRequest={a.carrierResponse=""},title={Text("Carrier response")},text={Text(a.carrierResponse)},confirmButton={TextButton(onClick={a.carrierResponse=""}){Text("Done")}})
    a.pending?.let{(n,video)->Options("Select calling SIM",a.lines().map{line->line.label to {a.place(n,video,line)}}){a.pending=null}}
}
@Composable fun SearchBox(s:String,set:(String)->Unit,hint:String){OutlinedTextField(s,set,Modifier.fillMaxWidth().padding(bottom=8.dp),placeholder={Text(hint)},leadingIcon={Glyph(R.drawable.i_search,null,size=20)},singleLine=true,shape=RoundedCornerShape(18.dp))}
@Composable fun EmptyLabel(s:String){Text(s,Modifier.padding(vertical=24.dp),color=MaterialTheme.colorScheme.onSurfaceVariant)}
@Composable fun AccessCard(title:String,sub:String,action:()->Unit){Surface(shape=RoundedCornerShape(17.dp),color=MaterialTheme.colorScheme.surfaceContainer){RowAction(title,sub,action=action)}}
@Composable fun PersonLine(p:PersonRow,click:()->Unit){Row(Modifier.fillMaxWidth().clickable(onClick=click).padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically){Photo(p.photo,p.name,44);Text(p.name,Modifier.padding(start=13.dp),fontWeight=FontWeight.Medium)}}
@OptIn(ExperimentalFoundationApi::class)
@Composable fun KeypadPage(a:MainActivity,people:List<PersonRow>,pick:(PersonRow)->Unit){
    var menu by remember{mutableStateOf(false)}
    BoxWithConstraints(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
        val diameter=(maxHeight*.119f).coerceIn(44.dp,86.dp)
        Column(Modifier.widthIn(max=405.dp).fillMaxHeight().fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally){
            Spacer(Modifier.weight(.55f))
            Text(a.dial.ifEmpty{"Enter number"},Modifier.combinedClickable(onClick={},onLongClick={menu=true}).padding(horizontal=2.dp),fontSize=if(a.dial.length>16)24.sp else 33.sp,fontWeight=FontWeight.Medium,maxLines=2,textAlign=TextAlign.Center,color=if(a.dial.isEmpty())MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
            if(menu)Options("Phone number",listOf("Copy" to {a.copy(a.dial)},"Paste" to {a.paste()},"Add to contacts" to {a.addContact(a.dial)})){menu=false}
            val matches=if(a.dial.isEmpty()) emptyList() else people.filter{matchPerson(it.name,it.number,a.dial)}.take(3)
            Row(Modifier.fillMaxWidth().height(43.dp).horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp,Alignment.CenterHorizontally)){matches.forEach{p->TextButton(onClick={pick(p)}){Text(p.name,maxLines=1)}}}
            Spacer(Modifier.weight(.35f))
            listOf("123","456","789","*0#").forEach{row->
                Row(Modifier.fillMaxWidth().padding(vertical=4.dp),horizontalArrangement=Arrangement.SpaceEvenly){row.forEach{ch->
                    Column(Modifier.size(diameter).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer).combinedClickable(onClick={a.appendDigits(ch.toString());a.keyTone(ch)},onLongClick={
                        when(ch){'0'->a.appendDigits("+");'1'->a.voicemail();in '2'..'9'->{val n=a.app.book.prefs.getString("speed/"+ch,null);if(n.isNullOrBlank()){a.page="Speed dial";a.notice="Assign a number to key $ch"}else a.call(n)};else->a.appendDigits(ch.toString())}
                    }),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center){
                        Text(ch.toString(),fontSize=(diameter.value*.44f).sp,lineHeight=(diameter.value*.46f).sp)
                        val letters=when(ch){'0'->"+";in '2'..'9'->keyLetters[ch.digitToInt()];else->""}
                        if(letters.isNotEmpty())Text(letters,fontSize=10.sp,fontWeight=FontWeight.SemiBold,letterSpacing=.9.sp,lineHeight=12.sp)
                    }
                }}
            }
            Row(Modifier.fillMaxWidth().padding(top=7.dp),horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically){
                Box(Modifier.size(diameter),contentAlignment=Alignment.Center){if(a.dial.isNotEmpty())IconAction(R.drawable.i_video,"Video call"){a.call(a.dial,true)}}
                Box(Modifier.size(diameter).clip(CircleShape).background(Green).clickable{a.call(a.dial)},contentAlignment=Alignment.Center){Glyph(R.drawable.i_call,"Call",Color.White,32)}
                Box(Modifier.size(diameter).combinedClickable(onClick={a.deleteDigit()},onLongClick={a.dial=""}),contentAlignment=Alignment.Center){Glyph(R.drawable.i_erase,"Delete digit",size=24)}
            }
            Spacer(Modifier.weight(.35f))
        }
    }
}
@Composable fun HistoryDetail(a:MainActivity,g:List<Recent>,close:()->Unit,confirm:(String,()->Unit)->Unit){
    val e=g.first();val n=e.number.takeIf{e.presentation==TelecomManager.PRESENTATION_ALLOWED}.orEmpty();val sims=remember{a.lines()}
    AlertDialog(onDismissRequest=close,title={Text(e.caller)},text={Column(Modifier.verticalScroll(rememberScrollState())){
        if(n.isNotEmpty()){Text(n);Row{IconAction(R.drawable.i_call,"Call back"){close();a.call(n)};TextButton(onClick={a.sms(n)}){Text("Text")};IconAction(R.drawable.i_video,"Video call"){close();a.call(n,true)};TextButton(onClick={a.copy(n)}){Text("Copy")}}
            RowAction("Block number"){confirm("Block $n?"){a.job{a.app.book.block(n);"Number blocked"}}}
            RowAction("Recordings for this number"){a.historyNumber=n;a.page="Recordings";close()}}
        Section("Call details");Text("Total duration · "+elapsedLabel(g.sumOf{it.duration}))
        g.forEach{r->val sim=sims.find{it.handle.id==r.sim}?.label.orEmpty()
            RowAction(kindLabel(r.kind)+" · "+DateFormat.getDateTimeInstance(DateFormat.MEDIUM,DateFormat.SHORT).format(Date(r.date)),elapsedLabel(r.duration)+(if(sim.isNotBlank())" · $sim" else "")){
                confirm("Delete this call entry?"){a.job{"Removed ${a.app.book.deleteHistory(listOf(r.id))} entry"}}
            }}
    }},confirmButton={TextButton(onClick=close){Text("Done")}})
}
