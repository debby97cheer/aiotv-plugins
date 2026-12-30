package com.aiotv.kids

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * 4 款遥控器原生少儿益智小游戏（均带流畅过渡动效与八音盒音效反馈）：
 * 1. 记忆翻牌大挑战（3D rotationY 翻牌动画）
 * 2. 趣味算术大闯关（分龄难度：5以内 / 10以内 / 九九乘法）
 * 3. 英语与拼音识字配对（连击星星奖励）
 * 4. 数字华容道 3x3 益智拼图
 */
object KidsMiniGames {

    private fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    private fun rounded(ctx: Context, fill: Int, r: Int, stroke: Int = 0, sw: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(ctx, r).toFloat()
            if (sw > 0 && stroke != 0) setStroke(dp(ctx, sw), stroke)
        }

    private fun gameBtnBg(ctx: Context, normal: Int, focused: Int, stroke: Int = 0xFFFFD54F.toInt()): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(ctx, focused, 16, stroke, 3))
            addState(intArrayOf(android.R.attr.state_pressed), rounded(ctx, focused, 16, stroke, 3))
            addState(intArrayOf(), rounded(ctx, normal, 16, 0x55FFFFFF, 1))
        }

    private fun popBounce(v: View) {
        val sx = ObjectAnimator.ofFloat(v, "scaleX", 0.92f, 1.08f, 1f)
        val sy = ObjectAnimator.ofFloat(v, "scaleY", 0.92f, 1.08f, 1f)
        AnimatorSet().apply {
            playTogether(sx, sy)
            duration = 280
            interpolator = OvershootInterpolator(1.6f)
            start()
        }
    }

    private fun flipCardAnim(v: View, onMidpoint: () -> Unit) {
        v.animate().rotationY(90f).setDuration(120).setInterpolator(DecelerateInterpolator()).withEndAction {
            onMidpoint()
            v.rotationY = -90f
            v.animate().rotationY(0f).setDuration(140).setInterpolator(OvershootInterpolator(1.2f)).start()
        }.start()
    }

    // ──────────────────────── 游戏 1：记忆翻牌大挑战 (4x3) ────────────────────────
    fun buildMemoryMatchView(
        ctx: Context,
        audio: KidsAudioEngine,
        scope: CoroutineScope,
        onBackToLobby: () -> Unit,
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val pairs = listOf(
            "小熊" to 0xFFE67E22.toInt(),
            "小兔" to 0xFFE84393.toInt(),
            "苹果" to 0xFFE74C3C.toInt(),
            "火箭" to 0xFF3498DB.toInt(),
            "太阳" to 0xFFF39C12.toInt(),
            "青蛙" to 0xFF2ECC71.toInt(),
        )
        val deck = (pairs + pairs).shuffled().toMutableList()
        val matched = BooleanArray(deck.size)
        var firstIdx = -1
        var lockInput = false
        var steps = 0
        var matchedPairs = 0

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 12) }
        }
        val statusTv = TextView(ctx).apply {
            text = "记忆翻牌大挑战  ·  找出 6 对相同的卡片！（已配对 0/6 · 步数 0）"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(statusTv)
        header.addView(makeActionBtn(ctx, "返回大厅", 0xFF2C3E50.toInt()) {
            audio.playClick()
            onBackToLobby()
        })
        root.addView(header)

        val cardViews = ArrayList<TextView>(deck.size)
        val gridHolder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        for (r in 0 until 3) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(ctx, 12) }
            }
            for (c in 0 until 4) {
                val idx = r * 4 + c
                val tv = TextView(ctx).apply {
                    text = "？"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    background = gameBtnBg(ctx, 0xCC1E3A5F.toInt(), 0xEE2B5896.toInt())
                    isFocusable = true
                    isFocusableInTouchMode = true
                    layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 96), 1f).apply {
                        if (c > 0) marginStart = dp(ctx, 12)
                    }
                    setOnClickListener {
                        if (lockInput || matched[idx] || idx == firstIdx) return@setOnClickListener
                        audio.playClick()
                        val (label, color) = deck[idx]
                        flipCardAnim(this) {
                            text = label
                            background = gameBtnBg(ctx, color, color)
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
                                if (matchedPairs == pairs.size) {
                                    audio.playWin()
                                    statusTv.text = "太棒啦！全部配对成功！（共用 $steps 步 · 获得 3 颗大星星）"
                                } else {
                                    statusTv.text = "配对成功！已配对 $matchedPairs/6 · 步数 $steps"
                                }
                            } else {
                                lockInput = true
                                statusTv.text = "差一点哦，再记住它们的位置吧！（已配对 $matchedPairs/6 · 步数 $steps）"
                                scope.launch {
                                    delay(780)
                                    audio.playWrong()
                                    flipCardAnim(cardViews[prev]) {
                                        cardViews[prev].text = "？"
                                        cardViews[prev].background = gameBtnBg(ctx, 0xCC1E3A5F.toInt(), 0xEE2B5896.toInt())
                                    }
                                    flipCardAnim(cardViews[idx]) {
                                        cardViews[idx].text = "？"
                                        cardViews[idx].background = gameBtnBg(ctx, 0xCC1E3A5F.toInt(), 0xEE2B5896.toInt())
                                    }
                                    lockInput = false
                                }
                            }
                        }
                    }
                }
                cardViews.add(tv)
                row.addView(tv)
            }
            gridHolder.addView(row)
        }
        root.addView(gridHolder)
        cardViews.firstOrNull()?.post { cardViews.first().requestFocus() }
        return root
    }

    // ──────────────────────── 游戏 2：趣味算术大闯关（分龄） ────────────────────────
    fun buildMathQuizView(
        ctx: Context,
        ageGroup: AgeGroup,
        audio: KidsAudioEngine,
        onBackToLobby: () -> Unit,
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        var stars = 0
        var streak = 0
        var correctAns = 0

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 16) }
        }
        val scoreTv = TextView(ctx).apply {
            text = "趣味算术闯关（${ageGroup.label}）  ·  星星：0   连对：0"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(scoreTv)
        header.addView(makeActionBtn(ctx, "返回大厅", 0xFF2C3E50.toInt()) {
            audio.playClick()
            onBackToLobby()
        })
        root.addView(header)

        val questionTv = TextView(ctx).apply {
            setTextColor(0xFFFFE082.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 38f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(ctx, 0xAA13223A.toInt(), 20, 0x8842A5FF.toInt(), 2)
            val p = dp(ctx, 26)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 18) }
        }
        root.addView(questionTv)

        val feedbackTv = TextView(ctx).apply {
            text = "用遥控器选择正确的数字吧！"
            setTextColor(0xFF90CAF9.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(ctx, 16))
        }
        root.addView(feedbackTv)

        val optBtns = ArrayList<TextView>(4)
        val optRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        fun nextQuestion() {
            val (qText, ans) = when (ageGroup) {
                AgeGroup.AGE_0_3 -> {
                    val a = Random.nextInt(1, 5)
                    val b = Random.nextInt(1, 5)
                    "$a  +  $b  =  ?" to (a + b)
                }
                AgeGroup.AGE_3_6 -> {
                    if (Random.nextBoolean()) {
                        val a = Random.nextInt(2, 10)
                        val b = Random.nextInt(1, 10)
                        "$a  +  $b  =  ?" to (a + b)
                    } else {
                        val a = Random.nextInt(5, 15)
                        val b = Random.nextInt(1, a)
                        "$a  -  $b  =  ?" to (a - b)
                    }
                }
                AgeGroup.AGE_6_12 -> {
                    when (Random.nextInt(3)) {
                        0 -> {
                            val a = Random.nextInt(2, 10)
                            val b = Random.nextInt(2, 10)
                            "$a  ×  $b  =  ?" to (a * b)
                        }
                        1 -> {
                            val a = Random.nextInt(10, 35)
                            val b = Random.nextInt(5, 25)
                            "$a  +  $b  =  ?" to (a + b)
                        }
                        else -> {
                            val a = Random.nextInt(20, 50)
                            val b = Random.nextInt(5, a - 1)
                            "$a  -  $b  =  ?" to (a - b)
                        }
                    }
                }
            }
            correctAns = ans
            questionTv.text = qText
            popBounce(questionTv)

            val choices = linkedSetOf(ans)
            while (choices.size < 4) {
                val delta = Random.nextInt(-5, 6)
                val cand = (ans + delta).coerceAtLeast(0)
                choices.add(cand)
            }
            val shuffled = choices.toList().shuffled()
            optBtns.forEachIndexed { idx, btn ->
                val v = shuffled[idx]
                btn.text = v.toString()
                btn.tag = v
            }
        }

        val btnColors = listOf(0xCC1E88E5.toInt(), 0xCC43A047.toInt(), 0xCCFB8C00.toInt(), 0xCC8E24AA.toInt())
        for (i in 0 until 4) {
            val btn = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = gameBtnBg(ctx, btnColors[i], 0xFF00ACC1.toInt())
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 88), 1f).apply {
                    if (i > 0) marginStart = dp(ctx, 14)
                }
                setOnClickListener {
                    val chosen = tag as? Int ?: return@setOnClickListener
                    if (chosen == correctAns) {
                        stars++
                        streak++
                        if (streak % 5 == 0) audio.playWin() else audio.playCorrect()
                        feedbackTv.text = "答对啦！真聪明！继续下一题~"
                        feedbackTv.setTextColor(0xFF69F0AE.toInt())
                        scoreTv.text = "趣味算术闯关（${ageGroup.label}）  ·  星星：$stars   连对：$streak"
                        popBounce(this)
                        nextQuestion()
                    } else {
                        streak = 0
                        audio.playWrong()
                        feedbackTv.text = "再算一算哦，差点就对啦！"
                        feedbackTv.setTextColor(0xFFFFAB91.toInt())
                        scoreTv.text = "趣味算术闯关（${ageGroup.label}）  ·  星星：$stars   连对：$streak"
                    }
                }
            }
            optBtns.add(btn)
            optRow.addView(btn)
        }
        root.addView(optRow)
        nextQuestion()
        optBtns.first().post { optBtns.first().requestFocus() }
        return root
    }

    // ──────────────────────── 游戏 3：英语 & 拼音识字配对 ────────────────────────
    fun buildWordMatchView(
        ctx: Context,
        audio: KidsAudioEngine,
        onBackToLobby: () -> Unit,
    ): View {
        val bank = listOf(
            "Apple (píng guǒ)" to "苹果",
            "Cat (xiǎo māo)" to "小猫",
            "Dog (xiǎo gǒu)" to "小狗",
            "Sun (tài yáng)" to "太阳",
            "Star (xīng xing)" to "星星",
            "Fish (xiǎo yú)" to "小鱼",
            "Bird (xiǎo niǎo)" to "小鸟",
            "Tree (dà shù)" to "大树",
            "Flower (huā duǒ)" to "花朵",
            "Car (qì chē)" to "汽车",
            "Water (shuǐ)" to "水",
            "Book (shū běn)" to "书本",
            "Moon (yuè liang)" to "月亮",
            "Rainbow (cǎi hóng)" to "彩虹",
            "Panda (xióng māo)" to "熊猫",
        )
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        var stars = 0
        var targetZh = ""

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 16) }
        }
        val scoreTv = TextView(ctx).apply {
            text = "英语 & 拼音识字配对  ·  已点亮星星：0"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(scoreTv)
        header.addView(makeActionBtn(ctx, "返回大厅", 0xFF2C3E50.toInt()) {
            audio.playClick()
            onBackToLobby()
        })
        root.addView(header)

        val promptTv = TextView(ctx).apply {
            setTextColor(0xFF80D8FF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(ctx, 0xAA162640.toInt(), 20, 0x8864B5F6.toInt(), 2)
            val p = dp(ctx, 26)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 16) }
        }
        root.addView(promptTv)

        val tipTv = TextView(ctx).apply {
            text = "找出上面单词对应的中文意思吧！"
            setTextColor(0xFFB0BEC5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setPadding(0, 0, 0, dp(ctx, 14))
        }
        root.addView(tipTv)

        val optBtns = ArrayList<TextView>(4)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        fun nextWord() {
            val pick = bank.random()
            promptTv.text = pick.first
            targetZh = pick.second
            popBounce(promptTv)
            val distractors = bank.map { it.second }.filter { it != targetZh }.shuffled().take(3)
            val all = (distractors + targetZh).shuffled()
            optBtns.forEachIndexed { idx, b -> b.text = all[idx] }
        }

        val colors = listOf(0xCC26A69A.toInt(), 0xCC5C6BC0.toInt(), 0xCCEC407A.toInt(), 0xCCFFA726.toInt())
        for (i in 0 until 4) {
            val btn = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = gameBtnBg(ctx, colors[i], 0xFF29B6F6.toInt())
                isFocusable = true
                isFocusableInTouchMode = true
                layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 84), 1f).apply {
                    if (i > 0) marginStart = dp(ctx, 14)
                }
                setOnClickListener {
                    if (text.toString() == targetZh) {
                        stars++
                        if (stars % 5 == 0) audio.playWin() else audio.playCorrect()
                        tipTv.text = "答对啦！你认识的词越来越多啦！"
                        tipTv.setTextColor(0xFF69F0AE.toInt())
                        scoreTv.text = "英语 & 拼音识字配对  ·  已点亮星星：$stars"
                        popBounce(this)
                        nextWord()
                    } else {
                        audio.playWrong()
                        tipTv.text = "再仔细看看拼音提示哦！"
                        tipTv.setTextColor(0xFFFFAB91.toInt())
                    }
                }
            }
            optBtns.add(btn)
            row.addView(btn)
        }
        root.addView(row)
        nextWord()
        optBtns.first().post { optBtns.first().requestFocus() }
        return root
    }

    // ──────────────────────── 游戏 4：数字华容道 (3x3 益智拼图) ────────────────────────
    fun buildSlidingPuzzleView(
        ctx: Context,
        audio: KidsAudioEngine,
        onBackToLobby: () -> Unit,
    ): View {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val board = IntArray(9) { if (it < 8) it + 1 else 0 }
        var steps = 0

        // 通过合法随机移动打乱，确保 100% 有解
        fun shuffleSolvable() {
            for (i in 0..7) board[i] = i + 1
            board[8] = 0
            var zeroPos = 8
            repeat(60) {
                val r = zeroPos / 3
                val c = zeroPos % 3
                val neighbors = mutableListOf<Int>()
                if (r > 0) neighbors += (r - 1) * 3 + c
                if (r < 2) neighbors += (r + 1) * 3 + c
                if (c > 0) neighbors += r * 3 + (c - 1)
                if (c < 2) neighbors += r * 3 + (c + 1)
                val next = neighbors.random()
                board[zeroPos] = board[next]
                board[next] = 0
                zeroPos = next
            }
            steps = 0
        }
        shuffleSolvable()

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(ctx, 14) }
        }
        val statusTv = TextView(ctx).apply {
            text = "数字华容道 3×3  ·  把数字按 1~8 排整齐吧！（步数：0）"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(statusTv)
        header.addView(makeActionBtn(ctx, "返回大厅", 0xFF2C3E50.toInt()) {
            audio.playClick()
            onBackToLobby()
        })
        root.addView(header)

        val cells = ArrayList<TextView>(9)
        fun renderBoard() {
            var solved = true
            for (i in 0 until 9) {
                val v = board[i]
                if (i < 8 && v != i + 1) solved = false
                val tv = cells[i]
                if (v == 0) {
                    tv.text = ""
                    tv.background = gameBtnBg(ctx, 0x44101A2C.toInt(), 0x771E3A5F.toInt())
                } else {
                    tv.text = v.toString()
                    val rightSpot = v == i + 1
                    tv.background = gameBtnBg(
                        ctx,
                        if (rightSpot) 0xCC2E7D32.toInt() else 0xCC1976D2.toInt(),
                        0xFF29B6F6.toInt(),
                    )
                }
            }
            if (solved && steps > 0) {
                audio.playWin()
                statusTv.text = "恭喜通关！你用了 $steps 步拼好了数字华容道！"
            } else {
                statusTv.text = "数字华容道 3×3  ·  点击空格旁边的数字即可滑动（步数：$steps）"
            }
        }

        val gridBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 320), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        for (r in 0 until 3) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(ctx, 10) }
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
                        val zeroIdx = board.indexOf(0)
                        val zr = zeroIdx / 3
                        val zc = zeroIdx % 3
                        if (kotlin.math.abs(r - zr) + kotlin.math.abs(c - zc) == 1) {
                            board[zeroIdx] = board[idx]
                            board[idx] = 0
                            steps++
                            audio.playClick()
                            popBounce(cells[zeroIdx])
                            renderBoard()
                        } else {
                            audio.playWrong()
                        }
                    }
                }
                cells.add(tv)
                row.addView(tv)
            }
            gridBox.addView(row)
        }
        root.addView(gridBox)
        renderBoard()
        cells.first().post { cells.first().requestFocus() }
        return root
    }

    private fun makeActionBtn(ctx: Context, text: String, bg: Int, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            val ph = dp(ctx, 14)
            val pv = dp(ctx, 8)
            setPadding(ph, pv, ph, pv)
            background = gameBtnBg(ctx, bg, 0xFF29B6F6.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { onClick() }
        }
}
