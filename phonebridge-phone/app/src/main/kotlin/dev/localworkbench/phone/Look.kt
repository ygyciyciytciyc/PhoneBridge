package dev.localworkbench.phone

import androidx.core.net.toUri

import android.util.Size
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val Blue=Color(0xff087aff);val Green=Color(0xff0ab956);val Red=Color(0xffef454c)
@Composable fun PhoneTheme(content:@Composable ()->Unit){
    val prefs=(LocalContext.current.applicationContext as PhoneApp).book.prefs
    var style by remember{mutableStateOf(prefs.getString("theme","System"))}
    DisposableEffect(prefs){
        val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener{_,key->if(key=="theme")style=prefs.getString("theme","System")}
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    }
    val dark=when(style){"Light"->false;"Dark"->true;else->isSystemInDarkTheme()}
    val scheme=if(dark) darkColorScheme(primary=Color(0xff81b5ff),surface=Color(0xff15171c),background=Color(0xff111318),surfaceContainer=Color(0xff252830))
    else lightColorScheme(primary=Color(0xff075fd9),background=Color(0xfffafafd),surface=Color(0xfffafafd),surfaceContainer=Color(0xffededef),onSurface=Color(0xff131418),onSurfaceVariant=Color(0xff5d606b))
    MaterialTheme(colorScheme=scheme){content()}
}
@Composable fun Glyph(icon:Int,label:String?,color:Color=LocalContentColor.current,size:Int=24){Icon(painterResource(icon),label,Modifier.size(size.dp),tint=color)}
@Composable fun IconAction(icon:Int,label:String,action:()->Unit){IconButton(onClick=action){Glyph(icon,label)}}
@Composable fun Photo(uri:String?,name:String,size:Int=48){
    val ctx=LocalContext.current
    val image by produceState<ImageBitmap?>(null,uri,size){value=if(uri.isNullOrEmpty())null else withContext(Dispatchers.IO){runCatching{ctx.contentResolver.loadThumbnail(uri.toUri(),Size(size*3,size*3),null).asImageBitmap()}.getOrNull()}}
    Box(Modifier.size(size.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer),contentAlignment=Alignment.Center){
        if(image!=null)Image(image!!,null,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
        else {val initials=name.trim().split(Regex("\\s+")).take(2).mapNotNull{it.firstOrNull()?.takeIf(Char::isLetter)}.joinToString("").uppercase()
            if(initials.isEmpty())Glyph(R.drawable.i_person,null,MaterialTheme.colorScheme.onSurfaceVariant,size/2) else Text(initials,fontSize=(size*.34).sp,color=MaterialTheme.colorScheme.onSurfaceVariant)}
    }
}
@Composable fun RowAction(title:String,sub:String="",icon:Int?=null,enabled:Boolean=true,action:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=54.dp).clickable(enabled=enabled,onClick=action).padding(vertical=9.dp,horizontal=6.dp),verticalAlignment=Alignment.CenterVertically){
        if(icon!=null){Glyph(icon,null,MaterialTheme.colorScheme.primary,22);Spacer(Modifier.width(14.dp))}
        Column(Modifier.weight(1f)){Text(title,fontSize=16.sp,color=if(enabled)MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            if(sub.isNotEmpty())Text(sub,fontSize=13.sp,lineHeight=17.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)}
    }
}
@Composable fun Section(title:String){Text(title,Modifier.padding(top=19.dp,bottom=7.dp),fontWeight=FontWeight.SemiBold,fontSize=17.sp,color=MaterialTheme.colorScheme.primary)}
@Composable fun Prompt(title:String,initial:String="",label:String="",onClose:()->Unit,onSave:(String)->Unit){
    var value by remember(title,initial){mutableStateOf(initial)}
    AlertDialog(onDismissRequest=onClose,title={Text(title)},text={OutlinedTextField(value,{value=it},label={Text(label)},modifier=Modifier.fillMaxWidth())},
        confirmButton={TextButton(onClick={onSave(value);onClose()}){Text("Save")}},dismissButton={TextButton(onClick=onClose){Text("Cancel")}})
}
@Composable fun Confirm(title:String,text:String,close:()->Unit,run:()->Unit){AlertDialog(onDismissRequest=close,title={Text(title)},text={Text(text)},confirmButton={TextButton(onClick={run();close()}){Text("Confirm",color=Red)}},dismissButton={TextButton(onClick=close){Text("Cancel")}})}
@Composable fun Options(title:String,items:List<Pair<String,()->Unit>>,close:()->Unit){AlertDialog(onDismissRequest=close,title={Text(title)},text={Column(Modifier.verticalScroll(rememberScrollState())){items.forEach{(n,f)->RowAction(n){close();f()}}}},confirmButton={TextButton(onClick=close){Text("Close")}})}
