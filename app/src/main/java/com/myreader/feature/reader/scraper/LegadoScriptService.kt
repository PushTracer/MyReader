package com.myreader.feature.reader.scraper

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The isolated service has no application permissions or access to the book repository. */
class LegadoScriptService : Service() {
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val channel = Messenger(Handler(Looper.getMainLooper()) { message ->
        val data = message.data
        val deadline = watchdog.schedule({ Process.killProcess(Process.myPid()) }, 1_500, TimeUnit.MILLISECONDS)
        try {
            val result = LegadoJavaScript.evaluateIsolated(
                data.getString("script").orEmpty(), data.getString("result").orEmpty(),
                data.getString("url").orEmpty(), data.getString("key").orEmpty(), data.getInt("page", 1)
            )
            runCatching {
                message.replyTo.send(Message.obtain().apply {
                    arg1 = message.arg1
                    this.data = Bundle().apply { putStringArrayList("values", ArrayList(result)) }
                })
            }
        } finally {
            deadline.cancel(false)
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = channel.binder

    override fun onDestroy() {
        watchdog.shutdownNow()
        super.onDestroy()
    }
}

internal class LegadoScriptClient(private val context: android.app.Application) {
    private data class Reply(val id: Int, val done: CountDownLatch = CountDownLatch(1)) {
        @Volatile var values: List<String> = emptyList()
    }

    private class Binding : ServiceConnection {
        @Volatile var remote: Messenger? = null
        val ready = CountDownLatch(1)

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            remote = Messenger(service)
            ready.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) { remote = null }
        override fun onBindingDied(name: ComponentName) { remote = null; ready.countDown() }
        override fun onNullBinding(name: ComponentName) { ready.countDown() }
    }

    private var binding: Binding? = null
    @Volatile private var pending: Reply? = null
    private var nextId = 0
    private val replies by lazy {
        val thread = HandlerThread("LegadoScriptReplies").apply { start() }
        Messenger(Handler(thread.looper) { message ->
            pending?.takeIf { it.id == message.arg1 }?.let {
                it.values = message.data.getStringArrayList("values").orEmpty()
                it.done.countDown()
            }
            true
        })
    }

    @Synchronized
    fun evaluate(script: String, input: String, baseUrl: String, key: String, page: Int): List<String> {
        if (Looper.myLooper() == Looper.getMainLooper()) return emptyList()
        return try {
            val remote = binding?.remote ?: connect() ?: return emptyList()
            val reply = Reply(++nextId).also { pending = it }
            remote.send(Message.obtain().apply {
                arg1 = reply.id
                replyTo = replies
                data = Bundle().apply {
                    putString("script", script)
                    putString("result", input)
                    putString("url", baseUrl.take(8_192))
                    putString("key", key.take(8_192))
                    putInt("page", page)
                }
            })
            if (!reply.done.await(2, TimeUnit.SECONDS)) disconnect()
            reply.values
        } catch (_: Exception) {
            disconnect()
            emptyList()
        } finally {
            pending = null
        }
    }

    private fun connect(): Messenger? {
        disconnect()
        val connection = Binding()
        if (!context.bindService(Intent(context, LegadoScriptService::class.java), connection, Context.BIND_AUTO_CREATE)) return null
        binding = connection
        connection.ready.await(3, TimeUnit.SECONDS)
        return connection.remote
    }

    private fun disconnect() {
        binding?.let { runCatching { context.unbindService(it) } }
        binding = null
    }
}
