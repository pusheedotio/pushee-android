package io.pushee.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.text.format.DateUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import io.pushee.core.PusheeInbox
import io.pushee.core.PusheeInboxMessage
import io.pushee.core.PusheeInboxState
import io.pushee.core.PusheeInboxStatus
import io.pushee.core.PusheeInboxStore
import io.pushee.core.PusheeResult
import io.pushee.core.PusheeSubscription
import io.pushee.core.PusheeTask

/**
 * A drop-in Message Center screen: newest first, an unread dot, title, body and relative time,
 * pull-to-refresh, more messages while scrolling, "Mark all read", and the empty, loading and
 * error states. Tapping a message marks it read and calls [setOnMessageClickListener] (open its
 * `deepLink` there). Swipe a message away, or long-press it, to delete it or toggle read;
 * TalkBack users get the same actions in the actions menu. Colours come from the theme (light
 * and dark). Texts are string resources (`pushee_inbox_*`) the app can override to localise.
 *
 * ```kotlin
 * val view = PusheeInboxView(context)
 * view.setOnMessageClickListener { message -> message.deepLink?.let(::open) }
 * setContentView(view)
 * ```
 *
 * It loads when attached to a window. Built on [PusheeInboxStore], which an app can use directly
 * for its own UI. Images (`imageUrl`) are not shown: the SDK has no image loader.
 */
public class PusheeInboxView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    /** A tap on a message (after the view asked the server to mark it read). Main thread. */
    public fun interface OnMessageClickListener {
        public fun onMessageClick(message: PusheeInboxMessage)
    }

    /** The state behind the view: refresh, paging and the optimistic read / delete calls. */
    public var store: PusheeInboxStore = PusheeInboxStore(Pushee.inbox)
        private set

    private var source: PusheeInbox = Pushee.inbox
    private var clickListener: OnMessageClickListener? = null
    private var lastStatus: PusheeInboxStatus? = null
    private var subscriptions = ArrayList<PusheeSubscription>()
    private var attached = false

    private val accent = themeColor(android.R.attr.colorAccent, 0xFF1A73E8.toInt())
    private val secondaryText: ColorStateList? = themeColorStateList(android.R.attr.textColorSecondary)

    private val unreadLabel = TextView(context).apply {
        secondaryText?.let { setTextColor(it) }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
    }
    private val markAllRead = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
        setText(R.string.pushee_inbox_mark_all_read)
        setTextColor(accent)
        setOnClickListener { store.markAllRead().onComplete { r -> if (r is PusheeResult.Failure) toast() } }
    }
    private val header = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(4), dp(8), dp(4))
        addView(unreadLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(markAllRead)
    }

    private val adapter = MessageAdapter()
    private val recycler = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context)
        adapter = this@PusheeInboxView.adapter
        addItemDecoration(DividerItemDecoration(context, DividerItemDecoration.VERTICAL))
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val last = (recyclerView.layoutManager as LinearLayoutManager).findLastVisibleItemPosition()
                if (last >= 0 && last >= this@PusheeInboxView.adapter.itemCount - LOAD_MORE_THRESHOLD) store.loadMore()
            }
        })
    }
    private val swipe = SwipeRefreshLayout(context).apply {
        setColorSchemeColors(accent)
        setOnRefreshListener { store.refresh() }
        addView(recycler, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private val progress = ProgressBar(context).apply { contentDescription = context.getString(R.string.pushee_inbox_loading) }
    private val stateTitle = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
    }
    private val stateMessage = TextView(context).apply {
        secondaryText?.let { setTextColor(it) }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        gravity = Gravity.CENTER
        setPadding(0, dp(8), 0, 0)
    }
    private val retry = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
        setText(R.string.pushee_inbox_retry)
        setTextColor(accent)
        setOnClickListener { store.refresh() }
    }
    private val stateBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(32), dp(32), dp(32), dp(32))
        ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
        addView(progress)
        addView(stateTitle)
        addView(stateMessage)
        addView(retry)
    }

    init {
        val body = FrameLayout(context).apply {
            addView(swipe, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(stateBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        ItemTouchHelper(SwipeToDelete()).attachToRecyclerView(recycler)
        render(store.state)
    }

    /** Called with the tapped message, after the view asked the server to mark it read. */
    public fun setOnMessageClickListener(listener: OnMessageClickListener?) {
        clickListener = listener
    }

    /**
     * Uses another [inbox] (default `Pushee.inbox`), page size or the unread-only list. Reloads
     * when the view is on screen.
     */
    @JvmOverloads
    public fun configure(inbox: PusheeInbox = Pushee.inbox, pageSize: Int = PusheeInbox.DEFAULT_LIMIT, unreadOnly: Boolean = false) {
        unsubscribe()
        source = inbox
        store = PusheeInboxStore(inbox, pageSize, unreadOnly)
        render(store.state)
        if (attached) subscribe()
    }

    /** Loads the first page again. */
    public fun refresh() {
        store.refresh()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        subscribe()
    }

    override fun onDetachedFromWindow() {
        attached = false
        unsubscribe()
        super.onDetachedFromWindow()
    }

    private fun subscribe() {
        subscriptions.add(store.subscribe { render(it) })
        // Another device read or deleted something, or a push added a message: reload when the count moved.
        subscriptions.add(source.addUnreadCountListener { count -> store.syncUnreadCount(count) })
        if (store.state.status == PusheeInboxStatus.IDLE) store.refresh() else render(store.state)
    }

    private fun unsubscribe() {
        subscriptions.forEach { it.remove() }
        subscriptions.clear()
    }

    private fun render(state: PusheeInboxState) {
        val empty = state.messages.isEmpty()
        swipe.isRefreshing = state.status == PusheeInboxStatus.REFRESHING
        val unread = state.unreadCount ?: 0
        header.visibility = if (empty) View.GONE else View.VISIBLE
        unreadLabel.text = if (unread > 0) resources.getQuantityString(R.plurals.pushee_inbox_unread_count, unread, unread) else ""
        markAllRead.isEnabled = unread > 0
        markAllRead.alpha = if (unread > 0) 1f else 0.4f

        stateBox.visibility = if (empty) View.VISIBLE else View.GONE
        if (empty) {
            val loading = state.status == PusheeInboxStatus.IDLE || state.status == PusheeInboxStatus.LOADING
            val failed = state.status == PusheeInboxStatus.ERROR
            progress.visibility = if (loading) View.VISIBLE else View.GONE
            stateTitle.visibility = if (loading) View.GONE else View.VISIBLE
            stateMessage.visibility = stateTitle.visibility
            retry.visibility = if (failed) View.VISIBLE else View.GONE
            stateTitle.setText(if (failed) R.string.pushee_inbox_error_title else R.string.pushee_inbox_empty_title)
            stateMessage.setText(if (failed) R.string.pushee_inbox_error_message else R.string.pushee_inbox_empty_message)
        } else if (state.status == PusheeInboxStatus.ERROR && lastStatus != PusheeInboxStatus.ERROR) {
            toast(R.string.pushee_inbox_error_title) // a refresh failed; the loaded messages stay
        }
        lastStatus = state.status
        val items: List<Item> = state.messages.map { Item.Row(it) } + if (state.status == PusheeInboxStatus.LOADING_MORE) listOf(Item.Footer) else emptyList()
        adapter.submitList(items)
    }

    private fun open(message: PusheeInboxMessage) {
        // Opening from the inbox does not report a push `opened` event (contract).
        if (!message.read) store.markRead(message.id)
        clickListener?.onMessageClick(message)
    }

    private fun toggleRead(message: PusheeInboxMessage) {
        val task: PusheeTask<PusheeInboxMessage?> = if (message.read) store.markUnread(message.id) else store.markRead(message.id)
        task.onComplete { r -> if (r is PusheeResult.Failure) toast() }
    }

    private fun delete(message: PusheeInboxMessage) {
        store.delete(message.id).onComplete { r -> if (r is PusheeResult.Failure) toast() }
    }

    private fun showMenu(anchor: View, message: PusheeInboxMessage) {
        PopupMenu(context, anchor).apply {
            menu.add(0, MENU_TOGGLE, 0, if (message.read) R.string.pushee_inbox_mark_unread else R.string.pushee_inbox_mark_read)
            menu.add(0, MENU_DELETE, 1, R.string.pushee_inbox_delete)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_TOGGLE -> toggleRead(message)
                    MENU_DELETE -> delete(message)
                }
                true
            }
        }.show()
    }

    private fun toast(text: Int = R.string.pushee_inbox_action_failed) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }

    private fun relativeTime(millis: Long?): String {
        if (millis == null) return ""
        val now = System.currentTimeMillis()
        val diff = maxOf(0L, now - millis)
        if (diff < DateUtils.MINUTE_IN_MILLIS) return context.getString(R.string.pushee_inbox_now)
        if (diff < 7 * DateUtils.DAY_IN_MILLIS) {
            return DateUtils.getRelativeTimeSpanString(millis, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()
        }
        val year = if (diff >= 300 * DateUtils.DAY_IN_MILLIS) DateUtils.FORMAT_SHOW_YEAR else DateUtils.FORMAT_NO_YEAR
        return DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or year)
    }

    private fun dp(value: Int): Int = Math.round(value * resources.displayMetrics.density)

    private fun themeColor(attr: Int, fallback: Int): Int {
        val a = context.obtainStyledAttributes(intArrayOf(attr))
        return try {
            a.getColor(0, fallback)
        } finally {
            a.recycle()
        }
    }

    private fun themeColorStateList(attr: Int): ColorStateList? {
        val a = context.obtainStyledAttributes(intArrayOf(attr))
        return try {
            a.getColorStateList(0)
        } finally {
            a.recycle()
        }
    }

    // ---- list ----

    private sealed class Item {
        data class Row(val message: PusheeInboxMessage) : Item()
        object Footer : Item()
    }

    private inner class MessageAdapter : ListAdapter<Item, RecyclerView.ViewHolder>(Diff) {
        override fun getItemViewType(position: Int): Int = if (getItem(position) is Item.Row) TYPE_ROW else TYPE_FOOTER

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == TYPE_ROW) {
                RowHolder()
            } else {
                object : RecyclerView.ViewHolder(
                    FrameLayout(context).apply {
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        setPadding(0, dp(12), 0, dp(12))
                        addView(
                            ProgressBar(context).apply { contentDescription = context.getString(R.string.pushee_inbox_loading) },
                            LayoutParams(dp(32), dp(32), Gravity.CENTER),
                        )
                    },
                ) {}
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = getItem(position)
            if (holder is RowHolder && item is Item.Row) holder.bind(item.message)
        }

        fun messageAt(position: Int): PusheeInboxMessage? = (currentList.getOrNull(position) as? Item.Row)?.message
    }

    private inner class RowHolder : RecyclerView.ViewHolder(LinearLayout(context)) {
        private val row = itemView as LinearLayout
        private val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accent)
            }
        }
        private val title = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val time = TextView(context).apply {
            secondaryText?.let { setTextColor(it) }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            setPadding(dp(8), 0, 0, 0)
        }
        private val body = TextView(context).apply {
            secondaryText?.let { setTextColor(it) }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val actionIds = ArrayList<Int>()
        private var message: PusheeInboxMessage? = null

        init {
            row.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            row.orientation = LinearLayout.HORIZONTAL
            row.minimumHeight = dp(72)
            row.setPadding(dp(16), dp(12), dp(16), dp(12))
            val selectable = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, selectable, true)) {
                row.setBackgroundResource(selectable.resourceId)
            }
            row.isClickable = true
            row.isFocusable = true
            row.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                topMargin = dp(8)
                marginEnd = dp(12)
            })
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(time)
            }
            row.addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(top)
                    addView(body)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.setOnClickListener { message?.let { open(it) } }
            row.setOnLongClickListener { v ->
                message?.let { showMenu(v, it) }
                true
            }
        }

        fun bind(m: PusheeInboxMessage) {
            message = m
            title.text = m.title
            title.setTypeface(null, if (m.read) Typeface.NORMAL else Typeface.BOLD)
            body.text = m.body ?: ""
            body.visibility = if (m.body.isNullOrEmpty()) View.GONE else View.VISIBLE
            val whenText = relativeTime(m.createdAtMillis)
            time.text = whenText
            dot.visibility = if (m.read) View.INVISIBLE else View.VISIBLE

            val parts = ArrayList<String>()
            if (!m.read) parts.add(context.getString(R.string.pushee_inbox_unread))
            parts.add(m.title)
            m.body?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
            if (whenText.isNotEmpty()) parts.add(whenText)
            row.contentDescription = parts.joinToString(". ")

            actionIds.forEach { ViewCompat.removeAccessibilityAction(row, it) }
            actionIds.clear()
            val toggle = context.getString(if (m.read) R.string.pushee_inbox_mark_unread else R.string.pushee_inbox_mark_read)
            actionIds.add(ViewCompat.addAccessibilityAction(row, toggle) { _, _ -> toggleRead(m); true })
            actionIds.add(ViewCompat.addAccessibilityAction(row, context.getString(R.string.pushee_inbox_delete)) { _, _ -> delete(m); true })
        }
    }

    private inner class SwipeToDelete : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
        override fun getSwipeDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int =
            if (viewHolder is RowHolder) super.getSwipeDirs(recyclerView, viewHolder) else 0

        override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean = false

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            val message = adapter.messageAt(viewHolder.bindingAdapterPosition) ?: return
            delete(message)
        }
    }

    private object Diff : DiffUtil.ItemCallback<Item>() {
        override fun areItemsTheSame(oldItem: Item, newItem: Item): Boolean = when {
            oldItem is Item.Row && newItem is Item.Row -> oldItem.message.id == newItem.message.id
            else -> oldItem === newItem
        }

        override fun areContentsTheSame(oldItem: Item, newItem: Item): Boolean = oldItem == newItem
    }

    private companion object {
        const val TYPE_ROW = 0
        const val TYPE_FOOTER = 1
        const val MENU_TOGGLE = 1
        const val MENU_DELETE = 2
        const val LOAD_MORE_THRESHOLD = 4
    }
}
