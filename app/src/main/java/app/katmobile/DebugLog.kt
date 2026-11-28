package app.katmobile

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class DebugLevel { INFO, WARN, ERROR, CRASH }

data class DebugEntry(
    val time:Long=System.currentTimeMillis(),
    val level:DebugLevel=DebugLevel.INFO,
    val tag:String="",
    val message:String=""
) {
    fun line():String {
        val stamp=SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",Locale.US).format(Date(time))
        return "$stamp [${level.name}] [$tag] $message"
    }
}

/**
 * Persistent debug log: logcat tag [LOGCAT_TAG], in-memory list, private file + external
 * app files (adb pullable). Crash / radio errors include stack traces.
 */
object DebugLog {
    const val LOGCAT_TAG="KATMobile"
    private const val FILE_NAME="kat-debug.log"
    private const val MAX_MEMORY=500
    private const val MAX_FILE_BYTES=512*1024
    val entries=MutableStateFlow<List<DebugEntry>>(emptyList())
    /** Absolute path of the external copy (for Settings / docs), or private if external missing. */
    val pathHint=MutableStateFlow("")
    private val lock=Any()
    private var privateFile:File?=null
    private var externalFile:File?=null
    private val io=Executors.newSingleThreadExecutor{r->Thread(r,"kat-debug-log").apply{isDaemon=true}}

    fun init(context:Context){
        synchronized(lock){
            if(privateFile!=null)return
            val app=context.applicationContext
            privateFile=File(app.filesDir,FILE_NAME)
            externalFile=app.getExternalFilesDir(null)?.let{File(it,FILE_NAME)}
            val seed=externalFile?.takeIf{it.exists()}?:privateFile!!
            entries.value=readTail(seed,MAX_MEMORY)
            pathHint.value=(externalFile?:privateFile)?.absolutePath.orEmpty()
        }
        info("App","Debug log ready · private=${privateFile?.absolutePath} · external=${externalFile?.absolutePath}")
        info("App","adb logcat -s KATMobile:* *:E · adb pull \"${externalPath()}\"")
    }

    fun info(tag:String,message:String)=append(DebugLevel.INFO,tag,message)
    fun warn(tag:String,message:String)=append(DebugLevel.WARN,tag,message)
    fun error(tag:String,message:String,error:Throwable?=null)=append(DebugLevel.ERROR,tag,message,error)
    fun crash(tag:String,message:String,error:Throwable?=null)=append(DebugLevel.CRASH,tag,message,error,flushNow=true)

    fun clear(){
        synchronized(lock){
            entries.value=emptyList()
            runCatching{privateFile?.writeText("")}
            runCatching{externalFile?.writeText("")}
        }
        info("Debug","Log cleared")
    }

    fun text():String=synchronized(lock){
        val prefer=externalFile?.takeIf{it.exists()&&it.length()>0}?:privateFile
        val onDisk=prefer?.takeIf{it.exists()}?.readText().orEmpty()
        if(onDisk.isNotBlank())onDisk else entries.value.joinToString("\n"){it.line()}
    }

    fun logFile():File?=externalFile?.takeIf{it.exists()}?:privateFile
    fun externalPath():String=externalFile?.absolutePath?:privateFile?.absolutePath.orEmpty()

    private fun append(level:DebugLevel,tag:String,message:String,error:Throwable?=null,flushNow:Boolean=false){
        val body=if(error==null)message else {
            val stack=error.stackTraceToString().lineSequence().take(40).joinToString("\n")
            if(message.isBlank())stack else "$message\n$stack"
        }.take(8_000)
        val entry=DebugEntry(level=level,tag=tag.take(32),message=body)
        val line=entry.line()
        synchronized(lock){entries.value=(entries.value+entry).takeLast(MAX_MEMORY)}
        // Always mirror to logcat so we can `adb logcat -s KATMobile:* *:E` without the phone UI.
        val logLine="[$tag] $body"
        when(level){
            DebugLevel.INFO->Log.i(LOGCAT_TAG,logLine)
            DebugLevel.WARN->Log.w(LOGCAT_TAG,logLine)
            DebugLevel.ERROR->if(error!=null)Log.e(LOGCAT_TAG,logLine,error)else Log.e(LOGCAT_TAG,logLine)
            DebugLevel.CRASH->if(error!=null)Log.e(LOGCAT_TAG,"CRASH $logLine",error)else Log.e(LOGCAT_TAG,"CRASH $logLine")
        }
        val write={
            try{
                listOfNotNull(privateFile,externalFile).forEach{target->
                    target.parentFile?.mkdirs()
                    target.appendText(line+"\n")
                    if(target.length()>MAX_FILE_BYTES)trimFile(target)
                }
                pathHint.value=externalPath()
            }catch(_:Exception){/* never crash the app for logging */}
        }
        if(flushNow)synchronized(lock,write) else io.execute{synchronized(lock,write)}
    }

    private fun trimFile(target:File){
        val keep=target.readLines().takeLast(MAX_MEMORY*2)
        target.writeText(keep.joinToString("\n",postfix="\n"))
    }

    private fun readTail(target:File,limit:Int):List<DebugEntry>{
        if(!target.exists())return emptyList()
        return runCatching{target.readLines().takeLast(limit).mapNotNull(::parseLine)}.getOrDefault(emptyList())
    }

    private fun parseLine(line:String):DebugEntry?{
        val match=Regex("""^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) \[(\w+)] \[([^\]]+)] (.*)$""",RegexOption.DOT_MATCHES_ALL).matchEntire(line)?:return DebugEntry(message=line)
        val time=runCatching{SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",Locale.US).parse(match.groupValues[1])?.time}.getOrNull()?:System.currentTimeMillis()
        val level=runCatching{DebugLevel.valueOf(match.groupValues[2])}.getOrDefault(DebugLevel.INFO)
        return DebugEntry(time=time,level=level,tag=match.groupValues[3],message=match.groupValues[4])
    }
}
