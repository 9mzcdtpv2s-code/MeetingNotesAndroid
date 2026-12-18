package com.dsh.meetingnotes.util

/**
 * 系统语音识别出来的原始文本很脏，这里做三件事：
 *  1. 去掉引擎在汉字之间乱插的空格（"今天 我们 开会" -> "今天我们开会"）
 *  2. 去掉字与字之间重复的标点（"好的。。" -> "好的。"）
 *  3. 处理"停一下重启"造成的重复：下一段开头和上一段结尾重叠时，把重叠部分砍掉
 *
 * 第 3 点是长会议转写的关键。系统引擎每次重启都会把麦克风缓冲里的最后半句话再听一遍，
 * 不处理的话时间轴上会出现"……下周三之前提交。下周三之前提交"这种重复。
 */
object TextCleaner {

    /** 汉字 / 假名 / 韩文：这些语言不用空格分词 */
    private const val CJK = "\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\uac00-\ud7af"

    private val SPACE_BETWEEN_CJK = Regex("(?<=[$CJK])[ \\t]+(?=[$CJK])")
    private val SPACE_BEFORE_PUNCT = Regex("[ \\t]+(?=[，。！？、；：）】》」』,.!?;:)])")
    private val SPACE_AFTER_OPEN = Regex("(?<=[（【《「『(])[ \\t]+")
    private val MULTI_PUNCT = Regex("([，。！？、；：,.!?;:]){2,}")
    private val MULTI_SPACE = Regex("[ \\t]{2,}")

    /** 单段文本清洗 */
    fun cleanSegment(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        s = MULTI_SPACE.replace(s, " ")
        s = SPACE_BETWEEN_CJK.replace(s, "")
        s = SPACE_BEFORE_PUNCT.replace(s, "")
        s = SPACE_AFTER_OPEN.replace(s, "")
        // "好的。。" -> "好的。"；但 "……" 是合法省略号，单独放行
        s = s.replace(Regex("([。！？，、；：])\\1+"), "$1")
        s = MULTI_PUNCT.replace(s) { m -> m.value.last().toString() }
        return s.trim()
    }

    /**
     * 把 [next] 接到 [prevTail] 后面，自动砍掉重复的接缝。
     *
     * 例：prevTail = "下周三之前提交"，next = "下周三之前提交方案" -> 返回 "方案"
     * 找不到重叠就原样返回。重叠太短（<=2 字）不认为是重复，避免误砍真实内容。
     */
    fun trimOverlap(prevTail: String, next: String): String {
        if (prevTail.isEmpty() || next.isEmpty()) return next
        val maxProbe = minOf(prevTail.length, next.length, 30)
        for (len in maxProbe downTo MIN_OVERLAP) {
            val tail = prevTail.substring(prevTail.length - len)
            if (next.startsWith(tail)) {
                return next.substring(len)
            }
        }
        return next
    }

    /**
     * 反向判断：新结果是不是把上一段整句重说了一遍（重启造成的大面积重复）。
     */
    fun isFullDuplicate(prevFinal: String, next: String): Boolean {
        if (prevFinal.isEmpty() || next.isEmpty()) return false
        if (next.length < MIN_OVERLAP) return false
        return prevFinal.endsWith(next) || prevFinal.contains(next)
    }

    /** 只保留中英文数字，用来做"内容是否为空"的判定 */
    fun meaningfulLength(s: String): Int =
        s.count { it.isLetterOrDigit() }

    /**
     * 丢掉没有信息量的结果：纯语气词、纯标点、单字重复。
     * 引擎在噪音里经常吐出"嗯""啊""的"之类的碎片，留在时间轴上很影响阅读。
     */
    fun isNoise(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return true
        if (meaningfulLength(t) == 0) return true
        if (t.length == 1 && meaningfulLength(t) == 1) {
            // 单个"嗯/啊/哦/呃/那个"之类的，直接丢
            return t in FILLERS
        }
        // 同一两个字重复多遍："的的的的"
        val distinct = t.toSet().size
        return t.length >= 4 && distinct == 1
    }

    private const val MIN_OVERLAP = 3

    private val FILLERS = setOf(
        "嗯", "啊", "哦", "呃", "额", "唉", "咦", "诶", "哈", "哎", "喂", "噢"
    )
}
