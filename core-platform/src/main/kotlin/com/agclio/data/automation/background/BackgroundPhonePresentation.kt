package com.agclio.data.automation.background

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView

/** The actual app-owned window drawn on the private display. No external Activity or input. */
internal class BackgroundPhonePresentation(
    context: Context,
    display: Display,
    private val displayId: Int,
) : Presentation(context, display) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.apply {
            // The preview is not an interactive system window; never compete for the user's focus.
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            setBackgroundDrawable(ColorDrawable(Color.rgb(19, 27, 40)))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(19, 27, 40))
            setPadding(24, 24, 24, 24)
            addView(TextView(context).apply {
                text = "Agclio"
                textSize = 32f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(TextView(context).apply {
                text = "#${displayId}"
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(176, 198, 220))
            })
            addView(TextClock(context).apply {
                format12Hour = "h:mm:ss"
                format24Hour = "HH:mm:ss"
                textSize = 24f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(0, 16, 0, 0)
            })
        }
        setContentView(content)
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}
