package com.retrotv.gamebox.ui

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.retrotv.gamebox.R

/**
 * 全屏遮罩 + 居中卡片的公共弹窗。
 *
 * 背景：部分设备（如坚果投影 Android 9）会把普通 wrap 内容 Dialog 的高度限制到半屏，
 * 长内容（游戏长按菜单、候选封面网格）会被裁掉底部按钮。统一改为全屏 Dialog +
 * FrameLayout scrim + 居中卡片，卡片尺寸完全由调用方控制。
 *
 * 用法：
 *   lateinit var cd: CardDialog
 *   cd = CardDialog(activity, boardWidthRatio = 0.48f,
 *       onShow = { CardDialog.focusInTouchMode(firstView) },
 *       onDismiss = { restoreFocus() })
 *   cd.card.setPadding(cd.dp(24), cd.dp(20), cd.dp(24), cd.dp(20))
 *   cd.card.addView(...)
 *   cd.show()
 */
class CardDialog(
    context: Context,
    boardWidthRatio: Float,
    boardHeight: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
    private val onShow: ((Dialog) -> Unit)? = null,
    private val onDismiss: (() -> Unit)? = null
) {
    val dialog: Dialog = Dialog(context, R.style.DarkDialog)
    val card: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        // 消费卡片空白处点击，避免穿透到外层 scrim
        isClickable = true
        setBackgroundResource(R.drawable.bg_dialog)
    }
    private val density = context.resources.displayMetrics.density

    fun dp(v: Int): Int = (v * density).toInt()

    init {
        val dm = context.resources.displayMetrics
        val scrim = FrameLayout(context).apply {
            addView(card, FrameLayout.LayoutParams(
                (dm.widthPixels * boardWidthRatio).toInt(),
                boardHeight,
                Gravity.CENTER
            ))
        }
        dialog.setContentView(scrim)
        // 点遮罩空白处关闭
        scrim.setOnClickListener { dialog.dismiss() }
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            onShow?.invoke(dialog)
        }
        dialog.setOnDismissListener { onDismiss?.invoke() }
    }

    fun show() = dialog.show()

    fun dismiss() {
        try {
            dialog.dismiss()
        } catch (_: Throwable) {
        }
    }

    companion object {
        /**
         * 触摸长按打开弹窗时仍处于 touch mode，必须让首个可交互控件支持在 touch mode 下
         * 拿焦点，否则第一次按 OK 只会落焦、不触发点击。
         */
        fun focusInTouchMode(v: View?) {
            if (v == null) return
            v.isFocusableInTouchMode = true
            v.requestFocus()
        }
    }
}
