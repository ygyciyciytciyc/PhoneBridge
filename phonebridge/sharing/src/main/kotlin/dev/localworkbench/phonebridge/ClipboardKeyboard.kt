package dev.localworkbench.phonebridge

import android.content.Context
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import kotlin.math.roundToInt

/** Only editor commands reach the current InputConnection. Clipboard sync uses ClipboardManager independently. */
class ClipboardKeyboard:InputMethodService(){
    private val app get()=application as SharingApplication
    private lateinit var layout:LinearLayout
    private var upper=false
    private var symbols=false
    private var numeric=false
    private var action=EditorInfo.IME_ACTION_NONE
    private fun dp(n:Int)=(n*resources.displayMetrics.density).roundToInt()
    override fun onCreate(){super.onCreate();app.personal.clip.keyboardChanged()}
    override fun onStartInput(attribute:EditorInfo?,restarting:Boolean){
        super.onStartInput(attribute,restarting)
        val type=attribute?.inputType ?:0
        numeric=(type and InputType.TYPE_MASK_CLASS) in setOf(InputType.TYPE_CLASS_NUMBER,InputType.TYPE_CLASS_DATETIME,InputType.TYPE_CLASS_PHONE)
        action=(attribute?.imeOptions ?:0) and EditorInfo.IME_MASK_ACTION
        upper=false;symbols=false
        if(::layout.isInitialized)render()
        app.personal.clip.keyboardChanged()
    }
    override fun onCreateInputView():View {
        layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(2),dp(3),dp(2),dp(4));setBackgroundColor(0xff20242b.toInt())}
        render();return layout
    }
    override fun onEvaluateFullscreenMode()=false
    override fun onDestroy(){super.onDestroy();app.personal.clip.keyboardChanged()}
    private fun render(){
        layout.removeAllViews()
        val rows=if(numeric)listOf("123","456","789","-0.") else if(symbols) listOf("1234567890","@#\u0024%&*-+()","!?/:'\";=_") else listOf("qwertyuiop","asdfghjkl","zxcvbnm")
        for(chars in rows){
            val row=row()
            for(c in chars){
                val value=if(upper && !symbols)c.uppercase() else c.toString()
                key(row,value) {currentInputConnection?.commitText(value,1);if(upper && !symbols){upper=false;render()}}
            }
        }
        val row=row()
        if(!numeric){
            key(row,"⇧",description="Shift"){upper=!upper;render()}
            key(row,if(symbols)"ABC" else "?123"){symbols=!symbols;render()}
            key(row,","){currentInputConnection?.commitText(",",1)}
        }
        key(row,"🌐",description="Switch keyboard"){(getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()}
        if(!numeric)key(row,"Space",3f){currentInputConnection?.commitText(" ",1)}
        if(!numeric)key(row,"."){currentInputConnection?.commitText(".",1)}
        key(row,"⌫",description="Backspace"){sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)}
        val label=when(action){EditorInfo.IME_ACTION_SEARCH->"Search";EditorInfo.IME_ACTION_NEXT->"Next";EditorInfo.IME_ACTION_DONE->"Done";EditorInfo.IME_ACTION_SEND->"Send";EditorInfo.IME_ACTION_GO->"Go";else->"Enter"}
        key(row,label,1.5f){if(!sendDefaultEditorAction(true))sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)}
    }
    private fun row()=LinearLayout(this).also {layout.addView(it,LinearLayout.LayoutParams(-1,dp(48)))}
    private fun key(row:LinearLayout,value:String,weight:Float=1f,description:String=value,press:()->Unit) {
        val key=Button(this).apply {
            text=value;contentDescription=description;isAllCaps=false;setPadding(0,0,0,0);minWidth=0;minimumWidth=0
            textSize=if(value.length>2)13f else 18f;typeface=Typeface.DEFAULT;setOnClickListener{press()}
        }
        row.addView(key,LinearLayout.LayoutParams(0,-1,weight))
    }
}
