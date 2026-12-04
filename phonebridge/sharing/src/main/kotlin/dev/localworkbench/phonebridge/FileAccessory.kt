package dev.localworkbench.phonebridge

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A loopback socket per pinned HTTPS stream, multiplexed over one AOA bulk endpoint. */
class FileAccessory(private val app: SharingApplication) {
    val port = MutableStateFlow(0)
    private val usb get() = app.getSystemService(UsbManager::class.java)
    private val permission = app.packageName + ".USB_FILE_PERMISSION"
    private val channels = ConcurrentHashMap<Int,Socket>()
    private var listener: ServerSocket? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var monitoring = false
    private var generation = 0
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_ACCESSORY_DETACHED) close()
            else if (intent.action == permission) {
                if (accessory()?.let(usb::hasPermission) == true) connect()
                else app.notice.value = "USB permission was declined."
            }
        }
    }
    private fun accessory() = usb.accessoryList?.firstOrNull { it.manufacturer=="PhoneBridge" && it.model=="File transfer" }
    fun connect() {
        if (!app.prefs.value.enhancedFiles || port.value != 0) return
        val accessory = accessory() ?: run { app.notice.value="Choose Connect USB cable on the desktop first.";return }
        if (!monitoring) {
            app.registerReceiver(receiver, IntentFilter(permission).apply { addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED) }, Context.RECEIVER_NOT_EXPORTED)
            monitoring=true
        }
        if (!usb.hasPermission(accessory)) {
            val result=PendingIntent.getBroadcast(app,0,Intent(permission).setPackage(app.packageName),PendingIntent.FLAG_IMMUTABLE)
            usb.requestPermission(accessory,result)
            return
        }
        val fd=usb.openAccessory(accessory) ?: run {app.notice.value="Cannot open USB accessory.";return}
        descriptor=fd
        val session=++generation
        val server=ServerSocket(0,12,InetAddress.getByName("127.0.0.1"))
        listener=server;port.value=server.localPort
        val output=FileOutputStream(fd.fileDescriptor)
        val input=FileInputStream(fd.fileDescriptor)
        fun frame(kind:Int, id:Int, data:ByteArray=byteArrayOf(), size:Int=0) {
            val bytes=ByteBuffer.allocate(9+size+if((9+size)%8==0)1 else 0).put(kind.toByte()).putInt(id).putInt(size).put(data,0,size).array()
            synchronized(output){output.write(bytes)}
        }
        app.scope.launch(Dispatchers.IO) {
            val ids=AtomicInteger()
            try {
                while(!server.isClosed){
                    val socket=server.accept()
                    if(channels.size>=12){socket.close();continue}
                    val id=ids.incrementAndGet()
                    channels[id]=socket
                    launch {
                        try {
                            frame(1,id)
                            val buffer=ByteArray(16000)
                            while(true){val n=socket.getInputStream().read(buffer);if(n<0)break;frame(2,id,buffer,n)}
                        } catch (_:IOException) {
                        } finally {channels.remove(id,socket);socket.close();runCatching{frame(3,id)}}
                    }
                }
            } catch (_:IOException) { }
        }
        app.scope.launch(Dispatchers.IO) {
            try {
                val stream=DataInputStream(BufferedInputStream(input,32768))
                val payload=ByteArray(16000)
                while(true){
                    val kind=stream.readUnsignedByte()
                    val id=stream.readInt()
                    val size=stream.readInt()
                    require(size in 0..payload.size)
                    stream.readFully(payload,0,size)
                    if((size+9)%8==0)stream.readUnsignedByte()
                    val socket=channels[id] ?: continue
                    if(kind==2)runCatching{socket.getOutputStream().write(payload,0,size)}
                    else if(kind==3)runCatching{socket.shutdownOutput()} else error("Invalid USB frame")
                }
            } catch (e:Exception) {
                android.util.Log.i("PhoneBridgeFiles","USB cable closed: "+e.javaClass.simpleName)
            } finally {withContext(Dispatchers.Main){if(generation==session)close()}}
        }
    }
    fun close() {
        generation++
        port.value=0
        runCatching{listener?.close()};listener=null
        channels.values.forEach{runCatching{it.close()}};channels.clear()
        runCatching{descriptor?.close()};descriptor=null
        if(monitoring){app.unregisterReceiver(receiver);monitoring=false}
    }
}
