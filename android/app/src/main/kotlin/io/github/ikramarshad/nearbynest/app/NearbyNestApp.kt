package io.github.ikramarshad.nearbynest.app

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import java.util.concurrent.Executors

class NearbyNestApp : Application() {
    lateinit var nest: Nest
        private set

    override fun onCreate() {
        super.onCreate()
        nest = Nest(this)
        Notifications.createChannels(this)
        // Key generation and the server start off the main thread; the UI waits on nest.started.
        Executors.newSingleThreadExecutor().execute {
            nest.start()
            android.os.Handler(mainLooper).post {
                ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) = nest.setForeground(true)
                    override fun onStop(owner: LifecycleOwner) = nest.setForeground(false)
                })
            }
        }
    }
}

val android.content.Context.nest: Nest get() = (applicationContext as NearbyNestApp).nest
