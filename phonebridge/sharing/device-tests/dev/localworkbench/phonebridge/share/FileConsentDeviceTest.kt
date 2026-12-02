package dev.localworkbench.phonebridge.share
import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.localworkbench.phonebridge.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class) class FileConsentDeviceTest {
    /** No transport, file or cellular request. Prompt actions are scoped to one transfer and nonce. */
    @Test fun verifyMobileChoicesWithoutSendingAnything(){
        val a=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SharingApplication
        val before=runBlocking{a.loadedPrefs()};val n=a.getSystemService(ConnectivityManager::class.java).activeNetwork
        assumeTrue(before.internetFileHandoff && before.mobileFiles==MobileFiles.ASK && n!=null && !a.personalCallInProgress && !a.sharing.fileRadioInUse)
        val policy=a.fileNetworks;val mock=InternetPath(n!!,LocationNetwork.CELLULAR,true)
        runBlocking{withTimeout(20_000){try{
            suspend fun pick(id:String,value:String)=supervisorScope{
                val job=async{runCatching{policy.permit(id,"Test phone",mock,false)}}
                val q=policy.prompt.first{it?.id==id}!!
                withContext(Dispatchers.Main){policy.respond(id,"wrong",value);check(!job.isCompleted);policy.respond(id,q.challenge,value)}
                job.await()
            }
            assertTrue(pick("one","once").getOrThrow());assertEquals(MobileFiles.ASK,a.prefs.value.mobileFiles)
            assertTrue(policy.permit("one","Test phone",mock,true))
            assertTrue(pick("two","abort").exceptionOrNull() is FileConsentException)
            assertTrue(pick("three","always").getOrThrow());a.prefs.first{it.mobileFiles==MobileFiles.ALWAYS}
            assertTrue(policy.permit("four","Test phone",mock,false))
            a.settings.edit{it.copy(mobileFiles=MobileFiles.BLOCK)};a.prefs.first{it.mobileFiles==MobileFiles.BLOCK}
            assertTrue(runCatching{policy.permit("five","Test phone",mock,true)}.exceptionOrNull() is FileConsentException)
        }finally{a.settings.edit{it.copy(mobileFiles=before.mobileFiles)};a.prefs.first{it.mobileFiles==before.mobileFiles}}}}
    }
}
