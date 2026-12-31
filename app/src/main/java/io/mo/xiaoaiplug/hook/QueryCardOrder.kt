package io.mo.xiaoaiplug.hook

/** 以 dialogId 区分同一任务中的不同提问。只拦截插件已经补过的提问。 */
internal class QueryCardOrder {
    private enum class State { NATIVE, ADDING, INSERTED }
    private val states = object : LinkedHashMap<String, State>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>) = size > 256
    }

    @Synchronized fun shouldSkip(id: String) = states[id] == State.INSERTED

    @Synchronized fun onAdded(id: String) {
        states.putIfAbsent(id, State.NATIVE)
    }

    fun beforeAnswer(id: String, insert: () -> Unit) {
        synchronized(this) {
            if (states.putIfAbsent(id, State.ADDING) != null) return
        }
        // 浮窗会把同一对象转发给结果列表，两层 addCard 返回后才开始去重。
        try {
            insert()
            synchronized(this) { states[id] = State.INSERTED }
        } finally {
            synchronized(this) { states.remove(id, State.ADDING) }
        }
    }
}
