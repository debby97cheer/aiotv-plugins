package com.aiotv.kids

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * 6 款多关卡闯关制少儿益智小游戏（共 69 关，糖果立体果冻按钮 + 动画过渡 + 八音盒音效）：
 * 1. 记忆翻牌大冒险（10 关：3x2 -> 4x3 -> 4x4 -> 5x4）
 * 2. 趣味算术闯关王（15 关：5以内 -> 10以内 -> 20以内 -> 乘法 -> 混合）
 * 3. 双语单词 & 拼音大闯关（12 关：60 词 12 主题）
 * 4. 数字华容道闯关（10 关：渐进打乱步数）
 * 5. 逻辑找不同 & 找规律（12 关）
 * 6. 彩虹打地鼠反应力挑战（10 关）
 */
object KidsMiniGames {

    private fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    /** 糖果立体果冻 3D 按钮背景（底部厚阴影 + 亮色圆角顶面 + 聚焦暖黄光晕边）。 */
    fun jellyBg(ctx: Context, topColor: Int, focusedColor: Int = topColor, radiusDp: Int = 20): StateListDrawable {
        fun make3d(fill: Int, stroke: Int, strokeDp: Int): LayerDrawable {
            val darkBottom = darkenColor(fill, 0.72f)
            val shadow = GradientDrawable().apply {
                setColor(darkBottom)
                cornerRadius = dp(ctx, radiusDp).toFloat()
            }
            val face = GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dp(ctx, radiusDp).toFloat()
                if (strokeDp > 0) setStroke(dp(ctx, strokeDp), stroke)
            }
            return LayerDrawable(arrayOf(shadow, face)).apply {
                setLayerInset(1, 0, 0, 0, dp(ctx, 4))
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), make3d(focusedColor, 0xFFFFE066.toInt(), 3))
            addState(intArrayOf(android.R.attr.state_pressed), make3d(focusedColor, 0xFFFFFFFF.toInt(), 3))
            addState(intArrayOf(), make3d(topColor, 0x55FFFFFF, 1))
        }
    }

    private fun darkenColor(color: Int, factor: Float): Int {
        val a = Color.alpha(color)
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    private fun rounded(ctx: Context, fill: Int, r: Int, stroke: Int = 0, sw: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(ctx, r).toFloat()
            if (sw > 0 && stroke != 0) setStroke(dp(ctx, sw), stroke)
        }

    private fun popBounce(v: View) {
        AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(v, "scaleX", 0.90f, 1.08f, 1f),
                ObjectAnimator.ofFloat(v, "scaleY", 0.90f, 1.08f, 1f),
            )
            duration = 260
            interpolator = OvershootInterpolator(1.6f)
            start()
        }
    }

    private fun flipCardAnim(v: View, onMid: () -> Unit) {
        v.animate().rotationY(90f).setDuration(110).setInterpolator(DecelerateInterpolator()).withEndAction {
            onMid()
            v.rotationY = -90f
            v.animate().rotationY(0f).setDuration(130).setInterpolator(OvershootInterpolator(1.2f)).start()
        }.start()
    }

    private fun makeHeader(
        ctx: Context,
        title: String,
        audio: KidsAudioEngine,
        extraBtnText: String? = null,
        onExtra: (() -> Unit)? = null,
        onBack: () -> Unit,
    ): Pair<LinearLayout, TextView> {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 12) }
        }
        val tv = TextView(ctx).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(tv)
        if (extraBtnText != null && onExtra != null) {
            row.addView(makeJellyBtn(ctx, extraBtnText, 0xFFFF9F43.toInt()) {
                audio.playClick(); onExtra()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = dp(ctx, 10) }
            })
        }
        row.addView(makeJellyBtn(ctx, "返回游戏大厅", 0xFF576574.toInt()) {
            audio.playClick(); onBack()
        })
        return row to tv
    }

    private fun makeJellyBtn(ctx: Context, text: String, color: Int, onClick: () -> Unit): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        val ph = dp(ctx, 16)
        val pv = dp(ctx, 9)
        setPadding(ph, pv, ph, pv + dp(ctx, 3))
        background = jellyBg(ctx, color, color, 20)
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
    }

    // ──────────────────────── 游戏 1：记忆翻牌大冒险（10 关） ────────────────────────
    fun buildMemoryMatchView(
        ctx: Context,
        startLevel: Int,
        audio: KidsAudioEngine,
        scope: CoroutineScope,
        onLevelCleared: (Int) -> Unit,
        onBackToLobby: () -> Unit,
    ): View {
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val wordBank = listOf(
            "小熊" to 0xFFFF9F43.toInt(), "小兔" to 0xFFFF6B81.toInt(), "苹果" to 0xFFEE5253.toInt(),
            "火箭" to 0xFF54A0FF.toInt(), "太阳" to 0xFFFECA57.toInt(), "青蛙" to 0xFF1DD1A1.toInt(),
            "恐龙" to 0xFF10AC84.toInt(), "海豚" to 0xFF00D2D3.toInt(), "彩虹" to 0xFF9B59B6.toInt(),
            "草莓" to 0xFFFF4757.toInt(), "熊猫" to 0xFF576574.toInt(), "飞船" to 0xFF3742FA.toInt(),
        )
        var curLevel = startLevel.coerceIn(1, 10)

        fun renderLevel(lv: Int) {
            curLevel = lv
            root.removeAllViews()
            val (cols, rows) = when (lv) {
                1, 2 -> 3 to 2      // 6张 (3对)
                3, 4, 5 -> 4 to 3   // 12张 (6对)
                6, 7, 8 -> 4 to 4   // 16张 (8对)
                else -> 5 to 4      // 20张 (10对)
            }
            val pairCount = (cols * rows) / 2
            val chosen = wordBank.shuffled().take(pairCount)
            val deck = (chosen + chosen).shuffled()
            val matched = BooleanArray(deck.size)
            var firstIdx = -1
            var locked = false
            var steps = 0
            var matchedPairs = 0

            val (hdr, statusTv) = makeHeader(
                ctx,
                "记忆翻牌 · 第 $lv / 10 关（配对 0/$pairCount · 步数 0）",
                audio,
                extraBtnText = if (lv < 10) "跳下一关" else "重玩第1关",
                onExtra = { renderLevel(if (lv < 10) lv + 1 else 1) },
                onBack = onBackToLobby,
            )
            root.addView(hdr)

            val cardViews = ArrayList<TextView>(deck.size)
            val cardH = dp(ctx, if (rows >= 4) 76 else 96)
            for (r in 0 until rows) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        .apply { bottomMargin = dp(ctx, 10) }
                }
                for (c in 0 until cols) {
                    val idx = r * cols + c
                    val tv = TextView(ctx).apply {
                        text = "★"
                        setTextColor(0xFFFFF3B0.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (rows >= 4) 19f else 22f)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        background = jellyBg(ctx, 0xFF2E86DE.toInt(), 0xFF54A0FF.toInt(), 18)
                        isFocusable = true
                        isFocusableInTouchMode = true
                        layoutParams = LinearLayout.LayoutParams(0, cardH, 1f).apply {
                            if (c > 0) marginStart = dp(ctx, 10)
                        }
                        setOnClickListener {
                            if (locked || matched[idx] || idx == firstIdx) return@setOnClickListener
                            audio.playClick()
                            val (label, col) = deck[idx]
                            flipCardAnim(this) {
                                text = label
                                setTextColor(Color.WHITE)
                                background = jellyBg(ctx, col, col, 18)
                            }
                            if (firstIdx == -1) {
                                firstIdx = idx
                            } else {
                                steps++
                                val prev = firstIdx
                                firstIdx = -1
                                if (deck[prev].first == deck[idx].first) {
                                    matched[prev] = true
                                    matched[idx] = true
                                    matchedPairs++
                                    audio.playCorrect()
                                    popBounce(cardViews[prev])
                                    popBounce(this)
                                    if (matchedPairs == pairCount) {
                                        audio.playWin()
                                        onLevelCleared(lv)
                                        statusTv.text = "太棒了！第 $lv 关通关！（$steps 步）即将进入下一关..."
                                        scope.launch {
                                            delay(1500)
                                            renderLevel(if (lv < 10) lv + 1 else 1)
                                        }
                                    } else {
                                        statusTv.text = "记忆翻牌 · 第 $lv / 10 关（配对 $matchedPairs/$pairCount · 步数 $steps）"
                                    }
                                } else {
                                    locked = true
                                    statusTv.text = "差一点哦，记住位置再来！（配对 $matchedPairs/$pairCount · 步数 $steps）"
                                    scope.launch {
                                        delay(750)
                                        audio.playWrong()
                                        listOf(prev, idx).forEach { i ->
                                            flipCardAnim(cardViews[i]) {
                                                cardViews[i].text = "★"
                                                cardViews[i].setTextColor(0xFFFFF3B0.toInt())
                                                cardViews[i].background = jellyBg(ctx, 0xFF2E86DE.toInt(), 0xFF54A0FF.toInt(), 18)
                                            }
                                        }
                                        locked = false
                                    }
                                }
                            }
                        }
                    }
                    cardViews.add(tv)
                    row.addView(tv)
                }
                root.addView(row)
            }
            cardViews.firstOrNull()?.post { cardViews.first().requestFocus() }
        }

        renderLevel(curLevel)
        return root
    }

    // ──────────────────────── 游戏 2：趣味算术闯关王（15 关） ────────────────────────
    fun buildMathQuizView(
        ctx: Context,
        startLevel: Int,
        audio: KidsAudioEngine,
        onLevelCleared: (Int) -> Unit,
        onBackToLobby: () -> Unit,
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        var curLevel = startLevel.coerceIn(1, 15)
        var progressInLevel = 0
        var correctAns = 0

        var statusTvRef: TextView? = null
        val (hdr, statusTv) = makeHeader(
            ctx,
            "趣味算术王 · 第 $curLevel / 15 关（进度 0/5）",
            audio,
            extraBtnText = "切换关卡",
            onExtra = {
                curLevel = if (curLevel < 15) curLevel + 1 else 1
                progressInLevel = 0
                statusTvRef?.text = "趣味算术王 · 第 $curLevel / 15 关（进度 0/5）"
            },
            onBack = onBackToLobby,
        )
        statusTvRef = statusTv
        root.addView(hdr)

        val qTv = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(ctx, 0xCC1E3A5F.toInt(), 24, 0xFFFFCA28.toInt(), 3)
            val p = dp(ctx, 26)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(ctx, 16) }
        }
        root.addView(qTv)

        val tipTv = TextView(ctx).apply {
            text = "每答对 5 题自动升入下一关！"
            setTextColor(0xFFFFF3B0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, 0, 0, dp(ctx, 16))
        }
        root.addView(tipTv)

        val optBtns = ArrayList<TextView>(4)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        fun genQuestion() {
            val (q, ans) = when {
                curLevel <= 3 -> {
                    val a = Random.nextInt(1, 5); val b = Random.nextInt(1, 6); "$a  +  $b  =  ?" to (a + b)
                }
                curLevel <= 6 -> {
                    if (Random.nextBoolean()) {
                        val a = Random.nextInt(2, 10); val b = Random.nextInt(2, 10); "$a  +  $b  =  ?" to (a + b)
                    } else {
                        val a = Random.nextInt(6, 15); val b = Random.nextInt(1, a); "$a  -  $b  =  ?" to (a - b)
                    }
                }
                curLevel <= 9 -> {
                    val a = Random.nextInt(10, 25); val b = Random.nextInt(5, 20)
                    if (Random.nextBoolean()) "$a  +  $b  =  ?" to (a + b) else "${a + b}  -  $a  =  ?" to b
                }
                curLevel <= 12 -> {
                    val a = Random.nextInt(2, 10); val b = Random.nextInt(2, 10); "$a  ×  $b  =  ?" to (a * b)
                }
                else -> {
                    val a = Random.nextInt(3, 10); val b = Random.nextInt(2, 9); val c = Random.nextInt(1, 10)
                    "$a × $b + $c = ?" to (a * b + c)
                }
            }
            correctAns = ans
            qTv.text = q
            popBounce(qTv)
            val set = linkedSetOf(ans)
            while (set.size < 4) set.add((ans + Random.nextInt(-6, 7)).coerceAtLeast(0))
            val list = set.toList().shuffled()
            optBtns.forEachIndexed { i, b -> b.text = list[i].toString(); b.tag = list[i] }
        }

        val colors = listOf(0xFFFF6B6B.toInt(), 0xFF1DD1A1.toInt(), 0xFF54A0FF.toInt(), 0xFFFF9F43.toInt())
        for (i in 0 until 4) {
            val btn = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = jellyBg(ctx, colors[i], colors[i], 22)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 92), 1f).apply {
                    if (i > 0) marginStart = dp(ctx, 14)
                }
                setOnClickListener {
                    val chosen = tag as? Int ?: return@setOnClickListener
                    if (chosen == correctAns) {
                        progressInLevel++
                        popBounce(this)
                        if (progressInLevel >= 5) {
                            audio.playWin()
                            onLevelCleared(curLevel)
                            tipTv.text = "第 $curLevel 关完美通关！自动进入第 ${if (curLevel < 15) curLevel + 1 else 1} 关！"
                            curLevel = if (curLevel < 15) curLevel + 1 else 1
                            progressInLevel = 0
                        } else {
                            audio.playCorrect()
                            tipTv.text = "答对啦！真棒，再来一题！"
                        }
                        statusTv.text = "趣味算术王 · 第 $curLevel / 15 关（进度 $progressInLevel/5）"
                        genQuestion()
                    } else {
                        audio.playWrong()
                        tipTv.text = "差一点哦，再仔细算一算吧！"
                    }
                }
            }
            optBtns.add(btn)
            row.addView(btn)
        }
        root.addView(row)
        genQuestion()
        optBtns.first().post { optBtns.first().requestFocus() }
        return root
    }

    // ──────────────────────── 游戏 3：双语单词 & 拼音大闯关（12 关 · 60 词） ────────────────────────
    fun buildWordMatchView(
        ctx: Context,
        startLevel: Int,
        audio: KidsAudioEngine,
        onLevelCleared: (Int) -> Unit,
        onBackToLobby: () -> Unit,
    ): View {
        val allLevels = listOf(
            "动物园" to listOf("Cat · xiǎo māo" to "小猫", "Dog · xiǎo gǒu" to "小狗", "Panda · xióng māo" to "熊猫", "Tiger · lǎo hǔ" to "老虎", "Rabbit · tù zi" to "兔子"),
            "水果摊" to listOf("Apple · píng guǒ" to "苹果", "Banana · xiāng jiāo" to "香蕉", "Grape · pú tao" to "葡萄", "Peach · táo zi" to "桃子", "Watermelon · xī guā" to "西瓜"),
            "彩虹屋" to listOf("Red · hóng sè" to "红色", "Blue · lán sè" to "蓝色", "Yellow · huáng sè" to "黄色", "Green · lǜ sè" to "绿色", "Purple · zǐ sè" to "紫色"),
            "大自然" to listOf("Sun · tài yáng" to "太阳", "Moon · yuè liang" to "月亮", "Star · xīng xing" to "星星", "Cloud · bái yún" to "白云", "Rain · xiǎo yǔ" to "小雨"),
            "交通城" to listOf("Car · qì chē" to "汽车", "Bus · gōng jiāo" to "公交车", "Train · huǒ chē" to "火车", "Plane · fēi jī" to "飞机", "Ship · lún chuán" to "轮船"),
            "海洋馆" to listOf("Fish · xiǎo yú" to "小鱼", "Whale · jīng yú" to "鲸鱼", "Crab · páng xiè" to "螃蟹", "Turtle · wū guī" to "乌龟", "Shark · shā yú" to "鲨鱼"),
            "我爱我家" to listOf("Mom · mā ma" to "妈妈", "Dad · bà ba" to "爸爸", "Home · jiā" to "家", "Bed · chuáng" to "小床", "Lamp · tái dēng" to "台灯"),
            "美味厨房" to listOf("Milk · niú nǎi" to "牛奶", "Bread · miàn bāo" to "面包", "Egg · jī dàn" to "鸡蛋", "Cake · dàn gāo" to "蛋糕", "Water · shuǐ" to "清水"),
            "书包文具" to listOf("Book · shū běn" to "书本", "Pen · gāng bǐ" to "钢笔", "Ruler · chǐ zi" to "尺子", "Bag · shū bāo" to "书包", "Paper · bái zhǐ" to "白纸"),
            "认识身体" to listOf("Eye · yǎn jing" to "眼睛", "Ear · ěr duo" to "耳朵", "Nose · bí zi" to "鼻子", "Hand · xiǎo shǒu" to "小手", "Foot · xiǎo jiǎo" to "小脚"),
            "小小运动" to listOf("Run · pǎo bù" to "跑步", "Jump · tiào yuè" to "跳跃", "Swim · yóu yǒng" to "游泳", "Sing · chàng gē" to "唱歌", "Dance · tiào wǔ" to "跳舞"),
            "四季天气" to listOf("Spring · chūn tiān" to "春天", "Summer · xià tiān" to "夏天", "Autumn · qiū tiān" to "秋天", "Winter · dōng tiān" to "冬天", "Snow · xuě huā" to "雪花"),
        )
        val allZhPool = allLevels.flatMap { it.second.map { p -> p.second } }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        var curLevel = startLevel.coerceIn(1, allLevels.size)
        var qIdx = 0
        var targetZh = ""

        val (hdr, statusTv) = makeHeader(
            ctx,
            "",
            audio,
            extraBtnText = "下一主题关",
            onExtra = {
                curLevel = if (curLevel < allLevels.size) curLevel + 1 else 1
                qIdx = 0
            },
            onBack = onBackToLobby,
        )
        root.addView(hdr)

        val wordTv = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(ctx, 0xCC2C3A6B.toInt(), 24, 0xFF48DBFB.toInt(), 3)
            val p = dp(ctx, 26)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(ctx, 16) }
        }
        root.addView(wordTv)

        val tipTv = TextView(ctx).apply {
            text = "选出对应的中文意思吧！"
            setTextColor(0xFFFFF3B0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, 0, 0, dp(ctx, 14))
        }
        root.addView(tipTv)

        val optBtns = ArrayList<TextView>(4)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        fun showCur() {
            val (themeName, words) = allLevels[curLevel - 1]
            val (enPy, zh) = words[qIdx % words.size]
            targetZh = zh
            statusTv.text = "双语识字 · 第 $curLevel / ${allLevels.size} 关【$themeName】（第 ${qIdx + 1}/5 词）"
            wordTv.text = enPy
            popBounce(wordTv)
            val wrong = allZhPool.filter { it != zh }.shuffled().take(3)
            val opts = (wrong + zh).shuffled()
            optBtns.forEachIndexed { i, b -> b.text = opts[i] }
        }

        val colors = listOf(0xFF00D2D3.toInt(), 0xFFFF9F43.toInt(), 0xFFFF6B81.toInt(), 0xFF5F27CD.toInt())
        for (i in 0 until 4) {
            val btn = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = jellyBg(ctx, colors[i], colors[i], 22)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 88), 1f).apply {
                    if (i > 0) marginStart = dp(ctx, 14)
                }
                setOnClickListener {
                    if (text.toString() == targetZh) {
                        qIdx++
                        popBounce(this)
                        if (qIdx >= 5) {
                            audio.playWin()
                            onLevelCleared(curLevel)
                            tipTv.text = "恭喜通关【${allLevels[curLevel - 1].first}】！进入下一主题关！"
                            curLevel = if (curLevel < allLevels.size) curLevel + 1 else 1
                            qIdx = 0
                        } else {
                            audio.playCorrect()
                            tipTv.text = "答对啦！继续加油！"
                        }
                        showCur()
                    } else {
                        audio.playWrong()
                        tipTv.text = "再看看拼音提示哦！"
                    }
                }
            }
            optBtns.add(btn)
            row.addView(btn)
        }
        root.addView(row)
        showCur()
        optBtns.first().post { optBtns.first().requestFocus() }
        return root
    }

    // ──────────────────────── 游戏 4：数字华容道闯关（10 关渐进难度） ────────────────────────
    fun buildSlidingPuzzleView(
        ctx: Context,
        startLevel: Int,
        audio: KidsAudioEngine,
        scope: CoroutineScope,
        onLevelCleared: (Int) -> Unit,
        onBackToLobby: () -> Unit,
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        var curLevel = startLevel.coerceIn(1, 10)
        val board = IntArray(9)
        var steps = 0

        fun initBoardForLevel(lv: Int) {
            for (i in 0..7) board[i] = i + 1
            board[8] = 0
            var zero = 8
            var prevZero = -1
            // 第1关只打乱3步（极易上手），逐关增加打乱深度至第10关50步
            val shuffleMoves = 3 + (lv - 1) * 5
            repeat(shuffleMoves) {
                val r = zero / 3; val c = zero % 3
                val ns = mutableListOf<Int>()
                if (r > 0) ns += (r - 1) * 3 + c
                if (r < 2) ns += (r + 1) * 3 + c
                if (c > 0) ns += r * 3 + (c - 1)
                if (c < 2) ns += r * 3 + (c + 1)
                val next = (ns.filter { it != prevZero }.ifEmpty { ns }).random()
                prevZero = zero
                board[zero] = board[next]
                board[next] = 0
                zero = next
            }
            steps = 0
        }

        val (hdr, statusTv) = makeHeader(
            ctx,
            "",
            audio,
            extraBtnText = "下一关",
            onExtra = {
                curLevel = if (curLevel < 10) curLevel + 1 else 1
                initBoardForLevel(curLevel)
            },
            onBack = onBackToLobby,
        )
        root.addView(hdr)

        val cells = ArrayList<TextView>(9)
        fun renderBoard() {
            var solved = true
            for (i in 0 until 9) {
                val v = board[i]
                if (i < 8 && v != i + 1) solved = false
                val tv = cells[i]
                if (v == 0) {
                    tv.text = ""
                    tv.background = jellyBg(ctx, 0x44101A2C.toInt(), 0x882E86DE.toInt(), 18)
                } else {
                    tv.text = v.toString()
                    tv.background = jellyBg(
                        ctx,
                        if (v == i + 1) 0xFF1DD1A1.toInt() else 0xFF54A0FF.toInt(),
                        0xFFFF9F43.toInt(),
                        18,
                    )
                }
            }
            if (solved && steps > 0) {
                audio.playWin()
                onLevelCleared(curLevel)
                statusTv.text = "第 $curLevel 关通关！（共用 $steps 步）即将进入下一关..."
                scope.launch {
                    delay(1400)
                    curLevel = if (curLevel < 10) curLevel + 1 else 1
                    initBoardForLevel(curLevel)
                    renderBoard()
                }
            } else {
                statusTv.text = "数字华容道 · 第 $curLevel / 10 关（点击空格旁数字滑动 · 步数 $steps）"
            }
        }

        val grid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 320), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        for (r in 0 until 3) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(ctx, 10) }
            }
            for (c in 0 until 3) {
                val idx = r * 3 + c
                val tv = TextView(ctx).apply {
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isFocusableInTouchMode = true
                    layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 90), 1f).apply {
                        if (c > 0) marginStart = dp(ctx, 10)
                    }
                    setOnClickListener {
                        val z = board.indexOf(0)
                        if (kotlin.math.abs(r - z / 3) + kotlin.math.abs(c - z % 3) == 1) {
                            board[z] = board[idx]; board[idx] = 0; steps++
                            audio.playClick()
                            popBounce(cells[z])
                            renderBoard()
                        } else audio.playWrong()
                    }
                }
                cells.add(tv)
                row.addView(tv)
            }
            grid.addView(row)
        }
        root.addView(grid)
        initBoardForLevel(curLevel)
        renderBoard()
        cells.first().post { cells.first().requestFocus() }
        return root
    }

    // ──────────────────────── 游戏 5：逻辑找不同 & 找规律大师（12 关） ────────────────────────
    fun buildLogicPatternView(
        ctx: Context,
        startLevel: Int,
        audio: KidsAudioEngine,
        onLevelCleared: (Int) -> Unit,
        onBackToLobby: () -> Unit,
    ): View {
        data class LogicQ(val prompt: String, val options: List<String>, val answer: String)
        val questions = listOf(
            LogicQ("找出不是同类的那一个：", listOf("小猫", "小狗", "小兔", "汽车"), "汽车"),
            LogicQ("找出规律填问号：红  蓝  红  蓝  ？", listOf("红", "绿", "黄", "紫"), "红"),
            LogicQ("找出不是水果的那一个：", listOf("苹果", "香蕉", "西瓜", "书包"), "书包"),
            LogicQ("按数字规律填问号：2   4   6   8   ？", listOf("9", "10", "11", "12"), "10"),
            LogicQ("哪一个不会在天上飞？", listOf("小鸟", "飞机", "蝴蝶", "小鱼"), "小鱼"),
            LogicQ("按规律填问号：★  ●  ●  ★  ●  ？", listOf("★", "●", "▲", "■"), "●"),
            LogicQ("按数字规律填问号：5   10   15   20   ？", listOf("22", "24", "25", "30"), "25"),
            LogicQ("哪一个是在水里生活的？", listOf("鲸鱼", "大象", "长颈鹿", "狮子"), "鲸鱼"),
            LogicQ("按倒数规律填问号：10   8   6   4   ？", listOf("1", "2", "3", "0"), "2"),
            LogicQ("找出不是交通工具的：", listOf("火车", "轮船", "自行车", "台灯"), "台灯"),
            LogicQ("按数字规律填问号：1   3   5   7   ？", listOf("8", "9", "10", "11"), "9"),
            LogicQ("按数字规律填问号：1   2   4   8   ？", listOf("10", "12", "14", "16"), "16"),
        )
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        var curLevel = startLevel.coerceIn(1, questions.size)

        val (hdr, statusTv) = makeHeader(ctx, "", audio, onBack = onBackToLobby)
        root.addView(hdr)

        val qTv = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(ctx, 0xCC223359.toInt(), 24, 0xFFFF9FF3.toInt(), 3)
            val p = dp(ctx, 26)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(ctx, 18) }
        }
        root.addView(qTv)

        val tipTv = TextView(ctx).apply {
            text = "动动小脑筋，选出正确答案！"
            setTextColor(0xFFFFF3B0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, 0, 0, dp(ctx, 16))
        }
        root.addView(tipTv)

        val btns = ArrayList<TextView>(4)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        fun showQ() {
            val q = questions[curLevel - 1]
            statusTv.text = "逻辑找规律大师 · 第 $curLevel / ${questions.size} 关"
            qTv.text = q.prompt
            popBounce(qTv)
            q.options.forEachIndexed { i, opt -> btns[i].text = opt }
        }

        val colors = listOf(0xFFFF6B6B.toInt(), 0xFF54A0FF.toInt(), 0xFF1DD1A1.toInt(), 0xFFFF9F43.toInt())
        for (i in 0 until 4) {
            val b = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = jellyBg(ctx, colors[i], colors[i], 22)
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 88), 1f).apply {
                    if (i > 0) marginStart = dp(ctx, 14)
                }
                setOnClickListener {
                    val q = questions[curLevel - 1]
                    if (text.toString() == q.answer) {
                        audio.playWin()
                        onLevelCleared(curLevel)
                        tipTv.text = "太聪明了！答对进入下一关！"
                        curLevel = if (curLevel < questions.size) curLevel + 1 else 1
                        popBounce(this)
                        showQ()
                    } else {
                        audio.playWrong()
                        tipTv.text = "再仔细观察一下规律哦！"
                    }
                }
            }
            btns.add(b)
            row.addView(b)
        }
        root.addView(row)
        showQ()
        btns.first().post { btns.first().requestFocus() }
        return root
    }

    // ──────────────────────── 游戏 6：彩虹打地鼠反应力挑战（10 关） ────────────────────────
    fun buildWhackMoleView(
        ctx: Context,
        startLevel: Int,
        audio: KidsAudioEngine,
        scope: CoroutineScope,
        onLevelCleared: (Int) -> Unit,
        onBackToLobby: () -> Unit,
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        var curLevel = startLevel.coerceIn(1, 10)
        var score = 0
        var activeIdx = -1
        var activeKind = 0 // 1=地鼠(+5) 2=金星星(+10) 3=炸弹(-5)
        var loopJob: Job? = null

        val (hdr, statusTv) = makeHeader(ctx, "", audio, onBack = {
            loopJob?.cancel()
            onBackToLobby()
        })
        root.addView(hdr)

        val holes = ArrayList<TextView>(9)
        fun targetScore(lv: Int) = 25 + (lv - 1) * 10
        fun tickMs(lv: Int) = (1350L - (lv - 1) * 95L).coerceAtLeast(520L)

        fun startRound(lv: Int) {
            curLevel = lv
            score = 0
            loopJob?.cancel()
            val goal = targetScore(lv)
            statusTv.text = "彩虹打地鼠 · 第 $lv / 10 关（得分 0 / 目标 $goal · 避开炸弹！）"
            loopJob = scope.launch {
                while (isActive) {
                    activeIdx = Random.nextInt(9)
                    activeKind = when (Random.nextInt(10)) {
                        in 0..5 -> 1
                        in 6..8 -> 2
                        else -> 3
                    }
                    holes.forEachIndexed { idx, tv ->
                        if (idx == activeIdx) {
                            when (activeKind) {
                                1 -> { tv.text = "小地鼠 +5"; tv.background = jellyBg(ctx, 0xFFFF9F43.toInt(), 0xFFFFBE76.toInt(), 20) }
                                2 -> { tv.text = "金星星 +10"; tv.background = jellyBg(ctx, 0xFFFECA57.toInt(), 0xFFFFE066.toInt(), 20) }
                                else -> { tv.text = "小炸弹 -5"; tv.background = jellyBg(ctx, 0xFFEE5253.toInt(), 0xFFFF6B6B.toInt(), 20) }
                            }
                            popBounce(tv)
                        } else {
                            tv.text = "草地洞"
                            tv.background = jellyBg(ctx, 0xAA1E6F50.toInt(), 0xCC2ECC71.toInt(), 20)
                        }
                    }
                    delay(tickMs(lv))
                }
            }
        }

        val grid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 440), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        for (r in 0 until 3) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(ctx, 10) }
            }
            for (c in 0 until 3) {
                val idx = r * 3 + c
                val tv = TextView(ctx).apply {
                    text = "草地洞"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isFocusableInTouchMode = true
                    layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 88), 1f).apply {
                        if (c > 0) marginStart = dp(ctx, 10)
                    }
                    setOnClickListener {
                        if (idx == activeIdx) {
                            when (activeKind) {
                                1 -> { score += 5; audio.playClick() }
                                2 -> { score += 10; audio.playCorrect() }
                                3 -> { score = (score - 5).coerceAtLeast(0); audio.playWrong() }
                            }
                            activeIdx = -1
                            text = "草地洞"
                            background = jellyBg(ctx, 0xAA1E6F50.toInt(), 0xCC2ECC71.toInt(), 20)
                            val goal = targetScore(curLevel)
                            if (score >= goal) {
                                loopJob?.cancel()
                                audio.playWin()
                                onLevelCleared(curLevel)
                                statusTv.text = "第 $curLevel 关过关！（得分 $score）即将进入下一关..."
                                scope.launch {
                                    delay(1400)
                                    startRound(if (curLevel < 10) curLevel + 1 else 1)
                                }
                            } else {
                                statusTv.text = "彩虹打地鼠 · 第 $curLevel / 10 关（得分 $score / 目标 $goal）"
                            }
                        }
                    }
                }
                holes.add(tv)
                row.addView(tv)
            }
            grid.addView(row)
        }
        root.addView(grid)
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { loopJob?.cancel() }
        })
        startRound(curLevel)
        holes[4].post { holes[4].requestFocus() }
        return root
    }
}
