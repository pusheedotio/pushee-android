package io.pushee.sample

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import io.pushee.android.Pushee
import io.pushee.android.PusheeInboxView
import io.pushee.core.PusheeException
import io.pushee.core.PusheeSubscription
import kotlinx.coroutines.launch

/** Every SDK call behind a button; results and pushes go to the log view. */
class MainActivity : ComponentActivity() {
    private lateinit var log: TextView
    private val subscriptions = ArrayList<PusheeSubscription>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        val userId = EditText(this).apply { hint = "External id (your user id)" }
        root.addView(userId)
        root.addView(button("Ask for notification permission") {
            Pushee.requestPermission(this).onComplete { show("Notifications permitted: ${it.getOrNull()}") }
        })
        root.addView(button("Log in") { call("login") { Pushee.login(userId.text.toString()).await() } })
        root.addView(button("Log out") { call("logout") { Pushee.logout(listOf("plan")).await() } })
        root.addView(button("Set tag plan=pro") { call("setTags") { Pushee.setTags(mapOf("plan" to "pro", "level" to 7)).await() } })
        root.addView(button("Track purchase") {
            call("trackEvent") { Pushee.trackEvent("purchase", mapOf("sku" to "A-1"), 9.99).await() }
        })
        root.addView(button("Turn pushes off/on") {
            Pushee.setPushEnabled(!Pushee.pushEnabled)
            show("pushEnabled = ${Pushee.pushEnabled}")
        })
        root.addView(button("Show subscriber id") { show("Subscriber: ${Pushee.subscriberId}") })
        val main = ScrollView(this).apply { addView(root) }
        // Message Center: the drop-in view, and the observable unread count on the button.
        val inboxView = PusheeInboxView(this).apply {
            setOnMessageClickListener { m -> show("Inbox message: ${m.title} deep_link=${m.deepLink}") }
        }
        val backToMain = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                isEnabled = false
                setContentView(main)
            }
        }
        onBackPressedDispatcher.addCallback(this, backToMain)
        val inboxButton = button("Open inbox") {
            backToMain.isEnabled = true
            setContentView(inboxView)
        }
        root.addView(inboxButton)
        subscriptions += Pushee.inbox.addUnreadCountListener { count -> inboxButton.text = "Open inbox ($count unread)" }
        log = TextView(this)
        root.addView(log)
        setContentView(main)

        subscriptions += Pushee.addNotificationReceivedListener { show("Received: ${it.title} ${it.data}") }
        subscriptions += Pushee.addNotificationOpenedListener { e ->
            show("Opened: ${e.notification.notificationId} action=${e.actionId} deep_link=${e.notification.data["deep_link"]}")
        }
    }

    override fun onDestroy() {
        subscriptions.forEach { it.remove() }
        super.onDestroy()
    }

    private fun call(name: String, block: suspend () -> Any) {
        lifecycleScope.launch {
            try {
                show("$name: ${block()}")
            } catch (e: PusheeException) {
                show("$name failed: ${e.code.wireName} ${e.message}")
            }
        }
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun show(line: String) {
        log.append(line + "\n")
    }
}
