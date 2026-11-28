package app.katmobile

import android.app.Application

/** Installs the persistent debug log and an uncaught-exception hook before UI starts. */
class KatApp:Application(){
    override fun onCreate(){
        super.onCreate()
        DebugLog.init(this)
        val previous=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler{thread,error->
            runCatching{DebugLog.crash("Crash","Uncaught on ${thread.name}",error)}
            previous?.uncaughtException(thread,error)?:run{
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
        val core=if(NativeDecoder.available)"KAT core OK (${NativeDecoder.protocols.size} protocols)"
        else"KAT core UNAVAILABLE: ${NativeDecoder.loadProblem}"
        DebugLog.info("App","KAT Mobile ${BuildConfig.VERSION_NAME} start · $core")
        if(!NativeDecoder.available)DebugLog.error("Core",NativeDecoder.loadProblem.ifBlank{"native library failed to load"})
    }
}
